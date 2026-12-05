package com.x176.engine;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

/**
 * 主题：只做一件事——把「令牌名」解析成当前主题下的色值。
 *
 * 两套方案（夜色紫 / 暮光紫）在 values/themes.xml 里各有一份映射，
 * 布局与 drawable 全部写 ?attr/x_*，所以切主题不需要改任何布局。
 *
 * 切换流程：SharedPreferences 写入 → Activity.recreate() →
 * onCreate 里 setTheme 重新解析一遍 ?attr。
 */
final class Themes {

    static final int NIGHT = 0;
    static final int TWILIGHT = 1;
    /** 书页工程：沿用旧“晨雾”槽位，老用户升级后自动落到新主题。 */
    static final int BOOK = 2;
    static final int PAPER = 3;

    private static final String PREFS = "x176";
    private static final String KEY = "theme";
    private static final String KEY_PAPER_INTRO = "paper_intro";
    private static final String KEY_BOOK_INTRO = "book_intro";

    private Themes() {
    }

    static int current(Context c) {
        SharedPreferences sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        // 书页工程首次上线：整套 UI 已按新语言重做，默认切一次，之后尊重用户选择。
        if (!sp.getBoolean(KEY_BOOK_INTRO, false)) {
            sp.edit().putBoolean(KEY_BOOK_INTRO, true)
                    .putBoolean(KEY_PAPER_INTRO, true)
                    .putInt(KEY, BOOK).putBoolean("theme_fade", true).apply();
            return BOOK;
        }
        // 旧版纸页方案迁移：只对从未见过任何纸面主题的安装生效。
        if (!sp.getBoolean(KEY_PAPER_INTRO, false)) {
            sp.edit().putBoolean(KEY_PAPER_INTRO, true).putInt(KEY, BOOK)
                    .putBoolean("theme_fade", true).apply();
            return BOOK;
        }
        return sp.getInt(KEY, BOOK);
    }

    static void apply(Activity a) {
        int t = current(a);
        a.setTheme(t == PAPER ? R.style.X176_Paper
                : (t == BOOK ? R.style.X176_Book
                : (t == TWILIGHT ? R.style.X176_Twilight : R.style.X176_Night)));
    }

    /** 底部脚本面板等对话框用：跟着当前主题走。 */
    static int sheetStyle(Context c) {
        int t = current(c);
        return t == PAPER ? R.style.X176_Sheet_Paper
                : (t == BOOK ? R.style.X176_Sheet_Book
                : (t == TWILIGHT ? R.style.X176_Sheet_Twilight : R.style.X176_Sheet_Night));
    }

    /** 普通对话框（改名/删除确认、脚本动作菜单）。 */
    static int dialogStyle(Context c) {
        int t = current(c);
        return t == PAPER ? R.style.X176_Dialog_Paper
                : (t == BOOK ? R.style.X176_Dialog_Book
                : (t == TWILIGHT ? R.style.X176_Dialog_Twilight : R.style.X176_Dialog_Night));
    }

    /** 两套纸面主题共用一套排版/绘制分支。 */
    static boolean isPaper(Context c) {
        int t = current(c);
        return t == PAPER || t == BOOK;
    }

    static boolean isBook(Context c) {
        return current(c) == BOOK;
    }

    /** 页头题记：两种纸页各一句。 */
    static String quote(Context c) {
        return c.getString(isBook(c) ? R.string.book_quote : R.string.paper_quote);
    }

    // ---------------------------------------------------------------- 字体
    // 每套主题只有一个字族，六个取字入口全部指向它：
    //   纸质 = Lora（西文）+ 思源宋体（中文）合并成的 lora_paper
    //   紫色 = Google Sans（中文回退系统黑体）
    // 旧的第二字族（IBM Plex Mono / Cormorant / 站酷小薇 / 龙藏）已全部退役，
    // 读数、标签、状态栏、统计等小字也走同一字族，不再有漏网的文本。

