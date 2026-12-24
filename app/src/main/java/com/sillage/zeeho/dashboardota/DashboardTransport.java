package com.sillage.zeeho.dashboardota;

import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONObject;

public final class DashboardTransport {

    public interface Events {
        void log(String text);

        void progress(long done, long total);

        default void status(String text) {
        }
    }

    interface Connector {
        Socket connect(String host, int port) throws IOException;
    }

    private final OtaSession session;
    private final Events events;
    private final Connector connector;

    public DashboardTransport(OtaSession session, Events events) {
        this(session, events, session::connect);
    }

    DashboardTransport(OtaSession session, Events events, Connector connector) {
        this.session = session;
        this.events = events;
        this.connector = connector;
    }

    // Detection probe

    public String probe(String host, boolean fe41) throws Exception {
        return probePorts(host, fe41 ? new int[]{Fe41Update.PORT} : new int[]{10950, 10086});
    }

    String probeAe7Both(String host) throws Exception {
        String raw=probePorts(host,new int[]{10086});
        try {
            return raw+probeAe7(host);
        } catch (IOException e) {
            session.check();
            return raw+"10950：未确认 FB70（"+describeFailure(e)+"）";
        }
    }

    String probeAe7(String host) throws Exception {
        Socket socket = connector.connect(host, 10950);
        try {
            String version = read10950Version(host,socket,new OtaWire(),true);
            requireAe7Version(version);
            return "10950：已识别 FB70，未发送固件";
        } finally {
            session.release(socket);
        }
    }

    private String probePorts(String host, int[] ports) throws Exception {
        StringBuilder out = new StringBuilder();
        for (int port : ports) {
            session.check();
            boolean reachable = false;
            String failure = null;
            for (int attempt = 1; attempt <= 3 && !reachable; attempt++) {
                try {
                    Socket socket = connector.connect(host, port);
                    session.release(socket);
                    reachable = true;
                    if (attempt > 1) {
                        events.log(port + "：第 " + attempt + " 次连接成功");
                    }
                } catch (IOException e) {
                    session.check();
                    failure = describeFailure(e);
                    if (attempt < 3) {
                        events.log(port + "：第 " + attempt
                                + " 次连接失败（" + failure
                                + "），500 毫秒后重试");
                        session.pause(500);
                    } else {
                        events.log(port + "：第 " + attempt
                                + " 次连接失败（" + failure
                                + "），不再重试");
                    }
                }
            }
            if (reachable) {
                out.append(port).append("：端口可连接，仪表未确认就绪\n");
            } else {
                out.append(port).append("：不可达 · ")
                        .append(failure).append('\n');
            }
        }
        return out.toString();
    }

    /** Failure wording for probe lines: the exception message,
     *  or its class name when the message is null or empty —
     *  the literal "null" must never reach the user. */
    private static String describeFailure(IOException e) {
        String message = e.getMessage();
        if (message == null || message.trim().isEmpty()) {
            return e.getClass().getSimpleName();
        }
        return message;
    }

    // Connection establishment with a 5-minute reachability wait

    private Socket connectForPush(String host, int port) throws Exception {
        long deadline = System.nanoTime() + 300_000_000_000L;
        long lastLog = 0;
        while (true) {
            session.check();
            try {
                return connector.connect(host, port);
            } catch (IOException e) {
                session.check();

                if (System.nanoTime() >= deadline) {
                    throw new IOException("等待 5 分钟，仍无法连接仪表", e);
                }
                long now = System.nanoTime();
                if (now - lastLog > 5_000_000_000L) {
                    events.log("等待 " + host + ":" + port
                            + " 就绪，可取消；不会在发送中断后自动重试。");
                    lastLog = now;
                }
                session.pause(500);
            }
        }
    }

    // Wire helpers

    private void raw(Socket socket, String value) throws IOException {
        byte[] data = value.getBytes(StandardCharsets.ISO_8859_1);
        session.write(socket, data, data.length);
    }

