// llvmbridge.cpp —— LLVM ORC JIT 的 JNI 桥（dev/可选后端）
//
// 与 tccbridge 的关系：两者导出**同一个 ABI**（x176_engine_start/process），
// 上层只按句柄选择后端，不关心是 TCC 还是 LLVM 生成的机器码。
//
// 链路：Eel2Cpp 发出 IR → LLVMParseIRInContext → 优化流水线
//       → 出 .o（落盘缓存）→ ORC 直接把这份 .o 装进 JIT → Lookup 取函数指针 → 直调
//
// 为什么不用 clang 前端：clang 的库再 +100 MB 级，而 IR 我们自己就能发。
// 体积账：libLLVM.so 约 51 MB（dev 包才带）。
//
// 优化流水线的取舍（2026-12 真机实测，Quantum 1.36 MB IR / cortex-a76）：
//   default<O2>  passes 3.4s + codegen 3.1s，运行时 2.0 Msamples/s
//   轻量流水线     passes 0.18s + codegen 1.5s，运行时 1.6 Msamples/s
// 慢的根源是 O2 的跨函数内联把每个小函数都摊进调用方，IR 与机器码同时膨胀；
// 而 EEL 脚本的 IR 本身就是「clang -O0 形态」，真正必需的是 mem2reg/GVN/instcombine
// 这一类函数内化简。实测运行时只差 20%（48 kHz 下仍有 30 倍以上余量），
// 编译却快 4 倍 —— 所以默认走轻量流水线，可用 loadWithPipeline 诊断覆盖。

#include <jni.h>

#include <string>
#include <vector>
#include <cstdint>
#include <cstring>
#include <cstdio>
#include <ctime>
#include <unistd.h>

#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "x176llvm", __VA_ARGS__)

#include <llvm-c/Core.h>
#include <llvm-c/IRReader.h>
#include <llvm-c/Analysis.h>
#include <llvm-c/Target.h>
#include <llvm-c/TargetMachine.h>
#include <llvm-c/LLJIT.h>
#include <llvm-c/Orc.h>
#include <llvm-c/Error.h>
#include <llvm-c/Transforms/PassBuilder.h>

