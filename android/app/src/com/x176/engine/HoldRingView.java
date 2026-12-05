package com.x176.engine;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

/**
 * 主按钮长按蓄力环。
 *
 * 沿电源键的胶囊轮廓描边（不是圆环）：700ms 线性到满格；松手未满格 160ms 回弹；
 * 满格后 220ms 放大 1.12 + 淡出。
 * 空闲态零回调：只有 CHARGING / REBOUND / BLOOM 三态会 postInvalidateOnAnimation。
 * onDraw 不 new 任何对象（Paint / RectF / Path 预分配）。
 */
public class HoldRingView extends View {

    private static final long CHARGE_MS = 700L;
    private static final long REBOUND_MS = 160L;
    private static final long BLOOM_MS = 220L;
    private static final long STEP_MS = 140L;

    private static final int IDLE = 0, CHARGING = 1, REBOUND = 2, BLOOM = 3;

    private final Paint base = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private final Path outline = new Path();
    private final Path partial = new Path();
    private final PathMeasure pm = new PathMeasure();
    private int lastW, lastH;

    private int state = IDLE;
    private long t0;
    private float progress;
    private float fromProgress;
    private float alpha = 1f;
    private float scale = 1f;
    private boolean fired;

    private Runnable onFull;

    public HoldRingView(Context c, AttributeSet attrs) {
        super(c, attrs);
        setWillNotDraw(false);
        setClickable(false);
        setFocusable(false);

        base.setStyle(Paint.Style.STROKE);
        base.setStrokeWidth(Tokens.dp(c, 2f));
        base.setColor(c.getResources().getColor(R.color.x_line, c.getTheme()));
        base.setAlpha(51);

        arc.setStyle(Paint.Style.STROKE);
        arc.setStrokeWidth(Tokens.dp(c, 2f));
        arc.setStrokeCap(Paint.Cap.ROUND);
        arc.setColor(c.getResources().getColor(R.color.x_peak_in, c.getTheme()));
    }

    public void setOnFull(Runnable r) {
        onFull = r;
    }

    /** 按下开始蓄力。 */
    public void startCharge() {
        state = CHARGING;
        t0 = android.os.SystemClock.uptimeMillis();
        progress = 0f;
        alpha = 1f;
        scale = 1f;
        fired = false;
        invalidate();
        postInvalidateOnAnimation();
    }

    /** 松手未满格：160ms 回弹到 0，结束后停止一切回调。 */
    public void cancelCharge() {
        if (state != CHARGING) return;
        state = REBOUND;
        t0 = android.os.SystemClock.uptimeMillis();
        fromProgress = progress;
        postInvalidateOnAnimation();
    }

    @Override
    protected void onDetachedFromWindow() {
        state = IDLE;
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (state == IDLE) return;

        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;

        long now = android.os.SystemClock.uptimeMillis();
        long dt = now - t0;
        boolean reduce = Motion.reduceMotion(getContext());

        if (state == CHARGING) {
            if (reduce) {
                // 无插值：每 140ms 跳一格，共 5 格
                int step = (int) Math.min(5, dt / STEP_MS);
                progress = step / 5f;
            } else {
                progress = Math.min(1f, dt / (float) CHARGE_MS);
            }
            if (progress >= 1f && !fired) {
                fired = true;
                if (onFull != null) onFull.run();
                if (reduce) {
                    state = IDLE;
                    progress = 0f;
                    invalidate();
                    return;
                }
                state = BLOOM;
                t0 = now;
            }
        } else if (state == REBOUND) {
            float k = Math.min(1f, dt / (float) REBOUND_MS);
            progress = fromProgress * (1f - k);
            if (k >= 1f) {
                state = IDLE;
                progress = 0f;
                invalidate();
                return;
            }
        } else if (state == BLOOM) {
            float k = Math.min(1f, dt / (float) BLOOM_MS);
            scale = 1f + .12f * k;
            alpha = 1f - k;
            if (k >= 1f) {
                state = IDLE;
                progress = 0f;
                scale = 1f;
                alpha = 1f;
                invalidate();
                return;
            }
        }

        float pad = Tokens.dp(getContext(), 1.5f);
        if (w != lastW || h != lastH) {
            lastW = w;
            lastH = h;
            oval.set(pad, pad, w - pad, h - pad);
            float rad = oval.height() / 2f;
            outline.reset();
            outline.addRoundRect(oval, rad, rad, Path.Direction.CW);
        }

        float cx = w / 2f, cy = h / 2f;
        canvas.save();
        canvas.scale(scale, scale, cx, cy);

        base.setAlpha((int) (51 * alpha));
        canvas.drawPath(outline, base);

        if (progress > 0f) {
            pm.setPath(outline, false);
            partial.reset();
            pm.getSegment(0f, pm.getLength() * progress, partial, true);
            arc.setAlpha((int) (255 * alpha));
            canvas.drawPath(partial, arc);
        }
        canvas.restore();

        if (state != IDLE) postInvalidateOnAnimation();
    }
}
