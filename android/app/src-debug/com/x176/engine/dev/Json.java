package com.x176.engine.dev;

import java.util.ArrayList;
import java.util.List;

/**
 * 极简 JSON 写入器（只用标准库，不依赖 org.json）。
 *
 * <p>为什么不用 org.json：协议结构需要能在 PC 上单测（JVM 里没有 android.jar 的实现），
 * 而字段顺序、数值格式又要稳定可读。这里只实现「对象 / 数组 / 字符串 / 数字 / 布尔 / null」，
 * 足够覆盖 state / resp / probe 三种报文。
 *
 * <p>数值纪律：NaN / Infinity 一律写成 null —— 非法 JSON 会让 CLI 整行丢弃。
 */
public final class Json {

    private Json() {
    }

    public static final class Obj {
        private final StringBuilder sb = new StringBuilder(256);
        private boolean first = true;

        public Obj() {
            sb.append('{');
        }

        private void sep(String k) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(esc(k)).append("\":");
        }

        public Obj put(String k, String v) {
            sep(k);
            if (v == null) sb.append("null");
            else sb.append('"').append(esc(v)).append('"');
            return this;
        }

        public Obj put(String k, long v) {
            sep(k);
            sb.append(v);
            return this;
        }

        public Obj put(String k, int v) {
            return put(k, (long) v);
        }

        public Obj put(String k, boolean v) {
            sep(k);
            sb.append(v);
            return this;
        }

        public Obj put(String k, double v) {
            sep(k);
            sb.append(num(v));
            return this;
        }

        public Obj put(String k, Double v) {
            if (v == null) return nul(k);
            return put(k, v.doubleValue());
        }

        public Obj nul(String k) {
            sep(k);
            sb.append("null");
            return this;
        }

        public Obj put(String k, Obj v) {
            sep(k);
            sb.append(v == null ? "{}" : v.end());
            return this;
        }

        public Obj put(String k, Arr v) {
            sep(k);
            sb.append(v == null ? "[]" : v.end());
            return this;
        }

        /** 原样塞入已经序列化好的 JSON（delta / state / probe 复用）。 */
        public Obj raw(String k, String rawJson) {
            sep(k);
            sb.append(rawJson == null || rawJson.isEmpty() ? "{}" : rawJson);
            return this;
        }

        public boolean isEmpty() {
            return first;
        }

        public String end() {
            return sb.append('}').toString();
        }

        @Override
        public String toString() {
            return end();
        }
    }

    public static final class Arr {
        private final StringBuilder sb = new StringBuilder(128);
        private boolean first = true;

        public Arr() {
            sb.append('[');
        }

        private void sep() {
            if (!first) sb.append(',');
            first = false;
        }

        public Arr add(String v) {
            sep();
            if (v == null) sb.append("null");
            else sb.append('"').append(esc(v)).append('"');
            return this;
        }

        public Arr add(long v) {
            sep();
            sb.append(v);
            return this;
        }

        public Arr add(double v) {
            sep();
            sb.append(num(v));
            return this;
        }

        public Arr add(Obj v) {
            sep();
            sb.append(v == null ? "{}" : v.end());
            return this;
        }

        public Arr addAll(List<Long> xs) {
            for (Long x : xs) add(x);
            return this;
        }

        public boolean isEmpty() {
            return first;
        }

        public String end() {
            return sb.append(']').toString();
        }

        @Override
        public String toString() {
            return end();
        }
    }

    public static String num(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return "null";
        if (v == Math.rint(v) && Math.abs(v) < 1e15) {
            return String.format(java.util.Locale.US, "%.0f", v);
        }
        String s = Double.toString(v);
        // Double.toString 可能给 1.0E-4；JSON 合法，保留原样
        return s;
    }

    public static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(java.util.Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    /** 常用：字符串数组。 */
    public static Arr strings(List<String> xs) {
        Arr a = new Arr();
        if (xs != null) for (String x : xs) a.add(x);
        return a;
    }

    /** 常用：整数数组。 */
    public static Arr longs(List<Long> xs) {
        Arr a = new Arr();
        if (xs != null) for (Long x : xs) a.add(x == null ? 0L : x);
        return a;
    }

    /** 调试用：把若干行 JSON 拼成 JSONL。 */
    public static String lines(List<String> rows) {
        StringBuilder sb = new StringBuilder();
        for (String r : rows) sb.append(r).append('\n');
        return sb.toString();
    }

    /** 小工具：可变长列表。 */
    public static <T> List<T> list() {
        return new ArrayList<>();
    }
}
