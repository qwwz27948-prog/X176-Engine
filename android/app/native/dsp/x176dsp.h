// x176dsp.h —— DSP 库（轨 B）的公共 C ABI。
//
// 设计约束（见 docs/DSP_LIB_PLAN.md）：
//   1. 与 x176_engine_* 同签名：双精度、左右平面、**原地处理**。
//      这样库和 EEL 引擎可以首尾相接，中间不需要任何转换层。
//   2. 全部 extern "C"，宿主不依赖 C++ 运行时；实现可以用 C++ 写。
//   3. 音频线程零分配、零锁、零异常。参数写入是原子 store，读在 block 边界。
//   4. M0 阶段只有 pass-through：不改变任何样本，用来验证链路与延迟。
//
// 版本策略：ABI 变更时 X176DSP_ABI_VERSION 必须递增；新增导出符号不算破坏。

#ifndef X176DSP_H
#define X176DSP_H

#ifdef __cplusplus
extern "C" {
#endif

#define X176DSP_ABI_VERSION 1

// 图规模上限。M0 不用，先定死，避免 M1 改 ABI。
#define X176DSP_MAX_NODES   32
#define X176DSP_MAX_PARAMS  8

// ---- 生命周期 ------------------------------------------------------------

// 语义化版本串，形如 "m0-2026-12-04"。仅用于日志与自检，不做比较。
const char* x176dsp_version(void);

// ABI 版本号。宿主加载后应校验，与头文件里的宏不一致则拒绝使用。
int x176dsp_abi_version(void);

// 库自身常驻内存字节数（不含样本缓冲）。M0 返回结构体大小。
long long x176dsp_mem_size(void);

// ---- 音频 ----------------------------------------------------------------

// 只调一次，且在第一次 process 之前。清空全部节点状态。
void x176dsp_start(double srate);

// 逐块调用，块大小与 EEL 引擎保持一致（默认 256 帧）。
// L/R 既是输入也是输出，原地处理；n 为帧数。
// M0：函数体为空 —— 样本原样返回，用于验证"接入但不改变声音"。
void x176dsp_process(double* L, double* R, long long n);

// ---- 图 ------------------------------------------------------------------

// 清空图状态（不动参数默认值）。
void x176dsp_reset(void);

// 当前图里的节点数。M0 恒为 0。
int x176dsp_node_count(void);

// ---- 参数（M0 占位，M1 接节点后生效）--------------------------------------

// 返回 0 成功，-1 表示 node/slot 越界或尚未实现。
int    x176dsp_set_param(int node, int slot, double value);
double x176dsp_get_param(int node, int slot);

#ifdef __cplusplus
}  // extern "C"
#endif

#endif  // X176DSP_H
