package com.x176.engine;

/**
 * LLVM ORC JIT 后端（可选）。
 *
 * <p>与 {@link Tcc} 的关系：两者导出**同一个 ABI**（x176_engine_start/process），
 * 上层按句柄选择用谁，不关心机器码是谁生成的。
 *
 * <p>是否可用取决于包里有没有 {@code libLLVM.so}。r63 起 release 包**默认带**它
 * （约 51 MB，压缩后整包 ~54 MB）；只有用 {@code build_m2.ps1 -NoLlvm} 构建的包才不含，
 * 此时 {@link #available()} 返回 false，调用方回退 TCC。
 */
public final class Llvm {

    private static boolean tried;
    private static boolean ok;
    private static String err = "";

    private Llvm() {
    }

    /** 尝试加载；失败不抛异常，只记录原因（调用方回退 TCC 即可）。 */
    public static synchronized boolean available() {
        if (tried) return ok;
        tried = true;
        try {
            System.loadLibrary("x176llvm");
            ok = true;
        } catch (Throwable t) {
            err = t.toString();
            ok = false;
        }
        return ok;
    }

    public static String loadError() {
        available();
        return err;
    }

    /** 自检：编译一段固定 IR 并执行，返回 "OK f(2)=7.000" 这样的字符串。 */
    public static native String selfTest();

    public static native String lastError();

    /** 编译 IR，返回句柄；0 表示失败（原因见 {@link #lastError()}）。 */
    public static native long load(String ir);

    /**
     * 带对象缓存的编译：命中时直接加载 .o（毫秒级），未命中则正常编译并落盘。
     * cacheDir 为空等价于 {@link #load(String)}。
     */
    public static native long loadCached(String ir, String cacheDir);

    /** 这条 IR 是否已有对象缓存。 */
    public static native boolean hasCached(String ir, String cacheDir);

    /** 只编译并写缓存，不建 JIT（给大脚本做后台预热）。 */
    public static native boolean warmCache(String ir, String cacheDir);

    /** 指定优化流水线（诊断用，如 "default<O1>"、"default<O0>"）。 */
    public static native long loadWithPipeline(String ir, String pipeline);

    /** 上一次 load 的分阶段耗时："parse=..ms passes=..ms jit=..ms"。 */
    public static native String loadStats();

    public static native void start(long handle, double sampleRate);

    public static native void process(long handle, double[] left, double[] right, int frames);

    /** 整条链按序处理同一块 PCM16（与 Tcc.processChain 完全等价）。 */
    public static native void processChainPcm(long[] handles, short[] pcm, int frames);

    public static native int fault(long handle);

    public static native void free(long handle);
}