namespace {

/** 默认优化流水线：函数内化简，不做跨函数内联（见文件头的实测数据）。 */
const char* kPipe = "function(sroa,instcombine,simplifycfg,gvn,reassociate,instcombine)";

/** 缓存格式版本：流水线或 IR 形态一改就换标签，旧缓存自然失效。 */
const char* kCacheTag = "x176-21.1.8-lite1";

std::string gLastError;
std::string gStats;                 // 上一轮 load 的分阶段耗时（ms），供 backend.llvm 诊断
double gChunkParseMs = 0;           // 本轮 load 内所有 chunk 二次 parse 的累计耗时


void setErr(const char* msg) {
    gLastError = msg ? msg : "(null)";
}

/** 目标初始化：少一个 AsmPrinter 就会报 "Target does not support MC emission"。 */
bool initTargetOnce() {
    static bool done = false;
    if (done) return true;
    LLVMInitializeAArch64TargetInfo();
    LLVMInitializeAArch64Target();
    LLVMInitializeAArch64TargetMC();
    LLVMInitializeAArch64AsmPrinter();
    LLVMInitializeAArch64AsmParser();
    done = true;
    return true;
}

bool consume(LLVMErrorRef e, const char* what) {
    if (!e) return true;
    char* msg = LLVMGetErrorMessage(e);
    gLastError = std::string(what) + ": " + (msg ? msg : "?");
    LLVMDisposeErrorMessage(msg);
    return false;
}


/** 对象缓存：把优化后的 .o 落盘，二次加载直接进 ObjectLayer，跳过 parse/passes/codegen。 */
static uint64_t fnv1aInto(uint64_t h, const char* d, size_t n) {
    for (size_t i = 0; i < n; ++i) { h ^= (unsigned char) d[i]; h *= 1099511628211ULL; }
    return h;
}

/** 从已缓存的 .o 直接建 JIT；失败返回 nullptr（调用方回落到正常编译）。 */
struct IrMod {
    LLVMOrcLLJITRef jit;
    void (*start)(double);
    void (*process)(double*, double*, long long);
    int (*fault)(void);
    bool objEmitted = false;
};

IrMod* from(jlong h) { return (IrMod*) (intptr_t) h; }

/** 把一组 .o 装进同一个 JITDylib 并取出入口；失败返回 nullptr。 */
static IrMod* jitFromObjects(const std::vector<std::string>& paths) {
    if (paths.empty()) return nullptr;
    LLVMOrcLLJITRef jit = nullptr;
    if (!consume(LLVMOrcCreateLLJIT(&jit, nullptr), "LLJIT")) return nullptr;
    for (const std::string& p : paths) {
        LLVMMemoryBufferRef mb = nullptr;
        char* err = nullptr;
        if (LLVMCreateMemoryBufferWithContentsOfFile(p.c_str(), &mb, &err)) {
            LLVMDisposeMessage(err);
            LLVMOrcDisposeLLJIT(jit);
            return nullptr;
        }
        if (!consume(LLVMOrcLLJITAddObjectFile(jit, LLVMOrcLLJITGetMainJITDylib(jit), mb), "add obj")) {
            LLVMOrcDisposeLLJIT(jit);
            return nullptr;
        }
    }
    IrMod* m = new IrMod();
    m->jit = jit;
    m->fault = nullptr;
    m->objEmitted = true;
    LLVMOrcExecutorAddress a = 0;
    if (!consume(LLVMOrcLLJITLookup(jit, &a, "x176_engine_start"), "lookup start")) { delete m; return nullptr; }
    m->start = (void (*)(double)) (uintptr_t) a;
    if (!consume(LLVMOrcLLJITLookup(jit, &a, "x176_engine_process"), "lookup process")) { delete m; return nullptr; }
    m->process = (void (*)(double*, double*, long long)) (uintptr_t) a;
    LLVMErrorRef fe = LLVMOrcLLJITLookup(jit, &a, "x176_engine_fault");
    if (!fe) m->fault = (int (*)(void)) (uintptr_t) a;
    else LLVMConsumeError(fe);
    return m;
}


}  // namespace

extern "C" {

/** 自检：编译一段 IR 并执行，返回结果字符串（不依赖外部脚本）。 */
JNIEXPORT jstring JNICALL
Java_com_x176_engine_Llvm_selfTest(JNIEnv* env, jclass) {
    initTargetOnce();
    const char* ir =
        "define double @f(double %x) {\n"
        "  %y = fmul double %x, 3.0\n"
        "  %z = fadd double %y, 1.0\n"
        "  ret double %z\n"
        "}\n";

    LLVMContextRef ctx = LLVMContextCreate();
    LLVMMemoryBufferRef buf = LLVMCreateMemoryBufferWithMemoryRangeCopy(ir, strlen(ir), "selftest");
    LLVMModuleRef mod = nullptr;
    char* parseErr = nullptr;
    LOGI("load: parse start");
    if (LLVMParseIRInContext(ctx, buf, &mod, &parseErr)) {
        std::string m = parseErr ? parseErr : "parse failed";
        LLVMDisposeMessage(parseErr);
        LLVMContextDispose(ctx);
        return env->NewStringUTF(("FAIL " + m).c_str());
    }

    LLVMOrcLLJITRef jit = nullptr;
    if (!consume(LLVMOrcCreateLLJIT(&jit, nullptr), "LLJIT")) return env->NewStringUTF("FAIL jit");
    LOGI("load: lljit created, adding module");
    LLVMOrcThreadSafeContextRef tsc = LLVMOrcCreateNewThreadSafeContext();
    LLVMOrcThreadSafeModuleRef tsm = LLVMOrcCreateNewThreadSafeModule(mod, tsc);
    if (!consume(LLVMOrcLLJITAddLLVMIRModule(jit, LLVMOrcLLJITGetMainJITDylib(jit), tsm), "add")) {
        return env->NewStringUTF("FAIL add");
    }
    LLVMOrcExecutorAddress addr = 0;
    if (!consume(LLVMOrcLLJITLookup(jit, &addr, "f"), "lookup")) {
        return env->NewStringUTF("FAIL lookup");
    }
    double (*f)(double) = (double (*)(double)) (uintptr_t) addr;
    char out[128];
    snprintf(out, sizeof(out), "OK f(2)=%.3f", f(2.0));
    return env->NewStringUTF(out);
}

static double nowMs() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000.0 + ts.tv_nsec / 1e6;
}

