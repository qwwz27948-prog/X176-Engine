package com.x176.engine;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.view.HapticFeedbackConstants;
import android.view.View;

/**
 * 触感词汇表：全工程只允许从这里发震动。
 *
 * 五个语义：tap（轻点）/ tick（选择，可强）/ reject（失败）/ boot（启动）/ settle（落定）。
 * 强度三档来自 prefs("haptic_level")：0 轻 / 1 标准（默认）/ 2 强。
 */
final class Haptics {

    static final int LIGHT = 0;
    static final int NORMAL = 1;
    static final int STRONG = 2;

    private Haptics() {
    }

    private static int level(Context c) {
        if (c == null) return NORMAL;
        try {
            SharedPreferences sp = c.getSharedPreferences("x176", Context.MODE_PRIVATE);
            int v = sp.getInt("haptic_level", NORMAL);
            return v < 0 ? 0 : (v > 2 ? 2 : v);
        } catch (Throwable t) {
            return NORMAL;
        }
    }

    private static boolean modern() {
        return Build.VERSION.SDK_INT >= 30;
    }

    /** 轻点：列表项、chip、卡片。 */
    static void tap(View v) {
        fire(v, modern() ? HapticFeedbackConstants.CLOCK_TICK
                : HapticFeedbackConstants.VIRTUAL_KEY);
    }

    /** 选择/切换：strong=true 时用 CONFIRM（或 LONG_PRESS）。 */
    static void tick(View v, boolean strong) {
        int lv = level(v == null ? null : v.getContext());
        if (lv == LIGHT || !strong) {
            fire(v, modern() ? HapticFeedbackConstants.KEYBOARD_TAP
                    : HapticFeedbackConstants.KEYBOARD_TAP);
            return;
        }
        if (lv == STRONG) {
            fire(v, modern() ? HapticFeedbackConstants.CONFIRM
                    : HapticFeedbackConstants.LONG_PRESS);
            return;
        }
        fire(v, modern() ? HapticFeedbackConstants.CONFIRM
                : HapticFeedbackConstants.LONG_PRESS);
    }

    /** 失败/非法操作。 */
    static void reject(View v) {
        int lv = level(v == null ? null : v.getContext());
        if (lv == LIGHT) {
            tap(v);
            return;
        }
        fire(v, modern() ? HapticFeedbackConstants.REJECT
                : HapticFeedbackConstants.LONG_PRESS);
    }

    /** 启动完成。 */
    static void boot(View v) {
        int lv = level(v == null ? null : v.getContext());
        if (lv == LIGHT) {
            tap(v);
            return;
        }
        fire(v, modern() ? HapticFeedbackConstants.GESTURE_START
                : HapticFeedbackConstants.LONG_PRESS);
    }

    /** 落定/收尾。 */
    static void settle(View v) {
        fire(v, modern() ? HapticFeedbackConstants.GESTURE_END
                : HapticFeedbackConstants.VIRTUAL_KEY);
    }

    /** 唯一的 performHapticFeedback 出口。 */
    private static void fire(View v, int constant) {
        if (v == null) return;
        try {
            v.performHapticFeedback(constant);
        } catch (Throwable ignored) {
        }
    }
}
