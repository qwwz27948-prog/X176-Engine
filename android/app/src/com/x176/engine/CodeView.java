package com.x176.engine;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.text.InputType;
import android.util.AttributeSet;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.Scroller;

/**
 * 虚拟化代码编辑器：只绘制可视行，只绘制长行的可视段。
 *
 * <p>为什么不用 {@code EditText}：原生 EditText 会为整篇文本构建 StaticLayout，
 * 20 万字符的脚本一打开就是数百毫秒到数秒，且每次改字都可能触发全文重排。
 * 这里把「排版」换成「行号 × 固定行高」的算术，滚动只是换起点，不重排。
 *
 * <p>v2 范围（编辑器升级 R1–R5）：撤销/重做 + 硬键盘导航、剪贴板与多点选择、
 * 查找/替换（可视行高亮）、选区手柄与细滚动条、EEL2 语法高亮（可关）。
 * 软折行仍未做 —— 它要重写整套「逻辑行 ↔ 视觉行」坐标映射（选区/手柄/高亮/光标全受影响），
 * 必须配真机回归再上，不做无验证的大改。
 *
 * <p>距离约束：本类不持有 Dialog/Activity 引用，回调用 {@link Listener}。
 */
public final class CodeView extends View {

    /** 光标/选区变化的通知（给外面的行号列显示用）。 */
    interface Listener {
        void onCursor(int line, int col, int lines, int chars);

        /** 撤销/重做栈可用性变化（底部按钮置灰/点亮）。 */
        default void onHistory(boolean canUndo, boolean canRedo) {
        }

        /** 选区变化：chars = 选中字符数（0 = 无选区），lines = 跨越行数。选区操作条与统计用。 */
        default void onSelection(int chars, int lines) {
        }

        /** 搜索状态：idx = 当前是第几处命中（1 基；0 = 无命中，-1 = 搜索关闭），count = 总命中（封顶 5000）。 */
        default void onSearch(int idx, int count) {
        }
    }

    private static final float PAD_DP = 12f;
    private static final float GUTTER_GAP_DP = 10f;
    private static final long BLINK_MS = 500;
    private static final long LONG_PRESS_MS = 420;
    /** 超过这个字符数的行才走"按测量跳过前缀"的退化路径（正常脚本行远小于此）。 */
    private static final int LONG_LINE_CHARS = 4096;
    /** 退化路径下每帧最多绘制的字符数。 */
    private static final int LONG_LINE_DRAW_CHARS = 2048;
    /**
     * 单次宽度测量的字符上限。
     *
     * <p>r16 卡死的根因：给每一行都做一次全文 `measureText`，10k 行就是 10k 次塑形；
     * 遇到几万字符的长行，单次就要秒级。所有宽度计算必须**有界**。
     */
    private static final int MEASURE_CAP = 512;
    /** 二分定位的字符上限，超过就按平均字宽估算。 */
    private static final int BISECT_CAP = 8192;
    /** 屏宽自适应目标：一屏希望看到的列数（代码编辑器看列数比看字号更有意义）。 */
    private static final int TARGET_COLS = 52;

    private TextBuffer buf = new TextBuffer("");
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gutterPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint curLinePaint = new Paint();
    private final Paint selPaint = new Paint();
    private final Paint matchPaint = new Paint();
    private final Paint caretPaint = new Paint();
    private final Paint handlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint kwPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint numPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cmtPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint secPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** 语法高亮开关（底栏「高亮」按钮，持久化在 prefs）。 */
    private boolean highlight = true;
    /** 逐行块注释状态表：hlState[l] = 第 l+1 行行首是否在块注释内。增量推进，编辑只回退到受影响行。 */
    private byte[] hlState = new byte[0];
    private int hlStateValid;
    /** 分词输出数组（复用零分配）。 */
    private final int[] tkKind = new int[EelLex.MAX_TOKENS + 1];
    private final int[] tkFrom = new int[EelLex.MAX_TOKENS + 1];
    private final int[] tkTo = new int[EelLex.MAX_TOKENS + 1];
    private final int[] tkOut = new int[1];
    /** 手柄视觉半径与触控吸附半径（触控必须远大于视觉，手指不精确）。 */
    private float handleR, handleTouchR, barW, minBar;

    private float textSizePx;
    private float charW = 10f;
    private float lineH = 20f;
    private float padPx;
    private float gutterGapPx;
    private float ascent;

    /** 选区 [selStart, selEnd)；两者相等即只有光标（光标在 selEnd）。 */
    private int selStart;
    private int selEnd;

    /**
     * 搜索状态：query 为空 = 关闭。命中不缓存 —— 高亮只扫可视行、导航扫全文，
     * 都是与文本规模线性但常数极小的成本；缓存反而要在每次编辑后失效重算。
     */
    private String query = "";
    private boolean caseSensitive;
    private int matchCount;

    private int scrollX;
    private int scrollY;
    /**
     * 每行实测宽度缓存（lineWCount 个有效）。
     *
     * <p>为什么缓存：横向滚动范围必须按最长行的**实测**宽度算（CJK 比等宽 ASCII 宽），
     * 但全文重测一次是百毫秒级；缓存后编辑只重测受影响行，max 重扫只是 float 遍历。
     * 旧实现 maxLineW 只增不减，删掉超长行后横向滚动范围虚大 —— 一并修掉。
     */
    private float[] lineW = new float[0];
    private int lineWCount;
    private float maxLineW;
    private int maxLineIdx;
    /**
     * colAtX 的逐字累计宽度缓存（同一行反复查询直接二分）。
     *
     * <p>拖选/点按定位每帧都要「x → 列」，旧实现每次从头逐字 measureText；
     * 一次拖选几十个 MOVE 事件 × 每事件 512 次塑形，白白吃掉一帧。
     * 以 (line, lineStart, lineLen) 三元组为键，编辑后在 afterEdit 里整体作废。
     */
    private int cwLine = -1, cwStart = -1, cwLen = -1, cwN;
    private float[] cwAcc = new float[0];
    /** 上下键的"理想列"：跨短行往返时不丢列位；其他移动方式重置为 -1。 */
    private int preferCol = -1;
    private int gutterW;
    private float gutterDigitW;

    private Listener listener;
    private boolean showLineNumbers = true;
    private Scroller scroller;

    private float downX, downY;
    private int downScrollX, downScrollY;
    private boolean dragging;
    private boolean selecting;
    private int selAnchor;
    private int touchSlop;
    private android.view.VelocityTracker vt;
    /** 双击选词 / 三击选行：系统双按窗口 + 上一次点按的位置与计数。 */
    private int doubleTapMs;
    private float lastTapX, lastTapY;
    private long lastTapUpMs;
    private int tapCount;
    /** 选区手柄拖拽：0 = 无；1 = 拖选区头；2 = 拖选区尾。 */
    private int handleDrag;

    private boolean blinkOn = true;
    private final Runnable blinker = new Runnable() {
        @Override
        public void run() {
            blinkOn = !blinkOn;
            postInvalidateOnAnimation();
            postDelayed(this, BLINK_MS);
        }
    };

    public CodeView(Context c) {
        this(c, null);
    }

