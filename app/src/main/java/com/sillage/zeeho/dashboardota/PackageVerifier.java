package com.sillage.zeeho.dashboardota;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** 手机端发送前预检：检查 ZIP/BIN 格式、预期大小和已实现的六项包内检查。不验来源、数字签名、车型适配性或实际更新结果。 */
public final class PackageVerifier {

    private static final String MAGIC = "GEMINI";
    private static final int MD5SUM_VAL_OFF = 0x00EA;
    private static final int TABLE_START = 0xC80;
    private static final int ENTRY_SIZE = 0x80;
    private static final int NAME_LEN = 16;
    private static final int ENTRY_MD5_OFF = 0x20;
    private static final int ENTRY_OFF_OFF = 0x44;
    private static final int ENTRY_LEN_OFF = 0x48;

    private static final int IMAGE_SKIP = 0x400;
    private static final int UIMAGE_SIZE_OFF = 0x0C;
    private static final int UIMAGE_HCRC_OFF = 0x04;
    private static final int UIMAGE_DCRC_OFF = 0x18;
    private static final int UIMAGE_NAME_OFF = 0x20;
    private static final int UIMAGE_NAME_LEN = 32;
    private static final String SCRIPT_NAME = "main update script";
    private static final String EMPTY_MD5 = "d41d8cd98f00b204e9800998ecf8427e";

    public static final long EXPECT_PACK_SIZE = 128094208L;

    private static final int SQUASHFS_EXPORTABLE = 0x0100;
    private static final int SQUASHFS_NO_XATTRS = 0x0400;

    // 按本应用已支持的固件布局校验；分区数或校验点数不符即拒绝。
    private static final int EXPECT_PARTITIONS = 19;
    private static final int EXPECT_MD5_POINTS = 74;
    static final long AE7_PACK_SIZE = 126369792L;
    static final long FE41_PACK_SIZE = 121705472L;
    // AE4/AE7 use the same structural verification as AE5i (in-pack
    // MD5, script CRC, partition table, script MD5 points, payloads).
    // No fixed sample hash: a modified pack that stays internally
    // consistent verifies the same way an AE5i pack does. The profile
    // is selected by pack size; the send path binds to the SHA-256 of
    // the exact file the user validated and confirmed.

    enum Profile {
        EXISTING_AE5I, AE4_MAX_MY25_FE41, AE7_FB70;
    }

    private static boolean supportedSize(long size) {
        return size == EXPECT_PACK_SIZE || size == FE41_PACK_SIZE || size == AE7_PACK_SIZE;
    }

    private PackageVerifier() {
    }

    public static final class Check {
        public final String name;
        public boolean ok;
        public String detail = "";

        Check(String name) {
            this.name = name;
        }

    }

    public static final class Result {
        public String packMd5 = "";
        public long packSize;
        Profile profile = Profile.EXISTING_AE5I;
        public final List<Check> checks = new ArrayList<>();

        public boolean allOk() {
            for (Check c : checks) {
                if (!c.ok) {
                    return false;
                }
            }
            return !checks.isEmpty();
        }

    }

    public interface Progress {
        void onStage(String line);
    }

    public static File extractInnerPack(File zip) throws Exception {
        return extractPack(zip);
    }