    private void frame(Socket socket, int command, JSONObject json)
            throws Exception {
        byte[] data = OtaWire.frame(command,
                json.toString().getBytes(StandardCharsets.UTF_8));
        session.write(socket, data, data.length);
    }

    private void frameRaw(Socket socket, int command, byte[] payload)
            throws Exception {
        byte[] data = OtaWire.frame(command, payload);
        session.write(socket, data, data.length);
    }

    private List<OtaWire.Frame> receive(Socket socket, OtaWire wire,
                                        long millis) throws Exception {
        long deadline = System.nanoTime() + millis * 1_000_000L;
        byte[] buf = new byte[0x10000];
        while (System.nanoTime() < deadline) {
            session.check();
            int n;
            try {
                n = socket.getInputStream().read(buf);
            } catch (SocketTimeoutException tick) {
                continue;
            }
            if (n < 0) {
                throw new EOFException("仪表断开连接，不能据此判定更新成功");
            }
            List<OtaWire.Frame> frames = wire.feed(buf, n);
            for (OtaWire.Frame f : frames) {
                if (wire.previousStep(f.command) && f.payload.length > 0) {
                    String code;
                    try {
                        code = new JSONObject(new String(f.payload, StandardCharsets.UTF_8)).optString("code");
                    } catch (RuntimeException notJson) {
                        continue;
                    }
                    if (!code.isEmpty() && !"1".equals(code)) {
                        String stage = f.command == 0x80000001 ? "START" : "PREPARE";
                        throw new IOException("仪表拒绝 " + stage + "：" + refusalText(code));
                    }
                }
            }
            if (!frames.isEmpty()) {
                return frames;
            }
        }
        return Collections.emptyList();
    }

    // Process every complete response in the read and any queued continuation
    // before committing a control step. A partial frame is never affirmative.
    private boolean batchComplete(Socket socket, OtaWire wire) throws IOException {
        session.check();
        return wire.pendingBytes() == 0 && socket.getInputStream().available() == 0;
    }

    private JSONObject awaitReply(Socket socket, OtaWire wire, int expected)
            throws Exception {
        long deadline = System.nanoTime() + 8_000_000_000L;
        JSONObject accepted = null;
        while (System.nanoTime() < deadline) {
            List<OtaWire.Frame> frames = receive(socket, wire, 600);
            for (OtaWire.Frame frame : frames) {
                events.log(String.format(Locale.ROOT,
                        "收到控制帧 0x%08X", frame.command));
                if (frame.command != expected) {
                    continue;
                }
                JSONObject json = new JSONObject(new String(frame.payload,
                        StandardCharsets.UTF_8));
                if (json.has("code")
                        && !"1".equals(json.optString("code"))) {
                    throw new IOException(
                            "仪表拒绝请求，code=" + json.optString("code"));
                }
                if (accepted != null && !accepted.optString("versionCode").equals(json.optString("versionCode")))
                    throw new IOException("仪表版本应答不一致，未继续推送");
                accepted = json;
            }
            if (accepted != null && batchComplete(socket, wire)) return accepted;
        }
        throw new IOException(String.format(Locale.ROOT,
                "未收到匹配应答 0x%08X，未继续推送", expected));
    }

    // One outstanding file operation, no unbounded buffering. Only the
    // calling thread may access the socket, progress callbacks or OTA state.
    private static final class DiskWorker implements AutoCloseable {
        final ExecutorService pool = Executors.newSingleThreadExecutor(
                r -> new Thread(r, "ota-10086-file"));
        private Future<?> pending;

