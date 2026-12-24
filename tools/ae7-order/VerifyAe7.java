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
                    if (verifyCode==11 || verifyCode==12) {
                        if(read(in).id!=0x10000005) throw new AssertionError("DATA was expected");
                        reply(peer,verifyCode==11?0x10000004:0x80000001,
                              verifyCode==11?"{\"code\":\"1\"}":"{\"code\":\"3\"}");
                        try {
                            while(true) {
                                int id=read(in).id;
                                if(id!=0x10000005) throw new AssertionError("DATA must stop without END or ACK");
                            }
                        } catch(EOFException expected) {
                            check(true,verifyCode==11?"收包中提前收到校验成功不会发 END 或 ACK":
                                           "收包中收到迟到的 START 拒绝不会发 END 或 ACK");
                        }
                        return null;
                    }
                    var digest=MessageDigest.getInstance("MD5");long count=0;
                    for(;;){
                        var next=read(in);
                        if(next.id==0x10000003)break;
                        if(next.id!=0x10000005)throw new AssertionError("DATA command "+next.id);
                        digest.update(next.payload);count+=next.payload.length;
                    }
                    check(count==zip.length() && HexFormat.of().formatHex(digest.digest()).equals(data.optString("md5")),"模拟端对账完整 ZIP 与 MD5");
                    reply(peer,0x80000003,"{\"code\":\"1\"}");
                    if(verifyCode==13) {
                        byte[] yes=OtaWire.frame(0x10000004,text("{\"code\":\"1\"}"));
                        byte[] no=OtaWire.frame(0x10000004,text("{\"code\":\"3\"}"));
                        byte[] together=java.util.Arrays.copyOf(yes,yes.length+no.length);
                        System.arraycopy(no,0,together,yes.length,no.length);
                        peer.getOutputStream().write(together);peer.getOutputStream().flush();
                    } else reply(peer,0x10000004,"{\"code\":\""+verifyCode+"\"}");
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
                           ?"仅回环的模拟刷写发送一次确认":"收到校验结果后未发送起刷确认");
                    return null;
                }
            });
            Thread t=new Thread(simulated,"FB70 loopback");t.setDaemon(true);t.start();
            var tx=new DashboardTransport(session,QUIET,(host,port)->{
                check(port==10950,"只用 10950");
                var s=new Socket(LOOP,server.getLocalPort());s.setTcpNoDelay(true);s.setSoTimeout(500);session.track(s);return s;
            });
            if(probeOnly)check(tx.probeAe7("192.168.0.1").contains("已识别"),"只读诊断识别目标版本");
            else if(!version.endsWith("FB70"))reject(()->tx.pushAe7("192.168.0.1",zip,true),"未确认仪表","AE7 流程拒绝 AE5i 目标");
            else if(verifyCode!=1)reject(()->tx.pushAe7("192.168.0.1",zip,true),
                      verifyCode==11?"提前请求":verifyCode==12?"拒绝 START":"验包失败","异常结果不会报告校验通过");
            else if(simulatedCommit)check(tx.pushAe7Loopback("127.0.0.1",zip).contains("更新结果待确认"),"模拟确认不报告更新成功");
            else check(tx.pushAe7("192.168.0.1",zip,true).contains("未启动更新"),"成功仍报告未起刷");
            simulated.get(25,TimeUnit.SECONDS);
        }
    }
    // Routing coverage for the real App entry: DashboardOtaService
    // enters via Ae7Route.choose(); verify model/port selection with
    // fakes (no TCP needed).
    static void chooseRouting() throws Exception {
        try (var session=new OtaSession()) {
            var ports=new java.util.ArrayList<Integer>();
            String ae7=Ae7Route.choose(VehicleModel.AE7_FB70,session,
                    port->{ports.add(port);return new Socket();},
                    socket->"primary10950",socket->"raw10086");
            check("primary10950".equals(ae7) && ports.equals(java.util.List.of(10950)),
                    "AE7 经 choose 走 10950 主通道");
            ports.clear();
            String ae7fallback=Ae7Route.choose(VehicleModel.AE7_FB70,session,
                    port->{ports.add(port);return port==10950?null:new Socket();},
                    socket->"primary10950",socket->"raw10086");
            check("raw10086".equals(ae7fallback) && ports.equals(java.util.List.of(10950,10086)),
                    "AE7 10950 连不上回退 10086");
            ports.clear();
            String ae4=Ae7Route.choose(VehicleModel.AE4_MAX_MY25,session,
                    port->{ports.add(port);return new Socket();},
                    socket->"primary10950",socket->"raw10086");
            check("raw10086".equals(ae4) && ports.equals(java.util.List.of(10086)),
                    "AE4 经 choose 只走 10086");
            ports.clear();
            String ae5i=Ae7Route.choose(VehicleModel.AE5I,session,
                    port->{ports.add(port);return new Socket();},
                    socket->"primary10950",socket->"raw10086");
            check("primary10950".equals(ae5i) && ports.equals(java.util.List.of(10950)),
                    "AE5i 经 choose 走 10950 主通道");
        }
    }
    public static void main(String[] args) throws Exception{
        chooseRouting();
        File bin=new File(args[0]);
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
                exchange(ok,"SW.1.00.61FB70",11,false,false);
                exchange(ok,"SW.1.00.61FB70",12,false,false);
                exchange(ok,"SW.1.00.61FB70",13,false,false);
                return "done";
            });
        } finally {
            try(var files=Files.list(work)){for(Path p:files.toList())Files.deleteIfExists(p);}
            Files.delete(work);
        }
    }
}
