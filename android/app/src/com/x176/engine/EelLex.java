package com.x176.engine;

/**
 * EEL2 行级语法分词器：纯 Java（PC 可测）、零分配（输出数组由调用方复用）、无回溯无正则。
 *
 * <p>与 CodeView 的虚拟化约束同源 —— 高亮**绝不允许吃掉一帧**：
 * <ul>
 *   <li>行级状态机：唯一的跨行状态是「是否在块注释内」，由调用方逐行推进；</li>
 *   <li>行长上限 {@link #MAX_LINE}：超出部分整体按 PLAIN 输出（病态长行成本恒定）；</li>
 *   <li>token 数上限 {@link #MAX_TOKENS}：满额后剩余内容合并为一个 PLAIN，不再细分。</li>
 * </ul>
 *
 * <p>覆盖范围（有意收敛）：{@code //} 与块注释、双引号字符串（行内闭合）、
 * 行首 {@code @} 段标记（@init/@sample/@slider…）、数字（十进制/十六进制）、EEL2 控制字。
 * 内置函数表（sin/max/…几百个）不做 —— 收益低且会把每行 token 数推高一个量级。
 */
final class EelLex {

    static final int PLAIN = 0, COMMENT = 1, STRING = 2, NUMBER = 3, KEYWORD = 4, SECTION = 5;
    static final int MAX_LINE = 4096;
    static final int MAX_TOKENS = 256;

    private EelLex() {
    }

    /**
     * 对 [start, end) 一行分词，token 连续铺满整行（无空洞）。
     *
     * @param inBlock 行首是否处于块注释内
     * @param out     out[0] = 行尾是否仍在块注释内（1/0）
     * @return token 数；kinds/froms/tos 由调用方复用（长度需 ≥ MAX_TOKENS + 1）
     */
    static int tokenize(char[] raw, int start, int end, boolean inBlock, int[] out,
                        int[] kinds, int[] froms, int[] tos) {
        int limit = Math.min(end, start + MAX_LINE);
        int n = 0, i = start;
        out[0] = 0;

        if (inBlock) {
            int close = indexOfSeq(raw, i, limit, "*/");
            int to = close < 0 ? limit : close + 2;
            n = emit(kinds, froms, tos, n, COMMENT, i, to);
            i = to;
            if (close < 0) {
                out[0] = 1;
                return n;
            }
        }

        while (i < limit) {
            if (n >= MAX_TOKENS) {
                return emit(kinds, froms, tos, n, PLAIN, i, limit);
            }
            char c = raw[i];
            if (c == '/' && i + 1 < limit && raw[i + 1] == '/') {
                return emit(kinds, froms, tos, n, COMMENT, i, limit);
            }
            if (c == '/' && i + 1 < limit && raw[i + 1] == '*') {
                int close = indexOfSeq(raw, i + 2, limit, "*/");
                int to = close < 0 ? limit : close + 2;
                n = emit(kinds, froms, tos, n, COMMENT, i, to);
                i = to;
                if (close < 0) {
                    out[0] = 1;
                    return n;
                }
                continue;
            }
            if (c == '"') {
                int q = i + 1;
                while (q < limit && raw[q] != '"') q++;
                int to = q < limit ? q + 1 : q;    // 未闭合也整体算串，行尾自然断
                n = emit(kinds, froms, tos, n, STRING, i, to);
                i = to;
                continue;
            }
            if (c == '@' && atLineLead(raw, start, i)) {
                int q = i + 1;
                while (q < limit && !isSpace(raw[q])) q++;
                n = emit(kinds, froms, tos, n, SECTION, i, q);
                i = q;
                continue;
            }
            if (isDigit(c)) {
                int q = i + 1;
                while (q < limit && isNumChar(raw[q])) q++;
                n = emit(kinds, froms, tos, n, NUMBER, i, q);
                i = q;
                continue;
            }
            if (TextBuffer.isWord(c)) {
                int q = i + 1;
                while (q < limit && TextBuffer.isWord(raw[q])) q++;
                n = emit(kinds, froms, tos, n, isKeyword(raw, i, q) ? KEYWORD : PLAIN, i, q);
                i = q;
                continue;
            }
            // 普通标点/运算符：连续合并成一个 PLAIN（'/'、'"'、'@'、词字符都断段）
            int q = i + 1;
            while (q < limit && !TextBuffer.isWord(raw[q]) && raw[q] != '"'
                    && raw[q] != '/' && raw[q] != '@') q++;
            n = emit(kinds, froms, tos, n, PLAIN, i, q);
            i = q;
        }
        if (n == 0) n = emit(kinds, froms, tos, 0, PLAIN, start, limit);
        return n;
    }

