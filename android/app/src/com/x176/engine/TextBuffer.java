package com.x176.engine;

/**
 * 编辑器文本模型：可变 char 缓冲 + 增量行索引。
 *
 * <p>为什么不用 {@code StringBuilder} + {@code split("\n")}：20 万字符 / 1 万行的脚本，
 * 每敲一个字都全量重扫、重建行表，输入延迟会直接顶到十几毫秒以上；行号、可视区、
 * 光标换算又都要频繁查表。这里把「行首偏移表」维护成增量结构，编辑一次的代价只与改动区相关。
 *
 * <p>约定：
 * <ul>
 *   <li>只认 {@code '\n'} 为换行（EEL 脚本与本项目的写回路径都是 \n）；{@code '\r'} 当普通字符。</li>
 *   <li>{@code lineStarts[0] == 0} 恒成立；末尾是 {@code '\n'} 时会有一个空的最后一行，
 *       与 {@code split("\n", -1)} 的语义一致。</li>
 *   <li>偏移/行号越界一律抛 {@link IndexOutOfBoundsException}，不静默截断
 *       （编辑器里静默截断会变成"删了别的行"这种最难查的 bug）。</li>
 * </ul>
 *
 * <p>本类是纯 Java（不依赖 Android），因此 {@code tools/test} 的 PC 侧可以直接 fuzz 它。
 */
final class TextBuffer {

    private char[] buf;
    private int len;

    /** lineStarts[i] = 第 i 行（0 基）的第一个字符偏移；有效长度 == {@link #lines}。 */
    private int[] starts;
    private int lines;

    /**
     * 一次编辑的影响摘要（编辑后的坐标系）：
     * 受影响行区间 [firstLine, lastLine]、行数变化 lineDelta、撤销/重做后的光标位置 caret。
     * CodeView 据此只重排受影响行的宽度缓存，不做全文重测。
     */
    static final class EditInfo {
        int firstLine;
        int lastLine;
        int lineDelta;
        int caret;
    }

    /** 一次编辑的逆操作记录：把 [start, start+removed.length) 换回 inserted 即撤销。 */
    private static final class Op {
        int start;
        String removed;
        String inserted;
    }

    /** 撤销栈深度上限；超出丢最旧（ArrayDeque 头进尾出）。 */
    private static final int MAX_OPS = 600;
    /** 日志记录的字符总量上限：防止一次 30 万字符粘贴 × 几百次把内存吃穿。 */
    private static final int MAX_RECORD_CHARS = 2_000_000;
    /** 相邻同类编辑在这个窗口内合并成一步（连续打字 = 一次撤销）。 */
    private static final long COALESCE_MS = 450;

    private final java.util.ArrayDeque<Op> undoStack = new java.util.ArrayDeque<>();
    private final java.util.ArrayDeque<Op> redoStack = new java.util.ArrayDeque<>();
    private long recordedChars;
    private long lastEditMs;
    private long revision;

    TextBuffer(String s) {
        int n = s == null ? 0 : s.length();
        buf = new char[Math.max(32, n + 32)];
        len = n;
        if (n > 0) s.getChars(0, n, buf, 0);
        starts = new int[Math.max(32, 1)];
        lines = 1;
        starts[0] = 0;
        for (int i = 0; i < len; i++) {
            if (buf[i] == '\n') appendLineStart(i + 1);
        }
    }

    // ==================================================================
    //  基本查询
    // ==================================================================

    int length() {
        return len;
    }

    int lineCount() {
        return lines;
    }

    char charAt(int offset) {
        checkOffset(offset, len);
        return buf[offset];
    }

    /** 第 line 行的首个字符偏移。 */
    int lineStart(int line) {
        checkOffset(line, lines - 1);
        return starts[line];
    }

    /** 第 line 行的结束偏移（不含 '\n'；最后一行则为 {@link #length()}）。 */
    int lineEnd(int line) {
        checkOffset(line, lines - 1);
        return line + 1 < lines ? starts[line + 1] - 1 : len;
    }