        void queue(java.util.concurrent.Callable<Void> io) {
            if (pending != null) throw new IllegalStateException("pending I/O");
            pending = pool.submit(io);
        }
        void await() throws Exception {
            if (pending == null) return;
            try {
                pending.get();
                pending = null;
            } catch (ExecutionException e) {
                Throwable t = e.getCause();
                if (t instanceof Exception) throw (Exception)t;
                if (t instanceof Error) throw (Error)t;
                throw new IOException(t);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new java.io.InterruptedIOException("任务已取消");
            }
        }
        @Override public void close() {
            pool.shutdownNow();
            boolean interrupted = false;
            while (!pool.isTerminated()) {
                try { pool.awaitTermination(100,TimeUnit.MILLISECONDS); }
                catch (InterruptedException e) { interrupted = true; }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static void readChunk(InputStream in,byte[] buf,int size) throws IOException {
        int offset = 0;
        while (offset < size) {
            if (Thread.currentThread().isInterrupted())
                throw new java.io.InterruptedIOException("读取已取消");
            int count = in.read(buf,offset,size-offset);
            if (count <= 0) throw new EOFException("固件读取不完整，未启动更新");
            offset += count;
        }
    }

    private long sendBare(Socket socket, File file, String approvedSha256) throws Exception {
        final long size = file.length();
        if (size != PackageVerifier.EXPECT_PACK_SIZE) throw new IOException("裸包长度错误");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        final int block = 1024*1024;
        byte[][] buffers = new byte[2][block];
        int index=0;
        long total=0, last=0;
        session.check();
        try (FileInputStream in=new FileInputStream(file); DiskWorker reader=new DiskWorker()) {
            readChunk(in,buffers[0],(int)Math.min(size,block));
            while (total < size) {
                session.check();
                int n=(int)Math.min(block,size-total);
                int next=(int)Math.min(block,size-total-n);
                if (next>0) {
                    final byte[] spare=buffers[index^1];
                    reader.queue(()->{readChunk(in,spare,next);return null;});
                }
                digest.update(buffers[index],0,n);
                session.write(socket,buffers[index],n);
                total+=n;
                long now=System.nanoTime();
                if (total==size || now-last>=150_000_000L) {
                    events.progress(total,size);
                    last=now;
                }
                reader.await();
                index^=1;
            }
            if (in.read()!=-1 || file.length()!=size)
                throw new IOException("固件长度变化，未启动更新");
            StringBuilder hex = new StringBuilder(64);
            for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            if (approvedSha256 == null || !approvedSha256.contentEquals(hex))
                throw new IOException("发送内容与校验确认的固件不一致，未启动更新");
        }
        return total;
    }

    private long sendFile(Socket socket, File file,
                          OtaWire wire) throws Exception {
        byte[] buf = new byte[0x10000];
        long total = 0;
        long lastProgress = 0;
        long lastDrain = 0;
        try (FileInputStream in = new FileInputStream(file)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                session.check();
                byte[] chunk = OtaWire.frame(0x10000005, Arrays.copyOf(buf,n));
                session.write(socket,chunk,chunk.length);
                total += n;
                long now = System.nanoTime();
                if (now - lastProgress >= 150_000_000L
                        || total == file.length()) {
                    events.progress(total, file.length());
                    lastProgress = now;
                }
                if (total - lastDrain >= 0x200000L || total == file.length()) {
                    // Only poll for asynchronous 10950 notifications during DATA.
                    // The nominal 1ms loop deadline cannot interrupt a 500ms blocking read.
                    int previous = socket.getSoTimeout();
                    try {
                        socket.setSoTimeout(5);
                        // OtaWire rejects premature VERIFY/END, including split headers.
                        receive(socket, wire, 1);
                        for (int i = 0; i < 16 && socket.getInputStream().available() > 0; i++)
                            receive(socket, wire, 1);
                        if (total == file.length() && socket.getInputStream().available() > 0)
                            throw new IOException("仪表回包积压，未发结束帧");
                    } finally {
                        socket.setSoTimeout(previous);
                    }
                    lastDrain = total;
                }
            }
        }
        return total;
    }

    public static String digest(File file, String algorithm,
                                OtaSession session) throws Exception {
        MessageDigest md = MessageDigest.getInstance(algorithm);
        byte[] buf = new byte[0x100000];
        try (FileInputStream in = new FileInputStream(file)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                session.check();
                md.update(buf, 0, n);
            }
        }
        StringBuilder out = new StringBuilder();
        for (byte b : md.digest()) {
            out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }
        return out.toString();
    }