    // ZIP 允许目录条目；必须恰有一个普通文件，且位于根目录、名为 GEMINI_PACK.BIN。读取时检查解压长度和 CRC。
    private static File extractPack(File zip) throws Exception {
        ZipFile zf = new ZipFile(zip);
        try {
            ZipEntry pack = null;
            int fileEntries = 0;
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) {
                    continue;
                }
                fileEntries++;

                if (!"GEMINI_PACK.BIN".equals(e.getName())) {
                    throw new IllegalArgumentException("ZIP 只能包含一个根目录下的 GEMINI_PACK.BIN 文件：" + e.getName());
                }
                if (pack != null) {
                    throw new IllegalArgumentException("ZIP 包含重复的 GEMINI_PACK.BIN");
                }
                if (e.getSize() < 0) {
                    throw new IllegalArgumentException("GEMINI_PACK.BIN 未提供有效的解压大小");
                }
                pack = e;
            }
            if (pack == null) {
                throw new IllegalArgumentException("ZIP 缺少 GEMINI_PACK.BIN");
            }
            if (fileEntries != 1) {
                throw new IllegalArgumentException("ZIP 只能包含一个文件条目，实际 " + fileEntries + " 个");
            }
            if (!supportedSize(pack.getSize())) {
                throw new IllegalArgumentException("内层 GEMINI_PACK.BIN 是 " + pack.getSize()
                        + " 字节，不符合已配置的仪表固件长度");
            }
            File out = File.createTempFile("ota_pack_", ".bin");
            InputStream in = zf.getInputStream(pack);
            boolean complete = false;
            java.io.OutputStream os = new java.io.FileOutputStream(out);
            try {
                byte[] buf = new byte[1 << 20];
                int n; long written = 0; CRC32 crc = new CRC32();
                while ((n = in.read(buf)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("校验已取消");
                    written += n;
                    if (written > pack.getSize()) throw new java.io.IOException("ZIP 解压超出长度上限");
                    crc.update(buf, 0, n); os.write(buf, 0, n);
                }
                if (written != pack.getSize() || crc.getValue() != pack.getCrc()) throw new java.io.IOException("ZIP 长度或 CRC 不匹配");
                complete = true;
            } finally {
                closeQuietly(os);
                closeQuietly(in);
                if (!complete) out.delete();
            }
            return out;
        } finally {
            try {
                zf.close();
            } catch (Exception ignored) {
            }
        }
    }

    public static Result verifyPack(File pack, Progress progress) throws Exception {
        Result r = new Result();
        r.packSize = pack.length();
        if (!supportedSize(r.packSize)) throw new java.io.IOException("GEMINI 整包长度错误：" + r.packSize);
        java.io.RandomAccessFile f = new java.io.RandomAccessFile(pack, "r");
        try {

            byte[] head = new byte[0x400];
            f.seek(0);
            f.readFully(head);
            String magic = new String(head, 0, 6, java.nio.charset.StandardCharsets.ISO_8859_1);
            if (!MAGIC.equals(magic)) {
                throw new IllegalArgumentException("不是 GEMINI 整包，文件头为「" + magic
                        + "」");
            }
            if (progress != null) {
                progress.onStage("正在检查内层 MD5 …");
            }
            if (r.packSize == AE7_PACK_SIZE) {
                r.profile = Profile.AE7_FB70;
            } else if (r.packSize == FE41_PACK_SIZE) {
                r.profile = Profile.AE4_MAX_MY25_FE41;
            }
            r.packMd5 = md5OfRange(f, 0, r.packSize);

            if (progress != null) {
                progress.onStage("检查包内校验值");
            }
            Check c1 = new Check("包内校验值");
            String storedSum = ascii(head, MD5SUM_VAL_OFF, 32);
            r.checks.add(c1);
            if (progress != null) {
                progress.onStage("检查包内校验值");
            }
            String wantSum = md5OfRange(f, IMAGE_SKIP, r.packSize - IMAGE_SKIP);
            c1.ok = wantSum.equals(storedSum);
            c1.detail = c1.ok ? "OK " + storedSum : "存 " + storedSum + "  应为 " + wantSum;

            if (progress != null) {
                progress.onStage("检查更新脚本");
            }
            Check c2 = new Check("更新脚本 CRC");
            r.checks.add(c2);
            int[] script = findMainScript(f, r.packSize);
            if (script == null) {
                c2.ok = false;
                c2.detail = "找不到更新脚本";
            } else {
                int hoff = script[0];
                int doff = script[1];
                int size = script[2];
                byte[] hdr = new byte[64];
                f.seek(hoff);
                f.readFully(hdr);
                long storedDcrc = be32(hdr, UIMAGE_DCRC_OFF);
                long calcDcrc = crc32OfRange(f, doff, size);
                long storedHcrc = be32(hdr, UIMAGE_HCRC_OFF);
                byte[] h0 = hdr.clone();
                java.util.Arrays.fill(h0, UIMAGE_HCRC_OFF, UIMAGE_HCRC_OFF + 4, (byte) 0);
                long calcHcrc = crc32(h0, 0, 64);
                boolean dOk = storedDcrc == calcDcrc;
                boolean hOk = storedHcrc == calcHcrc;
                c2.ok = dOk && hOk;
                c2.detail = String.format("dataCRC %08x/%08x%s headerCRC %08x/%08x%s",
                        storedDcrc, calcDcrc, dOk ? "" : "  不符", storedHcrc, calcHcrc, hOk ? "" : "  不符");

            }

            if (progress != null) {
                progress.onStage("检查分区数据");
            }
            Check c3 = new Check("分区数据校验");
            r.checks.add(c3);
            TableResult t3 = checkPartitionTable(f, r.packSize);

            boolean countOk = t3.total == EXPECT_PARTITIONS;
            boolean rangeOk = t3.oob == 0;
            c3.ok = t3.bad == 0 && countOk && rangeOk;
            StringBuilder d3 = new StringBuilder();
            d3.append(t3.bad == 0 ? "已识别 " + t3.total + " 项，MD5 匹配"
                    : t3.bad + " / " + t3.total + " 项 MD5 不符");
            if (!countOk) {
                d3.append("；预期分区数 ").append(EXPECT_PARTITIONS)
                        .append("，实际 ").append(t3.total)
                        .append("，不符合本工具支持的布局");
            }
            if (!rangeOk) {
                d3.append("；").append(t3.oob).append(" 项区间越界");
            }
            c3.detail = d3.toString();

            if (progress != null) {
                progress.onStage("检查脚本校验点");
            }
            Check c4 = new Check("脚本校验点");
            r.checks.add(c4);
            if (script == null) {
                c4.ok = false;
                c4.detail = "找不到更新脚本";
            } else {
                ScriptResult t4 = checkScriptMd5s(f, script[1], script[2]);
                boolean fe41 = r.profile == Profile.AE4_MAX_MY25_FE41;
                boolean ae7 = r.profile == Profile.AE7_FB70;
                int expectedPoints = ae7 ? 73 : fe41 ? 71 : EXPECT_MD5_POINTS;
                boolean c4count = t4.total == expectedPoints;
                // The stock FE41 script's last loads are FLASH_DRIVER and GD32_APP
                // before update_mcu. The first matches the parser's fatload pattern,
                // the second uses isp_ram_addr2. Both still pass partition checks.
                c4.ok = t4.bad == 0 && t4.oob == 0 && c4count && (!fe41 || t4.fatloads == 72) && (!ae7 || t4.fatloads == 74);
                StringBuilder d4 = new StringBuilder();
                d4.append(t4.bad == 0 ? "已识别 " + t4.total + " 项，校验值匹配"
                        : t4.bad + " / " + t4.total + " 项不符");
                if (t4.oob > 0) {
                    d4.append("；").append(t4.oob).append(" 项区间越界");
                }
                if (!c4count) {
                    d4.append("；预期校验点数 ").append(expectedPoints)
                            .append("，实际 ").append(t4.total)
                            .append(" —— 脚本结构可能已变，配对关系需重新分析");
                }
                if (fe41 || ae7) {
                    d4.append("；脚本读取项 ").append(t4.fatloads).append(ae7 ? " / 74" : " / 72");
                } else if (t4.fatloads > t4.total) {
                    d4.append("；fatload ").append(t4.fatloads)
                            .append(" 个但只配对到 ").append(t4.total).append(" 个校验点");
                }
                c4.detail = d4.toString();
            }

            checkPayloads(r, f, progress);
        } finally {
            try {
                f.close();
            } catch (Exception ignored) {
            }
        }
        return r;
    }

    private static void checkPayloads(Result r, java.io.RandomAccessFile f, Progress progress) {

        if (progress != null) {
            progress.onStage("检查系统分区和 MCU 固件");
        }
        Check c5 = new Check("SPAPP 超级块");
        r.checks.add(c5);
        try {
            long off = findPartitionOffset(f, "spapp.");
            if (off < 0) {
                c5.ok = false;
                c5.detail = "分区表缺少 SPAPP";
            } else {
                f.seek(IMAGE_SKIP + off);
                byte[] sb = new byte[96];
                f.readFully(sb);

                int magic = (int) le32(sb, 0);
                int inodes = (int) le32(sb, 4);
                int mkfsTime = (int) le32(sb, 8);
                int blockSize = (int) le32(sb, 12);
                int fragCount = (int) le32(sb, 16);
                int comp = le16(sb, 0x14);
                int blockLog = le16(sb, 0x16);
                int flags = le16(sb, 0x18);
                int idCount = le16(sb, 0x1A);
                int vmaj = le16(sb, 0x1C);
                int vmin = le16(sb, 0x1E);

                boolean magicOk = magic == 0x73717368;
                boolean verOk = vmaj == 4 && vmin == 0;
                boolean compOk = comp == 3;

                boolean nfsOff = (flags & SQUASHFS_EXPORTABLE) == 0;
                boolean noXattr = (flags & SQUASHFS_NO_XATTRS) != 0;
                StringBuilder d = new StringBuilder();
                d.append(magicOk ? "magic " : String.format("magic 不符%08x ", magic));
                d.append(verOk ? "4.0 " : String.format("版本 %d.%d 不符 ", vmaj, vmin));
                d.append(compOk ? "LZO" : String.format("压缩码 %d 不符(期望 3)", comp));
                d.append(" block=").append(blockSize).append("/log").append(blockLog);
                d.append(" inode=").append(inodes).append(" id=").append(idCount);
                d.append(" flags=").append(String.format("0x%04x", flags));
                d.append(nfsOff ? " NFS关" : " NFS开");
                d.append(noXattr ? " 无xattr" : " 有xattr");
                d.append(" mkfs=").append(mkfsTime).append(" frag=").append(fragCount);
                c5.detail = d.toString();
                c5.ok = magicOk && verOk && compOk && nfsOff && noXattr;

            }
        } catch (Exception e) {
            c5.ok = false;
            c5.detail = "读取失败：" + e;
        }

        Check c6 = new Check("GD32_APP 记录");
        r.checks.add(c6);
        try {
            long off = findPartitionOffset(f, "GD32_APP");
            if (off < 0) {
                c6.ok = false;
                c6.detail = "分区表缺少 GD32_APP";
                return;
            }
            long len = findPartitionLen(f, "GD32_APP");
            f.seek(IMAGE_SKIP + off);
            if (len <= 0 || len > 8L*1024*1024 || off < 0 || IMAGE_SKIP + off + len > f.length()) throw new java.io.IOException("GD32 分区范围无效或超过 8 MiB");
            byte[] buf = new byte[(int) len];
            f.readFully(buf);
            SRecord sr = verifySRecords(buf);
            StringBuilder d = new StringBuilder();
            d.append("S0=").append(sr.s0).append(" S3=").append(sr.s3)
                    .append(" S7=").append(sr.s7).append(" 共 ").append(sr.total);
            if (sr.bad > 0) {
                d.append("；").append(sr.bad).append(" 条校验和/长度不符");
            }
            if (sr.dataBytes > 0) {
                d.append("；覆盖 ").append(sr.dataBytes).append(" 字节数据");
            }
            c6.detail = d.toString();
            c6.ok = sr.bad == 0 && sr.s0 == 1 && sr.s7 == 1 && sr.s3 > 0;

        } catch (Exception e) {
            c6.ok = false;
            c6.detail = "读取失败：" + e;
        }
    }

    private static long findPartitionOffset(java.io.RandomAccessFile f, String name)
            throws Exception {
        for (int i = 0; ; i++) {
            int base = TABLE_START + i * ENTRY_SIZE;
            byte[] ent = new byte[ENTRY_SIZE];
            try {
                f.seek(base);
                f.readFully(ent);
            } catch (Exception e) {
                return -1;
            }
            int z = 0;
            while (z < NAME_LEN && ent[z] != 0) {
                z++;
            }
            if (z == 0) {
                return -1;
            }
            String n = new String(ent, 0, z, java.nio.charset.StandardCharsets.ISO_8859_1);
            if (name.equals(n)) {
                return le32(ent, ENTRY_OFF_OFF);
            }
        }
    }

    private static long findPartitionLen(java.io.RandomAccessFile f, String name) throws Exception {
        for (int i = 0; ; i++) {
            int base = TABLE_START + i * ENTRY_SIZE;
            byte[] ent = new byte[ENTRY_SIZE];
            try {
                f.seek(base);
                f.readFully(ent);
            } catch (Exception e) {
                return 0;
            }
            int z = 0;
            while (z < NAME_LEN && ent[z] != 0) {
                z++;
            }
            if (z == 0) {
                return 0;
            }
            String n = new String(ent, 0, z, java.nio.charset.StandardCharsets.ISO_8859_1);
            if (name.equals(n)) {
                return le32(ent, ENTRY_LEN_OFF);
            }
        }
    }

    private static final class SRecord {
        int s0, s3, s7;
        int total;
        int bad;

        long dataBytes;

    }

    private static SRecord verifySRecords(byte[] data) {
        SRecord r = new SRecord();
        int i = 0;
        int n = data.length;
        while (i < n) {

            while (i < n && (data[i] == '\r' || data[i] == '\n' || data[i] == ' '
                    || data[i] == '\t')) {
                i++;
            }
            if (i >= n) {
                break;
            }
            if (data[i] == 0) {

                int j = i;
                while (j < n && data[j] == 0) {
                    j++;
                }
                if (j >= n) {
                    break;
                }
                r.total++;
                r.bad++;
                i = j;
                continue;
            }
            if (data[i] != 'S') {
                r.total++;
                r.bad++;
                while (i < n && data[i] != '\n') {
                    i++;
                }
                continue;
            }
            int lineEnd = i;
            while (lineEnd < n && data[lineEnd] != '\n' && data[lineEnd] != '\r') {
                lineEnd++;
            }
            int type = (i + 1 < n) ? hexVal(data[i + 1]) : -1;

            int count = (i + 3 < n) ? ((hexVal(data[i + 2]) << 4) | hexVal(data[i + 3])) : -1;

            if (type < 0 || count < 1 || (lineEnd - i) != 4 + count * 2) {
                r.total++;
                r.bad++;
                i = lineEnd;
                continue;
            }

            int sum = 0;
            boolean parseOk = true;
            for (int k = 0; k < count + 1; k++) {
                int pos = i + 2 + k * 2;
                if (pos + 1 >= n) {
                    parseOk = false;
                    break;
                }
                int hi = hexVal(data[pos]);
                int lo = hexVal(data[pos + 1]);
                if (hi < 0 || lo < 0) {
                    parseOk = false;
                    break;
                }
                sum += (hi << 4) | lo;
            }
            if (!parseOk || (sum & 0xFF) != 0xFF) {
                r.bad++;
            }
            r.total++;
            if (type == 0) {
                r.s0++;
            } else if (type == 3) {
                r.s3++;

                if (count >= 5) {
                    r.dataBytes += (count - 5);
                }
            } else if (type == 7) {
                r.s7++;
            }
            i = lineEnd;
        }
        return r;
    }

    private static int hexVal(byte c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    private static final class TableResult {
        int total;
        int bad;
        int oob;
    }

    private static TableResult checkPartitionTable(java.io.RandomAccessFile f, long packSize)
            throws Exception {
        TableResult r = new TableResult();
        for (int i = 0; ; i++) {
            int base = TABLE_START + i * ENTRY_SIZE;
            if (base + ENTRY_SIZE > packSize) {
                break;
            }
            byte[] ent = new byte[ENTRY_SIZE];
            f.seek(base);
            f.readFully(ent);
            int z = 0;
            while (z < NAME_LEN && ent[z] != 0) {
                z++;
            }
            if (z == 0) {
                break;
            }
            String name = new String(ent, 0, z, java.nio.charset.StandardCharsets.ISO_8859_1);
            String stored = ascii(ent, ENTRY_MD5_OFF, 32);
            long off = le32(ent, ENTRY_OFF_OFF);
            long len = le32(ent, ENTRY_LEN_OFF);
            r.total++;
            if (len == 0) {

                if (!EMPTY_MD5.equals(stored)) {
                    r.bad++;
                }
                continue;
            }
            long s = off + IMAGE_SKIP;
            if (off < 0 || len < 0 || s + len > packSize) {
                r.oob++;
                continue;
            }
            if (!md5OfRange(f, s, len).equals(stored)) {
                r.bad++;
            }
        }
        return r;
    }

    private static final class ScriptResult {
        int total;
        int bad;
        int oob;
        int fatloads;
    }

    private static ScriptResult checkScriptMd5s(java.io.RandomAccessFile f, int doff, int size)
            throws Exception {
        ScriptResult r = new ScriptResult();
        if (size <= 0 || size > 4*1024*1024) throw new java.io.IOException("升级脚本超过 4 MiB 限制");
        byte[] script = new byte[size];
        f.seek(doff);
        f.readFully(script);
        String s = new String(script, java.nio.charset.StandardCharsets.ISO_8859_1);

        java.util.regex.Matcher mo = java.util.regex.Pattern
                .compile("isp_image_header_offset \\+ (0x[0-9A-Fa-f]+)").matcher(s);
        List<int[]> writes = new ArrayList<>();
        while (mo.find()) {
            writes.add(new int[]{mo.start(), (int) Long.parseLong(mo.group(1).substring(2), 16)});
        }
        java.util.regex.Matcher ms = java.util.regex.Pattern
                .compile("fatload \\$isp_if \\$isp_dev \\$isp_ram_addr "
                        + "\\$isp_update_file_name (0x[0-9A-Fa-f]+)").matcher(s);
        List<int[]> sizes = new ArrayList<>();
        while (ms.find()) {
            sizes.add(new int[]{ms.start(), (int) Long.parseLong(ms.group(1).substring(2), 16)});
        }
        java.util.regex.Matcher mm = java.util.regex.Pattern
                .compile("if test \"\\$md5sum_value\" = ([0-9a-f]{32})").matcher(s);
        List<String> md5vals = new ArrayList<>();
        while (mm.find()) {
            md5vals.add(mm.group(1));
        }
        r.fatloads = sizes.size();
        if (md5vals.isEmpty() || sizes.isEmpty()) {
            return r;
        }

        int total = Math.min(md5vals.size(), sizes.size());
        r.total = total;
        for (int i = 0; i < total; i++) {
            int of = i < writes.size() ? writes.get(i)[1] : sizes.get(i)[1];
            int sz = sizes.get(i)[1];
            long start = IMAGE_SKIP + of;
            if (start < 0 || start + sz > f.length()) {
                r.oob++;
                continue;
            }
            if (!md5OfRange(f, start, sz).equals(md5vals.get(i))) {
                r.bad++;
            }
        }
        return r;
    }

    private static int[] findMainScript(java.io.RandomAccessFile f, long packSize)
            throws Exception {
        byte[] marker = new byte[] {0x27, 0x05, 0x19, 0x56};
        int window = 1 << 20;
        long pos = 0;
        while (pos < packSize) {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("校验已取消");
            f.seek(pos);
            int want = (int) Math.min(window, packSize - pos);
            if (want <= 0) {
                break;
            }
            byte[] buf = new byte[want];
            f.readFully(buf);
            for (int i = 0; i + 64 <= want; i++) {
                if (buf[i] != marker[0] || buf[i + 1] != marker[1]
                        || buf[i + 2] != marker[2] || buf[i + 3] != marker[3]) {
                    continue;
                }
                String name = ascii(buf, i + UIMAGE_NAME_OFF, UIMAGE_NAME_LEN).trim();
                if (!SCRIPT_NAME.equals(name)) {
                    continue;
                }
                long size = be32(buf, i + UIMAGE_SIZE_OFF);
                long dataOff = pos + i + 64;
                if (size <= 0 || size > 4*1024*1024 || dataOff + size > packSize) {
                    continue;
                }
                return new int[]{(int) (pos + i), (int) dataOff, (int) size};
            }
            pos += Math.max(1, want - 64);
        }
        return null;
    }

    private static String md5OfRange(java.io.RandomAccessFile f, long off, long len)
            throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
        f.seek(off);
        byte[] buf = new byte[1 << 20];
        long left = len;
        while (left > 0) {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("校验已取消");
            int n = (int) Math.min(buf.length, left);
            f.readFully(buf, 0, n);
            md.update(buf, 0, n);
            left -= n;
        }
        return hex(md.digest());
    }

    private static long crc32OfRange(java.io.RandomAccessFile f, long off, long len)
            throws Exception {
        CRC32 crc = new CRC32();
        f.seek(off);
        byte[] buf = new byte[1 << 20];
        long left = len;
        while (left > 0) {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("校验已取消");
            int n = (int) Math.min(buf.length, left);
            f.readFully(buf, 0, n);
            crc.update(buf, 0, n);
            left -= n;
        }
        return crc.getValue();
    }

    private static long crc32(byte[] b, int off, int len) {
        CRC32 crc = new CRC32();
        crc.update(b, off, len);
        return crc.getValue();
    }

    private static long be32(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static long le32(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
    }

    private static int le16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static String ascii(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) {
            end++;
        }
        return new String(b, off, end - off, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16));
            sb.append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
    }

}
