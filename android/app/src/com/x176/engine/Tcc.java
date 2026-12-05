package com.x176.engine;

/** 片上编译器（TinyCC）。加载失败不影响主链路，只是脚本导入不可用。 */
public final class Tcc {

    private static boolean loaded;
    private static String loadError = "";

    static {
        try {
            System.loadLibrary("x176tcc");
            loaded = true;
        } catch (Throwable t) {
            loadError = t.toString();
        }
    }

    private Tcc() {
    }

    public static boolean isLoaded() {
        return loaded;
    }

    public static String loadError() {
        return loadError;
    }

    /** 最近一次编译/重定位失败的具体原因（空 = 没有错误或还没编译过）。 */
    public static native String lastError();

    /** 最小验证：编译一个函数并调用，返回结果串。 */
    public static native String selfTest();

    /** 编译一段完整的引擎源码，返回状态串（一次性诊断用）。 */
    public static native String compile7(String src);

    // ---- 句柄式 API：编译一次，长期持有 ----

    /** @return 句柄；0 表示编译/重定位/取符号失败 */
    public static native long load(String src);

    public static native boolean start(long handle, double sampleRate);

    /** 就地处理一块交错立体声 PCM16（frames ≤ 4096）。 */
    public static native void process(long handle, short[] pcm, int frames);

    /** 级联处理：按数组顺序依次调用多个引擎，只在首尾各做一次定点转换。 */
    public static native void processChain(long[] handles, short[] pcm, int frames);

    /** 生成代码里记录的越界/非法下标错误码（0 = 正常）。 */
    public static native int fault(long handle);

    /**
     * backend.bench：同一份 C 的两条编译路径对照（tcc JIT vs clang -O3 AOT）。
     *
     * @param handle tcc 编译后的句柄
     * @param idx    -1 = 对照内置 core；>=0 = 对照 dev 包里编进的真实用户脚本
     * @return [tcc 各轮 ns…][clang 各轮 ns…][不同样本数][最大绝对误差]，失败返回 null
     */
    public static native double[] benchNative(long handle, int idx, int frames, int reps, int iters);

    /** dev 包里编进了几个可对照的用户脚本（release 恒为 0）。 */
    public static native int benchScriptCount();

    /** 双精度平面处理（与 LLVM 后端同形态比较用）。 */
    public static native void processPlanes(long handle, double[] left, double[] right, int frames);

    public static native void free(long handle);
}
