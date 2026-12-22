package com.sillage.zeeho.dashboardota;

import java.util.Locale;

final class OtaText {
    private OtaText() {}
    private static final String[] LABELS = {
        "包内校验值", "更新脚本 CRC", "分区数据校验", "脚本校验点", "SPAPP 超级块", "GD32_APP 记录"
    };

    static String size(long bytes) {
        return String.format(Locale.ROOT, "%.1f MB", bytes / 1000000.0);
    }

    static String stage(String line) {
        return line == null ? "正在预检固件" : line;
    }

    static String result(PackageVerifier.Result r) {
        if (r.allOk() && r.checks.size() == LABELS.length) return "本地预检通过";
        for (int i = 0; i < r.checks.size() && i < LABELS.length; i++) {
            if (!r.checks.get(i).ok) return "未通过：" + LABELS[i] + "。未发送。";
        }
        return "预检未完成。未发送。";
    }

    static String details(PackageVerifier.Result r) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < r.checks.size() && i < LABELS.length; i++) {
            PackageVerifier.Check c = r.checks.get(i);
            out.append(LABELS[i]).append(c.ok ? "：通过" : "：未通过").append('\n');
            if (!c.ok) out.append(clean(c.detail)).append('\n');
        }
        return out.append("BIN MD5：").append(r.packMd5).append('\n')
            .append("仅检查包内数据，不验证来源、签名或车型适配。").toString();
    }

    static String clean(String s) {
        if (s == null || s.trim().isEmpty()) return "无法读取文件";
        if (s.startsWith("GEMINI 整包长度错误") || s.startsWith("内层 GEMINI_PACK.BIN 是"))
            return "固件大小不符，请重新选择完整固件";
        if (s.startsWith("不是 GEMINI 整包")) return "请选择 GEMINI 整包";
        return s.trim();
    }
}