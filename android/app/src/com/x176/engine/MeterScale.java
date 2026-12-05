package com.x176.engine;

/**
 * 电平条自适应刻度（纯逻辑，不含 View / android.graphics）。
 *
 * 上限 = 6 秒滑窗峰值向上取整到 6dB 步进，钳在 [-24, 0]，只允许五档。
 * 滑窗用衰减近似：每帧 peak = max(observed, peak - 6dB/s * dt)。
 */
final class MeterScale {

    static final float BOTTOM_DB = -60f;
    private static final float STEP_DB = 6f;
    private static final long CHANGE_GUARD_MS = 400L;
    private static final float DECAY_DB_PER_SEC = 6f;

    private float topDb = 0f;
    private float sharedTop = Float.NaN;
    private float slidingPeak = BOTTOM_DB;
    private long topChangedAt;
    private long lastMs;

    /** 两条电平共用同一上限，刻度标签才不会一高一低。 */
    void setSharedTop(float db) {
        sharedTop = db;
    }

    /** 喂一个电平；上限发生变化返回 1，否则 0。 */
    int onLevel(float db, long nowMs) {
        if (lastMs != 0 && nowMs > lastMs) {
            float dt = (nowMs - lastMs) / 1000f;
            slidingPeak -= DECAY_DB_PER_SEC * dt;
        }
        lastMs = nowMs;
        if (db > slidingPeak) slidingPeak = db;
        if (slidingPeak < BOTTOM_DB) slidingPeak = BOTTOM_DB;

        float candidate = (float) (Math.ceil(slidingPeak / STEP_DB) * STEP_DB);
        if (candidate > 0f) candidate = 0f;
        if (candidate < -24f) candidate = -24f;

        if (candidate != topDb && nowMs - topChangedAt >= CHANGE_GUARD_MS) {
            topDb = candidate;
            topChangedAt = nowMs;
            return 1;
        }
        return 0;
    }

    /** 电平在轴上的位置，0..1。 */
    float fraction(float db) {
        float span = (Float.isNaN(sharedTop) ? topDb : sharedTop) - BOTTOM_DB;
        if (span <= 0f) span = 60f;
        float f = (db - BOTTOM_DB) / span;
        if (f < 0f) return 0f;
        if (f > 1f) return 1f;
        return f;
    }

    /** 0..4：0 = -24dB 档，4 = 0dB 档。 */
    int topIndex() {
        int idx = Math.round((topDb + 24f) / STEP_DB);
        if (idx < 0) return 0;
        if (idx > 4) return 4;
        return idx;
    }

    float topDb() {
        return topDb;
    }
}
