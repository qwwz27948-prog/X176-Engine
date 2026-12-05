package com.x176.engine;

/**
 * 轨 B（DSP 库）的入口。libx176dsp.so = x176dsp.cpp + dspbridge.cpp(JNI)，NDK -O2。
 *
 * <p>与 {@link Dsp} 的关系：两条轨并行，互不替代。Dsp 是 EEL 引擎（运行时 JIT），
 * 本类是构建期 AOT 预编译的 DSP 库，参数走槽位、改参数不触发编译。
 *
 * <p>M0 状态：只有 pass-through，**尚未接进音频链**。接链要在 M1 定了串联顺序之后再做，
 * 现在接入反而会让 M0 的验收（与关闭库时逐位一致）失去意义。
 */
public final class DspLib {

    private static boolean loaded;
    private static String loadError;

    static {
        try {
            System.loadLibrary("x176dsp");
            loaded = true;
        } catch (Throwable t) {
            loadError = t.toString();
        }
    }

    private DspLib() {
    }

    public static boolean isLoaded() {
        return loaded;
    }

    public static String loadError() {
        return loadError == null ? "" : loadError;
    }

    public static native boolean nativeReady();

    public static native String version();

    public static native int abiVersion();

    public static native long memSize();

    /**
     * M0 验收：灌确定性样本跑 {@code iters} 轮，按位比对输出与输入。
     * pass-through 的合格标准是 {@code diff=0}。
     *
     * @return 一行 key=value，形如
     *         {@code ver=m0-2026-12-04 abi=1 iters=... frames=... samples=... diff=0 us=... nsPerSample=...}
     */
    public static native String selfTest(int iters, int frames);

    public static native int setParam(int node, int slot, double value);

    public static native double getParam(int node, int slot);

    public static native int nodeCount();
}
