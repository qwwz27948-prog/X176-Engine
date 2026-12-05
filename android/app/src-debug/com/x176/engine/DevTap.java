package com.x176.engine;

/**
 * 音频线程上的块级计量（dev 版本）。
 *
 * <p>三条纪律：
 *   1. 只在 {@code DevConfig.ON} 为真的构建里存在；release 是空实现，DSP 逐位结果不变。
 *   2. 只能由音频线程写；读侧只读 volatile 快照，不做加锁。
 *   3. 统计按 250 ms 窗口（12000 帧）封窗，和 CaptureService.publish 的窗口大小一致；
 *      {@code n} 是封窗序号，不是采样序号。
 *
 * <p>为什么值得加这一层：{@code stats.outDb} 是窗口峰值，无法区分「变响」和「变失真」；
 * RMS / 直流 / 削顶比例 / 过零率必须从样本算，但只需要块级（每块一次循环），
 * 不需要在每次采样里多一次函数调用。
 */
final class DevTap {

    /** 250 ms @ 48 kHz 的帧数。 */
    static final int WINDOW_FRAMES = 12000;

    /** 关掉逐样本计量（probe perf 用，避免测到探针自己）。 */
    static volatile boolean metering = true;

    // ---- 累计量（音频线程单写） ----
    private static long accN, accSqIn, accSqOut, accSumIn, accCross, accCrossOut,
            accClipIn, accClipOut;
    private static int lastMono, lastMonoOut;
    private static boolean hasLast, hasLastOut;
    static volatile long totalFrames;

    // ---- 封窗结果 ----
    static volatile long winN;
    static volatile double winRmsIn, winRmsOut, winToneHz, winToneHzOut, winDc, winClipIn;

    // ---- 单块耗时（perf） ----
    static volatile long perfBlocks;
    static volatile double perfUsSum, perfUsMax;
    /** 桶宽 0.02 µs/样本；0..254 为有效桶，255 为溢出。 */
    private static final long[] HIST = new long[256];

    private DevTap() {
    }

    static void in(short[] pcm, int n, int mode) {
        if (!metering) return;
        long sq = 0, sum = 0, clips = 0, cross = 0;
        int last = lastMono;
        boolean have = hasLast;
        for (int i = 0; i + 1 < n; i += 2) {
            int l = pcm[i];
            int r = pcm[i + 1];
            int m = (l + r) >> 1;
            sq += (long) l * l + (long) r * r;
            sum += m;
            if (l >= 32767 || l <= -32768 || r >= 32767 || r <= -32768) clips++;
            if (have && ((m >= 0) != (last >= 0))) cross++;
            last = m;
            have = true;
        }
        accSqIn += sq;
        accSumIn += sum;
        accClipIn += clips;
        accCross += cross;
        lastMono = last;
        hasLast = have;
        totalFrames += n / 2;
    }

    static void out(short[] pcm, int n, int mode) {
        if (!metering) return;
        long sq = 0, clips = 0, cross = 0;
        int last = lastMonoOut;
        boolean have = hasLastOut;
        for (int i = 0; i + 1 < n; i += 2) {
            int l = pcm[i];
            int r = pcm[i + 1];
            int m = (l + r) >> 1;
            sq += (long) l * l + (long) r * r;
            if (l >= 32767 || l <= -32768 || r >= 32767 || r <= -32768) clips++;
            if (have && ((m >= 0) != (last >= 0))) cross++;
            last = m;
            have = true;
        }
        accSqOut += sq;
        accClipOut += clips;
        accCrossOut += cross;
        lastMonoOut = last;
        hasLastOut = have;

        accN += n / 2;
        if (accN >= WINDOW_FRAMES) flush();
    }

    /** 封窗：只做除法，不做分配。 */
    private static void flush() {
        long cn = accN;
        if (cn <= 0) return;
        double denom = 2.0 * cn;
        winRmsIn = Math.sqrt(accSqIn / denom) / 32768.0;
        winRmsOut = Math.sqrt(accSqOut / denom) / 32768.0;
        winDc = accSumIn / (32768.0 * cn);
        winClipIn = accClipIn / (double) cn;
        // 过零率 -> Hz：正弦每个周期两次过零。输入侧用于确认生成器，输出侧才是「流过引擎」的证据
        winToneHz = accCross * (CaptureService.SAMPLE_RATE / 2.0) / cn;
        winToneHzOut = accCrossOut * (CaptureService.SAMPLE_RATE / 2.0) / cn;
        winN++;
        accN = 0;
        accSqIn = accSqOut = accSumIn = accCross = accCrossOut = accClipIn = accClipOut = 0;
    }

    static void perf(double us, int frames) {
        if (frames <= 0) return;
        perfBlocks++;
        perfUsSum += us;
        if (us > perfUsMax) perfUsMax = us;
        double perSample = us / frames;
        int b = (int) (perSample / 0.02);
        if (b < 0) b = 0;
        if (b > 255) b = 255;
        synchronized (HIST) {
            HIST[b]++;
        }
    }

    // ------------------------------------------------------------------ 读侧

    static long totalFrames() {
        return totalFrames;
    }

    static double[] window() {
        return new double[]{winN, winRmsIn, winRmsOut, winToneHz, winDc, winClipIn, winToneHzOut};
    }

    static long[] hist() {
        synchronized (HIST) {
            return HIST.clone();
        }
    }

    static long perfBlocks() {
        return perfBlocks;
    }

    static double[] perfSum() {
        return new double[]{perfUsSum, perfUsMax};
    }

    /** 从直方图取分位数（µs/样本）；空窗口返回 NaN。 */
    static double percentile(long[] h, double p) {
        long total = 0;
        for (long v : h) total += v;
        if (total <= 0) return Double.NaN;
        long target = (long) Math.ceil(total * p);
        long acc = 0;
        for (int i = 0; i < h.length; i++) {
            acc += h[i];
            if (acc >= target) {
                // 取桶中位：桶 i 覆盖 [i*0.02, (i+1)*0.02)
                return i * 0.02 + 0.01;
            }
        }
        return (h.length - 1) * 0.02;
    }
}
