package com.x176.engine;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.view.View;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 「调音行为」可视化：把脚本里启用的 EQ 节点 + 输出增益画成一条复合频响。
 *
 * <p>读的是脚本本身（set_p_eq / node_begin / 参数），所以旋钮一动，图上立刻能看到
 * 哪一段被抬/压了多少 —— 这就是「让用户知道自己在做什么」。
 *
 * <p>中线 = mid（中置），虚线 = side（侧声道）。两者权重不同正是 M/S 调音的关键。
 */
public final class TuningCurveView extends View {

    private static final float F_LO = 20f, F_HI = 20000f;

    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint zero = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint midPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sidePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint accentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path midPath = new Path();
    private final Path sidePath = new Path();
    private final Path accentPath = new Path();
    private final Path area = new Path();
    private final boolean paper;

    private List<EelParams.Band> bands = Collections.emptyList();
    private Map<String, Double> values = Collections.emptyMap();
    private double outGain;
    private boolean hasBands;
    private float range = 12f;
    private int cGrid, cZero, cText, cMid, cSide;
    private float density;

    public TuningCurveView(Context c) {
        this(c, null);
    }

    /** XML 里用的是 <com.x176.engine.TuningCurveView>，必须留 (Context, AttributeSet) 且类与构造器 public。 */
    public TuningCurveView(Context c, android.util.AttributeSet attrs) {
        super(c, attrs);
        density = getResources().getDisplayMetrics().density;
        paper = Themes.isPaper(c);
        cGrid = Themes.color(c, R.attr.x_stroke);
        cZero = Themes.color(c, paper ? R.attr.x_text_2 : R.attr.x_text_3);
        cText = Themes.color(c, R.attr.x_text_3);
        cMid = Themes.color(c, paper ? R.attr.x_text_2 : R.attr.x_accent);
        cSide = Themes.color(c, paper ? R.attr.x_text_3 : R.attr.x_accent_2);
        grid.setStyle(Paint.Style.STROKE);
        grid.setStrokeWidth((paper ? .8f : 1f) * density);
        grid.setColor(cGrid);
        if (paper) grid.setAlpha(120);
        zero.setStyle(Paint.Style.STROKE);
        zero.setStrokeWidth((paper ? .9f : 1f) * density);
        zero.setColor(cZero);
        if (paper) zero.setAlpha(150);
        text.setColor(cText);
        text.setTextSize((paper ? 8.2f : 9f) * density);
        text.setTypeface(Themes.mono(c));
        midPaint.setStyle(Paint.Style.STROKE);
        midPaint.setStrokeWidth((paper ? 1.25f : 2.4f) * density);
        midPaint.setColor(cMid);
        midPaint.setStrokeCap(Paint.Cap.ROUND);
        sidePaint.setStyle(Paint.Style.STROKE);
        sidePaint.setStrokeWidth((paper ? 1f : 1.6f) * density);
        sidePaint.setColor(cSide);
        if (paper) sidePaint.setAlpha(120);
        sidePaint.setPathEffect(new android.graphics.DashPathEffect(
                new float[]{3f * density, 3f * density}, 0));
        sidePaint.setStrokeCap(Paint.Cap.ROUND);
        accentPaint.setStyle(Paint.Style.STROKE);
        accentPaint.setStrokeWidth(1.8f * density);
        accentPaint.setColor(Themes.color(c, R.attr.x_accent));
        accentPaint.setStrokeCap(Paint.Cap.ROUND);
        fill.setStyle(Paint.Style.FILL);
    }

    void setData(List<EelParams.Band> bands, Map<String, Double> values, double outGain) {
        this.bands = bands == null ? Collections.<EelParams.Band>emptyList() : bands;
        this.values = values == null ? Collections.<String, Double>emptyMap() : values;
        this.outGain = outGain;
        hasBands = !this.bands.isEmpty();
        invalidate();
    }

    boolean hasBands() {
        return hasBands;
    }

    @Override
    protected void onDraw(Canvas cv) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float pl = 4f * density, pr = 4f * density, pt = 10f * density, pb = 14f * density;
        float iw = w - pl - pr, ih = h - pt - pb;
        if (iw <= 0 || ih <= 0) return;