static LLVMTargetMachineRef makeTM() {
    LLVMTargetRef target = nullptr;
    char* tErr = nullptr;
    char* defTriple = LLVMGetDefaultTargetTriple();
    if (LLVMGetTargetFromTriple(defTriple, &target, &tErr) != 0) {
        setErr(tErr ? tErr : "no target");
        LLVMDisposeMessage(tErr);
        LLVMDisposeMessage(defTriple);
        return nullptr;
    }
    char* cpuName = LLVMGetHostCPUName();
    char* cpuFeat = LLVMGetHostCPUFeatures();
    LLVMTargetMachineRef tm = LLVMCreateTargetMachine(target, defTriple,
                                                      cpuName ? cpuName : "generic",
                                                      cpuFeat ? cpuFeat : "",
                                                      LLVMCodeGenLevelDefault, LLVMRelocDefault,
                                                      LLVMCodeModelJITDefault);
    LLVMDisposeMessage(cpuName);
    LLVMDisposeMessage(cpuFeat);
    LLVMDisposeMessage(defTriple);
    return tm;
}

/**
 * 把优化后的模块文本切成两块：hot = 全局定义 + 除 x_init 外的全部函数，init = x_init + 声明。
 * 运行期热路径全留在 hot 里（同一模块内调用，无跨模块开销）；
 * init 只跑一次，跨模块调用代价可忽略。找不到 x_init 时不分块（initMod 为空）。
 */
static void splitInit(const std::string& text, std::string& hot, std::string& initMod) {
    std::vector<std::string> lines;
    size_t p = 0;
    while (p <= text.size()) {
        size_t q = text.find('\n', p);
        if (q == std::string::npos) { lines.push_back(text.substr(p)); break; }
        lines.push_back(text.substr(p, q - p));
        p = q + 1;
    }
    std::vector<std::string> decls, gExt, gOther, fnBody, fnDecl, fnName;
    bool inFn = false;
    std::string cur;
    for (const std::string& l : lines) {
        if (!inFn && l.rfind("define ", 0) == 0) {
            inFn = true;
            cur = l + "\n";
            size_t at = l.find('@');
            size_t lp = l.find('(', at);
            size_t rp = l.find(')', lp);
            if (at != std::string::npos && lp != std::string::npos && rp != std::string::npos) {
                std::string ret = l.substr(strlen("define "), at - strlen("define "));
                while (!ret.empty() && ret.back() == ' ') ret.pop_back();
                std::string name = l.substr(at + 1, lp - at - 1);
                std::string params = l.substr(lp + 1, rp - lp - 1);
                std::string types;
                size_t s = 0;
                while (s <= params.size()) {
                    size_t c = params.find(',', s);
                    std::string one = params.substr(s, c == std::string::npos ? std::string::npos : c - s);
                    size_t sp = one.rfind(' ');
                    if (sp != std::string::npos) one = one.substr(0, sp);
                    if (!types.empty()) types += ", ";
                    types += one;
                    if (c == std::string::npos) break;
                    s = c + 1;
                }
                fnDecl.push_back("declare dso_local " + ret + " @" + name + "(" + types + ")");
                fnName.push_back(name);
            } else {
                fnDecl.push_back("");
                fnName.push_back("");
            }
            continue;
        }
        if (inFn) {
            cur += l + "\n";
            if (l == "}") { fnBody.push_back(cur); inFn = false; }
            continue;
        }
        if (l.rfind("declare ", 0) == 0) { decls.push_back(l); continue; }
        if (l.rfind("@", 0) == 0 && l.find(" = ") != std::string::npos) {
            if (l.find(" private ") != std::string::npos || l.find(" internal ") != std::string::npos)
                gOther.push_back(l);
            else
                gExt.push_back(l);
        }
    }

    std::string common;
    for (const std::string& d : decls) common += d + "\n";
    for (const std::string& g : gOther) common += g + "\n";
    std::string extBlock;
    for (const std::string& g : gExt) {
        size_t eq = g.find(" = global ");
        if (eq == std::string::npos) continue;
        std::string name = g.substr(0, eq);
        std::string rest = g.substr(eq + strlen(" = global "));
        std::string type;
        if (!rest.empty() && rest[0] == '[') {
            size_t rb = rest.find(']');
            type = rest.substr(0, rb + 1);
        } else {
            size_t sp = rest.find(' ');
            type = sp == std::string::npos ? rest : rest.substr(0, sp);
        }
        extBlock += name + " = external dso_local global " + type + "\n";
    }

    initMod.clear();
    hot = common;
    for (const std::string& g : gExt) hot += g + "\n";

    int iso = -1;
    for (size_t i = 0; i < fnName.size(); ++i) if (fnName[i] == "x_init") { iso = (int) i; break; }
    if (iso < 0) {
        for (const std::string& f : fnBody) hot += f;
        return;
    }
    for (size_t i = 0; i < fnBody.size(); ++i) if ((int) i != iso) hot += fnBody[i];
    hot += fnDecl[iso] + "\n";

    initMod = common + extBlock;
    for (size_t i = 0; i < fnBody.size(); ++i)
        if ((int) i != iso && !fnDecl[i].empty()) initMod += fnDecl[i] + "\n";
    initMod += fnBody[iso];
}

