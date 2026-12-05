package com.x176.engine;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/**
 * Hero 里的 EQ 视觉：一条平滑曲线（不是柱子）。
 *
 * 三段状态：
 *   ignite()  → 碎裂上喷（每节点 24 ms 错峰，600 ms 落定）
 *   settle()  → 稳态呼吸：4 s 一个周期，振幅 8%，SOFT 插值（token: x_dur_breathe / x_breathe_amp）
 *   exhale()  → 逆序泄气
 *
 * 曲线本身用 Catmull-Rom 转三次贝塞尔，描边是横向渐变（accent-2 → accent → accent-deep），
 * 下方叠一层纵向渐隐填充，节点画小圆点。
 */
public class EqView extends View {

    private static final int BARS = 12;
    private static final float[] BASE = {42, 62, 78, 54, 88, 70, 96, 64, 80, 50, 66, 38};

    /* 碎裂上喷的关键帧 */
    private static final float[] BU = {0f, .30f, .52f, .74f, 1f};
    private static final float[] BSY = {.06f, 1.16f, .84f, 1.05f, 1f};
    private static final float[] BTY = {22f, -5f, 2f, -1f, 0f};

    private static final int IDLE = 0, BURST = 1, BREATHE = 2, EXHALE = 3, STATIC = 4;

    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint accent = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final Path area = new Path();
    private final Path wavePath = new Path();
    private final Path accentPath = new Path();
    private final Paint wavePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private boolean running;
    private float waveMix;
    private android.animation.ValueAnimator mixAnim;
    private final float[] amp = new float[BARS];
    private final float[] px = new float[BARS];
    private final float[] py = new float[BARS];
    private final float[] fromAmp = new float[BARS];

    private int state = IDLE;
    private long t0;
    private int cTop, cMid, cBot, cAccent;
    private float density;
    private float strokeW, dotR;
    private int breatheMs;
    private float breatheAmp;
    private final boolean paper;

    public EqView(Context c, AttributeSet attrs) {
        super(c, attrs);
        density = getResources().getDisplayMetrics().density;
        paper = Themes.isPaper(c);
        cTop = Themes.color(c, paper ? R.attr.x_text_2 : R.attr.x_accent_2);
        cMid = Themes.color(c, paper ? R.attr.x_text_2 : R.attr.x_accent);
        cBot = Themes.color(c, paper ? R.attr.x_text_2 : R.attr.x_accent_deep);
        cAccent = Themes.color(c, R.attr.x_accent);
        strokeW = Tokens.dp(c, paper ? 1.1f : 2.2f);
        dotR = Tokens.dp(c, paper ? 1.5f : 1.9f);
        breatheMs = Tokens.breatheMs(c);
        breatheAmp = Tokens.breatheAmp(c);

        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(strokeW);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);

