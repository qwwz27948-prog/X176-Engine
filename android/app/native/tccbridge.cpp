// tccbridge.cpp —— 片上编译器（TinyCC）的 JNI 桥
//
// 用途：把用户导入的 EEL2 脚本在设备上转译成 C 后，直接编译成函数指针运行，
// 不落盘、不 exec、不依赖 NDK clang。
//
// 关键点：
//   · 生成的 C 是 freestanding 的（不含头文件），外部符号在这里显式注册
//   · 越界由生成代码自己置错误码，不再 exit()，所以用户脚本写错不会杀进程
//   · 编译/重定位耗时在几百 ms 到数秒，必须在后台线程调用

#include <jni.h>

#include <math.h>
#include <string.h>
#include <stdio.h>
#include <stdlib.h>
#include <string>
#include <vector>
#include <chrono>
#include <algorithm>

#include "libtcc.h"

// 内置 DSP 的 clang AOT 版本（engine.cpp 里编进同一个 .so，符号同源同 ABI）。
// 用于 backend.bench：同一份 C，两条编译路径的机器码直接对照。
extern "C" {
void        x176_engine_start(double sr);
void        x176_engine_process(double* L, double* R, long long n);

// dev 专供（release 不带这些对象，弱符号解析为 null）
__attribute__((weak)) int  x176_bench_count(void);
__attribute__((weak)) void x176_bench_start(int i, double sr);
__attribute__((weak)) void x176_bench_process(int i, double* L, double* R, long long n);
}

namespace {

/** 最近一次编译错误（tcc 的回调是同步的，编译在单一后台线程）。 */
std::string gLastError;

void on_tcc_error(void* opaque, const char* msg) {
    std::string* out = (std::string*) opaque;
    if (out->size() > 4000) return;
    if (!out->empty()) out->push_back('\n');
    out->append(msg ? msg : "(null)");
}

/** 每次新建 state 都挂上错误回调，失败后 Java 侧可读回原因。 */
inline void hook_errors(TCCState* s) {
    gLastError.clear();
    tcc_set_error_func(s, &gLastError, on_tcc_error);
}

// C++ 里 fabs/pow 等是重载集，取地址有歧义，统一包一层
double s_fabs(double x) { return ::fabs(x); }
double s_floor(double x) { return ::floor(x); }
double s_ceil(double x) { return ::ceil(x); }
double s_fmod(double a, double b) { return ::fmod(a, b); }
double s_pow(double a, double b) { return ::pow(a, b); }
double s_sqrt(double x) { return ::sqrt(x); }
double s_sin(double x) { return ::sin(x); }
double s_cos(double x) { return ::cos(x); }
double s_tan(double x) { return ::tan(x); }
double s_exp(double x) { return ::exp(x); }
double s_log(double x) { return ::log(x); }
double s_log10(double x) { return ::log10(x); }
double s_atan(double x) { return ::atan(x); }
double s_atan2(double a, double b) { return ::atan2(a, b); }
double s_asin(double x) { return ::asin(x); }
double s_acos(double x) { return ::acos(x); }
double s_hypot(double a, double b) { return ::hypot(a, b); }
double s_trunc(double x) { return ::trunc(x); }
double s_round(double x) { return ::round(x); }
double s_fmin(double a, double b) { return ::fmin(a, b); }
double s_fmax(double a, double b) { return ::fmax(a, b); }

/** 把生成代码需要的 libc 符号注册进 TCC（它不会自己去 dlsym 系统库）。 */
void register_symbols(TCCState* s) {
    tcc_add_symbol(s, "memset", (void*) (void* (*)(void*, int, unsigned long)) memset);
    tcc_add_symbol(s, "memcpy", (void*) (void* (*)(void*, const void*, unsigned long)) memcpy);
    tcc_add_symbol(s, "memmove", (void*) (void* (*)(void*, const void*, unsigned long)) memmove);
    tcc_add_symbol(s, "memcmp", (void*) (int (*)(const void*, const void*, unsigned long)) memcmp);
    tcc_add_symbol(s, "strlen", (void*) (unsigned long (*)(const char*)) strlen);
    tcc_add_symbol(s, "fabs", (void*) s_fabs);
    tcc_add_symbol(s, "floor", (void*) s_floor);
    tcc_add_symbol(s, "ceil", (void*) s_ceil);
    tcc_add_symbol(s, "fmod", (void*) s_fmod);
    tcc_add_symbol(s, "pow", (void*) s_pow);
    tcc_add_symbol(s, "sqrt", (void*) s_sqrt);
    tcc_add_symbol(s, "sin", (void*) s_sin);
    tcc_add_symbol(s, "cos", (void*) s_cos);
    tcc_add_symbol(s, "tan", (void*) s_tan);
    tcc_add_symbol(s, "exp", (void*) s_exp);
    tcc_add_symbol(s, "log", (void*) s_log);
    tcc_add_symbol(s, "log10", (void*) s_log10);
    tcc_add_symbol(s, "atan", (void*) s_atan);
    tcc_add_symbol(s, "atan2", (void*) s_atan2);
    tcc_add_symbol(s, "asin", (void*) s_asin);
    tcc_add_symbol(s, "acos", (void*) s_acos);
    tcc_add_symbol(s, "hypot", (void*) s_hypot);
    tcc_add_symbol(s, "trunc", (void*) s_trunc);
    tcc_add_symbol(s, "round", (void*) s_round);
    tcc_add_symbol(s, "fmin", (void*) s_fmin);
    tcc_add_symbol(s, "fmax", (void*) s_fmax);
}

/**
 * 统一初始化：内存输出 + 无标准库 + 显式符号表。
 *
 * -nostdlib 是关键：默认 tcc_add_runtime() 会去找 libtcc1.a 和 libc 的
 * .so（安卓上没有这两样），直接导致 tcc_relocate 失败。生成的 C 是
 * freestanding 的，所有外部符号都由 register_symbols 满足。
 */
inline void setup(TCCState* s) {
    hook_errors(s);
    tcc_set_options(s, "-nostdlib");
    tcc_set_output_type(s, TCC_OUTPUT_MEMORY);
    register_symbols(s);
}

jstring ok(JNIEnv* env, const char* msg) {
    return env->NewStringUTF(msg);
}

}  // namespace