/** 把一块「已优化」的 IR 文本出码成 .o（不再跑流水线：切块发生在优化之后）。 */
static bool compileObject(const std::string& text, const std::string& path) {
    LLVMContextRef ctx = LLVMContextCreate();
    LLVMMemoryBufferRef mb = LLVMCreateMemoryBufferWithMemoryRangeCopy(text.data(), text.size(), "chunk");
    LLVMModuleRef mod = nullptr;
    char* perr = nullptr;
    double p0 = nowMs();
    if (LLVMParseIRInContext(ctx, mb, &mod, &perr)) {
        setErr(perr ? perr : "chunk 解析失败");
        LLVMDisposeMessage(perr);
        LLVMContextDispose(ctx);
        return false;
    }
    gChunkParseMs += nowMs() - p0;
    LLVMTargetMachineRef tm = makeTM();
    if (!tm) { LLVMDisposeModule(mod); LLVMContextDispose(ctx); return false; }
    // 临时名带序号：后台预热和前台挂载可能同时编同一块，别互相踩文件
    static int counter = 0;
    char suffix[32];
    snprintf(suffix, sizeof(suffix), ".%d.%d.tmp", getpid(), __sync_add_and_fetch(&counter, 1));
    std::string tmp = path + suffix;
    char* eErr = nullptr;
    bool ok = LLVMTargetMachineEmitToFile(tm, mod, (char*) tmp.c_str(), LLVMObjectFile, &eErr) == 0;
    if (!ok) {
        setErr(eErr ? eErr : "emit 失败");
        LOGI("chunk: emit failed: %s", eErr ? eErr : "?");
        LLVMDisposeMessage(eErr);
        remove(tmp.c_str());
    } else {
        rename(tmp.c_str(), path.c_str());
    }
    LLVMDisposeTargetMachine(tm);
    LLVMDisposeModule(mod);
    LLVMContextDispose(ctx);
    return ok;
}

/** 分块清单：按 IR 哈希记录这一版脚本由哪几个 .o 组成，命中时直接装。 */
static void writeManifest(const std::string& base, const std::vector<std::string>& paths) {
    FILE* f = fopen((base + ".chunks").c_str(), "wb");
    if (!f) return;
    for (const std::string& s : paths) { fwrite(s.data(), 1, s.size(), f); fputc('\n', f); }
    fclose(f);
}

static bool readManifest(const std::string& base, std::vector<std::string>& out) {
    FILE* f = fopen((base + ".chunks").c_str(), "rb");
    if (!f) return false;
    char buf[512];
    while (fgets(buf, sizeof(buf), f)) {
        size_t n = strlen(buf);
        while (n > 0 && (buf[n - 1] == '\n' || buf[n - 1] == '\r')) buf[--n] = 0;
        if (n == 0) continue;
        FILE* c = fopen(buf, "rb");
        if (!c) { fclose(f); out.clear(); return false; }   // 块被清理掉了：当作未命中
        fclose(c);
        out.push_back(buf);
    }
    fclose(f);
    return !out.empty();
}