    public CodeView(Context c, AttributeSet a) {
        super(c, a);
        textSizePx = Themes.dp(c, 12.5f);
        padPx = Themes.dp(c, PAD_DP);
        gutterGapPx = Themes.dp(c, GUTTER_GAP_DP);
        touchSlop = android.view.ViewConfiguration.get(c).getScaledTouchSlop();
        doubleTapMs = android.view.ViewConfiguration.get(c).getDoubleTapTimeout();
        scroller = new Scroller(c);
        setFocusable(true);
        setFocusableInTouchMode(true);

        textPaint.setTypeface(Typeface.MONOSPACE);
        gutterPaint.setTypeface(Typeface.MONOSPACE);
        gutterPaint.setColor(Themes.color(c, R.attr.x_text));
        gutterPaint.setAlpha(90);
        applyTextSize(textSizePx);

        textPaint.setColor(Themes.color(c, R.attr.x_text));

        curLinePaint.setColor(Themes.color(c, R.attr.x_card_edge));
        curLinePaint.setAlpha(40);

        selPaint.setColor(Themes.color(c, R.attr.x_accent));
        selPaint.setAlpha(56);

        matchPaint.setColor(Themes.color(c, R.attr.x_accent));
        matchPaint.setAlpha(42);

        handlePaint.setColor(Themes.color(c, R.attr.x_accent));
        barPaint.setColor(Themes.color(c, R.attr.x_text));
        barPaint.setAlpha(52);
        kwPaint.setColor(Themes.color(c, R.attr.x_accent));
        numPaint.setColor(Themes.color(c, R.attr.x_accent_2));
        strPaint.setColor(Themes.color(c, R.attr.x_glow_gold));
        cmtPaint.setColor(Themes.color(c, R.attr.x_text_3));
        secPaint.setColor(Themes.color(c, R.attr.x_glow_purple));
        handleR = Themes.dp(c, 3.5f);
        handleTouchR = Themes.dp(c, 14f);
        barW = Themes.dp(c, 3f);
        minBar = Themes.dp(c, 24f);

        caretPaint.setColor(Themes.color(c, R.attr.x_accent));

        measureGutter();
    }

    /**
     * 应用字号并重算排版度量。
     *
     * <p>行高与字宽都从 {@code FontMetrics} / {@code measureText} 现算，不写死比例 ——
     * 等宽字体在不同 ROM 上的 advance 并不一致。
     */
    private void applyTextSize(float px) {
        textSizePx = px;
        textPaint.setTextSize(px);
        gutterPaint.setTextSize(px * .86f);
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        ascent = fm.ascent;
        lineH = (fm.descent - fm.ascent) * 1.32f;
        charW = textPaint.measureText("M");
        cwLine = -1;   // 字号变了，逐字累计宽度缓存作废
        kwPaint.setTypeface(Typeface.MONOSPACE);
        numPaint.setTypeface(Typeface.MONOSPACE);
        strPaint.setTypeface(Typeface.MONOSPACE);
        cmtPaint.setTypeface(Typeface.MONOSPACE);
        secPaint.setTypeface(Typeface.MONOSPACE);
        kwPaint.setTextSize(px);
        numPaint.setTextSize(px);
        strPaint.setTextSize(px);
        cmtPaint.setTextSize(px);
        secPaint.setTextSize(px);
    }

