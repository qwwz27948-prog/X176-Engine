package com.x176.engine;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

/**
 * Hero 里的「IN → ENGINE → OUT」连线：运行时每 1.6s 一颗光点从左流到右。
 *
 * 空闲态完全静止：不注册任何 Choreographer/postOnAnimation 回调，只画两条静态线。
 * 节点闪烁由自身按锚点近似绘制，不依赖子 View 的坐标。
 */
public class ChainView extends View {

    private static final long PERIOD_MS = 1600L;
    private static final float TRAIL = 6f;      // 拖尾长度（dp）
    private static final float DOT_R = 3.2f;
    private static final float FLASH_WINDOW = 12f;  // 距离锚点多近算"经过"（dp）

    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** 三个节点的水平锚点（按容器宽度比例，足够贴合布局）。 */
    private final float[] anchor = {0.16f, 0.5f, 0.84f};

    private boolean running;
    private long t0;
    private int cLine, cDot;
    private float dp;
    private final boolean paper;

    public ChainView(Context c, AttributeSet attrs) {
        super(c, attrs);
        dp = getResources().getDisplayMetrics().density;
        paper = Themes.isPaper(c);
        cLine = Themes.color(c, R.attr.x_stroke);
        cDot = Themes.color(c, paper ? R.attr.x_accent : R.attr.x_accent_2);
        line.setStrokeWidth(paper ? Math.max(1f, dp * .9f) : dp);
        line.setStrokeCap(Paint.Cap.ROUND);
        if (paper) {
            line.setPathEffect(new DashPathEffect(new float[]{dp * 4f, dp * 4f}, 0));
        }
        glow.setStyle(Paint.Style.FILL);
        setWillNotDraw(false);
    }

    public void setRunning(boolean r) {
        if (r == running) return;
        running = r;
        removeCallbacks(tick);
        if (r) {
            t0 = android.os.SystemClock.uptimeMillis();
            postOnAnimation(tick);
        } else {
            invalidate();   // 只重绘一帧回到静止态
        }
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            invalidate();
            postOnAnimation(this);
        }
    };

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(tick);
        running = false;
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float y = h / 2f;

        // 底线：运行 50%，停止 30%（冻结，不再重绘）
        line.setColor(cLine);
        line.setAlpha(paper ? 150 : (running ? 128 : 76));
        canvas.drawLine(0, y, w, y, line);

        if (!running) return;   // 空闲：到此为止，无任何后续帧

        long now = android.os.SystemClock.uptimeMillis();
        float p = (now - t0) % PERIOD_MS / (float) PERIOD_MS;
        float x = p * w;

        if (paper) {
            // 纸面：只留一颗小橙点，没有拖尾和光晕
            glow.setColor(cDot);
            glow.setAlpha(210);
            canvas.drawCircle(x, y, DOT_R * dp * .62f, glow);
            return;
        }

        // 拖尾：从远到近画 6 个递减透明度的小圆（不分配对象）
        glow.setColor(cDot);
        for (int i = 6; i >= 1; i--) {
            float back = i * (TRAIL / 6f) * dp;
            float bx = x - back;
            if (bx < 0) continue;
            glow.setAlpha((int) (150 * (1f - i / 7f)));
            canvas.drawCircle(bx, y, DOT_R * dp * .55f, glow);
        }

        // 光点
        glow.setAlpha(255);
        canvas.drawCircle(x, y, DOT_R * dp, glow);

        // 节点闪烁：光点进入锚点附近时叠一层光晕，60ms 内衰减
        for (float a : anchor) {
            float ax = a * w;
            float d = Math.abs(x - ax);
            if (d < FLASH_WINDOW * dp) {
                float k = 1f - d / (FLASH_WINDOW * dp);
                glow.setAlpha((int) (200 * k));
                canvas.drawCircle(ax, y, 7f * dp * (0.7f + .3f * k), glow);
            }
        }
    }
}