/**
 * 编译主流程。base 非空时（缓存文件名前缀），优化后的模块会被切成「热代码 / x_init」两块，
 * 各自出码并落盘；编辑参数只改 init 块，热代码的 .o 直接命中。
 * ir/pipe 都是已取得的 C 字符串，本函数不负责释放。
 */
static jlong loadImpl(JNIEnv* env, const char* ir, const char* pipe, const std::string& base) {
    LOGI("load: enter, ir=%zu bytes%s", strlen(ir), base.empty() ? "" : " (will cache)");
    double t0 = nowMs();
    gChunkParseMs = 0;

    LLVMContextRef ctx = LLVMContextCreate();
    LLVMMemoryBufferRef membuf = LLVMCreateMemoryBufferWithMemoryRangeCopy(ir, strlen(ir), "eel");
    LLVMModuleRef mod = nullptr;
    char* parseErr = nullptr;
    if (LLVMParseIRInContext(ctx, membuf, &mod, &parseErr)) {
        setErr(parseErr ? parseErr : "IR 解析失败");
        LLVMDisposeMessage(parseErr);
        LLVMContextDispose(ctx);
        return 0;
    }
    double t1 = nowMs();

    // 默认 JIT 不校验 IR：无效 CFG（例如 phi 前驱写错）会被安静地编成读垃圾值的代码。
    {
        char* verr = nullptr;
        if (LLVMVerifyModule(mod, LLVMReturnStatusAction, &verr)) {
            setErr(verr ? verr : "IR 校验失败");
            LLVMDisposeMessage(verr);
            LLVMDisposeModule(mod);
            LLVMContextDispose(ctx);
            return 0;
        }
        LLVMDisposeMessage(verr);
    }

    LLVMTargetRef target = nullptr;
    char* tErr = nullptr;
    char* defTriple = LLVMGetDefaultTargetTriple();
    if (LLVMGetTargetFromTriple(defTriple, &target, &tErr) != 0) {
        setErr(tErr ? tErr : "no target");
        LLVMDisposeMessage(tErr);
        LLVMDisposeMessage(defTriple);
        LLVMDisposeModule(mod);
        LLVMContextDispose(ctx);
        return 0;
    }
    char* cpuName = LLVMGetHostCPUName();
    char* cpuFeat = LLVMGetHostCPUFeatures();
    LLVMTargetMachineRef tm = LLVMCreateTargetMachine(target, defTriple,
                                                      cpuName ? cpuName : "generic",
                                                      cpuFeat ? cpuFeat : "",
                                                      LLVMCodeGenLevelDefault, LLVMRelocDefault,
                                                      LLVMCodeModelJITDefault);
    LLVMDisposeMessage(cpuName);
    LLVMDisposeMessage(cpuFeat);
    LLVMDisposeMessage(defTriple);

    LLVMErrorRef pe = LLVMRunPasses(mod, pipe, tm, LLVMCreatePassBuilderOptions());
    double t2 = nowMs();
    if (pe) {
        consume(pe, "optimize");
        LLVMDisposeTargetMachine(tm);
        LLVMDisposeModule(mod);
        LLVMContextDispose(ctx);
        return 0;
    }

    // 没有缓存目录（诊断用）：直接把 IR 交给 ORC 出码。
    if (base.empty()) {
        LLVMOrcLLJITRef jit = nullptr;
        if (!consume(LLVMOrcCreateLLJIT(&jit, nullptr), "LLJIT")) {
            LLVMDisposeTargetMachine(tm);
            LLVMDisposeModule(mod);
            LLVMContextDispose(ctx);
            return 0;
        }
        LLVMOrcThreadSafeContextRef tsc = LLVMOrcCreateNewThreadSafeContext();
        LLVMOrcThreadSafeModuleRef tsm = LLVMOrcCreateNewThreadSafeModule(mod, tsc);
        LLVMDisposeTargetMachine(tm);
        if (!consume(LLVMOrcLLJITAddLLVMIRModule(jit, LLVMOrcLLJITGetMainJITDylib(jit), tsm), "add")) return 0;
        IrMod* m = new IrMod();
        m->jit = jit;
        LLVMOrcExecutorAddress a = 0;
        if (!consume(LLVMOrcLLJITLookup(jit, &a, "x176_engine_start"), "lookup start")) { delete m; return 0; }
        m->start = (void (*)(double)) (uintptr_t) a;
        if (!consume(LLVMOrcLLJITLookup(jit, &a, "x176_engine_process"), "lookup process")) { delete m; return 0; }
        m->process = (void (*)(double*, double*, long long)) (uintptr_t) a;
        LLVMErrorRef fe = LLVMOrcLLJITLookup(jit, &a, "x176_engine_fault");
        if (!fe) m->fault = (int (*)(void)) (uintptr_t) a; else { LLVMConsumeError(fe); m->fault = nullptr; }
        double t3 = nowMs();
        char stat[192];
        snprintf(stat, sizeof(stat), "parse=%.0fms passes=%.0fms orc=%.0fms", t1 - t0, t2 - t1, t3 - t2);
        gStats = stat;
        LOGI("load: done %s", stat);
        return (jlong) (intptr_t) m;
    }

    // 有缓存：把优化后的 IR 打印出来，按「热代码 / x_init」切成两块分别出码。
    // 这样参数编辑（只改 init 段里的数字）只需重编 init 那一块 —— 热代码的 .o 原样命中。
    // 热路径函数全在同一块里，跨模块调用为零，运行期吞吐与整模块编译一致（实测 1.5 vs 1.6 Msps）。
    char* printed = LLVMPrintModuleToString(mod);
    std::string optText = printed ? printed : "";
    LLVMDisposeMessage(printed);
    LLVMDisposeTargetMachine(tm);
    LLVMDisposeModule(mod);
    LLVMContextDispose(ctx);
    double t3 = nowMs();
    double tPrint = t3 - t2;

    double tSplit0 = nowMs();
    std::string hot, initMod;
    splitInit(optText, hot, initMod);
    double tSplit = nowMs() - tSplit0;
    std::vector<std::string> texts;
    texts.push_back(hot);
    if (!initMod.empty()) texts.push_back(initMod);

    std::string dir = base.substr(0, base.rfind('/') + 1);
    std::vector<std::string> paths;
    int compiledN = 0;
    double codegenMs = 0;
    double tCode0 = nowMs();
    for (const std::string& t : texts) {
        uint64_t h = 1469598103934665603ULL;
        h = fnv1aInto(h, kCacheTag, strlen(kCacheTag));
        h = fnv1aInto(h, t.data(), t.size());
        char nm[96];
        snprintf(nm, sizeof(nm), "%s-c%016llx.o", kCacheTag, (unsigned long long) h);
        std::string p = dir + nm;
        paths.push_back(p);
        FILE* f = fopen(p.c_str(), "rb");
        if (f) { fclose(f); continue; }
        double a = nowMs();
        if (!compileObject(t, p)) {
            LOGI("chunk: compile failed (%s)", gLastError.c_str());
            return 0;
        }
        codegenMs += nowMs() - a;
        compiledN++;
    }
    writeManifest(base, paths);
    double tCode1 = nowMs();

    double tLink0 = nowMs();
    IrMod* m = jitFromObjects(paths);
    if (!m) {
        LOGI("chunk: link failed (%s)", gLastError.c_str());
        remove((base + ".chunks").c_str());
        return 0;
    }
    m->objEmitted = true;
    double t4 = nowMs();
    char stat[288];
    snprintf(stat, sizeof(stat),
             "parse=%.0fms passes=%.0fms print=%.0fms split=%.0fms "
             "codegen=%.0fms(emit=%.0f parse2=%.0f, %d/%zu) link=%.0fms",
             t1 - t0, t2 - t1, tPrint, tSplit,
             tCode1 - tCode0, codegenMs, gChunkParseMs, compiledN, paths.size(), t4 - tLink0);
    gStats = stat;
    LOGI("load: done %s", stat);
    return (jlong) (intptr_t) m;
}

