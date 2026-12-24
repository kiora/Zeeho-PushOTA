#!/usr/bin/env bash
set -eu
if [ "$#" -ne 2 ]; then echo "用法：bash tools/verify-fe41-preflight.sh <AE5i 对照 BIN> <FE41 BIN>" >&2; exit 2; fi
base=$(cd "$(dirname "$0")/.." && pwd)
src=$base/app/src/main/java/com/sillage/zeeho/dashboardota/PackageVerifier.java
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
{
 sed -e '/^package /d' -e 's/^public final class PackageVerifier/final class PackageVerifier/' "$src" | sed '/^\/\*\* 手机端/,$d'
 cat <<'JAVA'
class VerifyFe41 {
 static void expect(boolean b, String label) {
  if (!b) throw new AssertionError(label);
  System.out.println("通过："+label);
 }
 interface Action { void run() throws Exception; }
 static void rejects(Action action,String message,String label) throws Exception {
  try { action.run(); throw new AssertionError(label); }
  catch (java.io.IOException e) { expect(e.getMessage().contains(message),label); }
 }
 static PackageVerifier.Result zipProbe(File zip) throws Exception {
  File bin=PackageVerifier.extractInnerPack(zip);
  try {return PackageVerifier.verifyPack(bin,null);}
  finally {java.nio.file.Files.deleteIfExists(bin.toPath());}
 }
 public static void main(String[] a) throws Exception {
  File orig=new File(a[0]), ae4=new File(a[1]), temp=new File(a[2]);
  var x=PackageVerifier.verifyPack(orig,null);
  expect(x.allOk() && x.checks.size()==6 && x.profile==PackageVerifier.Profile.EXISTING_AE5I,"AE5i BIN：六项预检及现有发送资格不变");
  var y=PackageVerifier.verifyPack(ae4,null);
  expect(y.allOk() && y.checks.size()==6 && y.profile==PackageVerifier.Profile.AE4_MAX_MY25_FE41,"FE41 BIN：六项预检通过");
  File zip=new File(temp,"test.zip");
  try(var out=new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(zip))) {
   out.putNextEntry(new ZipEntry("GEMINI_PACK.BIN"));
   java.nio.file.Files.copy(ae4.toPath(),out); out.closeEntry();
  }
  var z=zipProbe(zip);
  expect(z.allOk() && z.profile==y.profile,"FE41 ZIP：同一预检结果");
  File inner=PackageVerifier.extractInnerPack(zip);
  try {
   var md=java.security.MessageDigest.getInstance("SHA-256");
   try(var in=new java.io.FileInputStream(inner)){byte[] b=new byte[262144];int n;while((n=in.read(b))!=-1)md.update(b,0,n);}
   String innerSha=java.util.HexFormat.of().formatHex(md.digest());
   var md2=java.security.MessageDigest.getInstance("SHA-256");
   try(var in=new java.io.FileInputStream(ae4)){byte[] b=new byte[262144];int n;while((n=in.read(b))!=-1)md2.update(b,0,n);}
   expect(innerSha.equals(java.util.HexFormat.of().formatHex(md2.digest())),"批准哈希绑定内层 BIN，与裸 BIN 一致");
  } finally { java.nio.file.Files.deleteIfExists(inner.toPath()); }
  File changed=new File(temp,"changed.bin");
  java.nio.file.Files.copy(ae4.toPath(),changed.toPath());
  try(var f=new java.io.RandomAccessFile(changed,"rw")) {
   f.seek(4096);int old=f.read();f.seek(4096);f.write(old^1);
  }
  expect(!PackageVerifier.verifyPack(changed,null).allOk(),"改一字节被结构校验拦下");
  try(var f=new java.io.RandomAccessFile(changed,"rw")) {f.setLength(ae4.length()-1);}
  rejects(()->PackageVerifier.verifyPack(changed,null),"整包长度错误","截断包被拒绝");
 }
}
JAVA
 sed -n '/^\/\*\* 手机端/,$p' "$src" | sed 's/^public final class PackageVerifier/final class PackageVerifier/'
} > "$tmp/VerifyFe41.java"
java "$tmp/VerifyFe41.java" "$1" "$2" "$tmp"