    /**
     * 廉价块注释状态推进（不做完整分词）：CodeView 维护逐行状态表时调用。
     * 字符串里的 {@code /*}、{@code //} 不算注释起点。
     */
    static boolean blockEnd(char[] raw, int start, int end, boolean inBlock) {
        int lim = Math.min(end, start + MAX_LINE);
        int i = start;
        if (inBlock) {
            // 已在块注释内：先找 */，找不到整行仍是注释
            int close = indexOfSeq(raw, i, lim, "*/");
            if (close < 0) return true;
            i = close + 2;
        }
        boolean inStr = false;
        while (i < lim) {
            char c = raw[i];
            if (inStr) {
                if (c == '"') inStr = false;
                i++;
                continue;
            }
            if (c == '"') {
                inStr = true;
                i++;
                continue;
            }
            if (c == '/' && i + 1 < lim) {
                if (raw[i + 1] == '/') return false;      // 行注释：行尾无状态变化
                if (raw[i + 1] == '*') {
                    int close = indexOfSeq(raw, i + 2, lim, "*/");
                    if (close < 0) return true;
                    i = close + 2;
                    continue;
                }
            }
            i++;
        }
        return false;
    }

    // ==================================================================
    //  内部
    // ==================================================================

    private static int emit(int[] kinds, int[] froms, int[] tos, int n, int kind, int f, int t) {
        if (t <= f) return n;
        kinds[n] = kind;
        froms[n] = f;
        tos[n] = t;
        return n + 1;
    }

    /** @ 只有出现在行首（前导仅空白）才算段标记；行中的 @ 是普通字符。 */
    private static boolean atLineLead(char[] raw, int start, int i) {
        for (int k = start; k < i; k++) {
            if (!isSpace(raw[k])) return false;
        }
        return true;
    }

    private static boolean isSpace(char c) {
        return c == ' ' || c == '\t';
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    /** 数字延续：十六进制/科学计数法的组成字符（宁多勿少，多吞一个字母无害）。 */
    private static boolean isNumChar(char c) {
        return isDigit(c)
                || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')
                || c == 'x' || c == 'X' || c == '.' || c == 'e' || c == 'E';
    }

    private static boolean isKeyword(char[] r, int s, int e) {
        return eq(r, s, e, "if") || eq(r, s, e, "then") || eq(r, s, e, "else")
                || eq(r, s, e, "while") || eq(r, s, e, "loop") || eq(r, s, e, "function")
                || eq(r, s, e, "local") || eq(r, s, e, "import") || eq(r, s, e, "importC")
                || eq(r, s, e, "asm") || eq(r, s, e, "in");
    }

    private static boolean eq(char[] r, int s, int e, String w) {
        if (e - s != w.length()) return false;
        for (int i = 0; i < w.length(); i++) {
            if (r[s + i] != w.charAt(i)) return false;
        }
        return true;
    }

    private static int indexOfSeq(char[] r, int from, int to, String seq) {
        int n = seq.length();
        for (int i = from; i + n <= to; i++) {
            int j = 0;
            while (j < n && r[i + j] == seq.charAt(j)) j++;
            if (j == n) return i;
        }
        return -1;
    }
}
