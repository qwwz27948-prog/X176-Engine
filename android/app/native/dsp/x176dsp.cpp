// x176dsp.cpp —— DSP 库实现（M0：pass-through 骨架）。
//
// M0 的目的一句话：**证明两条轨能接上，且不改变声音。**
// 所以这里刻意不实现任何 DSP —— process() 是空函数，样本原样返回。
// 任何在这里"顺手加点处理"的冲动都应该压到 M1，否则 M0 的验收标准就失效了
// （它要的是与关闭库时逐位一致）。
//
// 热路径纪律：
//   · 不分配、不抛异常、不加锁、不打日志
//   · 全局状态用 POD，启动时清零一次
//   · 参数读写用普通 double（ARM64 上 8 字节对齐的读写本身是原子的）

#include "x176dsp.h"

namespace {

constexpr const char* kVersion = "m0-2026-12-04";

// 未来节点的槽位表。M0 只有占位，M1 起由各节点注册。
struct SlotStore {
    double v[X176DSP_MAX_NODES][X176DSP_MAX_PARAMS];
};

SlotStore gSlots;

double    gSampleRate = 0.0;
bool      gStarted    = false;
int       gNodeCount  = 0;

inline bool inRange(int node, int slot) {
    return node >= 0 && node < X176DSP_MAX_NODES && slot >= 0 && slot < X176DSP_MAX_PARAMS;
}

}  // namespace

extern "C" {

const char* x176dsp_version(void) {
    return kVersion;
}

int x176dsp_abi_version(void) {
    return X176DSP_ABI_VERSION;
}

long long x176dsp_mem_size(void) {
    return (long long) sizeof(SlotStore);
}

void x176dsp_start(double srate) {
    gSampleRate = srate;
    gNodeCount  = 0;
    for (int n = 0; n < X176DSP_MAX_NODES; ++n) {
        for (int s = 0; s < X176DSP_MAX_PARAMS; ++s) {
            gSlots.v[n][s] = 0.0;
        }
    }
    gStarted = true;
}

void x176dsp_process(double* L, double* R, long long n) {
    // M0：刻意留空。L/R 原样返回 = pass-through。
    // 参数 n 与 L/R 在 M1 起才会被真正使用；这里 (void) 掉避免编译告警。
    (void) L;
    (void) R;
    (void) n;
}

void x176dsp_reset(void) {
    gNodeCount = 0;
}

int x176dsp_node_count(void) {
    return gNodeCount;
}

int x176dsp_set_param(int node, int slot, double value) {
    if (!inRange(node, slot)) return -1;
    gSlots.v[node][slot] = value;
    return 0;
}

double x176dsp_get_param(int node, int slot) {
    if (!inRange(node, slot)) return 0.0;
    return gSlots.v[node][slot];
}

}  // extern "C"
