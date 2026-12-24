#!/usr/bin/env bash
set -eu
if [ "$#" -ne 2 ]; then echo "用法：bash tools/verify-fe41-loopback.sh <AE5i BIN> <FE41 BIN>" >&2; exit 2; fi
base=$(cd "$(dirname "$0")/.." && pwd)
src=$base/app/src/main/java/com/sillage/zeeho/dashboardota
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
{
 for name in Fe41Update VehicleModel PackageVerifier OtaSession NetworkAddress; do grep '^import ' "$src/$name.java"; done | sort -u
 cat <<'JAVA'
class VerifyLoopback {
 static void expect(boolean ok,String title) { if(!ok)throw new AssertionError(title); System.out.println("通过："+title); }
 interface Case { void run() throws Exception; }
 static void reject(Case c,String term,String title) throws Exception {
    try {c.run();throw new AssertionError(title);}
    catch(IOException e){expect(term==null||e.getMessage().contains(term),title);}
 }
 static String ascii(InputStream in,int n) throws IOException {return new String(in.readNBytes(n),java.nio.charset.StandardCharsets.US_ASCII);}
 public static void main(String[] args) throws Exception {
  File ae5=new File(args[0]), fe=new File(args[1]);
  PackageVerifier.Result p5=PackageVerifier.verifyPack(ae5,null), p4=PackageVerifier.verifyPack(fe,null);
  expect(p5.allOk()&&p5.checks.size()==6,"AE5i 对照包原有六项校验通过");
  expect(p4.allOk()&&p4.checks.size()==6,"FE41 正版原包六项校验通过");
  VehicleModel.AE5I.requireMatch(p5.profile);
  VehicleModel.AE4_MAX_MY25.requireMatch(p4.profile);
  reject(()->VehicleModel.AE5I.requireMatch(p4.profile),"车型","AE5i 拒绝 FE41 包");
  reject(()->VehicleModel.AE4_MAX_MY25.requireMatch(p5.profile),"车型","FE41 拒绝 AE5i 包");
  reject(()->VehicleModel.NONE.requireMatch(p4.profile),"选择车型","没有选择车型时拒绝");
  try(var session=new OtaSession()){
   try(var s=new Socket()){reject(()->Fe41Update.sendConfirmed(s,fe,session,null,false,true,"0".repeat(64)),"核对 FE41","没有核对目标时不发送");
   try(var s2=new Socket()){reject(()->Fe41Update.sendConfirmed(s2,fe,session,null,true,true,"0".repeat(64)),"不匹配","批准哈希不一致不发送");}}
  }
  try(var session=new OtaSession()){
   session.close();
   reject(()->Fe41Update.loopback(65535,fe,session,null),"取消","已取消不连接");
  }
  InetAddress local=InetAddress.getByName("127.0.0.1");
  try(var server=new ServerSocket(0,1,local); var session=new OtaSession()){
   server.setSoTimeout(1500);
   reject(()->Fe41Update.loopback(server.getLocalPort(),ae5,session,null),"车型","错误包在连线前拒绝");
   try(var unused=server.accept()){throw new AssertionError("错误包建立了连接");}
   catch(SocketTimeoutException ok){expect(true,"错误包未建立连接");}
  }
  try(var server=new ServerSocket(0,1,local); var session=new OtaSession()){
   server.setSoTimeout(180000);
   var receiver=new java.util.concurrent.FutureTask<String>(()->{
    try(var peer=server.accept()){
     peer.setSoTimeout(180000);
     InputStream in=peer.getInputStream();
     if(!"121705472".equals(ascii(in,9)))throw new AssertionError("长度");
     if(!"GEMINI_PACK.BIN".equals(ascii(in,15)))throw new AssertionError("文件名");
     var md=java.security.MessageDigest.getInstance("SHA-256");
     long remaining=fe.length();
     byte[] b=new byte[262144];
     while(remaining>0){int n=in.read(b,0,(int)Math.min(b.length,remaining));if(n<0)throw new EOFException();md.update(b,0,n);remaining-=n;}
     var expectMd=java.security.MessageDigest.getInstance("SHA-256");
     try(var fin=new FileInputStream(fe)){byte[] fb=new byte[262144];int fn;while((fn=fin.read(fb))!=-1)expectMd.update(fb,0,fn);}
     if(!java.util.HexFormat.of().formatHex(md.digest()).equals(java.util.HexFormat.of().formatHex(expectMd.digest())))
        throw new AssertionError("服务器收到的原包摘要");
     String tail=ascii(in,3);
     if(in.read()!=-1)throw new AssertionError("重复指令");
     return tail;
    }
   });
   Thread t=new Thread(receiver);t.setDaemon(true);t.start();
   String result=Fe41Update.loopback(server.getLocalPort(),fe,session,null);
   expect("OTA".equals(receiver.get(180,java.util.concurrent.TimeUnit.SECONDS)),"回环接收端收到原包完整数据及一次 OTA");
   expect(result.contains("结果待确认"),"接收字节与更新成功分开报告");
  }
 }
}
JAVA
 for name in Fe41Update VehicleModel PackageVerifier OtaSession NetworkAddress; do
   sed -E '/^(package|import) /d; s/^public final class /final class /' "$src/$name.java"
 done
} > "$tmp/VerifyLoopback.java"
java "$tmp/VerifyLoopback.java" "$1" "$2"
