package com.x176.engine;

import android.os.IBinder;

/**
 * 系统服务句柄的 native 入口。
 *
 * <p>{@code android.os.ServiceManager} 是隐藏 API，Java 反射在 targetSdk 35 下会被
 * blocklist 拦截；JNI 的 {@code GetStaticMethodID} 不经过 hiddenapi 校验，所以这里
 * 是「不依赖 Shizuku、不引入第三方豁免库」取 binder 的稳定路径。
 *
 * <p>只用于读取 {@code audio} / {@code media.audio_policy} 的 dump 文本，不做任何写操作。
 */
final class NativeBinder {

    static {
        System.loadLibrary("x176core");
    }

    private NativeBinder() {
    }

    /** @return 服务 binder；服务不存在或取不到时返回 null */
    static native IBinder getService(String name);
}