JNIEXPORT jlong JNICALL
Java_com_x176_engine_Llvm_loadWithPipeline(JNIEnv* env, jclass, jstring jir, jstring jpipe) {
    if (!jir) return 0;
    initTargetOnce();
    const char* ir = env->GetStringUTFChars(jir, nullptr);
    if (!ir) return 0;
    const char* pipe = jpipe ? env->GetStringUTFChars(jpipe, nullptr) : kPipe;
    jlong h = loadImpl(env, ir, pipe, std::string());
    env->ReleaseStringUTFChars(jir, ir);
    if (jpipe) env->ReleaseStringUTFChars(jpipe, pipe);
    return h;
}

/**
 * 带对象缓存的编译。命中缓存时只有「读 .o + 加进 ObjectLayer」，Quantum 这类 4 秒级脚本降到毫秒级。
 * 缓存名含 IR 的 FNV-1a 与 LLVM 版本前缀，语义或版本变更自动失效。
 */
/** 缓存文件名前缀（与 loadCached / warmCache 用同一套命名）。 */
static std::string cacheBaseFor(const char* ir, const char* dir) {
    uint64_t h = 1469598103934665603ULL;
    h = fnv1aInto(h, kCacheTag, strlen(kCacheTag));
    h = fnv1aInto(h, kPipe, strlen(kPipe));
    h = fnv1aInto(h, ir, strlen(ir));
    char name[96];
    snprintf(name, sizeof(name), "/%s-%016llx", kCacheTag, (unsigned long long) h);
    return std::string(dir) + name;
}

