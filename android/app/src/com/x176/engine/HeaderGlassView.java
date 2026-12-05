package com.x176.engine;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.os.Build;
import android.util.AttributeSet;
import android.view.View;

/**
 * 顶部毛玻璃条（64dp，不参与内容测量）。
 *
 * API 31+：把下方内容抓进一张 1/6 缩略图，再交给 RenderEffect 真正模糊；
 * API 26–30：不做抓取，退化为竖向渐变 scrim（按滚动距离 0→1）。
 *
 * 只覆盖 64dp，且 clickable=false —— 触摸事件继续下发给设置按钮。
 */
public class HeaderGlassView extends View {

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint scrim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final android.graphics.Rect dst = new android.graphics.Rect();

    private View source;
    private Bitmap small;
    private Canvas smallCanvas;
    private float progress;
    private boolean blurReady;

    public HeaderGlassView(Context c, AttributeSet attrs) {
        super(c, attrs);
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        scrim.setShader(null);
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                setRenderEffect(RenderEffect.createBlurEffect(18f, 18f, Shader.TileMode.CLAMP));
                blurReady = true;
            } catch (Throwable ignored) {
                blurReady = false;
            }
        }
    }

    public void setSource(View v) {
        source = v;
    }

    /** 0 = 完全透明（回顶即隐藏），1 = 完全出现。 */
    public void setProgress(float p) {
        if (p < 0) p = 0;
        if (p > 1) p = 1;
        if (Math.abs(p - progress) < 0.01f) return;
        progress = p;
        setVisibility(p <= 0.01f ? INVISIBLE : VISIBLE);
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        if (w > 0 && h > 0 && Build.VERSION.SDK_INT >= 31) {
            small = Bitmap.createBitmap(Math.max(1, w / 6), Math.max(1, h / 6),
                    Bitmap.Config.ARGB_8888);
            smallCanvas = new Canvas(small);
        }
        scrim.setShader(new LinearGradient(0, 0, 0, h,
                Themes.color(getContext(), R.attr.x_bg),
                withAlpha(Themes.color(getContext(), R.attr.x_bg), 0),
                Shader.TileMode.CLAMP));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (progress <= 0.01f) return;

        int w = getWidth(), h = getHeight();
        int a = (int) (progress * 255);

        if (blurReady && source != null && small != null && smallCanvas != null) {
            smallCanvas.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
            smallCanvas.save();
            smallCanvas.scale(1 / 6f, 1 / 6f);
            smallCanvas.clipRect(0, 0, w * 6, h * 6);
            try {
                source.draw(smallCanvas);
            } catch (Throwable ignored) {
            }
            smallCanvas.restore();
            paint.setAlpha(a);
            dst.set(0, 0, w, h);
            canvas.drawBitmap(small, null, dst, paint);
        } else {
            scrim.setAlpha(a);
            canvas.drawRect(0, 0, w, h, scrim);
        }
    }

    private static int withAlpha(int c, int alpha) {
        return (c & 0x00FFFFFF) | (alpha << 24);
    }
}
