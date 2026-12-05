package com.x176.engine.eel;

import java.util.ArrayList;
import java.util.List;

/**
 * 受管区块：V4 只重写标记之间的内容，标记外的用户手写代码一个字节都不动。
 *
 * <pre>
 * // >>> X176-V4 MANAGED BEGIN (schema=1)
 * ...节点 / 总线配置...
 * // <<< X176-V4 MANAGED END
 * </pre>
 */
public final class ManagedBlock {

    public static final String BEGIN = "// >>> X176-V4 MANAGED BEGIN (schema=1)";
    public static final String END = "// <<< X176-V4 MANAGED END";

    public static final class Range {
        public final int begin;
        public final int end;
        public final boolean found;

        Range(int begin, int end, boolean found) {
            this.begin = begin;
            this.end = end;
            this.found = found;
        }
    }

    private ManagedBlock() {
    }

    public static Range locate(String text) {
        String[] ls = text.split("\n", -1);
        int b = -1, e = -1;
        for (int i = 0; i < ls.length; i++) {
            String t = bare(ls[i]);
            if (b < 0 && t.contains("X176-V4 MANAGED BEGIN")) b = i;
            if (b >= 0 && t.contains("X176-V4 MANAGED END")) {
                e = i;
                break;
            }
        }
        return new Range(b, e, b >= 0 && e > b);
    }

    /** 没有标记时，把现有 node_begin..node_end 配置迁入受管区。 */
    public static String ensure(String text) {
        if (locate(text).found) return text;
        String eol = text.contains("\r\n") ? "\r\n" : "\n";
        String[] ls = text.split("\n", -1);
        List<String> lines = new ArrayList<>();
        for (String s : ls) lines.add(bare(s));

        int first = -1, last = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).trim().startsWith("node_begin(")) {
                first = i;
                break;
            }
        }
        for (int i = lines.size() - 1; i >= 0; i--) {
            if (lines.get(i).trim().startsWith("node_end(")) {
                last = i;
                break;
            }
        }

        if (first >= 0 && last > first) {
            lines.add(first, BEGIN);
            lines.add(last + 2, END);
        } else {
            // 没有节点块：插到 rebuild_active_list 之前，或文件末尾
            int at = -1;
            for (int i = 0; i < lines.size(); i++) {
                if (lines.get(i).trim().startsWith("rebuild_active_list(")) {
                    at = i;
                    break;
                }
            }
            if (at < 0) at = lines.size();
            lines.add(at, END);
            lines.add(at, "// V4 受管区：暂无配置");
            lines.add(at, BEGIN);
        }
        return join(lines, eol);
    }

    /** 用 config 替换标记之间的内容；标记本身保留。 */
    public static String replace(String text, String config) {
        Range r = locate(text);
        if (!r.found) {
            text = ensure(text);
            r = locate(text);
            if (!r.found) return text;
        }
        String eol = text.contains("\r\n") ? "\r\n" : "\n";
        String[] ls = text.split("\n", -1);
        List<String> out = new ArrayList<>();
        for (int i = 0; i <= r.begin; i++) out.add(bare(ls[i]));
        for (String s : (config == null ? "" : config).split("\n", -1)) {
            String t = bare(s);
            if (!t.trim().isEmpty()) out.add(t);
        }
        for (int i = r.end; i < ls.length; i++) out.add(bare(ls[i]));
        return join(out, eol);
    }

    /** 标记之间的文本（不含标记行），供 UI 展示与 diff。 */
    public static String content(String text) {
        Range r = locate(text);
        if (!r.found) return "";
        String[] ls = text.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = r.begin + 1; i < r.end; i++) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(bare(ls[i]));
        }
        return sb.toString();
    }

    private static String join(List<String> lines, String eol) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) sb.append(eol);
            sb.append(lines.get(i));
        }
        return sb.toString();
    }

    private static String bare(String line) {
        int n = line.length();
        return (n > 0 && line.charAt(n - 1) == '\r') ? line.substring(0, n - 1) : line;
    }
}
