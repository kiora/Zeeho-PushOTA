package com.sillage.zeeho.dashboardota;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;

/** FE41 bare update flow. Device selection requires explicit confirmation. */
final class Fe41Update {
    static final int PORT = 10086;
    static final String SUBMITTED = "已发送更新指令，结果待确认。请勿断电。";

    interface Progress { void update(long done, long total); }

    static String sendConfirmed(Socket socket, File pack, OtaSession task,
                                Progress progress, boolean confirmed, boolean flash,
                                String approvedSha256) throws Exception {
        task.check();
        if (!confirmed) throw new IOException("请核对 FE41 铭牌并直连该仪表，未发送。");
        if (pack.length()!=PackageVerifier.FE41_PACK_SIZE || approvedSha256==null ||
            !approvedSha256.equals(sha256(pack,task)))
            throw new IOException("固件不匹配 AE4 Max MY25，未发送。");
        return send(socket,pack,task,progress,flash,approvedSha256);
    }

    /** Isolated transport check: never contacts an address outside loopback. */
    static String loopback(int port, File pack, OtaSession task, Progress progress) throws Exception {
        task.check();
        PackageVerifier.Result result = PackageVerifier.verifyPack(pack, ignored -> {
            if (task.isCancelled() || Thread.currentThread().isInterrupted())
                throw new java.util.concurrent.CancellationException("校验已取消");
        });
        if (!result.allOk() || result.checks.size() != 6)
            throw new IOException("FE41 固件校验未通过，未发送");
        VehicleModel.AE4_MAX_MY25.requireMatch(result.profile);
        task.check();
        Socket socket = new Socket();
        task.track(socket);
        try {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 4000);
            return send(socket, pack, task, progress,true,sha256(pack,task));
        } finally {
            task.release(socket);
        }
    }

    private static String sha256(File pack, OtaSession task) throws Exception {
        var digest=java.security.MessageDigest.getInstance("SHA-256");
        try(var in=new FileInputStream(pack)){
            byte[] block=new byte[262144]; int n;
            while((n=in.read(block))!=-1){task.check();digest.update(block,0,n);}
        }
        StringBuilder hex=new StringBuilder();
        for(byte v:digest.digest()) {hex.append(Character.forDigit((v>>>4)&15,16));hex.append(Character.forDigit(v&15,16));}
        return hex.toString();
    }

    private static String send(Socket socket, File pack, OtaSession task, Progress progress, boolean flash, String approvedSha256) throws IOException {
        task.check();
        final long total = PackageVerifier.FE41_PACK_SIZE;
        if (!pack.isFile() || pack.length() != total) throw new IOException("FE41 固件长度错误，未发送");
        java.security.MessageDigest digest;
        try { digest = java.security.MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IOException("无法校验固件，未发送",e); }
        try (InputStream in = new BufferedInputStream(new FileInputStream(pack), 256 * 1024)) {
            ascii(socket, Long.toString(total), task);
            task.pause(200);
            ascii(socket, "GEMINI_PACK.BIN", task);
            task.pause(2000);
            byte[] buffer = new byte[256 * 1024];
            long sent = 0;
            while (sent < total) {
                task.check();
                int n = in.read(buffer, 0, (int)Math.min(buffer.length, total - sent));
                if (n < 0) throw new IOException("固件未完整发送，未请求更新");
                digest.update(buffer, 0, n);
                task.write(socket, buffer, n);
                sent += n;
                if (progress != null) progress.update(sent, total);
            }
            if (in.read() != -1) throw new IOException("固件长度已变化，未请求更新");
            StringBuilder hex = new StringBuilder(64);
            for (byte v : digest.digest()) {
                hex.append(Character.forDigit((v >>> 4) & 15,16));
                hex.append(Character.forDigit(v & 15,16));
            }
            if (approvedSha256==null || !approvedSha256.contentEquals(hex))
                throw new IOException("固件内容已变化，未请求更新");
            if (!flash) return "固件已发送，未启动更新。";
            task.pause(3000);
            // An ambiguous outcome is not permission to repeat the update command.
            ascii(socket, "OTA", task);
            return SUBMITTED;
        }
    }

    private static void ascii(Socket socket, String value, OtaSession task) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        task.write(socket, bytes, bytes.length);
    }

    private Fe41Update() {}
}