        // dB 量程：至少 ±3，最多 ±24，包住曲线
        float mx = 3f;
        int steps = (int) iw;
        for (int i = 0; i <= steps; i += 2) {
            double f = freqAt(i / (double) steps);
            if (!hasBands) break;
            double v = EelParams.response(bands, values, f, false)[0] + outGain;
            double s = EelParams.response(bands, values, f, true)[0] + outGain;
            mx = Math.max(mx, (float) Math.abs(v));
            mx = Math.max(mx, (float) Math.abs(s));
        }
        range = Math.min(24f, Math.max(3f, (float) (Math.ceil(mx / 3f) * 3f)));
        float parent = ih / 2f / range;

        // 网格：0dB 实线，±range/2 虚线，频率刻度
        float y0 = pt + ih / 2f;
        cv.drawLine(pl, y0, w - pr, y0, zero);
        for (int k = -2; k <= 2; k += 2) {
            float y = y0 - k * parent * (range / 2f) / 2f;
            if (Math.abs(y - y0) < 1f) continue;
            cv.drawLine(pl, y, w - pr, y, grid);
        }
        String[] fl = {"20", "100", "1k", "10k"};
        float[] fn = {20f, 100f, 1000f, 10000f};
        for (int i = 0; i < fl.length; i++) {
            float x = pl + (float) (Math.log(fn[i] / F_LO) / Math.log(F_HI / F_LO)) * iw;
            cv.drawLine(x, pt, x, pt + ih, grid);
            cv.drawText(fl[i], x - 4f * density, h - 3f * density, text);
        }

        if (!hasBands) {
            cv.drawText("未发现可解析的 EQ 节点", pl + 8f * density, y0 - 6f * density, text);
            return;
        }

        midPath.reset();
        sidePath.reset();
        boolean anySide = false;
        for (int i = 0; i <= steps; i++) {
            double f = freqAt(i / (double) steps);
            float x = pl + iw * i / steps;
            double vm = EelParams.response(bands, values, f, false)[0] + outGain;
            double vs = EelParams.response(bands, values, f, true)[0] + outGain;
            if (Math.abs(vs - vm) > 1e-6) anySide = true;
            float ym = y0 - (float) vm * parent;
            float ys = y0 - (float) vs * parent;
            if (i == 0) {
                midPath.moveTo(x, ym);
                sidePath.moveTo(x, ys);
            } else {
                midPath.lineTo(x, ym);
                sidePath.lineTo(x, ys);
            }
        }
        if (paper) {
            // 纸页：墨色底线 + 工程橙强调段，不铺渐变填充
            cv.drawPath(midPath, midPaint);
            accentPath.reset();
            boolean pen = false;
            for (int i = 0; i <= steps; i++) {
                double f = freqAt(i / (double) steps);
                float x = pl + iw * i / steps;
                double vm = EelParams.response(bands, values, f, false)[0] + outGain;
                float ym = y0 - (float) vm * parent;
                if (Math.abs(vm) > .08) {
                    if (!pen) {
                        accentPath.moveTo(x, ym);
                        pen = true;
                    } else {
                        accentPath.lineTo(x, ym);
                    }
                } else {
                    pen = false;
                }
            }
            if (anySide) cv.drawPath(sidePath, sidePaint);
            cv.drawPath(accentPath, accentPaint);
            return;
        }

        // 填充：中线以下的淡紫渐隐
        area.set(midPath);
        area.lineTo(pl + iw, y0);
        area.lineTo(pl, y0);
        area.close();
        fill.setShader(new LinearGradient(0, pt, 0, pt + ih,
                (cMid & 0x00FFFFFF) | 0x33000000, 0x00000000, Shader.TileMode.CLAMP));
        cv.drawPath(area, fill);
        fill.setShader(null);

        if (anySide) cv.drawPath(sidePath, sidePaint);
        cv.drawPath(midPath, midPaint);
    }

    private static double freqAt(double t) {
        return F_LO * Math.pow(F_HI / F_LO, t);
    }
}
