package com.x176.engine;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;

/**
 * 玻璃卡片背景（x_card_glass）。
 *
 * 三层，全部在 draw 内零分配：
 *   1) 底色填充（主题 surface）
 *   2) 顶部 8% 白 → 透明的竖向渐变（玻璃高光）
 *   3) 1dp 内描边高光 + 底边 1dp 暗边
 *
 * 阴影一律交给 elevation，这里不画任何硬阴影。
 *
 * 必须提供 ConstantState：本类被 {@code ripple_card_glass} 当作 &lt;item&gt; 的子 drawable。
 * RippleDrawable 的 ConstantState 由 Resources 缓存，再次 inflate 时
 * LayerDrawable.ChildDrawable 的拷贝逻辑只对「有 ConstantState」的子 drawable 调
 * newDrawable()；返回 null 时会把同一个实例共享给所有宿主，于是最后 layout 的那个
 * 视图会把 bounds 写进来，其余卡片的背景就按别人的高度画（脚本卡「背景比内容矮」的根因）。
 */
public class GlassCardDrawable extends Drawable {

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gloss = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final RectF inset = new RectF();
    private final Path clip = new Path();

    private float radius;
    private float hair;
    private int cSurface, cHair, cEdge, cGlossTop, cGlossBottom;
    private LinearGradient glossShader;
    private int builtW = -1, builtH = -1;

    /** XML 反序列化入口：DrawableInflater 只认无参构造，参数在 inflate 里补齐。 */
    public GlassCardDrawable() {
        stroke.setStyle(Paint.Style.STROKE);
        gloss.setStyle(Paint.Style.FILL);
    }

    /** 从 ConstantState 复制：每个宿主一份独立实例，bounds/alpha 互不影响。 */
    private GlassCardDrawable(GlassState s) {
        this();
        radius = s.radius;
        hair = s.hair;
        cSurface = s.surface;
        cHair = s.hairColor;
        cEdge = s.edgeColor;
        cGlossTop = s.glossTop;
        cGlossBottom = s.glossBottom;
        fill.setColor(cSurface);
        stroke.setStrokeWidth(hair);
        stroke.setColor(cHair);
        edge.setColor(cEdge);
    }

    @Override
    public ConstantState getConstantState() {
        return new GlassState(radius, hair, cSurface, cHair, cEdge, cGlossTop, cGlossBottom);
    }

    /** 不可变快照；newDrawable 只负责按同样的参数再造一份。 */
    static final class GlassState extends ConstantState {
        final float radius;
        final float hair;
        final int surface;
        final int hairColor;
        final int edgeColor;
        final int glossTop;
        final int glossBottom;

        GlassState(float radius, float hair, int surface, int hairColor, int edgeColor,
                   int glossTop, int glossBottom) {
            this.radius = radius;
            this.hair = hair;
            this.surface = surface;
            this.hairColor = hairColor;
            this.edgeColor = edgeColor;
            this.glossTop = glossTop;
            this.glossBottom = glossBottom;
        }

        @Override
        public Drawable newDrawable() {
            return new GlassCardDrawable(this);
        }

        @Override
        public Drawable newDrawable(android.content.res.Resources res) {
            return new GlassCardDrawable(this);
        }

        @Override
        public int getChangingConfigurations() {
            return 0;
        }
    }

    @Override
    public void inflate(android.content.res.Resources r,
                        org.xmlpull.v1.XmlPullParser parser,
                        AttributeSet attrs,
                        android.content.res.Resources.Theme theme)
            throws org.xmlpull.v1.XmlPullParserException, java.io.IOException {
        super.inflate(r, parser, attrs, theme);
        radius = r.getDimension(R.dimen.x_r_card);
        hair = r.getDimension(R.dimen.x_hairline);
        try {
            cHair = r.getColor(R.color.x_hairline, theme);
            cEdge = r.getColor(R.color.x_edge_dark, theme);
        } catch (Throwable ignored) {
            cHair = 0x1FFFFFFF;
            cEdge = 0x33000000;
        }
        cGlossTop = 0x14FFFFFF;
        cGlossBottom = 0x00FFFFFF;
        int surface = 0xFF121216;
        if (theme != null) {
            android.util.TypedValue tv = new android.util.TypedValue();
            if (theme.resolveAttribute(R.attr.x_surface, tv, true)) surface = tv.data;
            if (theme.resolveAttribute(R.attr.x_card_hairline, tv, true)) cHair = tv.data;
            if (theme.resolveAttribute(R.attr.x_card_edge, tv, true)) cEdge = tv.data;
            if (theme.resolveAttribute(R.attr.x_card_gloss_top, tv, true)) cGlossTop = tv.data;
            if (theme.resolveAttribute(R.attr.x_card_gloss_bottom, tv, true)) cGlossBottom = tv.data;
        }
        cSurface = surface;

        fill.setColor(cSurface);
        stroke.setStrokeWidth(hair);
        stroke.setColor(cHair);
        edge.setColor(cEdge);
    }

    /** 允许外部指定圆角（hero 卡用 28dp）。 */
    public void setRadiusPx(float r) {
        radius = r;
        builtW = -1;
        invalidateSelf();
    }

    @Override
    protected void onBoundsChange(android.graphics.Rect b) {
        super.onBoundsChange(b);
        builtW = -1;   // 尺寸变了，下次 draw 重建 shader
    }

    private void build(int w, int h) {
        if (w == builtW && h == builtH) return;
        builtW = w;
        builtH = h;
        glossShader = new LinearGradient(0, 0, 0, h,
                new int[]{cGlossTop, cGlossBottom},
                new float[]{0f, .62f}, Shader.TileMode.CLAMP);
        gloss.setShader(glossShader);
    }

    @Override
    public void draw(Canvas canvas) {
        android.graphics.Rect b = getBounds();
        int w = b.width(), h = b.height();
        if (w <= 0 || h <= 0) return;
        build(w, h);

        rect.set(b);

        // 1) 底
        canvas.drawRoundRect(rect, radius, radius, fill);

        // 2) 顶部高光渐变（按圆角裁剪，避免四角溢出）
        canvas.save();
        clip.reset();
        clip.addRoundRect(rect, radius, radius, Path.Direction.CW);
        canvas.clipPath(clip);
        canvas.drawRect(rect, gloss);
        canvas.restore();

        // 3) 内描边（0.5dp 内缩，让 1dp 线落在卡内）
        inset.set(rect);
        inset.inset(hair / 2f, hair / 2f);
        canvas.drawRoundRect(inset, radius - hair / 2f, radius - hair / 2f, stroke);

        // 4) 底边 1dp 暗边
        canvas.drawRect(b.left + radius * .5f, b.bottom - hair,
                b.right - radius * .5f, b.bottom, edge);
    }

    @Override
    public void setAlpha(int alpha) {
        fill.setAlpha(alpha);
    }

    @Override
    public void setColorFilter(ColorFilter cf) {
        fill.setColorFilter(cf);
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

}