    /** 偏移落在哪一行（二分）。offset == length() 时返回最后一行。 */
    int lineOf(int offset) {
        if (offset < 0 || offset > len) {
            throw new IndexOutOfBoundsException("offset " + offset + " / len " + len);
        }
        int lo = 0, hi = lines - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (starts[mid] <= offset) lo = mid;
            else hi = mid - 1;
        }
        return lo;
    }

    String lineText(int line) {
        return substring(lineStart(line), lineEnd(line));
    }

    /** 词字符：标识符组成（字母/数字/下划线）。双击选词与 Ctrl+←/→ 词移动共用。 */
    static boolean isWord(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    /**
     * offset 所在（或紧贴其左侧）的词区间 {@code [start, end)}；
     * 落在非词字符且左侧也非词时返回 {@code [offset, offset)}（空区间 = 不选）。
     *
     * <p>锚定规则：双击点往往落在词尾（下一个字符是非词），此时向左锚一格，
     * 保证「点词的最后一笔」也能选中整个词。CJK 字符按 {@link Character#isLetterOrDigit}
     * 计为词字符，双击中文注释会选中连续的中文段。
     */
    int[] wordRange(int offset) {
        if (offset < 0 || offset > len) {
            throw new IndexOutOfBoundsException("offset " + offset + " / len " + len);
        }
        int i = offset;
        if (i >= len || !isWord(buf[i])) {
            if (i > 0 && isWord(buf[i - 1])) i--;
            else return new int[]{offset, offset};
        }
        int s = i;
        while (s > 0 && isWord(buf[s - 1])) s--;
        int e = i + 1;
        while (e < len && isWord(buf[e])) e++;
        return new int[]{s, e};
    }

    String substring(int start, int end) {
        checkRange(start, end);
        return new String(buf, start, end - start);
    }

    @Override
    public String toString() {
        return new String(buf, 0, len);
    }

    /**
     * 渲染层零分配读取：直接返回底层数组。
     *
     * <p><b>长度可能大于 {@link #length()}，且编辑后会失效</b>，只能配合
     * {@link #lineStart(int)} / {@link #lineEnd(int)} 给出的区间即时使用，不要缓存。
     */
    char[] raw() {
        return buf;
    }

    // ==================================================================
    //  查找（纯函数，PC 可测；CodeView 的搜索栏/高亮都走这里）
    // ==================================================================

    private static boolean charEq(char a, char b, boolean cs) {
        return a == b || (!cs && Character.toLowerCase(a) == Character.toLowerCase(b));
    }

    /** [start, start+s.length()) 是否与 s 一致（替换前校验当前选区是不是命中项）。 */
    boolean regionMatches(int start, String s, boolean caseSensitive) {
        if (start < 0 || start + s.length() > len) return false;
        for (int j = 0; j < s.length(); j++) {
            if (!charEq(buf[start + j], s.charAt(j), caseSensitive)) return false;
        }
        return true;
    }

    /**
     * 从 from 起第一个完整落在 [from, to) 内的命中起点；无命中返回 -1。
     *
     * <p>朴素扫描 + 首字符快速跳过：EEL 脚本 ≤ 30 万字符，needle 通常几个字符，
     * 单次全文扫描在毫秒级；高亮按可视行调用（to = 行尾），成本与可视区相关而非全文。
     * 搜索跨行（needle 含 {@code '\n'}）天然支持 —— 缓冲区就是扁平 char 数组。
     */
    int indexOf(String needle, int from, int to, boolean caseSensitive) {
        int n = needle == null ? 0 : needle.length();
        if (n == 0) return -1;
        int hi = Math.min(to, len);
        char c0 = needle.charAt(0);
        for (int i = Math.max(0, from); i + n <= hi; i++) {
            if (!charEq(buf[i], c0, caseSensitive)) continue;
            int j = 1;
            while (j < n && charEq(buf[i + j], needle.charAt(j), caseSensitive)) j++;
            if (j == n) return i;
        }
        return -1;
    }

    /** 同上，右边界为文本末尾。 */
    int indexOf(String needle, int from, boolean caseSensitive) {
        return indexOf(needle, from, len, caseSensitive);
    }

    /** 起点 ≤ before 的最后一个命中；无命中返回 -1（findPrev 用）。 */
    int lastIndexOf(String needle, int before, boolean caseSensitive) {
        int n = needle == null ? 0 : needle.length();
        if (n == 0) return -1;
        char c0 = needle.charAt(0);
        for (int i = Math.min(before, len - n); i >= 0; i--) {
            if (!charEq(buf[i], c0, caseSensitive)) continue;
            int j = 1;
            while (j < n && charEq(buf[i + j], needle.charAt(j), caseSensitive)) j++;
            if (j == n) return i;
        }
        return -1;
    }

    /** 命中总数，数到 cap 即停（10 万处 "a" 不该为了显示计数卡住 UI）。 */
    int countMatches(String needle, boolean caseSensitive, int cap) {
        int n = needle == null ? 0 : needle.length();
        if (n == 0) return 0;
        int c = 0;
        for (int at = 0; at >= 0 && at < len; ) {
            at = indexOf(needle, at, caseSensitive);
            if (at < 0) break;
            if (++c >= cap) break;
            at += n;                      // 不重叠计数
        }
        return c;
    }

    // ==================================================================
    //  编辑
    // ==================================================================

    EditInfo insert(int offset, CharSequence text) {
        return replace(offset, offset, text);
    }

    EditInfo delete(int start, int end) {
        return replace(start, end, "");
    }

    /**
     * 把 [start, end) 替换成 text，并记入撤销日志。
     *
     * @return 受影响行区间与行数变化（编辑后坐标），供渲染层做增量重排
     */
    EditInfo replace(int start, int end, CharSequence text) {
        checkRange(start, end);
        String removed = end > start ? new String(buf, start, end - start) : "";
        String inserted = text == null || text.length() == 0
                ? "" : (text instanceof String ? (String) text : text.toString());
        EditInfo info = applyRaw(start, end, inserted);
        record(start, removed, inserted);
        return info;
    }

    /** 真正的替换 + 行表增量维护；不记日志（撤销/重做走这条路回放）。 */
    private EditInfo applyRaw(int start, int end, CharSequence text) {
        int insLen = text == null ? 0 : text.length();
        int removed = end - start;
        int delta = insLen - removed;
        int oldLines = lines;

        int firstLine = lineOf(start);
        int lastOldLine = lineOf(end);                     // end 所在行（含）
        // 受影响区在「编辑后」的右边界：受影响区之后的第一行行首（或文本末尾）
        int tailOldStart = lastOldLine + 1 < lines ? starts[lastOldLine + 1] : len;
        int tailNewStart = tailOldStart + delta;
        int tailLines = lines - 1 - lastOldLine;           // 受影响区之后的行起点个数

        ensureCapacity(len + delta);

        // 1) 搬字符
        System.arraycopy(buf, end, buf, start + insLen, len - end);
        if (insLen > 0) {
            for (int i = 0; i < insLen; i++) buf[start + i] = text.charAt(i);
        }
        len += delta;

        // 2) 扫描受影响区里的换行。
        //    有尾部时，[tailNewStart-1] 那个 '\n' 正是"尾部第一行"的换行，行起点就是 tailNewStart，
        //    已经由尾部整体平移得到 —— 必须排除，否则会多出一行（经典 off-by-one）。
        int limit = tailLines > 0 ? tailNewStart - 1 : tailNewStart;
        int inner = 0;
        for (int i = starts[firstLine]; i < limit; i++) {
            if (buf[i] == '\n') inner++;
        }
        int newLines = firstLine + 1 + inner + tailLines;
        ensureStarts(newLines);

        // 3) 尾部行起点先搬走（memmove，允许重叠），再整体平移
        if (tailLines > 0) {
            System.arraycopy(starts, lastOldLine + 1, starts, firstLine + 1 + inner, tailLines);
            for (int i = firstLine + 1 + inner; i < newLines; i++) starts[i] += delta;
        }

        // 4) 填受影响区内部的行起点
        int w = firstLine + 1;
        for (int i = starts[firstLine]; i < limit; i++) {
            if (buf[i] == '\n') starts[w++] = i + 1;
        }
        lines = newLines;

        EditInfo info = new EditInfo();
        info.firstLine = firstLine;
        info.lastLine = firstLine + inner;   // 含被编辑行本身与其后新拆出的行
        info.lineDelta = newLines - oldLines;
        info.caret = start + insLen;
        return info;
    }

    /**
     * 应用编辑但不记日志（输入法组词候选刷新用）：一次完整组词在提交时由
     * {@link #recordExternal} 记成一步，候选的每次重绘不进历史。
     */
    EditInfo replaceNoRecord(int start, int end, CharSequence text) {
        checkRange(start, end);
        return applyRaw(start, end, text == null ? "" : text);
    }

    /** 手工注入一条完整操作（组词提交）：永远单独成一步，不参与合并。 */
    void recordExternal(int start, String removed, String inserted) {
        revision++;
        redoStack.clear();
        lastEditMs = 0;
        Op op = new Op();
        op.start = start;
        op.removed = removed;
        op.inserted = inserted;
        undoStack.addFirst(op);
        recordedChars += removed.length() + inserted.length();
        trim();
    }

    // ==================================================================
    //  撤销 / 重做
    // ==================================================================

    boolean canUndo() {
        return !undoStack.isEmpty();
    }

    boolean canRedo() {
        return !redoStack.isEmpty();
    }

    /** 测试与状态面板用：当前栈深。 */
    int undoDepth() {
        return undoStack.size();
    }

    int redoDepth() {
        return redoStack.size();
    }

    /**
     * 每次文本变化（含撤销/重做）都会递增。
     * 保存按钮的脏状态判定用「revision != 载入时的 revision」，不用全文比对。
     */
    long revision() {
        return revision;
    }

    /** 载入新文件时调用：清空历史（跨文件的撤销没有意义，还会让行表回放越界）。 */
    void clearHistory() {
        undoStack.clear();
        redoStack.clear();
        recordedChars = 0;
        lastEditMs = 0;
    }

    /** @return 撤销结果（caret = 撤销点），无可撤销时返回 null */
    EditInfo undo() {
        Op op = undoStack.pollFirst();
        if (op == null) return null;
        // 原编辑把 [start, start+removed) 换成了 inserted；撤销 = 把 inserted 换回 removed
        EditInfo info = applyRaw(op.start, op.start + op.inserted.length(), op.removed);
        info.caret = op.start;
        redoStack.addFirst(op);
        revision++;
        lastEditMs = 0;      // 撤销打断合并链：下一次编辑必须开新 op
        return info;
    }

    /** @return 重做结果（caret = 重做后光标），无可重做时返回 null */
    EditInfo redo() {
        Op op = redoStack.pollFirst();
        if (op == null) return null;
        // 重做 = 原编辑再来一遍：把 [start, start+removed) 换成 inserted
        EditInfo info = applyRaw(op.start, op.start + op.removed.length(), op.inserted);
        info.caret = op.start + op.inserted.length();
        undoStack.addFirst(op);
        revision++;
        lastEditMs = 0;
        return info;
    }

    /**
     * 记一次编辑。合并规则（都要求 450 ms 窗口内）：
     * <ul>
     *   <li>连续打字：纯插入且首尾相接 → 追加进上一个 op；</li>
     *   <li>连续退格：纯删除且新删除段紧贴旧段左侧 → 向前扩展；</li>
     *   <li>任何一侧含 {@code '\n'} 都不合并 —— 回车天然是编辑边界。</li>
     * </ul>
     */
    private void record(int start, String removed, String inserted) {
        long now = System.currentTimeMillis();
        boolean inWindow = now - lastEditMs <= COALESCE_MS;
        lastEditMs = now;
        revision++;
        redoStack.clear();

        Op prev = undoStack.peekFirst();
        if (inWindow && prev != null && mergedInto(prev, start, removed, inserted)) {
            recordedChars += removed.length() + inserted.length();
            trim();
            return;
        }
        Op op = new Op();
        op.start = start;
        op.removed = removed;
        op.inserted = inserted;
        undoStack.addFirst(op);
        recordedChars += removed.length() + inserted.length();
        trim();
    }

    /** 就地合并；返回 false 表示不满足合并条件。 */
    private static boolean mergedInto(Op prev, int start, String removed, String inserted) {
        // 打字延续
        if (prev.removed.isEmpty() && removed.isEmpty()
                && prev.start + prev.inserted.length() == start
                && prev.inserted.indexOf('\n') < 0 && inserted.indexOf('\n') < 0) {
            prev.inserted = prev.inserted + inserted;
            return true;
        }
        // 退格延续：新删掉的段正好贴在旧段左边
        if (prev.inserted.isEmpty() && inserted.isEmpty()
                && start + removed.length() == prev.start
                && prev.removed.indexOf('\n') < 0 && removed.indexOf('\n') < 0) {
            prev.removed = removed + prev.removed;
            prev.start = start;
            return true;
        }
        return false;
    }

    private void trim() {
        while (undoStack.size() > MAX_OPS) {
            Op old = undoStack.pollLast();
            recordedChars -= old.removed.length() + old.inserted.length();
        }
        while (recordedChars > MAX_RECORD_CHARS && undoStack.size() > 1) {
            Op old = undoStack.pollLast();
            recordedChars -= old.removed.length() + old.inserted.length();
        }
    }

    // ==================================================================
    //  内部
    // ==================================================================

    private void appendLineStart(int at) {
        ensureStarts(lines + 1);
        starts[lines++] = at;
    }

    private void ensureCapacity(int need) {
        if (need <= buf.length) return;
        int cap = buf.length;
        while (cap < need) cap = cap + (cap >> 1) + 16;      // 1.5x 增长
        char[] nb = new char[cap];
        System.arraycopy(buf, 0, nb, 0, len);
        buf = nb;
    }

    private void ensureStarts(int need) {
        if (need <= starts.length) return;
        int cap = starts.length;
        while (cap < need) cap = cap + (cap >> 1) + 16;
        int[] ns = new int[cap];
        System.arraycopy(starts, 0, ns, 0, lines);
        starts = ns;
    }

    private void checkRange(int start, int end) {
        if (start < 0 || end < start || end > len) {
            throw new IndexOutOfBoundsException("[" + start + "," + end + ") / len " + len);
        }
    }

    private static void checkOffset(int v, int max) {
        if (v < 0 || v > max) throw new IndexOutOfBoundsException(v + " / " + max);
    }
}