    /**
     * 屏宽自适应：按「目标列数」反推字号，并夹在 [10.5sp, 15sp]。
     *
     * <p>代码编辑器的可用性主要由**一屏能看到多少列**决定，而不是由固定的 sp 决定。
     * 比例用当前实测的 {@code charW / textSizePx} 反推，避免假设 0.6。
     *
     * <p>只在**宽度**变化时重算（旋转、分屏）；输入法弹出只改高度，不该触发全量测量。
     */
    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || w == oldw) return;
        float ratio = charW / Math.max(1f, textSizePx);
        if (ratio <= 0.1f) return;
        float ideal = w / (float) TARGET_COLS / ratio;
        float min = Themes.dp(getContext(), 10.5f);
        float max = Themes.dp(getContext(), 15f);
        float px = Math.max(min, Math.min(max, ideal));
        if (Math.abs(px - textSizePx) < 1f) return;
        long t0 = System.nanoTime();
        applyTextSize(px);
        measureGutter();
        recomputeWidths();
        scrollX = 0;
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        if (ms > 60) {
            android.util.Log.w("x176", "CodeView.fit " + ms + " ms · " + (int) (px / getResources().getDisplayMetrics().scaledDensity) + "sp");
        }
        invalidate();
    }

    // ==================================================================
    //  对外
    // ==================================================================

    void setListener(Listener l) {
        listener = l;
    }

    TextBuffer buffer() {
        return buf;
    }

    /**
     * 载入整篇内容：**直接接管**传入的缓冲区（旧实现 delete+insert 等于把全文再拷一遍）。
     * 接管后调用方不得再持有该 TextBuffer。历史栈随新文件清零。
     */
    void setText(TextBuffer b) {
        long t0 = System.nanoTime();
        buf = b;
        buf.clearHistory();
        selStart = selEnd = 0;
        scrollX = scrollY = 0;
        preferCol = -1;
        tapCount = 0;
        query = "";
        matchCount = 0;
        cwLine = -1;
        hlStateValid = 0;
        recomputeWidths();
        measureGutter();
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        if (ms > 100) {
            android.util.Log.w("x176", "CodeView.load " + ms + " ms · " + buf.lineCount()
                    + " 行 · " + buf.length() + " 字符");
        }
        notifyCursor();
        notifyHistory();
        requestLayout();
        invalidate();
    }

    /** 保存用：整篇文本。 */
    String getText() {
        return buf.toString();
    }

    /** 载入时的修订号快照：保存按钮的脏状态判定基线。 */
    long revision() {
        return buf.revision();
    }

    boolean canUndo() {
        return buf.canUndo();
    }

    boolean canRedo() {
        return buf.canRedo();
    }

    /** 撤销一步：光标落在撤销点，宽度缓存增量重排。 */
    void undo() {
        TextBuffer.EditInfo info = buf.undo();
        if (info == null) {
            Haptics.reject(this);
            return;
        }
        Haptics.tick(this, false);
        selStart = selEnd = Math.max(0, Math.min(buf.length(), info.caret));
        preferCol = -1;
        afterEdit(info);
    }

    /** 重做一步。 */
    void redo() {
        TextBuffer.EditInfo info = buf.redo();
        if (info == null) {
            Haptics.reject(this);
            return;
        }
        Haptics.tick(this, false);
        selStart = selEnd = Math.max(0, Math.min(buf.length(), info.caret));
        preferCol = -1;
        afterEdit(info);
    }

    void setShowLineNumbers(boolean on) {
        showLineNumbers = on;
        measureGutter();
        invalidate();
    }

    /** 语法高亮开关（关闭 = 整行一次 drawText 的原路径，弱机可逃生）。 */
    void setHighlight(boolean on) {
        highlight = on;
        invalidate();
    }

    boolean isHighlight() {
        return highlight;
    }

    /** 把块注释状态表推进到第 line 行（含）；首次打开/向下滚动时增量补，编辑后从受影响行重算。 */
    private void ensureHlState(int line) {
        int n = buf.lineCount();
        if (line >= n) line = n - 1;
        if (hlState.length < n) hlState = new byte[Math.max(64, n + (n >> 1))];
        char[] raw = buf.raw();
        while (hlStateValid <= line && hlStateValid < n) {
            boolean prev = hlStateValid > 0 && hlState[hlStateValid - 1] == 1;
            hlState[hlStateValid] = (byte) (EelLex.blockEnd(
                    raw, buf.lineStart(hlStateValid), buf.lineEnd(hlStateValid), prev) ? 1 : 0);
            hlStateValid++;
        }
    }

    /** 跳转到第 line 行（0 基），并把光标放到行首。 */
    void jumpToLine(int line) {
        int l = Math.max(0, Math.min(buf.lineCount() - 1, line));
        int off = buf.lineStart(l);
        selStart = selEnd = off;
        preferCol = -1;
        scrollToClamped(0, Math.round(l * lineH - getHeight() * .35f));
        notifyCursor();
        invalidate();
    }

    // ==================================================================
    //  尺寸与滚动
    // ==================================================================

    /** 全量重算行宽缓存与最长行（滚动范围用）。带总预算，避免打开时无界工作。 */
    private void recomputeWidths() {
        int n = buf.lineCount();
        if (lineW.length < n) lineW = new float[Math.max(32, n + (n >> 1))];
        maxLineW = 0f;
        maxLineIdx = 0;
        int budget = 400_000;
        for (int i = 0; i < n; i++) {
            int s = buf.lineStart(i), e = buf.lineEnd(i);
            int c = e - s;
            float w = budget > 0
                    ? widthOf(s, e)
                    : c * charW * 2.1f;              // CJK 最宽约 2×，取上界
            if (budget > 0) budget -= Math.min(c, MEASURE_CAP);
            lineW[i] = w;
            if (w > maxLineW) {
                maxLineW = w;
                maxLineIdx = i;
            }
        }
        lineWCount = n;
    }

    /**
     * 编辑后的增量重排：尾部宽度整体平移（arraycopy），只重测受影响行，
     * max 用一遍 float 扫描重算 —— 单次编辑成本与受影响行数相关，与全文无关。
     */
    private void refreshWidths(TextBuffer.EditInfo info) {
        int oldCount = lineWCount;
        int newCount = buf.lineCount();
        if (lineW.length < newCount) lineW = new float[Math.max(32, newCount + (newCount >> 1))];
        int delta = newCount - oldCount;
        int tailNew = info.lastLine + 1;
        int tailOld = tailNew - delta;               // 恒等于旧坐标的 lastOldLine+1
        if (tailOld > 0 && tailOld < oldCount && tailNew < newCount) {
            System.arraycopy(lineW, tailOld, lineW, tailNew, oldCount - tailOld);
        }
        for (int i = Math.max(0, info.firstLine); i < Math.min(newCount, tailNew); i++) {
            lineW[i] = widthOf(buf.lineStart(i), buf.lineEnd(i));
        }
        lineWCount = newCount;
        maxLineW = 0f;
        maxLineIdx = 0;
        for (int i = 0; i < newCount; i++) {
            if (lineW[i] > maxLineW) {
                maxLineW = lineW[i];
                maxLineIdx = i;
            }
        }
    }

    private void measureGutter() {
        gutterDigitW = gutterPaint.measureText("0");
        int digits = Math.max(3, String.valueOf(Math.max(1, buf.lineCount())).length());
        gutterW = showLineNumbers ? (int) Math.ceil(gutterDigitW * digits + gutterGapPx) : 0;
    }

    private int contentH() {
        return (int) Math.ceil(padPx * 2 + buf.lineCount() * lineH);
    }

    private int contentW() {
        return (int) Math.ceil(padPx * 2 + gutterW + maxLineW + charW * 2);
    }

    private int maxScrollY() {
        return Math.max(0, contentH() - getHeight());
    }

    private int maxScrollX() {
        return Math.max(0, contentW() - getWidth());
    }

    private void scrollToClamped(int x, int y) {
        int nx = Math.max(0, Math.min(maxScrollX(), x));
        int ny = Math.max(0, Math.min(maxScrollY(), y));
        if (nx == scrollX && ny == scrollY) return;
        scrollX = nx;
        scrollY = ny;
        postInvalidateOnAnimation();
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        // 宽度跟随父容器；高度取给定值（这个控件自己滚动，不靠父容器）
        int w = resolveSize(getSuggestedMinimumWidth(), wSpec);
        int h = resolveSize((int) Math.min(contentH(), Integer.MAX_VALUE >> 2), hSpec);
        if (MeasureSpec.getMode(hSpec) == MeasureSpec.UNSPECIFIED) h = (int) lineH * 12;
        setMeasuredDimension(w, h);
    }

    // ==================================================================
    //  绘制
    // ==================================================================

    @Override
    protected void onDraw(Canvas c) {
        final int h = getHeight();
        final int w = getWidth();
        final int first = Math.max(0, (int) Math.floor((scrollY - padPx) / lineH));
        final int last = Math.min(buf.lineCount() - 1,
                (int) Math.floor((scrollY + h - padPx) / lineH));

        final int caretLine = buf.lineOf(Math.min(selEnd, buf.length()));

        // 当前行底纹
        if (caretLine >= first && caretLine <= last) {
            float y = padPx + caretLine * lineH - scrollY;
            c.drawRect(0, y, w, y + lineH, curLinePaint);
        }

        // 选区：逐行画矩形（左右端点按实测宽度算，不能用"字符数 × 固定宽"）
        if (selStart != selEnd) {
            int a = Math.min(selStart, selEnd), b = Math.max(selStart, selEnd);
            int la = buf.lineOf(a), lb = buf.lineOf(b);
            for (int l = Math.max(first, la); l <= Math.min(last, lb); l++) {
                int ls = buf.lineStart(l);
                int le = buf.lineEnd(l);
                int s = Math.max(a, ls);
                // 选区跨到下一行时，把行尾的换行也算进高亮
                int e = Math.min(b, (l == lb) ? le : le + 1);
                if (e < s) e = s;
                float y = padPx + l * lineH - scrollY;
                float x0 = leftX() + xInLine(ls, le, Math.min(s, le) - ls) - scrollX;
                float x1 = (l == lb && b <= le)
                        ? leftX() + xInLine(ls, le, e - ls) - scrollX
                        : leftX() + lineW[l] + charW * .6f - scrollX;   // 整行宽走缓存
                if (x1 < x0) {
                    float t = x0;
                    x0 = x1;
                    x1 = t;
                }
                c.drawRect(x0, y, Math.max(x1, x0 + 2f), y + lineH, selPaint);
            }
        }

        /**
         * 搜索命中底纹：只扫可视行（每行 ≤64 处），病态长行跳过 —— 高亮永远不许吃掉一帧。
         * 跨行命中（needle 含换行）不做行内高亮，导航仍然正确。
         */
        if (!query.isEmpty()) {
            int qn = query.length();
            for (int l = first; l <= last; l++) {
                int ls = buf.lineStart(l), le = buf.lineEnd(l);
                if (le - ls > LONG_LINE_CHARS) continue;
                float y = padPx + l * lineH - scrollY;
                int pos = ls, guard = 0;
                while (guard++ < 64) {
                    int at = buf.indexOf(query, pos, le, caseSensitive);
                    if (at < 0) break;
                    float x0 = leftX() + xInLine(ls, le, at - ls) - scrollX;
                    float x1 = leftX() + xInLine(ls, le, at - ls + qn) - scrollX;
                    c.drawRect(Math.min(x0, x1), y + lineH * .06f, Math.max(x0, x1), y + lineH * .94f, matchPaint);
                    pos = at + qn;
                }
            }
        }

        // 行号槽
        if (showLineNumbers) {
            for (int l = first; l <= last; l++) {
                float y = padPx + l * lineH - scrollY - ascent;
                String no = String.valueOf(l + 1);
                // 行号字体是等宽的：右对齐直接按位数算，省掉每行每帧一次 measureText
                c.drawText(no, padPx + gutterW - gutterGapPx - gutterDigitW * no.length(), y, gutterPaint);
            }
        }

        /**
         * 正文。
         *
         * <p>这里**不按字符数跳前缀**：`Typeface.MONOSPACE` 只保证 ASCII 等宽，
         * 中文注释会落到 CJK 回退字体，实际宽度不等于 `charW`。一旦按 `skip*charW` 定位，
         * 每换一次起点误差就变一次 —— 表现就是横向滚动时文本"生长"、右侧补不满。
         * 正确做法：整行交给 Canvas，用 clip 裁出可视区；只有病态超长行才退化为按测量定位。
         */
        c.save();
        // 视口裁在**屏幕坐标**（translate 之前）：文字只在行号槽右侧显示，
        // 否则横向滚动时文字会滑到行号下面去。
        c.clipRect(leftX(), 0, w, h);
        c.translate(-scrollX, 0);
        final char[] raw = buf.raw();
        final float left = leftX();
        if (highlight) ensureHlState(last);
        for (int l = first; l <= last; l++) {
            int s = buf.lineStart(l);
            int e = buf.lineEnd(l);
            if (e <= s) continue;
            float y = padPx + l * lineH - scrollY - ascent;
            if (e - s > LONG_LINE_CHARS) {
                // 病态长行（几十万字符单行）：按实测宽度二分找可视起点，避免每帧遍历全文；不高亮
                int from = firstVisibleInLine(s, e, scrollX);
                int count = Math.min(e - from, LONG_LINE_DRAW_CHARS);
                c.drawText(raw, from, count, left + xInLine(s, e, from - s), y, textPaint);
                continue;
            }
            if (!highlight) {
                c.drawText(raw, s, e - s, left, y, textPaint);
                continue;
            }
            boolean ib = l > 0 && hlState[l - 1] == 1;
            int tn = EelLex.tokenize(raw, s, e, ib, tkOut, tkKind, tkFrom, tkTo);
            if (tn <= 1) {
                // 整行一段（纯代码或纯注释）：仍是一次 drawText，零额外测量
                c.drawText(raw, s, e - s, left, y, tn == 1 ? paintFor(tkKind[0]) : textPaint);
                continue;
            }
            /**
             * 逐 token 绘制：token 连续铺满整行，x 用「上一段实测宽」累加，
             * 每字符只测一次 —— 总测量量与整行一次 measureText 同阶。
             */
            float x = left;
            for (int t = 0; t < tn; t++) {
                int tf = tkFrom[t], tt = tkTo[t];
                c.drawText(raw, tf, tt - tf, x, y, paintFor(tkKind[t]));
                x += widthOf(tf, tt);
            }
        }

        // 光标
        if (isFocused() && blinkOn) {
            int cl = caretLine;
            int cs = buf.lineStart(cl);
            int ce = Math.min(Math.max(selEnd, cs), buf.lineEnd(cl));
            float cx = left + xInLine(cs, ce, ce - cs);
            float cy = padPx + cl * lineH - scrollY;
            c.drawRect(cx, cy + lineH * .12f, cx + Math.max(2f, charW * .12f), cy + lineH * .88f, caretPaint);
        }
        c.restore();

        // 选区手柄 + 滚动条：屏幕坐标，画在 clip/translate 之后
        if (selStart != selEnd) {
            int a = Math.min(selStart, selEnd), b = Math.max(selStart, selEnd);
            drawHandle(c, handleX(a), handleY(a));
            drawHandle(c, handleX(b), handleY(b));
        }
        drawScrollBars(c, w, h);
    }

    /** 选区端点的屏幕 x（钳进正文可视区，滚出屏幕的手柄贴边显示，永远可抓）。 */
    private float handleX(int off) {
        int line = buf.lineOf(Math.min(off, buf.length()));
        int ls = buf.lineStart(line), le = buf.lineEnd(line);
        int col = Math.max(0, Math.min(Math.max(off, ls), le) - ls);
        float x = leftX() + xInLine(ls, le, col) - scrollX;
        return Math.max(leftX() + handleR, Math.min(getWidth() - barW - handleR, x));
    }

    private float handleY(int off) {
        int line = buf.lineOf(Math.min(off, buf.length()));
        return padPx + line * lineH - scrollY + lineH * .78f;
    }

    private void drawHandle(Canvas c, float x, float y) {
        if (y < 0f || y > getHeight()) return;   // 完全滚出视口的不画（x 已贴边钳制）
        c.drawCircle(x, y, handleR, handlePaint);
        c.drawRect(x - handleR * .5f, y - lineH * .28f, x + handleR * .5f, y, handlePaint);
    }

    /** 命中测试：返回 1 = 选区头，2 = 选区尾，0 = 没抓到。触控半径远大于视觉半径。 */
    private int hitHandle(float tx, float ty) {
        if (selStart == selEnd) return 0;
        int a = Math.min(selStart, selEnd), b = Math.max(selStart, selEnd);
        float ya = handleY(a), yb = handleY(b);
        boolean va = ya >= 0 && ya <= getHeight();
        boolean vb = yb >= 0 && yb <= getHeight();
        if (!va && !vb) return 0;
        float da = va ? (float) Math.hypot(tx - handleX(a), ty - ya) : Float.MAX_VALUE;
        float db = vb ? (float) Math.hypot(tx - handleX(b), ty - yb) : Float.MAX_VALUE;
        if (da <= handleTouchR || db <= handleTouchR) return da <= db ? 1 : 2;
        return 0;
    }

    /** 细滚动条：内容超出视口才画；纯算术零测量，每帧成本可忽略。 */
    private void drawScrollBars(Canvas c, int w, int h) {
        int ch = contentH();
        int mvy = maxScrollY();
        if (ch > h && mvy > 0) {
            float th = Math.max(minBar, (float) h * h / ch);
            float ty = (float) scrollY / mvy * (h - th);
            c.drawRoundRect(w - barW - 1f, ty, w - 1f, ty + th, barW, barW, barPaint);
        }
        int cw = contentW();
        int mvx = maxScrollX();
        if (cw > w && mvx > 0) {
            float tw = Math.max(minBar, (float) w * w / cw);
            float tx = (float) scrollX / mvx * (w - tw);
            c.drawRoundRect(tx, h - barW - 1f, tx + tw, h - 1f, barW, barW, barPaint);
        }
    }

    private float leftX() {
        return padPx + gutterW;
    }

    private Paint paintFor(int kind) {
        switch (kind) {
            case EelLex.COMMENT: return cmtPaint;
            case EelLex.STRING: return strPaint;
            case EelLex.NUMBER: return numPaint;
            case EelLex.KEYWORD: return kwPaint;
            case EelLex.SECTION: return secPaint;
            default: return textPaint;
        }
    }

    /**
     * [s, e) 的像素宽度，**有界**：超过 {@link #MEASURE_CAP} 个字符只量前缀再按比例外推（×1.15 留余量）。
     * 这样最坏情况下的单次成本也是常数，不会因为某行几万字符把一帧拖垮。
     */
    private float widthOf(int s, int e) {
        int n = e - s;
        if (n <= 0) return 0f;
        char[] raw = buf.raw();
        // 注意：measureText(char[], index, count) 的第三个参数是**字符数**，不是结束下标。
        // 早期版本把 end 当 count 传，等于要求塑形 (end - s) 个字符 ——
        // 小文件越界崩溃、20 万字符的文件直接秒级卡死。
        if (n <= MEASURE_CAP) return textPaint.measureText(raw, s, n);
        float head = textPaint.measureText(raw, s, Math.min(MEASURE_CAP, n));
        return head * n / MEASURE_CAP * 1.15f;
    }

    /**
     * 行内从行首往后 col 个字符处的 x（相对行首，按实测宽度，超长按比例外推）。
     *
     * <p>行尾 le 由调用方给出：旧实现每次内部 `lineOf(lineStart)` 二分找行尾，
     * 选区绘制一行要调两次，纯属重复劳动。
     */
    private float xInLine(int lineStart, int lineEnd, int col) {
        if (col <= 0) return 0f;
        return widthOf(lineStart, Math.min(lineStart + col, lineEnd));
    }

    /**
     * 行内某个 x 对应的列号：前 {@link #MEASURE_CAP} 个字符的累计宽度建缓存（同行重复查询零测量），
     * 超出部分按平均字宽估算。
     */
    private int colAtX(int line, float x) {
        int ls = buf.lineStart(line), le = buf.lineEnd(line);
        int n = le - ls;
        if (line != cwLine || ls != cwStart || n != cwLen) {
            int m = Math.min(n, MEASURE_CAP);
            if (cwAcc.length < m + 1) cwAcc = new float[m + 1 + 64];
            char[] raw = buf.raw();
            float acc = 0f;
            cwAcc[0] = 0f;
            for (int i = 0; i < m; i++) {
                acc += textPaint.measureText(raw, ls + i, 1);
                cwAcc[i + 1] = acc;
            }
            cwLine = line;
            cwStart = ls;
            cwLen = n;
            cwN = m;
        }
        if (x <= 0) return 0;
        int stop = cwN;
        if (stop == 0) return n;
        if (x >= cwAcc[stop]) {
            if (stop >= n) return n;
            return Math.min(n, stop + (int) ((x - cwAcc[stop]) / charW));
        }
        // 不变量：cwAcc[lo] <= x < cwAcc[hi]
        int lo = 0, hi = stop;
        while (hi - lo > 1) {
            int mid = (lo + hi) >>> 1;
            if (cwAcc[mid] <= x) lo = mid;
            else hi = mid;
        }
        float w = cwAcc[lo + 1] - cwAcc[lo];
        return lo + (x - cwAcc[lo] > w * 0.5f ? 1 : 0);
    }

    /** 超长行：找第一个右边界越过 x 的字符；超过 {@link #BISECT_CAP} 直接按平均字宽估。 */
    private int firstVisibleInLine(int s, int e, float x) {
        if (x <= 0) return s;
        if (e - s > BISECT_CAP) {
            return Math.min(e - 1, s + (int) (x / charW));
        }
        char[] raw = buf.raw();
        int lo = s, hi = e;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (widthOf(s, mid) < x) lo = mid + 1;
            else hi = mid;
        }
        return Math.max(s, lo - 1);
    }

    // ==================================================================
    //  触摸：点=定位光标，拖=滚动，长按后拖=选择
    // ==================================================================

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (vt == null) vt = android.view.VelocityTracker.obtain();
        vt.addMovement(ev);
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = ev.getX();
                downY = ev.getY();
                downScrollX = scrollX;
                downScrollY = scrollY;
                dragging = false;
                selecting = false;
                scroller.forceFinished(true);
                removeCallbacks(longPress);
                // 先试抓选区手柄：抓到就不进长按选择模式（否则拖手柄会打架）
                handleDrag = hitHandle(ev.getX(), ev.getY());
                if (handleDrag == 0) postDelayed(longPress, LONG_PRESS_MS);
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                return true;

            case MotionEvent.ACTION_MOVE: {
                float dx = ev.getX() - downX;
                float dy = ev.getY() - downY;
                if (!dragging && Math.hypot(dx, dy) > touchSlop) {
                    dragging = true;
                    removeCallbacks(longPress);
                }
                if (dragging) {
                    if (handleDrag > 0) {
                        int off = offsetAt(ev.getX(), ev.getY());
                        if (handleDrag == 1) selStart = off;
                        else selEnd = off;
                        notifyCursor();
                    } else if (selecting) {
                        selEnd = offsetAt(ev.getX(), ev.getY());
                        selStart = selAnchor;
                        notifyCursor();
                    } else {
                        scrollToClamped((int) (downScrollX - dx), (int) (downScrollY - dy));
                    }
                    invalidate();
                }
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                removeCallbacks(longPress);
                // handleDrag 守卫：轻点手柄（没拖动）不能走点按分支，否则选区会被就地清掉
                if (!dragging && handleDrag == 0 && ev.getActionMasked() == MotionEvent.ACTION_UP) {
                    int off = offsetAt(ev.getX(), ev.getY());
                    /**
                     * 点按计数：单 = 光标；双 = 选词；三 = 选整行（含换行，删除即整行消失）。
                     *
                     * <p>用系统双按窗口（{@code getDoubleTapTimeout}）而不是自定常量，
                     * 与 ROM 的触摸判定一致；位移超过 2×slop 视为新点（两下点在不同词上不该连击）。
                     * 三击后清零，第四次点按从头计。
                     */
                    long now = SystemClock.uptimeMillis();
                    boolean chained = tapCount > 0 && (now - lastTapUpMs) <= doubleTapMs
                            && Math.hypot(ev.getX() - lastTapX, ev.getY() - lastTapY) <= touchSlop * 2f;
                    tapCount = chained ? tapCount + 1 : 1;
                    lastTapUpMs = now;
                    lastTapX = ev.getX();
                    lastTapY = ev.getY();
                    if (tapCount == 2) {
                        int[] wr = buf.wordRange(off);
                        selStart = wr[0];
                        selEnd = wr[1];
                        if (selStart == selEnd) tapCount = 1;   // 点在非词字符：退回光标语义
                    } else if (tapCount >= 3) {
                        tapCount = 0;
                        int line = buf.lineOf(off);
                        selStart = buf.lineStart(line);
                        selEnd = Math.min(buf.length(), buf.lineEnd(line) + 1);
                    } else {
                        selStart = selEnd = off;
                    }
                    preferCol = -1;
                    // 只移动光标/选区，**不动画面**：点击点本来就在可视区内，
                    // 再"滚进视野"会让画面莫名跳一下（用户实测反馈）。
                    // scrollIntoView 只用于程序性移动（方向键 / 输入法提交 / 跳转到行）。
                    notifyCursor();
                    invalidate();
                    showIme();
                } else if (dragging && !selecting && handleDrag == 0 && vt != null) {
                    // 松手后的惯性（用真实速度，否则 fling 无意义）；拖手柄松手不滚
                    vt.computeCurrentVelocity(1000, 6000f);
                    int vx = (int) -vt.getXVelocity();
                    int vy = (int) -vt.getYVelocity();
                    scroller.fling(scrollX, scrollY, vx, vy, 0, maxScrollX(), 0, maxScrollY());
                }
                dragging = false;
                selecting = false;
                handleDrag = 0;
                if (vt != null) {
                    vt.recycle();
                    vt = null;
                }
                return true;

            default:
                return super.onTouchEvent(ev);
        }
    }

    private final Runnable longPress = new Runnable() {
        @Override
        public void run() {
            selecting = true;
            preferCol = -1;
            selAnchor = offsetAt(downX, downY);
            selStart = selEnd = selAnchor;
            notifyCursor();
            invalidate();
        }
    };

    @Override
    public void computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollToClamped(scroller.getCurrX(), scroller.getCurrY());
        }
    }

    private int offsetAt(float x, float y) {
        int line = (int) Math.floor((y + scrollY - padPx) / lineH);
        line = Math.max(0, Math.min(buf.lineCount() - 1, line));
        int ls = buf.lineStart(line);
        int le = buf.lineEnd(line);
        float rel = x + scrollX - leftX();
        if (rel <= 0) return ls;
        return Math.min(le, ls + colAtX(line, rel));
    }

    private void scrollIntoView() {
        int line = buf.lineOf(Math.min(selEnd, buf.length()));
        float top = padPx + line * lineH;
        if (top < scrollY) scrollToClamped(scrollX, (int) top);
        else if (top + lineH > scrollY + getHeight()) scrollToClamped(scrollX, (int) (top + lineH - getHeight()));
        int col = selEnd - buf.lineStart(line);
        /**
         * 横向定位必须走实测宽度：`col * charW` 是等宽假设，中英混排处会漂移
         * （CJK 落到回退字体比 charW 宽），表现为光标滚出视野后"跟不回来"。
         */
        float x = leftX() + xInLine(buf.lineStart(line), buf.lineEnd(line), col);
        if (x < scrollX + padPx) scrollToClamped((int) (x - padPx), scrollY);
        else if (x > scrollX + getWidth() - padPx * 2) scrollToClamped((int) (x - getWidth() + padPx * 2), scrollY);
    }

    private void notifyCursor() {
        if (listener == null) return;
        int line = buf.lineOf(Math.min(selEnd, buf.length()));
        listener.onCursor(line, selEnd - buf.lineStart(line), buf.lineCount(), buf.length());
        int a = Math.min(selStart, selEnd), b = Math.max(selStart, selEnd);
        // 跨越行数按「选中字符覆盖的行」算：b-1 是最后一个被选字符
        listener.onSelection(b - a, b > a ? buf.lineOf(b - 1) - buf.lineOf(a) + 1 : 0);
    }

    private void notifyHistory() {
        if (listener != null) listener.onHistory(buf.canUndo(), buf.canRedo());
    }

    private void showIme() {
        InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            setFocusableInTouchMode(true);
            requestFocus();
            imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT);
        }
    }

    @Override
    protected void onFocusChanged(boolean focused, int dir, android.graphics.Rect prev) {
        super.onFocusChanged(focused, dir, prev);
        removeCallbacks(blinker);
        if (focused) {
            blinkOn = true;
            postDelayed(blinker, BLINK_MS);
        } else {
            blinkOn = false;
        }
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(blinker);
        removeCallbacks(longPress);
        super.onDetachedFromWindow();
    }

    // ==================================================================
    //  输入法
    // ==================================================================

    @Override
    public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo out) {
        out.inputType = InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        out.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
        out.initialSelStart = selStart;
        out.initialSelEnd = selEnd;
        return new BaseInputConnection(this, false) {
            /**
             * 组词区间：中文输入法每次 setComposingText 都要先撤掉上一次的，否则越打越多。
             *
             * <p>撤销语义：候选刷新走 replaceNoRecord，compBase* 记住组词起点与被替换的原文，
             * 提交（commitText / finishComposingText）时把「原文 → 最终文本」记成**一步** ——
             * 否则打两个汉字就产生七八条撤销记录，一次 Ctrl+Z 只回退半截拼音。
             */
            private int compStart = -1, compEnd = -1, compBaseStart;
            private String compBaseRemoved = "";

            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                int n = text == null ? 0 : text.length();
                int a = Math.min(selStart, selEnd), b = Math.max(selStart, selEnd);
                TextBuffer.EditInfo info;
                int base;
                if (compStart >= 0 && compEnd >= compStart && compEnd <= buf.length()) {
                    info = buf.replaceNoRecord(compStart, compEnd, text);
                    buf.recordExternal(compBaseStart, compBaseRemoved,
                            text == null ? "" : text.toString());
                    base = compStart;
                } else {
                    info = buf.replace(a, b, text);
                    base = a;
                }
                compStart = compEnd = -1;
                // newCursorPosition 的语义：>0 相对「插入文本末尾 - 1」，<=0 相对「插入起点」
                // 不按它落光标，输入法算出来的光标就会和实际错开
                int caret = newCursorPosition > 0 ? base + n + (newCursorPosition - 1) : base - newCursorPosition;
                selStart = selEnd = Math.max(0, Math.min(buf.length(), caret));
                preferCol = -1;
                afterEdit(info);
                return true;
            }

            @Override
            public boolean setComposingText(CharSequence text, int newCursorPosition) {
                if (compStart >= 0 && compEnd >= compStart && compEnd <= buf.length()) {
                    buf.replaceNoRecord(compStart, compEnd, "");
                    selStart = selEnd = compStart;
                } else {
                    compStart = -1;
                }
                int a = Math.min(selStart, selEnd), b = Math.max(selStart, selEnd);
                if (compStart < 0) {
                    compBaseStart = a;
                    compBaseRemoved = a < b ? buf.substring(a, b) : "";
                }
                TextBuffer.EditInfo info = buf.replaceNoRecord(a, b, text);
                compStart = a;
                compEnd = a + (text == null ? 0 : text.length());
                selStart = selEnd = compEnd;
                preferCol = -1;
                afterEdit(info);
                return true;
            }

            @Override
            public boolean finishComposingText() {
                if (compStart >= 0 && compEnd >= compStart && compEnd <= buf.length()) {
                    // 部分输入法不经 commitText，直接 finish 就接受候选原文：同样记成一步
                    buf.recordExternal(compBaseStart, compBaseRemoved,
                            buf.substring(compStart, compEnd));
                }
                compStart = compEnd = -1;
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int before, int after) {
                int s = Math.max(0, selEnd - before);
                int e = Math.min(buf.length(), selEnd + after);
                if (e < s) e = s;
                TextBuffer.EditInfo info = buf.delete(s, e);
                selStart = selEnd = s;
                preferCol = -1;
                afterEdit(info);
                return true;
            }

            @Override
            public CharSequence getTextBeforeCursor(int n, int flags) {
                int s = Math.max(0, selEnd - Math.max(0, n));
                return buf.substring(s, Math.min(selEnd, buf.length()));
            }

            @Override
            public CharSequence getTextAfterCursor(int n, int flags) {
                int e = Math.min(buf.length(), selEnd + Math.max(0, n));
                return buf.substring(Math.min(selEnd, buf.length()), e);
            }

            @Override
            public CharSequence getSelectedText(int flags) {
                if (selStart == selEnd) return "";
                return buf.substring(Math.min(selStart, selEnd), Math.max(selStart, selEnd));
            }

            @Override
            public boolean setSelection(int s, int e) {
                int a = Math.max(0, Math.min(buf.length(), s));
                int b = Math.max(0, Math.min(buf.length(), e));
                selStart = a;
                selEnd = b;
                preferCol = -1;
                scrollIntoView();
                notifyCursor();
                invalidate();
                return true;
            }

            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                if (event.getAction() != KeyEvent.ACTION_DOWN) return true;
                // 只处理编辑类按键；其余交回系统（绝不调 super，否则会绕回 View.onKeyDown 递归）
                return handleKey(event.getKeyCode(), event.getMetaState());
            }
        };
    }

    // ==================================================================
    //  剪贴板 / 选择操作（选区操作条与 Ctrl+C/X/V/A 共用）
    // ==================================================================

    private ClipboardManager clipboard() {
        return (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
    }

    /** 复制：有选区复制选区；无选区复制当前整行（与主流编辑器一致，空行拒绝）。 */
    void copy() {
        int a = Math.min(selStart, selEnd), b = Math.max(selStart, selEnd);
        String text;
        if (a != b) {
            text = buf.substring(a, b);
        } else {
            int line = buf.lineOf(a);
            text = buf.substring(buf.lineStart(line), buf.lineEnd(line));
        }
        ClipboardManager cm = clipboard();
        if (text.isEmpty() || cm == null) {
            Haptics.reject(this);
            return;
        }
        cm.setPrimaryClip(ClipData.newPlainText("x176", text));
        Haptics.tick(this, false);
        notifyCursor();   // 让操作条刷新「粘贴」可用性
    }

    /** 剪切：有选区剪选区；无选区剪整行（连换行一起吃，剪掉空行也删行）。 */
    void cut() {
        int a = Math.min(selStart, selEnd), b = Math.max(selStart, selEnd);
        ClipboardManager cm = clipboard();
        if (cm == null) {
            Haptics.reject(this);
            return;
        }
        if (a != b) {
            cm.setPrimaryClip(ClipData.newPlainText("x176", buf.substring(a, b)));
            replaceSelection("");
        } else {
            int line = buf.lineOf(a);
            int ls = buf.lineStart(line), le = buf.lineEnd(line);
            if (ls == le && le == buf.length()) {
                Haptics.reject(this);       // 末尾空行：没东西可剪
                return;
            }
            cm.setPrimaryClip(ClipData.newPlainText("x176", buf.substring(ls, le)));
            TextBuffer.EditInfo info = buf.delete(ls, Math.min(buf.length(), le + 1));
            selStart = selEnd = ls;
            preferCol = -1;
            afterEdit(info);
        }
        Haptics.tick(this, false);
    }

    /** 粘贴：剪贴板文本替换选区 / 落在光标；走 replaceSelection 即自动进撤销栈。 */
    void paste() {
        ClipboardManager cm = clipboard();
        ClipData clip = cm == null ? null : cm.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) {
            Haptics.reject(this);
            return;
        }
        // coerceToText：图片/URI 剪贴板也能降级成文本，不让粘贴静默失败
        CharSequence t = clip.getItemAt(0).coerceToText(getContext());
        if (t == null || t.length() == 0) {
            Haptics.reject(this);
            return;
        }
        replaceSelection(t);
        Haptics.tick(this, false);
    }

    /** 全选：不滚动 —— 万行脚本跳到底部比留在原处更糟；光标语义上在文末。 */
    void selectAll() {
        selStart = 0;
        selEnd = buf.length();
        preferCol = -1;
        notifyCursor();
        invalidate();
        Haptics.tick(this, false);
    }

    /** 删除选区（无选区不动，避免误删光标后字符）。 */
    void deleteSelection() {
        if (selStart == selEnd) {
            Haptics.reject(this);
            return;
        }
        replaceSelection("");
        Haptics.tick(this, false);
    }

    // ==================================================================
    //  查找 / 替换（搜索栏接线在 MainActivity，逻辑与高亮在这里）
    // ==================================================================

    /** 设定搜索词并跳到光标后的第一个命中（回绕）。@return 总命中数（封顶 5000） */
    int setSearchQuery(String q, boolean cs) {
        query = q == null ? "" : q;
        caseSensitive = cs;
        matchCount = query.isEmpty() ? 0 : buf.countMatches(query, cs, 5000);
        if (!query.isEmpty()) findNext();
        else {
            notifySearch();
            invalidate();
        }
        return matchCount;
    }

    /** 下一处命中：从选区尾往后找，到底回绕。 */
    void findNext() {
        if (query.isEmpty()) {
            Haptics.reject(this);
            return;
        }
        int from = Math.max(selStart, selEnd);
        int at = buf.indexOf(query, from, caseSensitive);
        if (at < 0) at = buf.indexOf(query, 0, caseSensitive);
        if (at < 0) {
            Haptics.reject(this);
            notifySearch();
            return;
        }
        selectMatch(at);
    }

    /** 上一处命中：从选区头往前找，到顶回绕到文末。 */
    void findPrev() {
        if (query.isEmpty()) {
            Haptics.reject(this);
            return;
        }
        int a = Math.min(selStart, selEnd);
        int at = buf.lastIndexOf(query, a - 1, caseSensitive);
        if (at < 0) at = buf.lastIndexOf(query, buf.length() - query.length(), caseSensitive);
        if (at < 0) {
            Haptics.reject(this);
            notifySearch();
            return;
        }
        selectMatch(at);
    }

    private void selectMatch(int at) {
        selStart = at;
        selEnd = at + query.length();
        preferCol = -1;
        scrollIntoView();
        notifyCursor();
        notifySearch();
        invalidate();
        Haptics.tick(this, false);
    }

    /** 替换当前命中（仅当选中区恰是命中项），随后自动跳下一处。 */
    boolean replaceCurrent(String repl) {
        if (query.isEmpty()) {
            Haptics.reject(this);
            return false;
        }
        int a = Math.min(selStart, selEnd), b = Math.max(selStart, selEnd);
        if (b - a != query.length() || !buf.regionMatches(a, query, caseSensitive)) {
            Haptics.reject(this);
            return false;
        }
        TextBuffer.EditInfo info = buf.replace(a, b, repl == null ? "" : repl);
        selStart = selEnd = info.caret;
        preferCol = -1;
        afterEdit(info);
        findNext();
        return true;
    }

    /**
     * 全部替换：**整篇一次替换、一步进撤销栈**（一次 Ctrl+Z 全部还原）。
     * 逐处 replace 会产生 N 条撤销记录 —— 30 万字符脚本上这是灾难。
     *
     * @return 替换次数，0 = 无命中
     */
    int replaceAll(String repl) {
        if (query.isEmpty()) {
            Haptics.reject(this);
            return 0;
        }
        String r = repl == null ? "" : repl;
        StringBuilder sb = new StringBuilder(buf.length() + 16);
        int at = 0, c = 0;
        while (true) {
            int hit = buf.indexOf(query, at, caseSensitive);
            if (hit < 0) break;
            sb.append(buf.substring(at, hit));
            sb.append(r);
            at = hit + query.length();
            c++;
        }
        if (c == 0) {
            Haptics.reject(this);
            return 0;
        }
        sb.append(buf.substring(at, buf.length()));
        TextBuffer.EditInfo info = buf.replace(0, buf.length(), sb);
        selStart = selEnd = 0;
        preferCol = -1;
        afterEdit(info);
        Haptics.tick(this, false);
        return c;
    }

    /** 当前选中区是第几处命中（1 基）；选中区不是命中或无搜索时返回 0。 */
    private int currentMatchIndex() {
        if (query.isEmpty()) return 0;
        int a = Math.min(selStart, selEnd);
        if (!buf.regionMatches(a, query, caseSensitive)) return 0;
        int idx = 1;
        for (int at = buf.indexOf(query, 0, caseSensitive); at >= 0 && at < a;
             at = buf.indexOf(query, at + query.length(), caseSensitive)) {
            idx++;
        }
        return idx;
    }

    private void notifySearch() {
        if (listener == null) return;
        listener.onSearch(query.isEmpty() ? -1 : currentMatchIndex(), matchCount);
    }

    // ==================================================================
    //  编辑动作（输入法与硬键盘共用，避免两条路径各写一套逻辑）
    // ==================================================================

    private void replaceSelection(CharSequence text) {
        int a = Math.min(selStart, selEnd), b = Math.max(selStart, selEnd);
        TextBuffer.EditInfo info = buf.replace(a, b, text);
        selStart = selEnd = info.caret;
        preferCol = -1;
        afterEdit(info);
    }

    /** 编辑落地后的统一收尾：增量重排宽度 → 行号位 → 滚进视野 → 通知 → 重绘。 */
    private void afterEdit(TextBuffer.EditInfo info) {
        cwLine = -1;   // 行内容变了，colAtX 的累计宽度缓存作废
        // 块注释状态表回退到受影响行（之前的行不受影响，之后的全部重算）
        if (hlStateValid > info.firstLine) hlStateValid = Math.max(0, info.firstLine);
        refreshWidths(info);
        measureGutter();
        scrollIntoView();
        notifyCursor();
        notifyHistory();
        if (!query.isEmpty()) {
            matchCount = buf.countMatches(query, caseSensitive, 5000);
            notifySearch();
        }
        invalidate();
    }

    /** 只动光标（方向键 / 点按）：不改文本，宽度缓存无需重排。 */
    private void afterMove() {
        scrollIntoView();
        notifyCursor();
        invalidate();
    }

    /** 返回 true = 已消费。meta 传 KeyEvent.getMetaState()，支持 Ctrl/Shift 组合。 */
    private boolean handleKey(int keyCode, int meta) {
        boolean shift = (meta & KeyEvent.META_SHIFT_ON) != 0;
        boolean ctrl = (meta & (KeyEvent.META_CTRL_ON | KeyEvent.META_META_ON)) != 0;
        switch (keyCode) {
            case KeyEvent.KEYCODE_Z:
                if (!ctrl) return false;
                if (shift) redo();
                else undo();
                return true;
            case KeyEvent.KEYCODE_Y:
                if (!ctrl) return false;
                redo();
                return true;
            case KeyEvent.KEYCODE_C:
                if (!ctrl) return false;
                copy();
                return true;
            case KeyEvent.KEYCODE_X:
                if (!ctrl) return false;
                cut();
                return true;
            case KeyEvent.KEYCODE_V:
                if (!ctrl) return false;
                paste();
                return true;
            case KeyEvent.KEYCODE_A:
                if (!ctrl) return false;
                selectAll();
                return true;
            case KeyEvent.KEYCODE_DEL:
                if (selStart != selEnd) {
                    replaceSelection("");
                } else if (selEnd > 0) {
                    TextBuffer.EditInfo info = buf.delete(selEnd - 1, selEnd);
                    selStart = selEnd = selEnd - 1;
                    preferCol = -1;
                    afterEdit(info);
                }
                return true;
            case KeyEvent.KEYCODE_FORWARD_DEL:
                if (selStart != selEnd) {
                    replaceSelection("");
                } else if (selEnd < buf.length()) {
                    TextBuffer.EditInfo info = buf.delete(selEnd, selEnd + 1);
                    preferCol = -1;
                    afterEdit(info);
                }
                return true;
            case KeyEvent.KEYCODE_ENTER:
                // 回车自动续上当前行行首缩进：脚本分段缩进不用每次手敲
                replaceSelection("\n" + currentIndent());
                return true;
            case KeyEvent.KEYCODE_TAB:
                return handleTab(shift);
            case KeyEvent.KEYCODE_DPAD_LEFT:
                moveHorizontal(-1, shift, ctrl);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                moveHorizontal(1, shift, ctrl);
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                moveVertical(-1, shift);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                moveVertical(1, shift);
                return true;
            case KeyEvent.KEYCODE_MOVE_HOME:
                moveHome(shift);
                return true;
            case KeyEvent.KEYCODE_MOVE_END:
                moveEnd(shift);
                return true;
            case KeyEvent.KEYCODE_PAGE_UP:
                movePage(-1);
                return true;
            case KeyEvent.KEYCODE_PAGE_DOWN:
                movePage(1);
                return true;
            default:
                return false;
        }
    }

    /** 当前行行首的空白串（自动缩进用）。 */
    private String currentIndent() {
        int ls = buf.lineStart(buf.lineOf(Math.min(selEnd, buf.length())));
        int le = buf.lineEnd(buf.lineOf(Math.min(selEnd, buf.length())));
        char[] raw = buf.raw();
        int i = ls;
        while (i < le && (raw[i] == ' ' || raw[i] == '\t')) i++;
        return i > ls ? buf.substring(ls, i) : "";
    }

    /** Tab：插入 4 空格；Shift+Tab：对当前行反缩进（最多削掉 4 个行首空白）。 */
    private boolean handleTab(boolean shift) {
        if (!shift && selStart != selEnd) {
            replaceSelection("    ");
            return true;
        }
        int line = buf.lineOf(Math.min(selEnd, buf.length()));
        int ls = buf.lineStart(line);
        if (shift) {
            char[] raw = buf.raw();
            int cut = 0;
            while (cut < 4 && ls + cut < buf.lineEnd(line)
                    && (raw[ls + cut] == ' ' || raw[ls + cut] == '\t')) cut++;
            if (cut == 0) return true;
            TextBuffer.EditInfo info = buf.delete(ls, ls + cut);
            selStart = selEnd = Math.max(ls, selEnd - cut);
            preferCol = -1;
            afterEdit(info);
        } else {
            TextBuffer.EditInfo info = buf.replace(selEnd, selEnd, "    ");
            selStart = selEnd = info.caret;
            preferCol = -1;
            afterEdit(info);
        }
        return true;
    }

    /** 左右键：Ctrl 按词跳（标识符/标点边界），Shift 扩展选区。 */
    private void moveHorizontal(int dir, boolean shift, boolean ctrl) {
        int off = selEnd;
        if (ctrl) {
            char[] raw = buf.raw();
            int n = buf.length();
            if (dir < 0) {
                int i = Math.max(0, Math.min(off, n));
                while (i > 0 && !TextBuffer.isWord(raw[i - 1])) i--;
                while (i > 0 && TextBuffer.isWord(raw[i - 1])) i--;
                off = i;
            } else {
                int i = Math.max(0, Math.min(off, n));
                while (i < n && !TextBuffer.isWord(raw[i])) i++;
                while (i < n && TextBuffer.isWord(raw[i])) i++;
                off = i;
            }
        } else {
            off = selEnd + dir;
        }
        setCaret(off, shift);
    }

    /** 上下键：sticky 列位（preferCol）—— 往返经过短行不丢列。 */
    private void moveVertical(int dir, boolean shift) {
        int line = buf.lineOf(Math.min(selEnd, buf.length()));
        int col = selEnd - buf.lineStart(line);
        if (preferCol < 0) preferCol = col;
        int nl = Math.max(0, Math.min(buf.lineCount() - 1, line + dir));
        int ls = buf.lineStart(nl), le = buf.lineEnd(nl);
        int off = Math.min(le, ls + Math.min(preferCol, le - ls));
        if (shift) selEnd = off;
        else selStart = selEnd = off;
        afterMove();
    }

    /** Home：先跳行首第一个非空白，再按跳真正的行首（两段式）。 */
    private void moveHome(boolean shift) {
        int line = buf.lineOf(Math.min(selEnd, buf.length()));
        int ls = buf.lineStart(line), le = buf.lineEnd(line);
        char[] raw = buf.raw();
        int i = ls;
        while (i < le && (raw[i] == ' ' || raw[i] == '\t')) i++;
        int target = (selEnd == i && i > ls) ? ls : i;
        setCaret(target, shift);
    }

    private void moveEnd(boolean shift) {
        int line = buf.lineOf(Math.min(selEnd, buf.length()));
        setCaret(buf.lineEnd(line), shift);
    }

    /** 翻页：整屏滚动 + 光标保持列位。 */
    private void movePage(int dir) {
        int pageLines = Math.max(1, (int) (getHeight() / lineH) - 2);
        int line = buf.lineOf(Math.min(selEnd, buf.length()));
        int col = preferCol >= 0 ? preferCol : selEnd - buf.lineStart(line);
        int nl = Math.max(0, Math.min(buf.lineCount() - 1, line + dir * pageLines));
        preferCol = col;
        selStart = selEnd = Math.min(buf.lineEnd(nl), buf.lineStart(nl) + col);
        scrollToClamped(scrollX, (int) Math.max(0,
                Math.min(maxScrollY(), scrollY + dir * pageLines * lineH)));
        scrollIntoView();
        notifyCursor();
        invalidate();
    }

    private void setCaret(int off, boolean extend) {
        off = Math.max(0, Math.min(buf.length(), off));
        if (extend) {
            if (selStart == selEnd) selStart = selEnd;   // 起点即锚
            selEnd = off;
        } else {
            selStart = selEnd = off;
        }
        preferCol = -1;
        afterMove();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (handleKey(keyCode, event.getMetaState())) return true;
        return super.onKeyDown(keyCode, event);
    }
}
