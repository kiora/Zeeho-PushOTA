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
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile OtaSession session;
    private volatile Future<?> future;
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
    private PowerManager.WakeLock wake;
    private android.net.wifi.WifiManager.WifiLock wifi;
    public static final class Snapshot {
        public final boolean busy, verified, isZip;
        public final String status, info, log, details, sha;
        public final long sent, total;
        Snapshot(DashboardOtaService s) {
            busy=s.busy; verified=s.verified; isZip=s.zip;
            status=s.status; info=s.info; details=s.details; sha=s.sha; sent=s.sent; total=s.total;
            synchronized (s.log) { log=s.log.toString(); }
        }
    }
    public Snapshot snapshot() { return new Snapshot(this); }
    public static void command(Context context, String action, String host, boolean flash, Uri uri, String expected) {
        Intent i = new Intent(context, DashboardOtaService.class).setAction(action)
                .putExtra("approved",expected).putExtra("host", host).putExtra("flash", flash);
        if (uri != null) { i.setData(uri); i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        context.startForegroundService(i);
    }
    @Override public void onCreate() {
        super.onCreate(); directory = new File(getFilesDir(), "dashboard-ota");
        directory.mkdirs(); OtaPreparation.clean(directory); selected = new File(directory, "selected.pkg");
        File partial = new File(directory,"selected.part");
        if (partial.isFile()) partial.delete();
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
        lastStart=id;
        if (busy) { append("已有任务执行中，忽略重复启动。"); return START_NOT_STICKY; }
        if (intent == null || intent.getAction() == null) { stopSelf(id); return START_NOT_STICKY; }
        busy=true; sent=0; total=0; session=new OtaSession();
        status="准备任务…";
        getSharedPreferences("ota29_history",0).edit().putString("result","任务中断或未记录结果，请查看仪表").apply();
        try { startForeground(NOTIFICATION, notification()); acquireLocks(); }
        catch (RuntimeException error) { status="无法启动后台任务，请检查应用权限"; append(status); busy=false; session.close(); releaseLocks(); stopSelf(id); return START_NOT_STICKY; }
        final OtaSession task = session;
        final String action=intent.getAction(), host=intent.getStringExtra("host");
        final boolean flash=intent.getBooleanExtra("flash",false);
        final Uri uri=intent.getData();
        future=worker.submit(() -> {
            runner=Thread.currentThread();
            try {
                DashboardTransport.Events events = new DashboardTransport.Events() {
                    public void log(String text) { append(text); }
                    public void progress(long done, long size) { sent=done; total=size; }
                    public void status(String line) { status=line; sent=total=0; }
                };
                DashboardTransport transport = new DashboardTransport(task,events);
                if (IMPORT.equals(action)) {
                    verified=false; info="等待校验"; details=""; sha="";
                    if (uri != null) importFile(uri,task);
                    validate(task,false); status="本地预检通过。未发送。";
                } else {
                    String target=NetworkAddress.requirePrivateIpv4(host==null?"":host);
                    if (PROBE.equals(action)) { status="检测网络与端口…"; status=transport.probe(target); }
                    else if (PUSH.equals(action)) {
                        String approved=intent.getStringExtra("approved");
                        if(!verified || approved==null || approved.isEmpty() || !approved.equals(sha))
                            throw new IOException("请重新校验并确认固件");
                        status="正在重新预检固件";
                        File pack=validate(task,!zip);
                        try {
                            task.check();
                            if(!approved.equals(sha)) {
                                verified=false;
                                throw new IOException("固件已变化，请重新确认");
                            }
                            if (zip) {
                                events.status("通过 10950 发送已校验的 ZIP");
                                status=transport.push10950(target,selected,flash);
                            } else {
                                events.status("正在连接 10086");
                                java.net.Socket socket=transport.connect10086BeforeSend(target);
                                if (socket!=null) {
                                    events.status("通过 10086 发送 BIN");
                                    status=transport.push10086(socket,pack,flash);
                                } else {
                                    task.check();
                                    events.log("发送前无法连接 10086，改用 10950；未向 10086 写入数据。");
                                    status=OtaPreparation.route(false,selected,approved,task,events,file->{
                                        events.status("通过 10950 发送自动打包的 update.zip");
                                        return transport.push10950(target,file,flash);
                                    });
                                }
                            }
                        } finally {
                            if(pack!=null && !pack.equals(selected) && !pack.delete() && pack.exists())
                                append("临时固件未能删除");
                        }
                    } else throw new IOException("未知任务");
                }
                append(status);
            } catch (Exception e) {
                status=task.isCancelled() || Thread.currentThread().isInterrupted()
                        ?"任务已取消；已发出的固件或更新指令不能撤回"
                        :e instanceof java.net.SocketTimeoutException?"连接超时，请检查仪表网络"
                        :e instanceof java.util.zip.ZipException?"ZIP 文件损坏，未发送"
                        :"任务未完成，"+OtaText.clean(e.getMessage()==null?e.getClass().getSimpleName():e.getMessage());
                append(status);
            } finally {
                task.close(); runner=null; Thread.interrupted();
                if(!verified && ("正在校验".equals(info)||"等待校验".equals(info))) info="请重新选择固件";
                String savedLog; synchronized(log){savedLog=log.toString();}
                try {
                    boolean saved=getSharedPreferences("ota29_history",0).edit()
                            .putString("result",status).putString("info",info)
                            .putString("name",name).putString("log",savedLog).commit();
                    if (!saved) append("本次任务记录未保存");
                } catch (RuntimeException failure) {
                    append("本次任务记录未保存");
                } finally {
                    main.post(() -> { busy=false; future=null; releaseLocks(); stopForeground(true); stopSelf(lastStart); });
                }
            }
        });
        return START_NOT_STICKY;
    }
    private void importFile(Uri uri, OtaSession task) throws Exception {
        status="导入固件到应用私有目录…";
        File partial = new File(directory,"selected.part"); boolean complete=false; long size=0;
        try {
        try (InputStream in=getContentResolver().openInputStream(uri); OutputStream out=new FileOutputStream(partial)) {
            if (in==null) throw new IOException("无法读取所选文件");
            byte[] b=new byte[1024*1024];int n;
            while ((n=in.read(b))!=-1) {
                task.check();size+=n;
                if (size>512L*1024*1024) throw new IOException("固件超过 512 MiB 上限");
                out.write(b,0,n);sent=size;
            }
            if (size<1024) throw new IOException("文件过小，无法作为仪表整包");
        }
        task.check();
        if (!partial.renameTo(selected)) throw new IOException("固件保存失败");
        complete=true;
        } finally { if (!complete) partial.delete(); }
        name="所选固件";
        try (android.database.Cursor cursor=getContentResolver().query(uri,new String[]{android.provider.OpenableColumns.DISPLAY_NAME},null,null,null)) {
            if(cursor!=null&&cursor.moveToFirst())name=cursor.getString(0);
        } catch (RuntimeException ignored) {}
    }
    private File validate(OtaSession task,boolean retainBare) throws Exception {
        verified=false; details=""; sha=""; info="正在校验"; sent=total=0; task.check();
        if (!selected.isFile()) throw new IOException("尚未选择固件");
        try (InputStream in=new FileInputStream(selected)) { zip=in.read()=='P' && in.read()=='K'; }
        info=(name==null?"固件":name.replaceAll("[\\p{Cntrl}]"," "))+"\n"+(zip?"ZIP":"BIN")+"  "+OtaText.size(selected.length());
        if(!zip && !DashboardTransport.isRawPack(selected)) throw new IOException("请选择完整的 GEMINI 固件");
        File extracted=null;
        try {
            File source=selected;
            if(zip){status="正在读取 ZIP";extracted=PackageVerifier.extractInnerPack(selected);source=extracted;}
            PackageVerifier.Result r=PackageVerifier.verifyPack(source,line->{
                try {task.check();}catch(IOException e){throw new java.util.concurrent.CancellationException("校验已取消");}
                status=OtaText.stage(line);
            });
            task.check();
            String verdict=OtaText.result(r);
            details=OtaText.details(r);
            if(!r.allOk() || r.checks.size()!=6) throw new IOException(verdict);
            status="正在保存校验结果";
            // The service owns selected.pkg and serializes import/validation/push.
            // Hold the exact verified ZIP extraction only for the 10086 caller.
            sha=DashboardTransport.digest(selected,"SHA-256",task);details+="\n所选文件 SHA-256\n"+sha; task.check(); info+="\n"+verdict; verified=true;
            if(!retainBare)return null;
            extracted=null; // Caller owns the extraction until the push finishes.
            return source;
        }finally{if(extracted!=null)extracted.delete();}
    }
    public void cancel() { OtaSession s=session;if(s!=null)s.close();Thread t=runner;if(t!=null)t.interrupt(); }
    public boolean clearHistory() {
        if (busy) return false;
        if (!HistoryStorage.clear(getSharedPreferences("ota29_history",0))) return false;
        synchronized (log) { log.setLength(0); }
        info="记录已清除，请重新预检固件";
        sha=""; details=""; verified=false;
        status="记录已清除"; sent=0; total=0;
        return true;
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
