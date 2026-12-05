package com.x176.engine;

import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.widget.TextView;

import java.util.Locale;

/**
 * 全局动效与触感。所有时长/缩放都来自 x_tokens.xml，不在这里写魔法数字。
 *
 * 两条曲线：
 *   SOFT   —— 按下与位移，无过冲
 *   SPRING —— 抬起、入场、选中，带回弹
 *
 * 不用 AnimationUtils / 默认 View 动画：那套不能打断、也不受 token 控制。
 */
final class Motion {

    static final Interpolator SOFT = new PathInterpolator(.3f, .8f, .2f, 1f);
    static final Interpolator SPRING = new PathInterpolator(.34f, 1.56f, .64f, 1f);

    private Motion() {
    }

    // ---------------------------------------------------------------- 动效降级

    private static long scaleCheckedAt;
    private static boolean scaleReduced;

    /**
     * 系统「动画时长缩放」为 0 时，全部自定义动效降为瞬时。
     * 所有动画入口必须走这里，不要各处自己读 Settings.Global。
     */
    static boolean reduceMotion(android.content.Context c) {
        if (c == null) return false;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - scaleCheckedAt < 1000) return scaleReduced;   // 1s 缓存，避免每帧读 Setting
        scaleCheckedAt = now;
        try {
            float s = android.provider.Settings.Global.getFloat(
                    c.getContentResolver(),
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
            scaleReduced = s == 0f;
        } catch (Throwable t) {
            scaleReduced = false;
        }
        return scaleReduced;
    }

    /** 动效时长：降级时为 0（ViewPropertyAnimator 会直接到位）。 */
    static int duration(android.content.Context c, int ms) {
        return reduceMotion(c) ? 0 : ms;
    }

    // ---------------------------------------------------------------- 按压

    /** 兼容旧调用：允许指定按下比例（内部仍走 token 时长与回弹）。 */
    static void pressable(final View v, final float customScale) {
        if (v == null) return;
        pressable(v, customScale, true);
    }

    static void pressable(View v) {
        pressable(v, true);
    }

    static void pressable(final View v, final boolean withHaptic) {
        float s = Tokens.pressScale(v.getContext());
        pressable(v, s, withHaptic);
    }

    private static void pressable(final View v, final float customScale, final boolean withHaptic) {
        if (v == null) return;
        final float down = customScale;
        final float over = Tokens.overshootScale(v.getContext());
        final int pressMs = duration(v.getContext(), Tokens.pressMs(v.getContext()));
        final int releaseMs = duration(v.getContext(), Tokens.releaseMs(v.getContext()));

        v.setOnTouchListener((view, e) -> {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) {
                // 禁用态：不缩放、不震、不拦事件
                if (!view.isEnabled()) return false;
                // 可打断：任何新按下都先取消上一段动画
                view.animate().cancel();
                view.animate().scaleX(down).scaleY(down)
                        .setDuration(pressMs).setInterpolator(SOFT).start();
                if (withHaptic) Haptics.tap(view);
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                view.animate().cancel();
                // 两段回弹：先越过 1.0 到 1.02，再落回 1.0 —— 总时长仍在 280ms 内
                view.animate().scaleX(over).scaleY(over)
                        .setDuration(releaseMs / 2).setInterpolator(SOFT)
                        .withEndAction(() -> view.animate()
                                .scaleX(1f).scaleY(1f)
                                .setDuration(releaseMs / 2)
                                .setInterpolator(SPRING)
                                .start())
                        .start();
            }
            return false;
        });
    }

    // ---------------------------------------------------------------- 入场

    /** 竖排容器逐条淡入上浮，默认 22ms 错峰。 */
    static void staggerIn(ViewGroup box) {
        if (box == null) return;
        staggerIn(box, Tokens.staggerMs(box.getContext()));
    }

    static void staggerIn(ViewGroup box, long step) {
        if (box == null) return;
        if (reduceMotion(box.getContext())) {
            for (int i = 0; i < box.getChildCount(); i++) {
                View v = box.getChildAt(i);
                if (v == null) continue;
                v.animate().cancel();
                v.setAlpha(1f);
                v.setTranslationY(0f);
            }
            return;
        }
        int ms = Tokens.enterMs(box.getContext());
        int n = box.getChildCount();
        for (int i = 0; i < n; i++) {
            View v = box.getChildAt(i);
            if (v == null || v.getVisibility() != View.VISIBLE) continue;
            v.animate().cancel();
            v.setAlpha(0f);
            v.setTranslationY(Tokens.dp(v.getContext(), 14));
            v.animate().alpha(1f).translationY(0f)
                    .setStartDelay(i * step)
                    .setDuration(ms)
                    .setInterpolator(SPRING)
                    .start();
        }
    }

    static void pop(View v) {
        if (v == null) return;
        v.animate().cancel();
        if (reduceMotion(v.getContext())) {
            v.setScaleX(1f);
            v.setScaleY(1f);
            return;
        }
        v.setScaleX(.6f);
        v.setScaleY(.6f);
        v.animate().scaleX(1f).scaleY(1f)
                .setDuration(Tokens.popMs(v.getContext()))
                .setInterpolator(SPRING).start();
    }

    // ---------------------------------------------------------------- 数值

    /** 数值变化 count-up：240ms 内从 from 滚到 to，带单位格式化。 */
    static void countUp(TextView tv, double from, double to, String fmt) {
        if (tv == null) return;
        if (reduceMotion(tv.getContext())) {
            Object running = tv.getTag(R.id.x_tag_anim);
            if (running instanceof android.animation.ValueAnimator) {
                ((android.animation.ValueAnimator) running).cancel();
            }
            tv.setTag(R.id.x_tag_anim, null);
            tv.setText(String.format(Locale.US, fmt, (float) to));
            return;
        }
        Object tag = tv.getTag(R.id.x_tag_anim);
        if (tag instanceof android.animation.ValueAnimator) {
            ((android.animation.ValueAnimator) tag).cancel();
        }
        android.animation.ValueAnimator a =
                android.animation.ValueAnimator.ofFloat((float) from, (float) to);
        a.setDuration(Tokens.countMs(tv.getContext()));
        a.setInterpolator(SOFT);
        a.addUpdateListener(anim -> tv.setText(
                String.format(Locale.US, fmt, anim.getAnimatedValue())));
        tv.setTag(R.id.x_tag_anim, a);
        a.start();
    }

    // ---------------------------------------------------------------- 触感

    static void tick(View v) {
        Haptics.tap(v);
    }

    static void tickStrong(View v) {
        Haptics.tick(v, true);
    }

    static void tickReject(View v) {
        Haptics.reject(v);
    }
}