/** 这条 IR 有没有现成的分块缓存（清单 + 各块 .o 都在）。 */
JNIEXPORT jboolean JNICALL
Java_com_x176_engine_Llvm_hasCached(JNIEnv* env, jclass, jstring jir, jstring jdir) {
    if (!jir || !jdir) return JNI_FALSE;
    const char* ir = env->GetStringUTFChars(jir, nullptr);
    const char* dir = env->GetStringUTFChars(jdir, nullptr);
    jboolean ok = JNI_FALSE;
    if (ir && dir && *dir) {
        std::vector<std::string> paths;
        ok = readManifest(cacheBaseFor(ir, dir), paths) ? JNI_TRUE : JNI_FALSE;
    }
    if (ir) env->ReleaseStringUTFChars(jir, ir);
    if (dir) env->ReleaseStringUTFChars(jdir, dir);
    return ok;
}

/**
 * 只编译并写缓存，不建 JIT。给「大脚本首次用 TCC 起播、后台慢慢烘缓存」用：
 * 下次切换这条脚本时 loadCached 直接命中，毫秒级进 LLVM。
 */
JNIEXPORT jboolean JNICALL
Java_com_x176_engine_Llvm_warmCache(JNIEnv* env, jclass, jstring jir, jstring jdir) {
    if (!jir || !jdir) return JNI_FALSE;
    initTargetOnce();
    const char* ir = env->GetStringUTFChars(jir, nullptr);
    const char* dir = env->GetStringUTFChars(jdir, nullptr);
    jboolean ok = JNI_FALSE;
    if (ir && dir && *dir) {
        std::string base = cacheBaseFor(ir, dir);
        double t0 = nowMs();
        jlong h = loadImpl(env, ir, kPipe, base);
        if (h) {
            IrMod* m = from(h);
            if (m) { if (m->jit) LLVMOrcDisposeLLJIT(m->jit); delete m; }
            // 以产物为准：清单和各块 .o 都齐了才算烘好。
            std::vector<std::string> paths;
            ok = readManifest(base, paths) ? JNI_TRUE : JNI_FALSE;
            LOGI("warm: %.0fms %s -> %s", nowMs() - t0, base.c_str(), ok ? "ok" : "FAIL(no object)");
        }
    }
    if (ir) env->ReleaseStringUTFChars(jir, ir);
    if (dir) env->ReleaseStringUTFChars(jdir, dir);
    return ok;
}