    static android.graphics.Typeface display(Context c) {
        return c.getResources().getFont(isPaper(c)
                ? R.font.lora_paper_semibold : R.font.google_sans_semibold);
    }

    static android.graphics.Typeface cjkDisplay(Context c) {
        return c.getResources().getFont(isPaper(c)
                ? R.font.lora_paper_semibold : R.font.google_sans_bold);
    }

    static android.graphics.Typeface serif(Context c) {
        return c.getResources().getFont(isPaper(c)
                ? R.font.lora_paper_regular : R.font.google_sans_regular);
    }

    static android.graphics.Typeface serifStrong(Context c) {
        return c.getResources().getFont(isPaper(c)
                ? R.font.lora_paper_semibold : R.font.google_sans_semibold);
    }

    static android.graphics.Typeface mono(Context c) {
        return c.getResources().getFont(isPaper(c)
                ? R.font.lora_paper_regular : R.font.google_sans_regular);
    }

    static android.graphics.Typeface script(Context c) {
        return c.getResources().getFont(isPaper(c)
                ? R.font.lora_paper_regular : R.font.google_sans_medium);
    }

    /** 数字等宽：读数不会再因为数字宽度不同而左右跳。 */
    static void tabular(android.widget.TextView tv) {
        tv.setFontFeatureSettings("tnum");
    }

    static void set(Context c, int v) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY, v)
                .putBoolean("theme_fade", true)   // 下次 onCreate 做 260ms 淡入
                .apply();
    }

    /**
     * 切主题后 recreate 的淡入：先让首帧画出来，再用 260ms 把窗口 alpha 0→1。
     * 直接硬切会闪白/闪黑，尤其是从夜色紫切到暮光紫。
     */
    static void fadeInIfNeeded(final android.app.Activity a) {
        final android.content.SharedPreferences sp =
                a.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!sp.getBoolean("theme_fade", false)) return;
        sp.edit().putBoolean("theme_fade", false).apply();

        final android.view.Window w = a.getWindow();
        if (w == null) return;
        final android.view.View root = w.getDecorView();
        root.setAlpha(0f);
        // 延迟一帧，确保 setTheme 后的首帧已经完成测量与绘制
        root.post(() -> root.animate()
                .alpha(1f)
                .setDuration(260)
                .setInterpolator(new android.view.animation.PathInterpolator(.3f, .8f, .2f, 1f))
                .start());
    }

    /** 取令牌色值；解析失败时退回白色，避免控件直接消失。 */
    static int color(Context c, int attr) {
        TypedValue tv = new TypedValue();
        if (!c.getTheme().resolveAttribute(attr, tv, true)) return 0xFFFFFFFF;
        return tv.data;
    }

    /** 取主题里的 drawable 资源（如 x_card_bg），失败返回 0。 */
    static int drawable(Context c, int attr) {
        TypedValue tv = new TypedValue();
        if (!c.getTheme().resolveAttribute(attr, tv, true)) return 0;
        return tv.resourceId;
    }

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    /** 底部系统导航条高度：弹层自己加 padding，避免按钮被手势条压住。 */
    static int navBottom(android.view.WindowInsets insets) {
        if (insets == null) return 0;
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            return insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom;
        }
        return insets.getSystemWindowInsetBottom();
    }

    /**
     * 宽屏适配：平板 / 横屏时内容不再拉满整屏，
     * 收成一条 x_content_max 宽、水平居中的阅读列；手机上维持 match_parent 不动。
     */
    static void fitColumn(Activity a, int id) {
        View v = a.findViewById(id);
        if (v == null) return;
        int max = a.getResources().getDimensionPixelSize(R.dimen.x_content_max);
        int screen = a.getResources().getDisplayMetrics().widthPixels;
        if (screen <= max) return;
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        lp.width = max;
        if (lp instanceof FrameLayout.LayoutParams) {
            ((FrameLayout.LayoutParams) lp).gravity = Gravity.CENTER_HORIZONTAL;
        }
        v.setLayoutParams(lp);
    }
}
