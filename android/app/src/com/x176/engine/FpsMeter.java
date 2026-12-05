package com.x176.engine;

import android.view.Choreographer;

import java.util.Locale;

/**
 * 帧率采样：Choreographer 每帧回调，1 秒结算一次，同时统计最近 5 秒的掉帧数。
 *
 * 只在前台且用户开启时注册；关闭立即移除回调，避免后台空转。
 */
final class FpsMeter implements Choreographer.FrameCallback {

    private static final long WINDOW_NS = 1_000_000_000L;
    private static final long DROP_NS = 25_000_000L;   // >25ms 记一次掉帧（40fps 以下）

    private Choreographer ch;
    private boolean running;
    private long lastFrame;
    private long windowStart;
    private int frames;
    private int drops;
    private int dropWindow;

    /** 最近 5 秒掉帧数（环形）。 */
    private final int[] history = new int[5];
    private int hi;

    volatile String text = "";
    private int lastFpsValue;
    private int lastTotalDrops;

    void start() {
        if (running) return;
        if (ch == null) ch = Choreographer.getInstance();
        running = true;
        lastFrame = 0;
        windowStart = System.nanoTime();
        frames = 0;
        drops = 0;
        dropWindow = 0;
        java.util.Arrays.fill(history, 0);
        hi = 0;
        ch.postFrameCallback(this);
    }

    float lastFps() { return lastFpsValue; }

    int totalDrops() { return lastTotalDrops; }

    void stop() {
        running = false;
        if (ch != null) ch.removeFrameCallback(this);
        text = "";
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        if (!running) return;

        if (lastFrame != 0) {
            long d = frameTimeNanos - lastFrame;
            if (d > DROP_NS) {
                drops++;
                dropWindow++;
            }
        }
        lastFrame = frameTimeNanos;
        frames++;

        if (frameTimeNanos - windowStart >= WINDOW_NS) {
            float secs = (frameTimeNanos - windowStart) / 1e9f;
            int fpsNow = Math.round(frames / secs);
            history[hi % history.length] = dropWindow;
            hi++;
            int total = 0;
            for (int v : history) total += v;
            lastFpsValue = fpsNow;
            lastTotalDrops = total;
            text = String.format(Locale.US, "%d fps · 掉 %d", fpsNow, total);

            windowStart = frameTimeNanos;
            frames = 0;
            dropWindow = 0;
        }

        ch.postFrameCallback(this);
    }
}