    // Port 10086: bare GEMINI_PACK.BIN push

    // Return null only for exhausted pre-send connection attempts.
    // Any failure before a single byte is sent (refused, timeout, no
    // local interface for the target, bind failure) may fall back to
    // the other channel; once connected, the caller sends on this
    // exact socket and never falls back, so firmware is never sent
    // twice. Cancellation is not a connection failure.
    Socket connectBeforeSend(String host, int port) throws IOException {
        for (int attempt=1; attempt<=3; attempt++) {
            session.check();
            try {
                return connector.connect(host,port);
            } catch (java.io.InterruptedIOException e) {
                throw e;
            } catch (IOException e) {
                session.check();
                events.log(port+"：第 "+attempt+" 次无法连接（"+describeFailure(e)+"）");
                if (attempt<3) session.pause(500);
            }
        }
        return null;
    }

    String push10086(Socket socket, File file, boolean requestFlash,
                     String approvedSha256) throws Exception {
        try {
            session.check();
            if (file==null || !file.isFile()
                    || file.length()!=PackageVerifier.EXPECT_PACK_SIZE
                    || approvedSha256==null
                    || !approvedSha256.equals(digest(file,"SHA-256",session))) {
                throw new IOException("固件与校验确认的内容不一致，未发送");
            }
            events.log("10086 已连接；发送长度、文件名、裸包。TCP 不保证服务端"
                    + " recv 边界，保留上游阶段间隔。");
            raw(socket, Long.toString(file.length()));
            session.pause(200);
            raw(socket, "GEMINI_PACK.BIN");
            session.pause(2000);
            long sent = sendBare(socket, file, approvedSha256);
            if (sent != file.length()) {
                throw new IOException("发送长度不一致，未启动更新");
            }
            session.pause(3000);
            session.check();
            if (!requestFlash) {
                return "已发送全部包字节，未发送 OTA 命令；"
                        + "仪表是否完整接收尚未确认。";
            }
            raw(socket, "OTA");
            events.log("已发送更新指令。"
                    + "请查看仪表确认结果。");
            events.status("已发送更新指令，等待仪表响应");

            // loop only ends when the connection drops — the
            // instrument reboots once flashing starts — or the
            // user cancels. There is no resend cap and no expiry;

            // connection is released at once and the exit line
            // records the total, the elapsed time and the reason.
            // A failure here never fails the push.
            long holdStartNanos = System.nanoTime();
            int resends = 0;
            int summaryFrom = 10;
            int summaryMinute = 1;
            try {
                while (true) {
                    session.pause(5000);
                    raw(socket, "OTA");
                    resends++;
                    long elapsedSec = (System.nanoTime()
                            - holdStartNanos) / 1_000_000_000L;
                    if (resends <= 9) {
                        events.log("OTA 保连：已补发第 " + resends
                                + " 次 OTA（首次发送后约 "
                                + (resends * 5) + " 秒）。");
                    } else if (elapsedSec >= 60L * summaryMinute) {
                        events.log("OTA 保连：已补发第 " + summaryFrom
                                + "-" + resends + " 次 OTA（累计 "
                                + resends + " 次，首次发送后约 "
                                + elapsedSec + " 秒）。");
                        summaryFrom = resends + 1;
                        summaryMinute++;
                    }
                }
            } catch (IOException e) {
                long elapsedSec = (System.nanoTime()
                        - holdStartNanos) / 1_000_000_000L;
                String holdEnd = session.isCancelled()
                        ? "用户取消"
                        : "连接中断（" + describeFailure(e) + "）";
                events.log("OTA 保连结束：" + holdEnd + "，共补发 "
                        + resends + " 次，耗时约 " + elapsedSec + " 秒。");
            }
            return "已发送更新指令，结果待确认。请勿断电。";
        } finally {
            session.release(socket);
        }
    }

