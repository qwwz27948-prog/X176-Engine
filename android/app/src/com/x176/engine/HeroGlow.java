package com.x176.engine;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;

/**
 * Hero 卡的径向光晕：以按压位置为中心，紫→金→透明。
 *
 * 关键点：它实现了 Drawable 的 hotspot 协议，所以被 LayerDrawable 包裹后，
 * 只要在触摸事件里调 layer.setHotspot(x, y)，光晕就会跟着手指走。
 * 半径固定 120dp（token: x_glow_r），颜色三段（token: x_glow_*）。
 */
public class HeroGlow extends Drawable {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();
    private final RectF boundsRect = new RectF();
    private final float radius;
    private final float corner;
    private final int cPurple, cGold, cFade;

    private float hotX = -1e5f;
    private float hotY = -1e5f;
    private float glowAlpha = 0f;
    private RadialGradient gradient;

    public HeroGlow(Context c) {
        ctx = c;
        radius = Tokens.px(c, R.dimen.x_glow_r);
        // 与 hero 卡同源的圆角 token，保证裁剪轮廓和卡片外框严丝合缝
        corner = Tokens.px(c, R.dimen.x_r_hero);
        cPurple = Themes.color(c, R.attr.x_glow_purple);
        cGold = Themes.color(c, R.attr.x_glow_gold);
        cFade = Themes.color(c, R.attr.x_glow_fade);
    }

    /** 0..1，跟着按压力度淡入淡出。 */
    public void setGlowAlpha(float a) {
        glowAlpha = a < 0 ? 0 : (a > 1 ? 1 : a);
        invalidateSelf();
    }

    @Override
    public void setHotspot(float x, float y) {
        // 累计位移 < 4px 不重建 shader：hotX/hotY 只在重建时更新，
        // 所以这里是「距上次重建」的累计位移，而不是逐帧增量。
        if (Math.abs(x - hotX) + Math.abs(y - hotY) < 4f) return;
        hotX = x;
        hotY = y;
        build();
        invalidateSelf();
    }

    private final android.content.Context ctx;
    private float tintShift;
    private long lastShiftAt;
    private final float[] hsvTmp = new float[3];

    /** 色相微调：±16°，只改 hue，保留原 alpha/S/V（预分配数组，不每帧 new）。 */
    public void setTintShift(float hueDeg) {
        if (Motion.reduceMotion(ctx)) hueDeg = 0f;
        if (Math.abs(hueDeg - tintShift) < .5f) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastShiftAt < 120) return;
        lastShiftAt = now;
        tintShift = hueDeg;
        build();
        invalidateSelf();
    }

    private int shifted(int color) {
        if (tintShift == 0f) return color;
        android.graphics.Color.colorToHSV(color, hsvTmp);
        hsvTmp[0] = (hsvTmp[0] + tintShift + 360f) % 360f;
        return android.graphics.Color.HSVToColor(android.graphics.Color.alpha(color), hsvTmp);
    }

    private void build() {
        gradient = new RadialGradient(hotX, hotY, radius,
                new int[]{shifted(cPurple), shifted(cGold), shifted(cFade)},
                new float[]{0f, .48f, 1f},
                Shader.TileMode.CLAMP);
    }

    @Override
    public void draw(Canvas canvas) {
        if (glowAlpha <= 0.01f || gradient == null) return;
        paint.setShader(gradient);
        paint.setAlpha((int) (glowAlpha * 255));
        canvas.save();
        // 按 hero 卡圆角裁剪：clipRect 会在四个角漏光
        boundsRect.set(getBounds());
        clip.reset();
        clip.addRoundRect(boundsRect, corner, corner, Path.Direction.CW);
        canvas.clipPath(clip);
        canvas.drawCircle(hotX, hotY, radius, paint);
        canvas.restore();
    }

    @Override
    public void setAlpha(int alpha) {
        glowAlpha = alpha / 255f;
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter cf) {
        paint.setColorFilter(cf);
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
