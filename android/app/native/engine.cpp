// engine.cpp —— M2 音频链路的 JNI 桥。
//
// 调用的是 Eel2Cpp 生成的「库模式」C ABI（x176_core.cpp），与 M1 实测同一份代码：
//   x176_engine_start(sr) / x176_engine_process(L, R, n)
//
// 这里只做两件事：
//   1) PCM16 <-> double 的转换（引擎内部全程 float64，M1 已证逐位一致）
//   2) 预分配 L/R 平面缓冲，热路径零分配、零 JNI 往返（每块只进一次 JNI）
//
// 不做重采样、不做格式协商——采样率由 Java 侧固定 48 kHz 交给系统去匹配。

#include <jni.h>

#include <vector>

extern "C" {
void        x176_engine_start(double sr);
void        x176_engine_process(double* L, double* R, long long n);
long long   x176_engine_mem_size(void);
const char* x176_engine_version(void);
}

namespace {

std::vector<double> gL;
std::vector<double> gR;

constexpr double kScale = 32768.0;
constexpr double kInv   = 1.0 / 32768.0;

inline void reserve(int frames) {
    if ((int) gL.size() < frames) {
        gL.resize(frames);
        gR.resize(frames);
    }
}

inline double clamp16(double v) {
    if (v > 32767.0) return 32767.0;
    if (v < -32768.0) return -32768.0;
    return v;
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_x176_engine_Dsp_nativeReady(JNIEnv*, jclass) {
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_com_x176_engine_Dsp_version(JNIEnv* env, jclass) {
    return env->NewStringUTF(x176_engine_version());
}

JNIEXPORT jlong JNICALL
Java_com_x176_engine_Dsp_memSize(JNIEnv*, jclass) {
    return (jlong) x176_engine_mem_size();
}

JNIEXPORT void JNICALL
Java_com_x176_engine_Dsp_start(JNIEnv*, jclass, jdouble sr) {
    x176_engine_start((double) sr);
}

/**
 * 就地处理一块交错立体声 PCM16。
 * pcm 长度 = frames * 2；越界样本按 int16 饱和，绝不回绕（回绕会产生爆音）。
 */
/**
 * 取系统服务句柄（如 "audio"）。
 *
 * 为什么放在 native：android.os.ServiceManager 是隐藏 API，targetSdk 35 下
 * Java 反射会被 blocklist 拦截；JNI 的 GetStaticMethodID 不经过 hiddenapi
 * 校验，因此这里是唯一不依赖 Shizuku / 不依赖第三方豁免库的稳定入口。
 * 返回 null 表示服务不存在或取不到。
 */
JNIEXPORT jobject JNICALL
Java_com_x176_engine_NativeBinder_getService(JNIEnv* env, jclass, jstring name) {
    if (name == nullptr) return nullptr;
    jclass sm = env->FindClass("android/os/ServiceManager");
    if (sm == nullptr) {
        env->ExceptionClear();
        return nullptr;
    }
    jmethodID get = env->GetStaticMethodID(
            sm, "getService", "(Ljava/lang/String;)Landroid/os/IBinder;");
    if (get == nullptr) {
        env->ExceptionClear();
        return nullptr;
    }
    jobject binder = env->CallStaticObjectMethod(sm, get, name);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    return binder;
}

JNIEXPORT void JNICALL
Java_com_x176_engine_Dsp_processPcm(JNIEnv* env, jclass, jshortArray pcm, jint frames) {
    if (frames <= 0) return;
    reserve(frames);

    jshort* p = env->GetShortArrayElements(pcm, nullptr);
    if (p == nullptr) return;

    for (int i = 0; i < frames; ++i) {
        gL[i] = (double) p[2 * i] * kInv;
        gR[i] = (double) p[2 * i + 1] * kInv;
    }

    x176_engine_process(gL.data(), gR.data(), (long long) frames);

    for (int i = 0; i < frames; ++i) {
        p[2 * i]     = (jshort) clamp16(gL[i] * kScale);
        p[2 * i + 1] = (jshort) clamp16(gR[i] * kScale);
    }

    env->ReleaseShortArrayElements(pcm, p, 0);
}

}  // extern "C"