    // Port 10950: official-protocol zip push (3.9.0 sequence:
    // reset -> version -> START -> progress -> PREPARE -> DATA
    // -> END -> heartbeat verify wait -> ACK)

    private static final byte[] NO_PAYLOAD = new byte[0];

    /** True when the file is a raw GEMINI pack (magic at offset 0). */
    public static boolean isRawPack(File file) {
        if (file == null || !file.isFile() || file.length() < 0x400) {
            return false;
        }
        try (InputStream in = new FileInputStream(file)) {
            byte[] head = new byte[6];
            return in.read(head) == 6 && "GEMINI".equals(
                    new String(head, StandardCharsets.ISO_8859_1));
        } catch (IOException e) {
            return false;
        }
    }

    static File wrapBinAsZip(File bin, OtaSession task, Events progress) throws IOException {
        if (task != null) task.check();
        File out = File.createTempFile("ota10950-", ".ota.zip", bin.getParentFile());
        boolean complete = false;
        try {
            try (InputStream in = new FileInputStream(bin);
                 ZipOutputStream zos = new ZipOutputStream(new java.io.BufferedOutputStream(
                         new FileOutputStream(out), 128 * 1024))) {
                ZipEntry entry = new ZipEntry("GEMINI_PACK.BIN");
                long length = bin.length(), done = 0;
                entry.setSize(length);
                zos.putNextEntry(entry);
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (task != null) task.check();
                    zos.write(buf, 0, n);
                    done += n;
                    if (progress != null) progress.progress(done, length);
                }
                if (done != length) throw new IOException("BIN 长度变化，未发送");
                zos.closeEntry();
            }
            if (task != null) task.check();
            complete = true;
            return out;
        } finally {
            if (!complete) out.delete();
        }
    }

    String pushAe7(String host, File zip, boolean requestFlash) throws Exception {
        return pushAe7Checked(host,zip,requestFlash,false);
    }

    // Used only by the local simulator. A non-loopback peer always fails closed.
    String pushAe7Loopback(String host, File zip) throws Exception {
        if (!"127.0.0.1".equals(host)) throw new IOException("回环测试只允许本机");
        return pushAe7Checked(host,zip,true,true);
    }

    private String pushAe7Checked(String host, File zip, boolean requestFlash, boolean loopbackOnly) throws Exception {
        // Same structural verification as AE5i: no fixed sample hash.
        File pack = PackageVerifier.extractInnerPack(zip);
        try {
            PackageVerifier.Result result = PackageVerifier.verifyPack(pack, null);
            if (!result.allOk() || result.profile != PackageVerifier.Profile.AE7_FB70)
                throw new IOException("AE7 固件校验未通过，未发送");
            OtaPreparation.verify(zip, PackageVerifier.AE7_PACK_SIZE,
                    digest(pack, "SHA-256", session), session);
        } finally {
            if (pack != null && pack.exists()) pack.delete();
        }
        return push10950(host,zip,requestFlash,true,loopbackOnly);
    }

    static void requireAe7Version(String version) throws IOException {
        // Same shape as the AE5I check: only the model suffix matters,
        // any firmware version ending in FB70 is accepted.
        if (version == null || !version.trim().toUpperCase(java.util.Locale.ROOT).endsWith("FB70"))
            throw new IOException("未确认仪表为 FB70，未发送固件：" + version);
    }

    private String read10950Version(String host, Socket socket, OtaWire wire, boolean ae7) throws Exception {
        JSONObject request = new JSONObject();
        request.put("versionCode",1);
        request.put("SP_CONFIG_MODEL_GEMINI_PROJECT_CODE",host);
        frame(socket,0x10000011,request);
        JSONObject reply=awaitReply(socket,wire,0x80000011);
        if (ae7 && !"1".equals(reply.optString("code")))
            throw new IOException("仪表未确认版本查询，未发送固件");
        return reply.optString("versionCode");
    }

