package com.x176.engine;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/**
 * 点火覆盖层（对应 HTML 的 .blast / .sweep / .sparks）。
 *
 * 一条时间轴同时驱动三件事：
 *   0–700 ms    冲击波：径向白光从 50%/32% 炸开，alpha 0 → .58 → 0
 *   40–1000 ms  顶边流光：2dp 渐变光带从左扫到右
 *   20–1110 ms  火花：4 点从卡片底部飞散
 *
 * 一次 play() 只跑 1.25 s，结束就自己停下，不常驻刷新。
 */
public class IgniteOverlay extends View {

    private static final long TOTAL = 1250;
    private static final float[] SX = {-62, -20, 28, 66};
    private static final float[] SY = {-54, -78, -70, -42};
    private static final long[] SDELAY = {20, 100, 60, 140};

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int accent2;
    private final float density;

    private long t0 = -1;
    private boolean active;

    public IgniteOverlay(Context c, AttributeSet attrs) {
        super(c, attrs);
        density = getResources().getDisplayMetrics().density;
        accent2 = Themes.color(c, R.attr.x_accent_2);
        setWillNotDraw(false);
    }

    public void play() {
        t0 = SystemClock.uptimeMillis();
        active = true;
        invalidate();
    }

    public void stop() {
        active = false;
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        active = false;
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!active || t0 < 0) return;
        long e = SystemClock.uptimeMillis() - t0;
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;

        if (e < 700) drawBlast(canvas, w, h, e / 700f);
        if (e >= 40 && e < 1000) drawSweep(canvas, w, (e - 40) / 960f);
        if (e < 1110) drawSparks(canvas, w, h, e);

        if (e >= TOTAL) {
            active = false;
            return;
        }
        postInvalidateOnAnimation();
    }

    /** 冲击波：白光 + 一圈 accent-2 的晕 */
    private void drawBlast(Canvas canvas, int w, int h, float p) {
        float scale = .86f + .26f * ease(p);
        float alpha = p < .12f ? (p / .12f) * .58f : .58f * (1f - (p - .12f) / .88f);
        if (alpha <= 0) return;
        float cx = w * .5f, cy = h * .32f, rad = w * .56f * scale;

        int inner = blend(Color.WHITE, accent2, .48f, alpha);
        int mid = blend(accent2, accent2, 0f, alpha * .82f);
        paint.setShader(new RadialGradient(cx, cy, Math.max(1f, rad),
                new int[]{inner, mid, Color.TRANSPARENT},
                new float[]{0f, .26f, .70f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, rad, paint);
        paint.setShader(null);
    }

    /** 顶边流光：2dp 渐变光带 */
    private void drawSweep(Canvas canvas, int w, float p) {
        float alpha = p < .14f ? p / .14f : (p > .74f ? (1f - p) / .26f : 1f);
        if (alpha <= 0) return;
        float cx = w * (-.04f + 1.08f * p);
        float half = w * .5f;
        float band = Tokens.dp(getContext(), 2f);

        paint.setShader(new LinearGradient(cx - half, 0, cx + half, 0,
                new int[]{Color.TRANSPARENT, alphaOf(accent2, .78f * alpha),
                        alphaOf(Color.WHITE, alpha), alphaOf(accent2, .78f * alpha),
                        Color.TRANSPARENT},
                new float[]{0f, .26f, .5f, .74f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, w, band, paint);
        paint.setShader(null);
    }

    /** 火花：4 点从底部中心飞散，逐渐缩小 */
    private void drawSparks(Canvas canvas, int w, int h, long e) {
        float cx = w / 2f, cy = h;
        for (int i = 0; i < SX.length; i++) {
            long s = e - SDELAY[i];
            if (s < 0 || s >= 860) continue;
            float p = s / 860f;
            float alpha = p < .14f ? p / .14f : (1f - (p - .14f) / .86f);
            float travel = 1f - (1f - p) * (1f - p);
            float x = cx + Tokens.dp(getContext(), SX[i] * travel);
            float y = cy + Tokens.dp(getContext(), SY[i] * travel);
            float r = Math.max(.4f, Tokens.dp(getContext(), 2.5f * (1f - .84f * p)));

            paint.setShader(new RadialGradient(x, y, Math.max(1f, r * 2.2f),
                    new int[]{alphaOf(Color.WHITE, alpha),
                            alphaOf(accent2, alpha * .72f), Color.TRANSPARENT},
                    new float[]{0f, .52f, 1f}, Shader.TileMode.CLAMP));
            canvas.drawCircle(x, y, r * 2.2f, paint);
            paint.setShader(null);
        }
    }

    private static float ease(float p) {
        return 1f - (1f - p) * (1f - p);
    }

    private static int alphaOf(int color, float a) {
        int al = (int) (Math.max(0f, Math.min(1f, a)) * 255);
        return (al << 24) | (color & 0x00FFFFFF);
    }

    private static int blend(int a, int b, float t, float alpha) {
        int r = (int) (Color.red(a) + (Color.red(b) - Color.red(a)) * t);
        int g = (int) (Color.green(a) + (Color.green(b) - Color.green(a)) * t);
        int bl = (int) (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t);
        int al = (int) (Math.max(0f, Math.min(1f, alpha)) * 255);
        return (al << 24) | (r << 16) | (g << 8) | bl;
    }
}
