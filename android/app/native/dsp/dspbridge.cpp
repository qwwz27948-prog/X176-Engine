// dspbridge.cpp —— libx176dsp.so 的 JNI 桥。
//
// 与 engine.cpp 的分工不同：engine.cpp 是 EEL 引擎（轨 A）的宿主，本文件只负责
// 把 DSP 库（轨 B）暴露给 Java，**不参与现有音频链路的调用**。
// M0 阶段唯一的作用是让 dev 通道能跑一次自检，证明"库能加载、能调用、不改样本"。
//
// 这里的 selfTest 不追求跑分精度：它要回答的是"逐位一致吗"，不是"多快"。
// 真正的时间指标等 M1 接进音频链之后用 audio.tick 量。

#include <jni.h>

#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>

#include "x176dsp.h"

namespace {

// 确定性伪随机：同一种子每次跑出同一批样本，便于复现。
unsigned gSeed = 0x9E3779B9u;

inline double nextDouble() {
    gSeed ^= gSeed << 13;
    gSeed ^= gSeed >> 17;
    gSeed ^= gSeed << 5;
    return ((double) (gSeed & 0xFFFFFFu) / 8388608.0) - 1.0;  // [-1, 1)
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_x176_engine_DspLib_nativeReady(JNIEnv*, jclass) {
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_com_x176_engine_DspLib_version(JNIEnv* env, jclass) {
    return env->NewStringUTF(x176dsp_version());
}

JNIEXPORT jint JNICALL
Java_com_x176_engine_DspLib_abiVersion(JNIEnv*, jclass) {
    return (jint) x176dsp_abi_version();
}

JNIEXPORT jlong JNICALL
Java_com_x176_engine_DspLib_memSize(JNIEnv*, jclass) {
    return (jlong) x176dsp_mem_size();
}

/**
 * dsp.selftest —— M0 的验收工具。
 *
 * 灌一批确定性样本，跑 iters 轮 x176dsp_process，然后**按位**比对输出与原始输入。
 * pass-through 的合格标准是 diff 恒为 0；任何非零都说明库动了样本，M0 不通过。
 *
 * 返回一行 key=value，便于 dev 通道直接回显与断言。
 */
JNIEXPORT jstring JNICALL
Java_com_x176_engine_DspLib_selfTest(JNIEnv* env, jclass, jint iters, jint frames) {
    if (iters <= 0 || frames <= 0 || frames > 65536) {
        return env->NewStringUTF("error=E_BAD_ARGS");
    }

    const size_t n = (size_t) frames;
    const size_t bytes = n * sizeof(double);
    double* L  = static_cast<double*>(std::malloc(bytes));
    double* R  = static_cast<double*>(std::malloc(bytes));
    double* L0 = static_cast<double*>(std::malloc(bytes));
    double* R0 = static_cast<double*>(std::malloc(bytes));
    if (!L || !R || !L0 || !R0) {
        std::free(L); std::free(R); std::free(L0); std::free(R0);
        return env->NewStringUTF("error=E_OOM");
    }

    gSeed = 0x9E3779B9u;
    for (size_t i = 0; i < n; ++i) {
        L[i] = nextDouble();
        R[i] = nextDouble();
    }
    std::memcpy(L0, L, bytes);
    std::memcpy(R0, R, bytes);

    x176dsp_start(48000.0);

    const auto t0 = std::chrono::steady_clock::now();
    for (int it = 0; it < iters; ++it) {
        x176dsp_process(L, R, (long long) n);
    }
    const auto t1 = std::chrono::steady_clock::now();

    long long diff = 0;
    for (size_t i = 0; i < n; ++i) {
        if (std::memcmp(&L[i], &L0[i], sizeof(double)) != 0) ++diff;
        if (std::memcmp(&R[i], &R0[i], sizeof(double)) != 0) ++diff;
    }

    const double us = std::chrono::duration<double, std::micro>(t1 - t0).count();
    const long long total = (long long) (n * 2 * (size_t) iters);
    char buf[320];
    std::snprintf(buf, sizeof buf,
                  "ver=%s abi=%d iters=%d frames=%d samples=%lld diff=%lld us=%.1f nsPerSample=%.4f",
                  x176dsp_version(), x176dsp_abi_version(), (int) iters, (int) frames,
                  total, diff, us, us * 1000.0 / (double) total);

    std::free(L); std::free(R); std::free(L0); std::free(R0);
    return env->NewStringUTF(buf);
}

// 参数槽位的 JNI 封装。M0 里节点数为 0，调用合法但无实际作用；
// 留在 ABI 里是为了 M1 接节点时 Java 侧不用改签名。
JNIEXPORT jint JNICALL
Java_com_x176_engine_DspLib_setParam(JNIEnv*, jclass, jint node, jint slot, jdouble v) {
    return (jint) x176dsp_set_param((int) node, (int) slot, (double) v);
}

JNIEXPORT jdouble JNICALL
Java_com_x176_engine_DspLib_getParam(JNIEnv*, jclass, jint node, jint slot) {
    return (jdouble) x176dsp_get_param((int) node, (int) slot);
}

JNIEXPORT jint JNICALL
Java_com_x176_engine_DspLib_nodeCount(JNIEnv*, jclass) {
    return (jint) x176dsp_node_count();
}

}  // extern "C"
