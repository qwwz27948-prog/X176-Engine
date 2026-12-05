package com.x176.engine;

/**
 * 原生引擎入口。libx176core.so = Eel2Cpp 生成的 x176_core.cpp + engine.cpp(JNI)，NDK -O2。
 *
 * 调用纪律（M1 已验证的宿主契约）：
 *   start(sr) 必须只调一次，且在第一次 processPcm 之前 —— 它清空全部状态并跑一遍 @init。
 *   processPcm 逐块调用，块大小固定（默认 256 帧），与整段处理逐位一致。
 */
public final class Dsp {

    private static boolean loaded;
    private static String loadError;

    static {
        try {
            System.loadLibrary("x176core");
            loaded = true;
        } catch (Throwable t) {
            loadError = t.toString();
        }
    }

    private Dsp() {
    }

    public static boolean isLoaded() {
        return loaded;
    }

    public static String loadError() {
        return loadError == null ? "" : loadError;
    }

    public static native boolean nativeReady();

    public static native String version();

    public static native long memSize();

    public static native void start(double srate);

    public static native void processPcm(short[] pcm, int frames);
}
