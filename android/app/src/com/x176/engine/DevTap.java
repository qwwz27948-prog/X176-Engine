package com.x176.engine;

/**
 * 音频线程上的计量探针（release 空实现）。
 *
 * <p>调用点都包在 {@code if (DevConfig.ON)} 里；release 的 ON 是编译期常量 false，
 * 因此这些方法不会被调用，也不会改变 DSP 的逐位结果。
 *
 * <p>dev 构建用 {@code src-debug} 里的同名类替换：块级（不是样本级）累计 RMS / 直流 /
 * 削顶 / 过零率 / 单块耗时直方图，供 state.stats 与 probe input|output|perf 读取。
 */
final class DevTap {

    private DevTap() {
    }

    static void in(short[] pcm, int n, int mode) {
    }

    static void out(short[] pcm, int n, int mode) {
    }

    static void perf(double us, int frames) {
    }
}
