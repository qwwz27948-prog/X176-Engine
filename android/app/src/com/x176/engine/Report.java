package com.x176.engine;

import java.util.Locale;

/**
 * 会话报告生成器：纯 Java，不依赖 android.*，方便在 PC 上直接跑出样例。
 * 缺失值统一用 NaN / -1 表示，渲染成「—」。
 */
final class Report {

    static final class SessionStats {
        public long startedAtMs;
        public double peakInDb = Double.NaN;
        public double peakOutDb = Double.NaN;
        public double avgInDb = Double.NaN;
        public double avgOutDb = Double.NaN;
        public long bootMs = -1;
        public double fpsAvg = -1;
        public int fpsDrops = -1;
        public int presetSwitches;
        public int bootCount;
    }

    private Report() {
    }

    static String build(SessionStats s, String version, String theme) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("# X176 会话报告\n\n");
        sb.append("版本 ").append(nz(version)).append(" · 主题 ").append(nz(theme)).append(" · ")
                .append(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                        .format(new java.util.Date())).append("\n\n");

        sb.append("## 指标\n\n");
        sb.append("| 指标 | 值 |\n|---|---|\n");

        row(sb, "会话时长", duration(s.startedAtMs));
        row(sb, "峰值电平 输入", db(s.peakInDb));
        row(sb, "峰值电平 输出", db(s.peakOutDb));
        row(sb, "平均电平 输入", db(s.avgInDb));
        row(sb, "平均电平 输出", db(s.avgOutDb));
        row(sb, "启动耗时", s.bootMs >= 0 ? s.bootMs + " ms" : "—");
        row(sb, "FPS 均值", s.fpsAvg >= 0 ? String.format(Locale.US, "%.1f", s.fpsAvg) : "—");
        row(sb, "掉帧次数", s.fpsDrops >= 0 ? String.valueOf(s.fpsDrops) : "—");
        row(sb, "预设切换次数", String.valueOf(s.presetSwitches));
        row(sb, "启动次数", String.valueOf(s.bootCount));

        sb.append("\n## 说明\n\n本报告不含任何音频内容与设备标识。\n");
        return sb.toString();
    }

    private static void row(StringBuilder sb, String k, String v) {
        sb.append("| ").append(k).append(" | ").append(v).append(" |\n");
    }

    private static String duration(long startedAtMs) {
        if (startedAtMs <= 0) return "—";
        long sec = Math.max(0, (System.currentTimeMillis() - startedAtMs) / 1000);
        return String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60);
    }

    private static String db(double v) {
        if (Double.isNaN(v)) return "—";
        return String.format(Locale.US, "%.1f dBFS", v);
    }

    private static String nz(String s) {
        return s == null || s.isEmpty() ? "—" : s;
    }
}
