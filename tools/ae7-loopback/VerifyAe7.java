package com.sillage.zeeho.dashboardota;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.*;
import org.json.JSONObject;

final class VerifyAe7 {
    static final InetAddress LOOP=InetAddress.getLoopbackAddress();
    static final DashboardTransport.Events QUIET=new DashboardTransport.Events(){
        public void log(String s){}
        public void progress(long n,long size){}
    };
    static void check(boolean ok,String title){
        if(!ok)throw new AssertionError(title);
        System.out.println("通过："+title);
    }
    interface Work { void run() throws Exception; }
    static void reject(Work work,String reason,String title) throws Exception {
        try{work.run();throw new AssertionError(title);}
        catch(IOException e){check(e.getMessage()!=null && e.getMessage().contains(reason),title);}
    }
    static byte[] text(String value){return value.getBytes(StandardCharsets.UTF_8);}
    record Frame(int id,byte[] payload) {}
    static Frame read(DataInputStream in) throws Exception{
        if(in.readUnsignedByte()!=0)throw new AssertionError("frame header");
        in.readUnsignedByte();int id=in.readInt(),len=in.readInt();
        if(len<0 || len>OtaWire.MAX_PAYLOAD)throw new AssertionError("frame length");
        byte[] payload=in.readNBytes(len);
        if(payload.length!=len)throw new EOFException();
        return new Frame(id,payload);
    }
    static void reply(Socket p,int id,String json) throws Exception{
        var bytes=OtaWire.frame(id,text(json));
        p.getOutputStream().write(bytes);p.getOutputStream().flush();
    }
    static void exchange(File zip,String version,int verifyCode,boolean probeOnly,boolean simulatedCommit) throws Exception {
        try(var server=new ServerSocket(0,1,LOOP);var session=new OtaSession()){
            server.setSoTimeout(15000);
            FutureTask<Void> simulated=new FutureTask<>(()->{
                try(var peer=server.accept()){
                    peer.setSoTimeout(20000);
                    var in=new DataInputStream(peer.getInputStream());
                    check(read(in).id==0x10000011,"先读版本，不先发送复位");
                    reply(peer,0x80000011,"{\"code\":\"1\",\"versionCode\":\""+version+"\"}");
                    if(probeOnly || !version.endsWith("FB70")){
                        check(in.read()==-1,"只读诊断或车型不符时未发 START");
                        return null;
                    }
                    var start=read(in);
                    var data=new JSONObject(new String(start.payload,StandardCharsets.UTF_8));
                    check(start.id==0x10000001 && "FB70".equals(data.optString("vehicleType"))
                         && "update.zip".equals(data.optString("fileName"))
                         && Long.parseLong(data.optString("fileSize"))==zip.length(),
                         "START 使用 FB70 与已封装的 ZIP 长度");
                    reply(peer,0x80000001,"{\"code\":\"1\"}");
                    if(read(in).id!=0x10000006 || read(in).id!=0x10000002) throw new AssertionError("PREPARE");
                    reply(peer,0x80000002,"{\"code\":\"1\"}");
                    var digest=MessageDigest.getInstance("MD5");long count=0;
                    for(;;){
                        var next=read(in);
                        if(next.id==0x10000003)break;
                        if(next.id!=0x10000005)throw new AssertionError("DATA command "+next.id);
                        digest.update(next.payload);count+=next.payload.length;
                    }
                    check(count==zip.length() && HexFormat.of().formatHex(digest.digest()).equals(data.optString("md5")),"模拟端对账完整 ZIP 与 MD5");
                    reply(peer,0x80000003,"{\"code\":\"1\"}");
                    reply(peer,0x10000004,"{\"code\":\""+verifyCode+"\"}");
                    int acks=0;
                    while(true){
                        int b=in.read();if(b<0)break;
                        if(b!=0)throw new AssertionError("unexpected byte");
                        in.readUnsignedByte();
                        int command=in.readInt(), size=in.readInt();
                        if(size!=0)throw new AssertionError("ACK size");
                        if(command==0x80000004)acks++;
                        else if(command!=0x100000FF)throw new AssertionError("unexpected frame");
                    }
                    check(acks==(simulatedCommit?1:0),simulatedCommit
                           ?"正式 10950 发送路径在模拟端仅收到一次确认":"收到校验结果后未发送起刷确认");
                    return null;
                }
            });
            Thread t=new Thread(simulated,"FB70 loopback");t.setDaemon(true);t.start();
            var tx=new DashboardTransport(session,QUIET,(host,port)->{
                check(port==10950,"只用 10950");
                var s=new Socket(LOOP,server.getLocalPort());s.setTcpNoDelay(true);s.setSoTimeout(500);session.track(s);return s;
            });
            if(probeOnly)check(tx.probeAe7("192.168.0.1").contains("已识别"),"只读诊断识别目标版本");
            else if(!version.endsWith("FB70"))reject(()->tx.pushAe7("192.168.0.1",zip,false),"未确认仪表","AE7 流程拒绝 AE5i 目标");
            else if(verifyCode!=1)reject(()->tx.pushAe7("192.168.0.1",zip,false),"验包失败","拒绝结果不会报告校验通过");
            else if(simulatedCommit)check(tx.push10950Connected("192.168.0.1",
                    tx.connectBeforeSend("192.168.0.1",10950),zip,true,true,false)
                    .equals(Ae7Route.SUBMITTED),"模拟确认不报告更新成功");
            else check(tx.pushAe7("192.168.0.1",zip,false).contains("未启动更新"),"成功仍报告未起刷");
            simulated.get(25,TimeUnit.SECONDS);
        }
    }
    private static final String BIN="10086", ZIP="10950";
    static void verifyRouting(File bin) throws Exception {
        for(VehicleModel m:new VehicleModel[]{VehicleModel.AE5I,VehicleModel.AE7_FB70}){
            try(var task=new OtaSession();var main=new Socket()){
                check(ZIP.equals(Ae7Route.choose(m,task,port->{if(port!=10950)throw new AssertionError("wrong primary");return main;},
                    s0->{if(s0!=main)throw new AssertionError("reconnected");return ZIP;},
                    s0->{throw new AssertionError("fallback after connect");})),m.label+" 优先 10950，复用同一连接");
            }
            var tried=new java.util.ArrayList<Integer>();
            try(var task=new OtaSession();var raw=new Socket()){
                check(BIN.equals(Ae7Route.choose(m,task,port->{tried.add(port);return port==10950?null:raw;},
                    s0->{throw new AssertionError("wrong route");},s0->BIN)) && tried.equals(java.util.List.of(10950,10086)),
                    m.label+" 仅在 10950 连不上时改用 10086");
            }
        }
        try(var task=new OtaSession();var raw=new Socket()){
            check(BIN.equals(Ae7Route.choose(VehicleModel.AE4_MAX_MY25,task,port->{if(port!=10086)throw new AssertionError("FE41 10950");return raw;},
                s0->{throw new AssertionError("FE41 zip sender");},s0->BIN)), "AE4 Max MY25 只连接 10086");
        }
        try(var task=new OtaSession();var main=new Socket()){
            reject(()->Ae7Route.choose(VehicleModel.AE7_FB70,task,port->{if(port!=10950)throw new AssertionError("fallback after error");return main;},
                s0->{throw new IOException("发送失败");},s0->BIN),"发送失败","10950 已连接后的失败不回退");
        }
        try(var task=new OtaSession()){
            reject(()->Ae7Route.choose(VehicleModel.AE5I,task,port->{throw new InterruptedIOException("取消");},
                s0->ZIP,s0->BIN),"取消","取消不回退");
        }
        try(var server=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"));var session=new OtaSession()) {
            server.setSoTimeout(10000);
            var rx=new FutureTask<Void>(()->{
                try(var peer=server.accept();var in=peer.getInputStream()){
                    peer.setSoTimeout(20000);
                    check("126369792".equals(new String(in.readNBytes(9),StandardCharsets.US_ASCII)),"10086 发送真实 AE7 长度");
                    check("GEMINI_PACK.BIN".equals(new String(in.readNBytes(15),StandardCharsets.US_ASCII)),"10086 裸包文件名正确");
                    long left=bin.length();byte[] b=new byte[262144];var sha=MessageDigest.getInstance("SHA-256");
                    while(left>0){int n=in.read(b,0,(int)Math.min(left,b.length));if(n<0)throw new EOFException();sha.update(b,0,n);left-=n;}
                    check(HexFormat.of().formatHex(sha.digest()).equals(DashboardTransport.digest(bin,"SHA-256",session)),"10086 模拟接收方收到的完整裸包摘要一致");
                    check("OTA".equals(new String(in.readNBytes(3),StandardCharsets.US_ASCII)) && in.read()==-1,"10086 仅在本机模拟中发送一次确认");
                }
                return null;
            });
            Thread t=new Thread(rx,"AE7 10086 simulator");t.setDaemon(true);t.start();
            var socket=new Socket();session.track(socket);
            socket.connect(new InetSocketAddress("127.0.0.1",server.getLocalPort()),4000);
            check(Ae7Route.send10086(socket,bin,session,QUIET,true,true,DashboardTransport.digest(bin,"SHA-256",session)).equals(Ae7Route.SUBMITTED),
                    "正式 10086 发送路径只提示查看仪表结果");
            rx.get(20,TimeUnit.SECONDS);
        }
    }
    public static void main(String[] args) throws Exception{
        File bin=new File(args[0]);
        verifyRouting(bin);
        var r=PackageVerifier.verifyPack(bin,null);
        check(r.allOk() && r.checks.size()==6 && VehicleModel.from("AE7_FB70")==VehicleModel.AE7_FB70,"已核验的 AE7 BIN 通过六项检查");
        VehicleModel.AE7_FB70.requireMatch(r.profile);
        reject(()->VehicleModel.AE5I.requireMatch(r.profile),"车型","AE5i 不接受 AE7 包");
        reject(()->VehicleModel.AE4_MAX_MY25.requireMatch(r.profile),"车型","AE4 不接受 AE7 包");
        reject(()->VehicleModel.AE7_FB70.requireMatch(PackageVerifier.Profile.EXISTING_AE5I),"车型","AE7 不接受 AE5i 包");
        DashboardTransport.requireAe7Version("SW.1.00.62FB70");
        check(true,"其他 FB70 版本按结尾放行");
        reject(()->DashboardTransport.requireAe7Version("SW.1.01.15AE5I"),"未确认","非 FB70 结尾拒绝");
        Path work=Files.createTempDirectory("fb70-test-");
        try(var session=new OtaSession()){
            File tamper=Files.copy(bin.toPath(),work.resolve("tampered.bin")).toFile();
            try(var f=new RandomAccessFile(tamper,"rw")){f.seek(0x400);int c=f.read();f.seek(0x400);f.write(c^1);}
            check(!PackageVerifier.verifyPack(tamper,null).allOk(),"改一字节被结构校验拦下");
            var bad=new DashboardTransport(session,QUIET,(h,p)->{throw new AssertionError("错误文件竟建立连接");});
            reject(()->Ae7Route.send10086(new Socket(),tamper,session,QUIET,false,true,DashboardTransport.digest(tamper,"SHA-256",session)),
                    "请核对","没确认 FB70 时禁止 10086 发包");
            reject(()->bad.pushAe7Loopback("192.168.0.1",tamper),"本机","回环更新不可指定仪表地址");
            reject(()->bad.pushAe7("192.168.0.1",tamper,false),"zip","坏文件不建立连接");
            File zip=DashboardTransport.wrapBinAsZip(tamper,session,QUIET);
            reject(()->bad.pushAe7("192.168.0.1",zip,false),"校验未通过","ZIP 中的错包不建立连接");
            zip.delete();
            reject(()->OtaPreparation.canonicalZip(bin,PackageVerifier.AE7_PACK_SIZE,"0000000000000000000000000000000000000000000000000000000000000000",session,QUIET,ok->"x"),"不一致","批准哈希与内层 BIN 不一致时不发送");
            OtaPreparation.canonicalZip(bin,PackageVerifier.AE7_PACK_SIZE,DashboardTransport.digest(bin,"SHA-256",session),session,QUIET,ok->{
                File extracted=PackageVerifier.extractInnerPack(ok);
                try{check(PackageVerifier.verifyPack(extracted,null).allOk(),"规范 ZIP 可提取并复验");}
                finally{Files.delete(extracted.toPath());}
                exchange(ok,"SW.1.00.61FB70",1,true,false);
                exchange(ok,"SW.1.01.15AE5I",1,false,false);
                exchange(ok,"SW.1.00.61FB70",1,false,false);
                exchange(ok,"SW.1.00.61FB70",3,false,false);
                exchange(ok,"SW.1.00.99FB70",1,false,true);
                return "done";
            });
        } finally {
            try(var files=Files.list(work)){for(Path p:files.toList())Files.deleteIfExists(p);}
            Files.delete(work);
        }
    }
}