        wavePaint.setStyle(Paint.Style.STROKE);
        wavePaint.setStrokeWidth(strokeW);
        wavePaint.setStrokeCap(Paint.Cap.ROUND);
        wavePaint.setStrokeJoin(Paint.Join.ROUND);
        fill.setStyle(Paint.Style.FILL);
        dot.setColor(cTop);
        if (paper) {
            accent.setStyle(Paint.Style.STROKE);
            accent.setStrokeWidth(Tokens.dp(c, 1.6f));
            accent.setStrokeCap(Paint.Cap.ROUND);
            accent.setStrokeJoin(Paint.Join.ROUND);
            accent.setColor(cAccent);
            grid.setStyle(Paint.Style.STROKE);
            grid.setStrokeWidth(Math.max(1f, Tokens.dp(c, .6f)));
            grid.setColor(withAlpha(cTop, 32));
        }
        setWillNotDraw(false);
    }

    // ------------------------------------------------------------------ 状态

    public void ignite() {
        state = BURST;
        t0 = SystemClock.uptimeMillis();
        removeCallbacks(tick);
        invalidate();
        postOnAnimation(tick);
    }

    public void settle() {
        // 系统关掉了动画：停在满幅静态曲线，不起循环
        if (Motion.reduceMotion(getContext())) {
            state = STATIC;
            removeCallbacks(tick);
            invalidate();
            return;
        }
        state = BREATHE;
        t0 = SystemClock.uptimeMillis();
        removeCallbacks(tick);
        invalidate();
        postDelayed(tick, 16);
    }

    public void exhale() {
        captureCurrent();
        state = EXHALE;
        t0 = SystemClock.uptimeMillis();
        removeCallbacks(tick);
        invalidate();
        postOnAnimation(tick);
    }

    public void reset() {
        state = IDLE;
        removeCallbacks(tick);
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(tick);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        // shader 只和尺寸有关，缓存起来，避免每帧重建
        if (paper) {
            stroke.setShader(null);
            stroke.setColor(cTop);
            fill.setShader(null);
            fill.setColor(Color.TRANSPARENT);
            wavePaint.setShader(null);
            wavePaint.setColor(cTop);
        } else {
            stroke.setShader(new LinearGradient(0, 0, Math.max(1, w), 0,
                    new int[]{cTop, cMid, cBot}, new float[]{0f, .55f, 1f}, Shader.TileMode.CLAMP));
            fill.setShader(new LinearGradient(0, 0, 0, Math.max(1, h),
                    new int[]{withAlpha(cMid, 0x46), withAlpha(cBot, 0x00)},
                    null, Shader.TileMode.CLAMP));
            wavePaint.setShader(stroke.getShader());
        }
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (state == IDLE) return;
            invalidate();
            long e = SystemClock.uptimeMillis() - t0;
            if (state == BURST) {
                if (e > 600 + 11 * 24 + 40) {
                    settle();
                    return;
                }
                postOnAnimation(this);
            } else if (state == EXHALE) {
                if (e > 1150 + 11 * 45 + 60) {
                    state = IDLE;
                    invalidate();
                    return;
                }
                postOnAnimation(this);
            } else {
                postDelayed(this, 16);
            }
        }
    };

    /** 把「此刻」的呼吸相位记下来，泄气从这里开始，避免跳变。 */
    private void captureCurrent() {
        if (state != BREATHE) {
            for (int i = 0; i < BARS; i++) fromAmp[i] = 1f;
            return;
        }
        float e = (SystemClock.uptimeMillis() - t0) / 1000f;
        for (int i = 0; i < BARS; i++) {
            fromAmp[i] = breath(i, e);
        }
    }

    /** 4 s 一个周期、振幅 8% 的呼吸；用 SOFT 插值把三角波磨圆。 */
    private float breath(int i, float e) {
        float period = breatheMs / 1000f;
        float u = (e - i * .075f) / period;
        u -= (float) Math.floor(u);
        float tri = u < .5f ? u * 2f : (1f - u) * 2f;
        float eased = Motion.SOFT.getInterpolation(tri);
        return 1f + breatheAmp * (eased * 2f - 1f);
    }

    // ------------------------------------------------------------------ 绘制

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;

        if (paper) {
            // 纸面示波器的底部刻度：只做标尺，不抢曲线
            float gap = density * 22f;
            grid.setColor(withAlpha(cTop, 30));
            for (float x = 0; x <= w; x += gap) {
                canvas.drawLine(x, h - density * 7f, x, h - density * 2f, grid);
            }
        }

        float step = w / (float) (BARS - 1);
        float e = (SystemClock.uptimeMillis() - t0) / 1000f;
        float topPad = strokeW + dotR;

        for (int i = 0; i < BARS; i++) {
            float sy, alpha;
            switch (state) {
                case BURST: {
                    float u = clamp((e - i * .024f) / .6f);
                    sy = interp(BU, BSY, u);
                    alpha = .94f * clamp(u < .2f ? u / .2f : 1f);
                    break;
                }
                case BREATHE: {
                    sy = breath(i, e);
                    alpha = .94f;
                    break;
                }
                case EXHALE: {
                    float u = clamp((e - (11 - i) * .045f) / 1.15f);
                    sy = fromAmp[i] * (1f - u);
                    alpha = .94f * (1f - u);
                    break;
                }
                case STATIC: {
                    sy = 1f;
                    alpha = .94f;
                    break;
                }
                default: {
                    sy = .06f;
                    alpha = .20f;
                    break;
                }
            }
            if (sy > 1.25f) sy = 1.25f;
            amp[i] = clamp(sy);
            px[i] = i * step;
            py[i] = h - topPad - (h - topPad * 2f) * (BASE[i] / 100f) * amp[i];
        }

        buildSmoothPath();
        area.set(path);
        area.lineTo(px[BARS - 1], h);
        area.lineTo(px[0], h);
        area.close();

        float a = state == IDLE ? (paper ? .55f : .20f) : .94f;

        // 运行中叠加波形，200ms 交叉淡入；两条线各自按权重淡出淡入，不硬跳
        float curveA = a * (1f - waveMix);
        stroke.setAlpha((int) (curveA * 255));
        fill.setAlpha((int) (curveA * 255));
        dot.setAlpha((int) (curveA * 255));

        if (curveA > 0.01f) {
            if (!paper) canvas.drawPath(area, fill);
            canvas.drawPath(path, stroke);
            if (paper) {
                // 一段橙墨，落在曲线中段
                accentPath.reset();
                accentPath.moveTo(px[3], py[3]);
                for (int i = 4; i <= 7; i++) accentPath.lineTo(px[i], py[i]);
                accent.setAlpha((int) (curveA * 255));
                canvas.drawPath(accentPath, accent);
            }
            for (int i = 0; i < BARS; i++) {
                if (paper) dot.setColor(i == 6 ? cAccent : cTop);
                canvas.drawCircle(px[i], py[i], dotR, dot);
            }
        }

        if (waveMix > 0.01f) {
            buildWave();
            wavePaint.setAlpha((int) (a * waveMix * 255));
            canvas.drawPath(wavePath, wavePaint);
        }
    }

    /** 引擎运行时切到滚动波形；停止回落呼吸曲线。 */
    public void setRunning(boolean r) {
        if (r == running) return;
        running = r;
        if (mixAnim != null) mixAnim.cancel();
        if (Motion.reduceMotion(getContext())) {
            waveMix = r ? 1f : 0f;
            invalidate();
            return;
        }
        mixAnim = android.animation.ValueAnimator.ofFloat(waveMix, r ? 1f : 0f);
        mixAnim.setDuration(200);
        mixAnim.setInterpolator(Motion.SOFT);
        mixAnim.addUpdateListener(an -> {
            waveMix = (Float) an.getAnimatedValue();
            invalidate();
        });
        mixAnim.start();
    }

    /** 从环形缓冲取最近 2 秒，直接画成折线；不分配任何对象。 */
    private void buildWave() {
        int w = getWidth(), h = getHeight();
        float[] buf = CaptureService.WAVE;
        int n = buf.length;
        int head = CaptureService.wavePos;
        float mid = h / 2f;
        float amp = h * .42f;

        wavePath.reset();
        for (int i = 0; i < n; i++) {
            float v = buf[(head + i) % n];
            if (v > 1f) v = 1f;
            float x = i * w / (float) (n - 1);
            float y = mid - v * amp;
            if (i == 0) {
                wavePath.moveTo(x, y);
            } else {
                wavePath.lineTo(x, y);
            }
        }
    }

    /** Catmull-Rom → 三次贝塞尔，得到不过冲的平滑曲线。 */
    private void buildSmoothPath() {
        path.reset();
        path.moveTo(px[0], py[0]);
        for (int i = 0; i < BARS - 1; i++) {
            float p0x = px[i == 0 ? 0 : i - 1], p0y = py[i == 0 ? 0 : i - 1];
            float p1x = px[i], p1y = py[i];
            float p2x = px[i + 1], p2y = py[i + 1];
            float p3x = px[i + 2 > BARS - 1 ? BARS - 1 : i + 2];
            float p3y = py[i + 2 > BARS - 1 ? BARS - 1 : i + 2];

            float c1x = p1x + (p2x - p0x) / 6f;
            float c1y = p1y + (p2y - p0y) / 6f;
            float c2x = p2x - (p3x - p1x) / 6f;
            float c2y = p2y - (p3y - p1y) / 6f;

            path.cubicTo(c1x, c1y, c2x, c2y, p2x, p2y);
        }
    }

    // ------------------------------------------------------------------ 工具

    private static int withAlpha(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color));
    }

    private static float interp(float[] xs, float[] ys, float x) {
        if (x <= xs[0]) return ys[0];
        for (int i = 1; i < xs.length; i++) {
            if (x <= xs[i]) {
                float t = (x - xs[i - 1]) / (xs[i] - xs[i - 1]);
                return ys[i - 1] + (ys[i] - ys[i - 1]) * t;
            }
        }
        return ys[ys.length - 1];
    }

    private static float clamp(float v) {
        return v < 0 ? 0 : (v > 1 ? 1 : v);
    }
}