    private String push10950(String host, File file, boolean requestFlash, boolean ae7, boolean loopbackOnly)
            throws Exception {
        Socket socket = connectForPush(host,10950);
        return push10950Connected(host,socket,file,requestFlash,ae7,loopbackOnly);
    }

    String push10950Connected(String host, Socket socket, File file, boolean requestFlash,
                              boolean ae7, boolean loopbackOnly) throws Exception {
        OtaWire wire = new OtaWire();
        try {
            // Use the selected session socket; a failed transfer does not restart elsewhere.
            // AE7 canonical ZIP is validated before the connection is selected.
            long expectedSize = file.length();
            String md5 = digest(file, "MD5", session);
            if (expectedSize <= 0 || file.length() != expectedSize)
                throw new IOException("文件大小异常，请重新选择固件");
            if (loopbackOnly && (!socket.getInetAddress().isLoopbackAddress()
                    || !socket.getLocalAddress().isLoopbackAddress()))
                throw new IOException("回环测试只允许本机");
            wire.beginPush();
            // Reset (soft gate): clears only the instrument's busy
            // flag for the previous session; the leftover file is
            // NOT deleted here — the next START truncates it with
            // fopen64 "wb" (bench evidence 2026-12-09). No
            // acknowledgement within 2 s is not a failure — and
            // proves nothing either way.
            if (!ae7) {
                frameRaw(socket, 0x10000007, NO_PAYLOAD);
                boolean resetAcked = false;
                long resetDeadline = System.nanoTime() + 2_000_000_000L;
                while (!resetAcked && System.nanoTime() < resetDeadline) {
                    for (OtaWire.Frame f : receive(socket, wire, 200)) {
                        if (f.command == 0x80000007) {
                            resetAcked = true;
                        } else {
                            logFrame("复位等待期间", f);
                        }
                    }
                }
                events.log(resetAcked
                        ? "仪表已应答复位帧（0x80000007）"
                        : "已发复位帧，仪表未确认（软门控，继续）");
            }

            String version = read10950Version(host,socket,wire,ae7);
            if (ae7) {
                requireAe7Version(version);
            } else {
                Matcher matcher = Pattern
                        .compile("([A-Za-z]{2}[0-9][A-Za-z0-9]*)$")
                        .matcher(version);
                if (!matcher.find()
                        || !"AE5I".equalsIgnoreCase(matcher.group(1))) {
                    throw new IOException(
                            "未确认仪表为 AE5I，拒绝使用当前包结构推送：" + version);
                }
            }
            events.log(ae7 ? "已核对仪表版本：" + version : "仪表版本：" + version
                    + "。包内目标版本未自动推断，兼容性须由选包者确认。");

            JSONObject start = new JSONObject();
            start.put("fileName", "update.zip");
            start.put("fileSize", expectedSize);
            start.put("vehicleType", ae7 ? "FB70" : "AE5I");
            start.put("version", "1.0.1");
            start.put("md5", md5);
            frame(socket, 0x10000001, start);
            // No automatic retry (3.9.0): a silent START may already
            // have been accepted instrument-side; a timeout ends the
            // session and the user re-initiates explicitly.
            gateStep(socket, wire, 0x80000001, "START", 30_000L);

            // Progress (cmd6) is only recognised on the DATA
            // channel (OtaWire stamps it there). Short wait, ungated.
            JSONObject progress = new JSONObject();
            progress.put("progress", "0");
            frame(socket, 0x10000006, progress);
            long progressDeadline = System.nanoTime() + 1_500_000_000L;
            while (System.nanoTime() < progressDeadline) {
                List<OtaWire.Frame> frames = receive(socket, wire, 200);
                for (OtaWire.Frame f : frames) {
                    logFrame("进度帧后", f);
                }
                if (!frames.isEmpty()) {
                    break;
                }
            }

            frameRaw(socket, 0x10000002, NO_PAYLOAD);
            gateStep(socket, wire, 0x80000002, "PREPARE", 8_000L);

            events.status("正在发送 ZIP");
            long sent = sendFile(socket, file, wire);
            if (sent != expectedSize || file.length() != expectedSize) {
                throw new IOException("发送长度不匹配，未发结束帧");
            }
            frameRaw(socket, 0x10000003, NO_PAYLOAD);
            wire.endSent();
            events.log("已发送结束帧（空载荷），等待仪表应答与校验结果。");
            events.status("传输完成，等待仪表校验");
            return awaitVerify(socket, wire, requestFlash, ae7);
        } finally {
            session.release(socket);
        }
    }

