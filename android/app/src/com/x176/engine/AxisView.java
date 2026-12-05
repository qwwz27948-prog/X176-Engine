package com.x176.engine;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

/**
 * 24dp 刻度条：5 个等分标签，随电平上限切换做 180ms 交叉淡入。
 *
 * 所有字符串在类加载时建好；onDraw 只取引用，不 new 任何对象。
 */
public class AxisView extends View {

    private static final int STEPS = 5;
    private static final float[] POS = {0f, .25f, .5f, .75f, 1f};

    /** LABELS[topIndex][i]，topIndex 0=-24dB 档 … 4=0dB 档。 */
    private static final String[][] LABELS = new String[5][STEPS];

    static {
        for (int k = 0; k < 5; k++) {
            float top = -24f + k * 6f;
            float span = top - (-60f);
            for (int i = 0; i < STEPS; i++) {
                int v = Math.round(-60f + span * i / (STEPS - 1));
                LABELS[k][i] = String.valueOf(v);
            }
        }
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int shown = 4;
    private int fading = -1;
    private long fadeAt;
    private float fadeAlpha = 1f;

    public AxisView(Context c, AttributeSet attrs) {
        super(c, attrs);
        setWillNotDraw(false);
        paint.setAntiAlias(true);
        paint.setColor(Themes.color(c, R.attr.x_text_3));
        paint.setTypeface(Themes.serif(c));
        paint.setFontFeatureSettings("tnum");
        paint.setTextSize(Tokens.dp(c, 10f));
    }

    public void setTopIndex(int idx) {
        if (idx == shown && fading < 0) return;
        if (Motion.reduceMotion(getContext())) {
            shown = idx;
            fading = -1;
            fadeAlpha = 1f;
            invalidate();
            return;
        }
        fading = shown;
        shown = idx;
        fadeAt = android.os.SystemClock.uptimeMillis();
        fadeAlpha = 0f;
        postInvalidateOnAnimation();
    }

    @Override
    protected void onDetachedFromWindow() {
        fading = -1;
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;

        Paint.FontMetrics fm = paint.getFontMetrics();
        float baseline = h / 2f - (fm.ascent + fm.descent) / 2f;
        int left = getPaddingLeft();
        int right = w - getPaddingRight();
        float usable = right - left;

        long now = android.os.SystemClock.uptimeMillis();
        if (fading >= 0) {
            fadeAlpha = Math.min(1f, (now - fadeAt) / 180f);
            if (fadeAlpha >= 1f) fading = -1;
        }

        if (fading >= 0) {
            paint.setAlpha((int) (255 * (1f - fadeAlpha)));
            drawRow(canvas, fading, left, usable, baseline);
            paint.setAlpha((int) (255 * fadeAlpha));
            drawRow(canvas, shown, left, usable, baseline);
            postInvalidateOnAnimation();
        } else {
            paint.setAlpha(255);
            drawRow(canvas, shown, left, usable, baseline);
        }
    }

    private void drawRow(Canvas canvas, int idx, int left, float usable, float baseline) {
        String[] row = LABELS[idx < 0 ? 0 : (idx > 4 ? 4 : idx)];
        for (int i = 0; i < STEPS; i++) {
            float x = left + usable * POS[i];
            float tw = paint.measureText(row[i]);
            float dx;
            if (i == 0) {
                dx = x;                       // 左端贴左边
            } else if (i == STEPS - 1) {
                dx = x - tw;                  // 右端贴右边
            } else {
                dx = x - tw / 2f;             // 中间居中
            }
            canvas.drawText(row[i], dx, baseline, paint);
        }
    }
}