extern "C" {

/** 最小验证：编译一个函数、重定位、调用，返回结果。 */
JNIEXPORT jstring JNICALL
Java_com_x176_engine_Tcc_selfTest(JNIEnv* env, jclass) {
    TCCState* s = tcc_new();
    if (!s) return ok(env, "FAIL: tcc_new()");

    setup(s);

    const char* src = "#ifndef __cplusplus\n"
            "typedef int bool;\n"
            "#endif\n"
            "extern double fabs(double);\n"
            "int add(int a, int b) { return a + b; }\n"
            "double magic(double x) { return fabs(x) * 0.5 + 1.0; }\n";

    if (tcc_compile_string(s, src) < 0) {
        tcc_delete(s);
        return ok(env, "FAIL: tcc_compile_string");
    }
    if (tcc_relocate(s) < 0) {
        tcc_delete(s);
        return ok(env, "FAIL: tcc_relocate");
    }

    int (*add)(int, int) = (int (*)(int, int)) tcc_get_symbol(s, "add");
    double (*magic)(double) = (double (*)(double)) tcc_get_symbol(s, "magic");
    if (!add || !magic) {
        tcc_delete(s);
        return ok(env, "FAIL: tcc_get_symbol");
    }

    int a = add(2, 3);
    double m = magic(-4.0);
    tcc_delete(s);

    char buf[160];
    snprintf(buf, sizeof(buf), "OK  add(2,3)=%d  magic(-4.0)=%.3f", a, m);
    return ok(env, buf);
}

// ---------------------------------------------------------------------------
// 句柄式 API：编译一次，长期持有，供音频线程反复调用
// ---------------------------------------------------------------------------
namespace {

struct Mod {
    TCCState* state;
    void (*start)(double);
    void (*process)(double*, double*, long long);
    long long (*mem_size)(void);
    double* (*mem)(void);
    int (*fault)(void);
};

jlong to_handle(Mod* m) { return (jlong) (intptr_t) m; }
Mod* from_handle(jlong h) { return (Mod*) (intptr_t) h; }

// 音频线程用的平面缓冲，避免每次分配
double gL[4096];
double gR[4096];

}  // namespace

/** 编译并持有；失败返回 0。 */
JNIEXPORT jlong JNICALL
Java_com_x176_engine_Tcc_load(JNIEnv* env, jclass, jstring jsrc) {
    if (!jsrc) return 0;
    const char* src = env->GetStringUTFChars(jsrc, nullptr);
    if (!src) return 0;

    TCCState* s = tcc_new();
    if (!s) {
        env->ReleaseStringUTFChars(jsrc, src);
        return 0;
    }
    setup(s);

    int rc = tcc_compile_string(s, src);
    env->ReleaseStringUTFChars(jsrc, src);
    if (rc < 0 || tcc_relocate(s) < 0) {
        if (gLastError.empty()) gLastError = rc < 0 ? "编译失败（未返回具体信息）" : "重定位失败";
        tcc_delete(s);
        return 0;
    }

    Mod* m = new Mod();
    m->state = s;
    m->start = (void (*)(double)) tcc_get_symbol(s, "x176_engine_start");
    m->process = (void (*)(double*, double*, long long)) tcc_get_symbol(s, "x176_engine_process");
    m->mem_size = (long long (*)(void)) tcc_get_symbol(s, "x176_engine_mem_size");
    m->mem = (double* (*)(void)) tcc_get_symbol(s, "x176_engine_mem");
    m->fault = (int (*)(void)) tcc_get_symbol(s, "x176_engine_fault");
    if (!m->start || !m->process) {
        gLastError = "缺少导出符号 x176_engine_start / x176_engine_process";
        tcc_delete(s);
        delete m;
        return 0;
    }
    return to_handle(m);
}

JNIEXPORT jboolean JNICALL
Java_com_x176_engine_Tcc_start(JNIEnv*, jclass, jlong h, jdouble sr) {
    Mod* m = from_handle(h);
    if (!m) return JNI_FALSE;
    m->start((double) sr);
    return JNI_TRUE;
}

/**
 * 双精度平面入口：backend.llvm 做「同一缓冲、同一调用形态」的后端对照时用。
 * 与 LLVM 路径用完全相同的 double[]，避免 PCM16 往返把差异算进测量。
 */
JNIEXPORT void JNICALL
Java_com_x176_engine_Tcc_processPlanes(JNIEnv* env, jclass, jlong h,
                                       jdoubleArray jl, jdoubleArray jr, jint frames) {
    Mod* m = from_handle(h);
    if (!m || !m->process || frames <= 0) return;
    jdouble* L = env->GetDoubleArrayElements(jl, nullptr);
    jdouble* R = env->GetDoubleArrayElements(jr, nullptr);
    if (L && R) m->process(L, R, (long long) frames);
    if (L) env->ReleaseDoubleArrayElements(jl, L, 0);
    if (R) env->ReleaseDoubleArrayElements(jr, R, 0);
}

JNIEXPORT void JNICALL
Java_com_x176_engine_Tcc_process(JNIEnv* env, jclass, jlong h, jshortArray pcm, jint frames) {    Mod* m = from_handle(h);
    if (!m || frames <= 0 || frames > 4096) return;

    jshort* p = env->GetShortArrayElements(pcm, nullptr);
    if (!p) return;
    for (int i = 0; i < frames; ++i) {
        gL[i] = (double) p[2 * i] / 32768.0;
        gR[i] = (double) p[2 * i + 1] / 32768.0;
    }
    m->process(gL, gR, (long long) frames);
    for (int i = 0; i < frames; ++i) {
        double l = gL[i] * 32768.0;
        double r = gR[i] * 32768.0;
        if (l > 32767.0) l = 32767.0;
        if (l < -32768.0) l = -32768.0;
        if (r > 32767.0) r = 32767.0;
        if (r < -32768.0) r = -32768.0;
        p[2 * i] = (jshort) l;
        p[2 * i + 1] = (jshort) r;
    }
    env->ReleaseShortArrayElements(pcm, p, 0);
}

/**
 * 级联处理：一块 PCM 依次过多个脚本引擎（句柄数组，顺序即处理顺序）。
 * 只在首尾各做一次 double<->PCM16 转换，避免多级之间的量化损失。
 */
JNIEXPORT void JNICALL
Java_com_x176_engine_Tcc_processChain(JNIEnv* env, jclass, jlongArray jhs,
                                      jshortArray pcm, jint frames) {
    if (!jhs || !pcm || frames <= 0 || frames > 4096) return;
    jsize n = env->GetArrayLength(jhs);
    if (n <= 0) return;

    jlong* hs = env->GetLongArrayElements(jhs, nullptr);
    if (!hs) return;
    jshort* p = env->GetShortArrayElements(pcm, nullptr);
    if (!p) { env->ReleaseLongArrayElements(jhs, hs, JNI_ABORT); return; }

    for (int i = 0; i < frames; ++i) {
        gL[i] = (double) p[2 * i] / 32768.0;
        gR[i] = (double) p[2 * i + 1] / 32768.0;
    }
    for (jsize k = 0; k < n; ++k) {
        Mod* m = from_handle(hs[k]);
        if (m && m->process) m->process(gL, gR, (long long) frames);
    }
    for (int i = 0; i < frames; ++i) {
        double l = gL[i] * 32768.0;
        double r = gR[i] * 32768.0;
        if (l > 32767.0) l = 32767.0;
        if (l < -32768.0) l = -32768.0;
        if (r > 32767.0) r = 32767.0;
        if (r < -32768.0) r = -32768.0;
        p[2 * i] = (jshort) l;
        p[2 * i + 1] = (jshort) r;
    }
    env->ReleaseShortArrayElements(pcm, p, 0);
    env->ReleaseLongArrayElements(jhs, hs, JNI_ABORT);
}

JNIEXPORT jint JNICALL
Java_com_x176_engine_Tcc_fault(JNIEnv*, jclass, jlong h) {
    Mod* m = from_handle(h);
    return (m && m->fault) ? m->fault() : -1;
}

JNIEXPORT void JNICALL
Java_com_x176_engine_Tcc_free(JNIEnv*, jclass, jlong h) {
    Mod* m = from_handle(h);
    if (!m) return;
    tcc_delete(m->state);
    delete m;
}

/**
 * 编译 x176 生成的 C 源码并返回引擎版本串。
 * 成功后调用方即可用 x176_engine_* 函数指针驱动引擎。
 */
JNIEXPORT jstring JNICALL
Java_com_x176_engine_Tcc_lastError(JNIEnv* env, jclass) {
    return env->NewStringUTF(gLastError.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_x176_engine_Tcc_compile7(JNIEnv* env, jclass, jstring jsrc) {
    if (!jsrc) return ok(env, "FAIL: 空源码");
    const char* src = env->GetStringUTFChars(jsrc, nullptr);
    if (!src) return ok(env, "FAIL: GetStringUTFChars");

    TCCState* s = tcc_new();
    if (!s) {
        env->ReleaseStringUTFChars(jsrc, src);
        return ok(env, "FAIL: tcc_new()");
    }

    setup(s);

    int rc = tcc_compile_string(s, src);
    env->ReleaseStringUTFChars(jsrc, src);

    if (rc < 0) {
        tcc_delete(s);
        return ok(env, "FAIL: 语法/编译错误");
    }
    if (tcc_relocate(s) < 0) {
        tcc_delete(s);
        return ok(env, "FAIL: tcc_relocate");
    }

    const char* (*ver)(void) = (const char* (*)(void)) tcc_get_symbol(s, "x176_engine_version");
    void (*start)(double) = (void (*)(double)) tcc_get_symbol(s, "x176_engine_start");

    char buf[200];
    if (!ver || !start) {
        snprintf(buf, sizeof(buf), "FAIL: 缺少导出符号 (ver=%p start=%p)", (void*) ver, (void*) start);
        tcc_delete(s);
        return ok(env, buf);
    }
    snprintf(buf, sizeof(buf), "OK  编译并重定位成功  version=%s", ver());
    // 注意：这里不删 state —— 调用方要接管句柄。当前原型先删掉（本轮只验证可行性）。
    tcc_delete(s);
    return ok(env, buf);
}

/** dev 包里编进了几个可对照的用户脚本；release 恒为 0（弱符号为空）。 */
JNIEXPORT jint JNICALL
Java_com_x176_engine_Tcc_benchScriptCount(JNIEnv*, jclass) {
    return x176_bench_count ? x176_bench_count() : 0;
}

/**
 * backend.bench：**同一份 C**，tcc 生成的机器码 vs clang -O3(-ffp-contract=off) 生成的机器码。
 *
 * 为什么这样比是公平的：
 *   · 两条路径编译的是同一段 C 文本（调用方保证传入的 src 与构建期一致）
 *   · ABI 相同：x176_engine_start(double) / x176_engine_process(double*,double*,long long)
 *   · 输入相同、状态复位方式相同、缓冲相同；每轮交换先后顺序抵消频率漂移
 *
 * 返回 double[iters*2 + 2]：[tcc 各轮 ns…][clang 各轮 ns…][不同样本数][最大绝对误差]
 * 位级不一致会直接反映在后两个数上 —— 速度再快，声音变了也不能用。
 */
JNIEXPORT jdoubleArray JNICALL
Java_com_x176_engine_Tcc_benchNative(JNIEnv* env, jclass, jlong h,
                                     jint idx, jint frames, jint reps, jint iters) {
    Mod* m = from_handle(h);
    if (!m || !m->process || !m->start) return nullptr;
    if (frames <= 0 || frames > 4096) frames = 512;
    if (reps <= 0 || reps > 4096) reps = 256;
    if (iters <= 0 || iters > 200) iters = 24;

    // idx < 0：对照内置 core（clang 版就在本 .so 里）
    // idx >= 0：对照 dev 包里编进来的真实用户脚本（clang 版）
    const bool useBench = idx >= 0;
    if (useBench && (!x176_bench_count || !x176_bench_start || !x176_bench_process)) return nullptr;
    if (useBench && idx >= x176_bench_count()) return nullptr;

    const int n = frames;
    std::vector<double> inL(n), inR(n);
    std::vector<double> aL(n), aR(n), bL(n), bR(n);

    // 确定性输入：正弦 + 固定种子噪声。全零输入会让分支预测过于理想，测不出真实差距。
    uint32_t s = 0x9E3779B9u;
    for (int i = 0; i < n; ++i) {
        s ^= s << 13; s ^= s >> 17; s ^= s << 5;
        double r = (double) (s & 0xFFFF) / 65535.0 - 0.5;
        double t = (double) i / 48000.0;
        inL[i] = 0.12 * sin(6.283185307179586 * 440.0 * t) + 0.02 * r;
        inR[i] = 0.12 * sin(6.283185307179586 * 660.0 * t) - 0.02 * r;
    }

    std::vector<double> tccNs(iters, 0.0), clangNs(iters, 0.0);
    long long diffSamples = 0;
    double maxDiff = 0.0;

    for (int k = 0; k < iters; ++k) {
        const bool tccFirst = (k % 2) == 0;
        for (int pass = 0; pass < 2; ++pass) {
            const bool runTcc = (pass == 0) == tccFirst;
            std::vector<double>& L = runTcc ? aL : bL;
            std::vector<double>& R = runTcc ? aR : bR;

            // 复位两条路径的内部状态，再灌同一段输入
            m->start(48000.0);
            if (useBench) x176_bench_start(idx, 48000.0);
            else          x176_engine_start(48000.0);
            std::copy(inL.begin(), inL.end(), L.begin());
            std::copy(inR.begin(), inR.end(), R.begin());

            auto t0 = std::chrono::steady_clock::now();
            for (int r = 0; r < reps; ++r) {
                if (runTcc) m->process(L.data(), R.data(), (long long) n);
                else if (useBench) x176_bench_process(idx, L.data(), R.data(), (long long) n);
                else        x176_engine_process(L.data(), R.data(), (long long) n);
            }
            auto t1 = std::chrono::steady_clock::now();
            double ns = std::chrono::duration<double, std::nano>(t1 - t0).count();
            (runTcc ? tccNs : clangNs)[k] = ns;
        }

        for (int i = 0; i < n; ++i) {
            if (aL[i] != bL[i]) {
                diffSamples++;
                double d = fabs(aL[i] - bL[i]);
                if (d > maxDiff) maxDiff = d;
            }
            if (aR[i] != bR[i]) {
                diffSamples++;
                double d = fabs(aR[i] - bR[i]);
                if (d > maxDiff) maxDiff = d;
            }
        }
    }

    const int outLen = iters * 2 + 2;
    jdoubleArray out = env->NewDoubleArray(outLen);
    if (!out) return nullptr;
    std::vector<double> v(outLen);
    for (int i = 0; i < iters; ++i) {
        v[i] = tccNs[i];
        v[iters + i] = clangNs[i];
    }
    v[iters * 2] = (double) diffSamples;
    v[iters * 2 + 1] = maxDiff;
    env->SetDoubleArrayRegion(out, 0, outLen, v.data());
    return out;
}

}  // extern "C"