JNIEXPORT jlong JNICALL
Java_com_x176_engine_Llvm_loadCached(JNIEnv* env, jclass, jstring jir, jstring jdir) {
    if (!jir) return 0;
    initTargetOnce();
    const char* ir = env->GetStringUTFChars(jir, nullptr);
    if (!ir) return 0;

    std::string base;
    if (jdir) {
        const char* dir = env->GetStringUTFChars(jdir, nullptr);
        if (dir && *dir) base = cacheBaseFor(ir, dir);
        if (dir) env->ReleaseStringUTFChars(jdir, dir);
    }

    if (!base.empty()) {
        std::vector<std::string> paths;
        if (readManifest(base, paths)) {
            double c0 = nowMs();
            IrMod* hm = jitFromObjects(paths);
            if (hm) {
                gStats = "cache-hit";
                LOGI("cache: hit %.0fms (%zu chunks)", nowMs() - c0, paths.size());
                env->ReleaseStringUTFChars(jir, ir);
                return (jlong) (intptr_t) hm;
            }
            remove((base + ".chunks").c_str());
            LOGI("cache: bad entry removed");
        }
    }

    jlong h = loadImpl(env, ir, kPipe, base);
    env->ReleaseStringUTFChars(jir, ir);
    return h;
}

JNIEXPORT jlong JNICALL
Java_com_x176_engine_Llvm_load(JNIEnv* env, jclass c, jstring jir) {
    return Java_com_x176_engine_Llvm_loadWithPipeline(env, c, jir, nullptr);
}

JNIEXPORT jstring JNICALL
Java_com_x176_engine_Llvm_loadStats(JNIEnv* env, jclass) {
    return env->NewStringUTF(gStats.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_x176_engine_Llvm_lastError(JNIEnv* env, jclass) {
    return env->NewStringUTF(gLastError.c_str());
}

JNIEXPORT void JNICALL
Java_com_x176_engine_Llvm_start(JNIEnv*, jclass, jlong h, jdouble sr) {
    IrMod* m = from(h);
    if (m && m->start) m->start((double) sr);
}

JNIEXPORT void JNICALL
Java_com_x176_engine_Llvm_process(JNIEnv* env, jclass, jlong h, jdoubleArray jl, jdoubleArray jr, jint n) {
    IrMod* m = from(h);
    if (!m || !m->process) return;
    jdouble* L = env->GetDoubleArrayElements(jl, nullptr);
    jdouble* R = env->GetDoubleArrayElements(jr, nullptr);
    if (L && R) m->process(L, R, (long long) n);
    if (L) env->ReleaseDoubleArrayElements(jl, L, 0);
    if (R) env->ReleaseDoubleArrayElements(jr, R, 0);
}

/**
 * PCM16 链入口：语义与 tccbridge 的 processChain 完全一致（一次转换、按序过每个脚本、一次回转）。
 * 两条后端必须用同样的换算与饱和，否则换后端会有音量/削波差异。
 */
JNIEXPORT void JNICALL
Java_com_x176_engine_Llvm_processChainPcm(JNIEnv* env, jclass, jlongArray jhs,
                                          jshortArray pcm, jint frames) {
    if (!jhs || !pcm || frames <= 0 || frames > 4096) return;
    jsize n = env->GetArrayLength(jhs);
    if (n <= 0) return;

    jlong* hs = env->GetLongArrayElements(jhs, nullptr);
    if (!hs) return;
    jshort* p = env->GetShortArrayElements(pcm, nullptr);
    if (!p) { env->ReleaseLongArrayElements(jhs, hs, JNI_ABORT); return; }

    double L[4096], R[4096];
    for (int i = 0; i < frames; ++i) {
        L[i] = (double) p[2 * i] / 32768.0;
        R[i] = (double) p[2 * i + 1] / 32768.0;
    }
    for (jsize k = 0; k < n; ++k) {
        IrMod* m = from(hs[k]);
        if (m && m->process) m->process(L, R, (long long) frames);
    }
    for (int i = 0; i < frames; ++i) {
        double l = L[i] * 32768.0;
        double r = R[i] * 32768.0;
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
Java_com_x176_engine_Llvm_fault(JNIEnv*, jclass, jlong h) {
    IrMod* m = from(h);
    return (m && m->fault) ? m->fault() : 0;
}

JNIEXPORT void JNICALL
Java_com_x176_engine_Llvm_free(JNIEnv*, jclass, jlong h) {
    IrMod* m = from(h);
    if (!m) return;
    if (m->jit) LLVMOrcDisposeLLJIT(m->jit);
    delete m;
}

}  // extern "C"