    /**
     * Hard gate for one control step: waits for the step's reply
     * frame and requires code "1". Refusal codes 2..5 share one
     * meaning across START/PREPARE/END (upstream gate table). A
     * timeout ends the session; there is no automatic retry.
     */
    private void gateStep(Socket socket, OtaWire wire, int expected,
                          String stage, long timeoutMs) throws Exception {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        boolean accepted = false;
        while (System.nanoTime() < deadline) {
            List<OtaWire.Frame> frames = receive(socket, wire, 600);
            for (OtaWire.Frame f : frames) {
                if (f.command != expected || f.payload.length <= 0) {
                    logFrame(stage + " 等待期间", f);
                    continue;
                }
                JSONObject json = new JSONObject(new String(
                        f.payload, StandardCharsets.UTF_8));
                if (!json.has("code")) {
                    continue;
                }
                String code = json.optString("code");
                if ("1".equals(code)) {
                    accepted = true;
                    continue;
                }
                throw new IOException("仪表拒绝 " + stage + "："
                        + refusalText(code));
            }
            if (accepted && batchComplete(socket, wire)) {
                wire.accepted(expected);
                events.log(stage + " 已受理（code 1）");
                return;
            }
        }
        throw new IOException(stage + " 应答超时（" + (timeoutMs / 1000)
                + " 秒），已终止本次推送；仪表可能已受理，"
                + "请留意仪表状态后再重新发起");
    }

    private static String refusalText(String code) {
        if ("2".equals(code)) {
            return "车型不符（code 2）";
        }
        if ("3".equals(code)) {
            return "请挂 P 挡（code 3）";
        }
        if ("4".equals(code)) {
            return "车速不为 0（code 4）";
        }
        if ("5".equals(code)) {
            return "电量低于 20%（code 5）";
        }
        return "code " + code;
    }

    private void logFrame(String where, OtaWire.Frame f) {
        events.log(where + "收到帧 0x" + Integer.toHexString(f.command)
                + "（" + f.payload.length + " 字节），仅记录。");
    }

