package com.sillage.zeeho.dashboardota;

import java.io.*;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.zip.*;

/** Only the service's single worker may prepare an already verified selection. */
final class OtaPreparation {
    private OtaPreparation() {}
    interface Sender { String send(File file) throws Exception; }

    static String canonicalZip(File selected, long expectedSize, String approvedSha, OtaSession task,
                               DashboardTransport.Events events, Sender sender) throws Exception {
        task.check();
        if (!DashboardTransport.isRawPack(selected) || selected.length()!=expectedSize)
            throw new IOException("BIN 格式或长度不正确，未发送");
        File dir=selected.getParentFile();
        long bound=selected.length()+4L*1024*1024;
        if (dir.getUsableSpace()<bound) throw new IOException("手机存储空间不足，请至少留出 "
                    + ((bound + 1024*1024 - 1) / (1024*1024)) + " MB 后重试");
        events.status("正在打包 BIN");
        events.log("10950 正在将 BIN 打包为 ZIP");
        File zip=DashboardTransport.wrapBinAsZip(selected,task,events);
        try {
            events.status("正在核对 ZIP 内容");
            verify(zip,selected.length(),approvedSha,task);
            task.check();
            events.log("ZIP 核对通过，文件大小 "+zip.length()+" 字节");
            return sender.send(zip);
        } finally {
            if (!zip.delete() && zip.exists()) events.log("临时 ZIP 未清理，下次启动时重试");
        }
    }

    static void verify(File zip,long size,String sha,OtaSession task) throws Exception {
        CRC32 crc=new CRC32();
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        try(ZipFile z=new ZipFile(zip)){
            ZipEntry e=z.getEntry("GEMINI_PACK.BIN");
            if(z.size()!=1 || e==null || e.getSize()!=size || e.getMethod()!=ZipEntry.DEFLATED)
                throw new IOException("ZIP 文件结构错误，未发送");
            long done=0;
            try(InputStream in=z.getInputStream(e)){
                byte[] buf=new byte[256*1024];
                int n;
                while((n=in.read(buf))!=-1){
                    task.check();
                    if((done+=n)>size) throw new IOException("ZIP 文件长度异常，未发送");
                    digest.update(buf,0,n);
                    crc.update(buf,0,n);
                }
            }
            StringBuilder hex=new StringBuilder();
            for(byte b:digest.digest()) hex.append(String.format(Locale.ROOT,"%02x",b&255));
            if(done!=size || e.getCrc()!=crc.getValue() || !hex.toString().equalsIgnoreCase(sha))
                throw new IOException("ZIP 内容与所选 BIN 不一致，未发送");
        }
    }

    static void clean(File dir){
        File[] files=dir.listFiles();
        if(files!=null) for(File f:files)
            if(f.isFile() && f.getName().matches("ota10950-[0-9]+\\.ota\\.zip")) f.delete();
    }
}
