package com.sillage.zeeho.dashboardota;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import java.io.*;
import java.util.concurrent.*;

/** One owner for import, validation and transfer; UI can detach without cancelling a transfer. */
public final class DashboardOtaService extends Service {
    public static final String IMPORT = "import", PROBE = "probe", PUSH = "push";
    private static final String CHANNEL = "dashboard_ota_29";
    private static final int NOTIFICATION = 209;
    public final class LocalBinder extends Binder { public DashboardOtaService service() { return DashboardOtaService.this; } }
    private final LocalBinder binder = new LocalBinder();
    // App-level serial history writer shared across service instances:
    // save, clear and task-start markers land in queue order, so an
    // old snapshot can never write back after a clear, and a rebuilt
    // service cannot reorder writes.
    private static final ExecutorService HISTORY_WRITER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ota-history"); t.setDaemon(true); return t;
    });
    private final ExecutorService worker = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "ota-worker"); t.setDaemon(true); return t;
    });
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile OtaSession session;
    private volatile Thread runner;
    private volatile boolean busy;
    private volatile String status = "请选择固件并完成预检", info = "未选择固件", sha = "", name = "";
    private volatile long sent, total;
    private volatile String details="";
    private int lastStart;
    private final StringBuilder log = new StringBuilder();
    private File directory, selected;
    private boolean zip;
    private volatile boolean verified;
    private volatile VehicleModel checkedModel=VehicleModel.NONE;
    private PowerManager.WakeLock wake;
    private android.net.wifi.WifiManager.WifiLock wifi;
    public static final class Snapshot {
        public final boolean busy, verified, isZip;
        public final VehicleModel checkedModel;
        public final String status, info, log, details, sha;
        public final long sent, total;
        Snapshot(DashboardOtaService s) {
            busy=s.busy; verified=s.verified; isZip=s.zip; checkedModel=s.checkedModel;
            status=s.status; info=s.info; details=s.details; sha=s.sha; sent=s.sent; total=s.total;
            synchronized (s.log) { log=s.log.toString(); }
        }
    }
    public Snapshot snapshot() { return new Snapshot(this); }
    public static void command(Context context, String action, String host, boolean flash, Uri uri, String expected, VehicleModel model) {
        command(context,action,host,flash,uri,expected,model,false);
    }

    static void command(Context context, String action, String host, boolean flash, Uri uri,
                        String expected, VehicleModel model, boolean rawTargetConfirmed) {
        Intent i = new Intent(context, DashboardOtaService.class).setAction(action)
                .putExtra("model",model.name()).putExtra("approved",expected).putExtra("host", host).putExtra("flash", flash).putExtra("rawTargetConfirmed",rawTargetConfirmed);
        if (uri != null) { i.setData(uri); i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        context.startForegroundService(i);
    }
    @Override public void onCreate() {
        super.onCreate(); directory = new File(getFilesDir(), "dashboard-ota");
        directory.mkdirs(); OtaPreparation.clean(directory); selected = new File(directory, "selected.pkg");
        File[] stale = directory.listFiles((d,n) -> n.startsWith("selected") && n.endsWith(".part"));
        if (stale != null) for (File f : stale) f.delete();
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "仪表更新", NotificationManager.IMPORTANCE_LOW));
        android.content.SharedPreferences history=getSharedPreferences("ota29_history",0);
        String previous=history.getString("result","");
        if (selected.isFile()) { name=history.getString("name","上次选择的固件"); info=name+"\n请重新校验"; status="请点击重新校验，确认固件信息"; }
        if(!previous.isEmpty())status="上次任务："+previous+"\n再次推送前请重新校验固件。";
        synchronized(log){log.append(history.getString("log",""));}
    }
    @Override public IBinder onBind(Intent intent) { return binder; }
    @Override public int onStartCommand(Intent intent, int flags, int id) {
        // startForegroundService obliges startForeground within ~5 s on
        // Android 12+, even for a duplicate or empty start; satisfy it
        // before returning or stopping, or the process is killed with
        // ForegroundServiceDidNotStartInTimeException.
        if (busy) {
            // Adopt the newest startId: stopSelf(oldId) would not stop
            // the service once a newer start has been delivered.
            lastStart=id;
            try { startForeground(NOTIFICATION, notification()); } catch (RuntimeException ignored) {}
            append("已有任务执行中，忽略重复启动。"); return START_NOT_STICKY;
        }
        if (intent == null || intent.getAction() == null) {
            try { startForeground(NOTIFICATION, notification()); } catch (RuntimeException ignored) {}
            stopForeground(true); stopSelf(id); return START_NOT_STICKY;
        }
        lastStart=id;
        busy=true; sent=0; total=0; session=new OtaSession();
        // Single start marker, through the queue only: if the process
        // dies mid-task, reopening shows the interruption notice, and
        // no out-of-queue write can be overwritten by a queued one.
        HISTORY_WRITER.execute(() ->
            getSharedPreferences("ota29_history",0).edit()
                .putString("result","任务中断或未记录结果，请查看仪表").commit());
        status="准备任务…";
        try { startForeground(NOTIFICATION, notification()); acquireLocks(); }
        catch (RuntimeException error) { status="无法启动后台任务，请检查应用权限"; append(status); busy=false; session.close(); releaseLocks(); stopSelf(id); return START_NOT_STICKY; }
        final OtaSession task = session;
        final String action=intent.getAction(), host=intent.getStringExtra("host");
        final boolean flash=intent.getBooleanExtra("flash",false);
        final boolean rawTargetConfirmed=intent.getBooleanExtra("rawTargetConfirmed",false);
        final Uri uri=intent.getData();
        final VehicleModel model=VehicleModel.from(intent.getStringExtra("model"));
        worker.submit(() -> {
            runner=Thread.currentThread();
            // Set on the main thread when the final result commits;
            // late progress/status callbacks are then rejected.
            final boolean[] ended = {false};
            String result = null;
            try {
                model.requireSelected();
                DashboardTransport.Events events = new DashboardTransport.Events() {
                    public void log(String text) { main.post(() -> { if (session == task && !ended[0]) append(text); }); }
                    public void progress(long done, long size) { main.post(() -> { if (session == task && !ended[0]) { sent=done; total=size; } }); }
                    public void status(String line) { main.post(() -> { if (session == task && !ended[0]) { status=line; sent=total=0; } }); }
                };
                DashboardTransport transport = new DashboardTransport(task,events);
                if (IMPORT.equals(action)) {
                    commitOnMain(task, () -> {
                        verified=false; checkedModel=VehicleModel.NONE; info="等待校验"; details=""; sha="";
                    });
                    if (uri != null) importFile(uri,task);
                    validate(task,model,false); result="本地校验通过，未发送。";
                } else {
                    String target=NetworkAddress.requirePrivateIpv4(host==null?"":host);
                    if (PROBE.equals(action)) { events.status("检测网络与端口…");
                        result=model==VehicleModel.AE7_FB70 ? transport.probeAe7Both(target)
                                : transport.probe(target,model==VehicleModel.AE4_MAX_MY25); }
                    else if (PUSH.equals(action)) {
                        String approved=intent.getStringExtra("approved");
                        if(!verified || checkedModel!=model || approved==null || approved.isEmpty() || !approved.equals(sha))
                            throw new IOException("请重新校验并确认固件");
                        events.status("正在重新校验固件");
                        File pack=validate(task,model,true);
                        try {
                            task.check();
                            if(!approved.equals(sha)) {
                                commitOnMain(task, () -> verified=false);
                                throw new IOException("固件已变化，请重新确认");
                            }
                            final boolean inputZip=zip;
                            if(model!=VehicleModel.AE5I && !rawTargetConfirmed)
                                throw new IOException("请核对仪表铭牌并直连后再更新。");
                            OtaPreparation.Sender sendRoute=zipFile->Ae7Route.choose(model,task,port->{
                                events.status("正在连接 "+port);
                                return transport.connectBeforeSend(target,port);
                            },socket->{
                                events.status("通过 10950 发送 ZIP");
                                return transport.push10950Connected(target,socket,zipFile,flash,model==VehicleModel.AE7_FB70,false);
                            },socket->{
                                events.status("通过 10086 发送 BIN"+(inputZip?"（从 ZIP 提取）":""));
                                if(model==VehicleModel.AE4_MAX_MY25)
                                    return Fe41Update.sendConfirmed(socket,pack,task,events::progress,rawTargetConfirmed,flash,approved);
                                if(model==VehicleModel.AE7_FB70)
                                    return Ae7Route.send10086(socket,pack,task,events,rawTargetConfirmed,flash,approved);
                                return transport.push10086(socket,pack,flash,approved);
                            });
                            if(model==VehicleModel.AE4_MAX_MY25) {
                                result=sendRoute.send(null);
                            } else if(inputZip && model==VehicleModel.AE5I) {
                                result=sendRoute.send(selected);
                            } else {
                                boolean ae7=model==VehicleModel.AE7_FB70;
                                result=OtaPreparation.canonicalZip(pack,
                                        ae7?PackageVerifier.AE7_PACK_SIZE:PackageVerifier.EXPECT_PACK_SIZE,
                                        approved,task,events,sendRoute);
                            }
                        } finally {
                            if(pack!=null && !pack.equals(selected) && !pack.delete() && pack.exists())
                                events.log("临时固件未能删除");
                        }
                    } else throw new IOException("未知任务");
                }
            } catch (Exception e) {
                result=task.isCancelled() || Thread.currentThread().isInterrupted()
                        ?"任务已取消；已发出的固件或更新指令不能撤回"
                        :e instanceof java.net.SocketTimeoutException?"连接超时，请检查仪表网络"
                        :e instanceof java.util.zip.ZipException?"ZIP 文件损坏，未发送"
                        :"任务未完成，"+OtaText.clean(e.getMessage()==null?e.getClass().getSimpleName():e.getMessage());
            } finally {
                task.close(); Thread.interrupted();
                // Final result, history snapshot and cleanup commit in
                // one main-thread callback; late progress is rejected
                // once ended is set, so it cannot overwrite the result.
                final String finalResult = result == null ? "任务未完成" : result;
                main.post(() -> {
                    if (session != task) return; // abandoned / newer task owns the service
                    ended[0] = true;
                    status = finalResult;
                    append(status);
                    runner = null;
                    if(!verified && ("正在校验".equals(info)||"等待校验".equals(info))) info="请重新选择固件";
                    String savedLog; synchronized(log){savedLog=log.toString();}
                    // Main thread only commits state + snapshot; the
                    // disk write runs on a serial background thread so
                    // slow storage cannot stall the UI or next task.
                    final String snapResult=status, snapInfo=info, snapName=name;
                    HISTORY_WRITER.execute(() -> {
                        try {
                            boolean saved=getSharedPreferences("ota29_history",0).edit()
                                    .putString("result",snapResult).putString("info",snapInfo)
                                    .putString("name",snapName).putString("log",savedLog).commit();
                            if (!saved) main.post(() -> append("本次任务记录未保存"));
                        } catch (RuntimeException failure) {
                            main.post(() -> append("本次任务记录未保存"));
                        }
                    });
                    busy=false; releaseLocks(); stopForeground(true); stopSelf(lastStart);
                });
            }
        });
        return START_NOT_STICKY;
    }
    /** Shared task state may only be written by the current session.
     *  An abandoned task returning from a blocking provider call must
     *  confirm it is still current before touching any shared field. */
    private void requireCurrent(OtaSession task) throws IOException {
        if (session != task) throw new IOException("任务已被新任务取代");
        task.check();
    }
    /** Commit shared state on the main thread: session check and the
     *  writes happen in one main-thread callback, so a takeover (also
     *  main-thread) cannot slip between check and write. */
    private void commitOnMain(OtaSession task, Runnable writes) throws IOException {
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        boolean[] committed = {false};
        main.post(() -> {
            if (session == task && !task.isCancelled()) { writes.run(); committed[0] = true; }
            done.countDown();
        });
        try { done.await(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new InterruptedIOException("操作已取消"); }
        if (!committed[0]) throw new IOException("任务已被新任务取代");
    }
    private void importFile(Uri uri, OtaSession task) throws Exception {
        requireCurrent(task);
        main.post(() -> { if (session == task) status="导入固件到应用私有目录…"; });
        if (directory.getUsableSpace() < 140L*1024*1024)
            throw new IOException("手机存储空间不足，请至少留出 140 MB 后重试");
        // Unique temp per import: an abandoned import (cancelled while
        // the provider was stuck opening) must never truncate or delete
        // the temp file a newer import is writing.
        File partial = new File(directory,"selected-"+System.nanoTime()+".part");
        boolean complete=false; long size=0;
        try {
        try (InputStream in=getContentResolver().openInputStream(uri); OutputStream out=new FileOutputStream(partial)) {
            if (in==null) throw new IOException("无法读取所选文件");
            // Cancel closes the stream so a blocked cloud read wakes up.
            task.trackCloseable(in);
            byte[] b=new byte[1024*1024];int n;
            while ((n=in.read(b))!=-1) {
                task.check();size+=n;
                if (size>512L*1024*1024) throw new IOException("固件超过 512 MiB 上限");
                if ((size & 0x3FFFFFFL) == 0 && directory.getUsableSpace() < 32L*1024*1024)
                    throw new IOException("手机存储空间不足，导入已停止");
                out.write(b,0,n); final long doneSize=size; main.post(() -> { if (session == task) sent=doneSize; });
            }
            if (size<1024) throw new IOException("文件过小，无法作为仪表整包");
        }
        requireCurrent(task);
        if (!partial.renameTo(selected)) throw new IOException("固件保存失败");
        complete=true;
        } finally { if (!complete) partial.delete(); }
        String displayName="所选固件";
        try (android.database.Cursor cursor=getContentResolver().query(uri,new String[]{android.provider.OpenableColumns.DISPLAY_NAME},null,null,null)) {
            if(cursor!=null&&cursor.moveToFirst())displayName=cursor.getString(0);
        } catch (RuntimeException ignored) {}
        final String finalName=displayName;
        commitOnMain(task, () -> name=finalName);
    }
    private File validate(OtaSession task,VehicleModel model,boolean retainBare) throws Exception {
        commitOnMain(task, () -> {
            verified=false; checkedModel=VehicleModel.NONE; details=""; sha=""; info="正在校验"; sent=total=0;
        });
        if (!selected.isFile()) throw new IOException("尚未选择固件");
        boolean isZip;
        try (InputStream in=new FileInputStream(selected)) { isZip=in.read()=='P' && in.read()=='K'; }
        String baseInfo=(name==null?"固件":name.replaceAll("[\\p{Cntrl}]"," "))+"\n"+(isZip?"ZIP":"BIN")+"  "+OtaText.size(selected.length());
        commitOnMain(task, () -> { zip=isZip; info=baseInfo; });
        if(!isZip && !DashboardTransport.isRawPack(selected)) throw new IOException("请选择完整的 GEMINI 固件");
        File extracted=null;
        try {
            File source=selected;
            if(isZip){main.post(() -> { if (session == task) status="正在读取 ZIP"; });
                extracted=PackageVerifier.extractInnerPack(selected);source=extracted;}
            PackageVerifier.Result r=PackageVerifier.verifyPack(source,line->{
                try {task.check();}catch(IOException e){throw new java.util.concurrent.CancellationException("校验已取消");}
                String stage=OtaText.stage(line);
                main.post(() -> { if (session == task) status=stage; });
            });
            requireCurrent(task);
            String verdict=OtaText.result(r);
            String resultDetails=OtaText.details(r);
            if(!r.allOk() || r.checks.size()!=6) {
                String failInfo=baseInfo+"\n"+model.label+"\n"+verdict;
                commitOnMain(task, () -> { details=resultDetails; info=failInfo; });
                throw new IOException(verdict);
            }
            model.requireMatch(r.profile);
            main.post(() -> { if (session == task) status="正在保存校验结果"; });
            // The service owns selected.pkg and serializes import/validation/push.
            // Hold the exact verified ZIP extraction only for the 10086 caller.
            // Approved hash always binds the inner GEMINI_PACK.BIN that
            // will actually be sent, whether the user picked a ZIP or a
            // bare BIN; senders compare against the BIN, never the ZIP.
            String digest=DashboardTransport.digest(source,"SHA-256",task);
            String finalDetails=resultDetails+"\n内层固件 BIN SHA-256\n"+digest;
            String finalInfo=baseInfo+"\n"+model.label+"\n"+verdict;
            commitOnMain(task, () -> {
                sha=digest; details=finalDetails; info=finalInfo;
                checkedModel=model; verified=true;
            });
            if(!retainBare)return null;
            extracted=null; // Caller owns the extraction until the push finishes.
            return source;
        }finally{if(extracted!=null)extracted.delete();}
    }
    /** The UI calls this on the main thread when changing model. */
    void invalidateModelApproval() {
        if (busy) return;
        verified=false; checkedModel=VehicleModel.NONE; sha=""; details="";
        info=selected.isFile()?"已有固件，请重新校验":"未选择固件";
        status="请按所选车型校验固件";
        sent=total=0;
    }
    public void cancel() {
        Thread t=runner; if(t!=null)t.interrupt();
        final OtaSession s=session; if(s!=null)s.close();
        if (!busy || s == null) return;
        // A cloud provider can block inside openInputStream() before any
        // stream exists to close. If the worker has not finished shortly
        // after cancel, abandon it: release the UI/service state so the
        // task does not show busy forever. The abandoned worker's
        // completion is ignored via the session-identity guard, and its
        // partial file is cleaned up when it eventually returns.
        main.postDelayed(() -> {
            if (busy && session == s) {
                session = null; runner = null; busy = false;
                status = "任务已取消（文件提供方无响应，已放弃等待）";
                append(status);
                releaseLocks(); stopForeground(true); stopSelf(lastStart);
            }
        }, 15000);
    }
    /** Async: callback receives the actual disk result on the main thread. */
    public void clearHistory(java.util.function.Consumer<Boolean> done) {
        if (busy) { done.accept(false); return; }
        HISTORY_WRITER.execute(() -> {
            boolean cleared = HistoryStorage.clear(getSharedPreferences("ota29_history",0));
            main.post(() -> { if (cleared) applyClearedState(); done.accept(cleared); });
        });
    }
    private void applyClearedState() {
        synchronized (log) { log.setLength(0); }
        info="记录已清除，请重新预检固件";
        sha=""; details=""; checkedModel=VehicleModel.NONE; verified=false;
        status="记录已清除"; sent=0; total=0;
    }

    private void append(String text) {
        synchronized(log){log.append(text).append('\n');if(log.length()>60000)log.delete(0,log.length()-60000);}
    }
    private Notification notification() {
        PendingIntent open=PendingIntent.getActivity(this,0,new Intent(this,DashboardOtaActivity.class),PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this,CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("仪表更新").setContentText("任务执行中，点击查看状态")
                .setContentIntent(open).setOngoing(true).build();
    }
    private void acquireLocks() {
        PowerManager power=(PowerManager)getSystemService(POWER_SERVICE);
        wake=power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"zeeho:dashboard-ota");wake.acquire(30*60*1000L);
        android.net.wifi.WifiManager manager=(android.net.wifi.WifiManager)getApplicationContext().getSystemService(WIFI_SERVICE);
        if(manager!=null){wifi=manager.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF,"zeeho:dashboard-ota");wifi.acquire();}
    }
    private void releaseLocks() { if(wake!=null&&wake.isHeld())wake.release();if(wifi!=null&&wifi.isHeld())wifi.release(); }
    @Override public void onDestroy() { cancel();worker.shutdownNow();releaseLocks();super.onDestroy(); }
}
