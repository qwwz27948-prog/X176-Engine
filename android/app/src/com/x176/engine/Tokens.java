package com.x176.engine;

import android.content.Context;

/**
 * 设计令牌的 Java 侧入口。
 *
 * 规则：Java 里不再出现裸 dp 数字、不再出现裸 0xAARRGGBB。
 * 需要新值时，先在 res/values/x_tokens.xml 增加 token，再在这里暴露。
 */
final class Tokens {

    private Tokens() {
    }

    // ---------------------------------------------------------------- 尺寸

    static float dp(Context c, float v) {
        return v * c.getResources().getDisplayMetrics().density;
    }

    static int px(Context c, int dimenRes) {
        return c.getResources().getDimensionPixelSize(dimenRes);
    }

    /** Hero 径向光晕半径（120dp）。 */
    static int glowRadius(Context c) {
        return px(c, R.dimen.x_glow_r);
    }

    // ---------------------------------------------------------------- 动效

    static int pressMs(Context c) {
        return c.getResources().getInteger(R.integer.x_dur_press);
    }

    static int releaseMs(Context c) {
        return c.getResources().getInteger(R.integer.x_dur_release);
    }

    static int countMs(Context c) {
        return c.getResources().getInteger(R.integer.x_dur_count);
    }

    static int staggerMs(Context c) {
        return c.getResources().getInteger(R.integer.x_dur_stagger);
    }

    static int enterMs(Context c) {
        return c.getResources().getInteger(R.integer.x_dur_enter);
    }

    static int popMs(Context c) {
        return c.getResources().getInteger(R.integer.x_dur_pop);
    }

    static int breatheMs(Context c) {
        return c.getResources().getInteger(R.integer.x_dur_breathe);
    }

    static float breatheAmp(Context c) {
        return c.getResources().getInteger(R.integer.x_breathe_amp) / 100f;
    }

    static float pressScale(Context c) {
        return c.getResources().getInteger(R.integer.x_scale_press_pct) / 100f;
    }

    static float overshootScale(Context c) {
        return c.getResources().getInteger(R.integer.x_scale_over_pct) / 100f;
    }

    // ---------------------------------------------------------------- 颜色

    static int color(Context c, int attr) {
        return Themes.color(c, attr);
    }

    static int colorRes(Context c, int colorRes) {
        return c.getResources().getColor(colorRes, c.getTheme());
    }
}
