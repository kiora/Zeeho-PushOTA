package com.sillage.zeeho.dashboardota;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/** AE7 routing is independent of the AE5i and FE41 profiles. */
final class Ae7Route {
    static final String CONFIRM_TARGET = "请核对 FB70 铭牌并直连该仪表，未发送。";
    static final String SUBMITTED = "更新指令已发送，请在仪表查看结果。请勿断电。";
    interface Connect { Socket open(int port) throws Exception; }
    interface Direct { String send(Socket s) throws Exception; }

    static String choose(VehicleModel model, OtaSession task, Connect connect,
                         Direct primary, Direct raw) throws Exception {
        model.requireSelected();
        task.check();
        if(model!=VehicleModel.AE4_MAX_MY25) {
            Socket connected=connect.open(10950);
            if(connected!=null) {
                try { task.check(); return primary.send(connected); }
                finally { task.release(connected); }
            }
        }
        task.check();
        Socket socket=connect.open(10086);
        if(socket==null) throw new IOException("无法连接 10086，未发送。");
        try { task.check(); return raw.send(socket); }
        finally { task.release(socket); }
    }

    static String send10086(Socket socket, File bin, OtaSession session,
                            DashboardTransport.Events events, boolean operatorConfirmed,
                            boolean requestFlash, String approvedSha256) throws Exception {
        try {
            session.check();
            if (!operatorConfirmed) throw new IOException(CONFIRM_TARGET);
            if (!socket.isConnected() || socket.isClosed()) throw new IOException("10086 连接已关闭，未发送。");
            if (!bin.isFile() || bin.length()!=PackageVerifier.AE7_PACK_SIZE ||
                    approvedSha256==null || !approvedSha256.equals(DashboardTransport.digest(bin,"SHA-256",session)))
                throw new IOException("固件不匹配 AE7 / FB70，未发送。");
            try (InputStream in=new BufferedInputStream(new FileInputStream(bin),262144)) {
                long total=PackageVerifier.AE7_PACK_SIZE;
                ascii(socket,Long.toString(total),session);
                session.pause(200);
                ascii(socket,"GEMINI_PACK.BIN",session);
                session.pause(2000);
                MessageDigest md=MessageDigest.getInstance("SHA-256");
                byte[] block=new byte[262144];long done=0;
                while(done<total) {
                    session.check();
                    int n=in.read(block,0,(int)Math.min(block.length,total-done));
                    if(n<0)throw new IOException("裸包截断，未确认更新");
                    md.update(block,0,n);
                    session.write(socket,block,n);
                    done+=n;events.progress(done,total);
                }
                StringBuilder hash=new StringBuilder(64);
                for(byte b:md.digest()) hash.append(String.format(Locale.ROOT,"%02x",b&255));
                if(in.read()!=-1 || !approvedSha256.contentEquals(hash))
                    throw new IOException("发送内容变化，未确认更新");
                if(requestFlash) {
                    session.pause(3000);
                    ascii(socket,"OTA",session);
                }
                return requestFlash ? SUBMITTED : "固件已发送，未启动更新。";
            }
        } finally { session.release(socket); }
    }
    private static void ascii(Socket s,String text,OtaSession session) throws IOException {
        byte[] bytes=text.getBytes(StandardCharsets.US_ASCII);
        session.write(s,bytes,bytes.length);
    }
    private Ae7Route() {}
}