    /**
     * END-reply and verify wait. A 1 Hz heartbeat (0x100000FF)
     * keeps the instrument session alive while it verifies; the
     * ten-minute total deadline is monotonic and is never extended
     * by heartbeats or stray frames. The verify ACK is an empty
     * 0x80000004, sent exactly once, only when flashing was
     * requested and the instrument reports code "1".
     */
    private String awaitVerify(Socket socket, OtaWire wire,
                               boolean requestFlash, boolean requireEnd) throws Exception {
        long deadline = System.nanoTime() + 600_000_000_000L;
        long endReplyDeadline = System.nanoTime() + 10_000_000_000L;
        // Once the instrument reports verify code 1, the END receipt
        // should already have arrived or follow within seconds. Cap
        // the extra wait at 30 s instead of the full ten minutes, and
        // never send the flash ACK without the END receipt.
        long verifiedEndDeadline = 0;
        long nextHeartbeat = System.nanoTime() + 1_000_000_000L;
        int endState = 0;
        boolean verified = false;
        while (true) {
            if (System.nanoTime() >= deadline) {
                throw new IOException("未收到校验请求；传输字节已发送，"
                        + "接收与更新结果未确认");
            }
            if (endState == 0
                    && System.nanoTime() >= endReplyDeadline) {
                endState = 2;
                events.log("未收到仪表 end 应答（10 秒），"
                        + "继续等待校验结果。");
            }
            if (System.nanoTime() >= nextHeartbeat) {
                frameRaw(socket, 0x100000FF, NO_PAYLOAD);
                nextHeartbeat = System.nanoTime() + 1_000_000_000L;
            }
            List<OtaWire.Frame> frames = receive(socket, wire, 200);
            for (OtaWire.Frame f : frames) {
                if (f.command == 0x80000003) {
                    String code = "";
                    if (f.payload.length > 0) {
                        code = new JSONObject(new String(f.payload,
                                StandardCharsets.UTF_8)).optString("code");
                    }
                    if ("2".equals(code)) {
                        throw new IOException("仪表未收齐文件"
                                + "（字节对账失败），未进入校验"
                                + "（end 应答 code 2）");
                    }
                    if (!code.isEmpty() && !"1".equals(code))
                        throw new IOException("仪表拒绝 END：" + refusalText(code));
                    if (requireEnd && !"1".equals(code))
                        throw new IOException("仪表未确认收到完整 ZIP");
                    endState=1;
                    events.log("仪表 end 应答 code=" + code
                            + "，等待校验结果。");
                } else if (f.command == 0x10000004) {
                    String code = "";
                    if (f.payload.length > 0) {
                        code = new JSONObject(new String(f.payload,
                                StandardCharsets.UTF_8)).optString("code");
                    }
                    if ("1".equals(code)) {
                        verified = true;
                        continue;
                    }
                    if ("2".equals(code)) {
                        throw new IOException("仪表 MD5 比对不符"
                                + "（包在传输或落盘中损坏），未启动更新"
                                + "（code 2）");
                    }
                    if ("3".equals(code)) {
                        throw new IOException("仪表验包失败（包不自洽），"
                                + "未启动更新（code 3）");
                    }
                    if ("5".equals(code)) {
                        throw new IOException("仪表校验未通过：请挂 P 挡，"
                                + "未启动更新（code 5）");
                    }
                    if ("6".equals(code)) {
                        throw new IOException("仪表校验未通过：车速不为 0，"
                                + "未启动更新（code 6）");
                    }
                    if ("7".equals(code)) {
                        throw new IOException("仪表校验未通过："
                                + "电量低于 20%，未启动更新（code 7）");
                    }
                    // Unknown codes are logged only; they must not
                    // revoke a verify success already received.
                    events.log("收到未识别的校验结果代码：" + code
                            + "，继续等待。");
                } else {
                    logFrame("等待校验期间", f);
                }
            }
            if (verified && requireEnd && endState!=1) {
                if (verifiedEndDeadline == 0) {
                    verifiedEndDeadline = System.nanoTime() + 30_000_000_000L;
                    events.log("仪表校验已通过，等待 END 完整收包应答（最多 30 秒）。");
                } else if (System.nanoTime() >= verifiedEndDeadline) {
                    throw new IOException("仪表校验通过，但 30 秒内未收到 END "
                            + "完整收包应答，未发送更新 ACK，未启动更新；"
                            + "请查看仪表状态后再决定是否重试");
                }
            }
            if (verified && (!requireEnd || endState==1) && batchComplete(socket, wire)) {
                if (!requestFlash) {
                    return "仪表校验通过；本次未发送更新 "
                            + "ACK，未启动更新。";
                }
                frameRaw(socket, 0x80000004, NO_PAYLOAD);
                return requireEnd ? Ae7Route.SUBMITTED : "仪表校验通过，已确认更新。"
                        + "更新结果待确认。请勿断电。";
            }
        }
    }

}
