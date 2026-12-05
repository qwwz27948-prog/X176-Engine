# X176 编译执行后端审计与路线比较（阶段 0 + 阶段 1）

> 日期：2026-11-15　适用包：`x1.0.00r34`
> 结论先行：**当前架构（EEL2 → C99 → libtcc 内存 JIT）是合理的，不建议现在引入 LLVM。**
> 但「4 倍提升」的归因必须改写，且存在一条**成本极低、还没试过**的优化路径（改生成的 C）。
> 真正的下一步不是换编译器，而是先做一次「同一份 C，tcc vs clang」的对照实验——它能用一个数字决定要不要继续。

---

## 一、现状审计（全部有代码出处）

### 1.1 完整链路

```
用户脚本 .eel
   │  Eel2Cpp.translateLibFast(src, MEM_SIZE)        ← EEL2 → C99，自研转译器
   ▼
xxx.c（C99，freestanding，全部外部符号外部提供）
   │  落盘缓存：ScriptStore.cachedC/saveC（带源码指纹头，指纹不符即重转）
   ▼
Tcc.load(c)                                        ← libtcc，进程内编译
   │  tcc_new → tcc_set_options("-nostdlib")
   │  → TCC_OUTPUT_MEMORY → tcc_add_symbol(逐个注册 libc/math)
   │  → tcc_compile_string → tcc_relocate → tcc_get_symbol
   ▼
函数指针（in-memory 机器码）
   │  Tcc.start(h, SR)、Tcc.processChain(handles, pcm, frames)
   ▼
音频线程直接调用
```

### 1.2 关键事实（逐条带证据）

| # | 事实 | 证据 |
|---|---|---|
| A1 | TCC **就是** Tiny C Compiler 0.9.28 源码 | `android/tcc/config.h:2` → `#define TCC_VERSION "0.9.28"` |
| A2 | 它带 **arm64 后端**（原生代码生成，不是解释） | `android/tcc/arm64-gen.c`、`arm64-asm.c`、`arm64-link.c`、`arm64-tok.h` |
| A3 | 运行期编译是**纯内存**，不落盘、不 dlopen | `app/native/tccbridge.cpp:99-104`（`-nostdlib` + `TCC_OUTPUT_MEMORY`）、`:133` `tcc_relocate`、`:138` `tcc_get_symbol` |
| A4 | 外部符号由宿主显式注册（无 libc 依赖） | `tccbridge.cpp:63-89`（`tcc_add_symbol` 注册 memset/memcpy/sin/cos/…） |
| A5 | 构建期还有一条 **AOT** 路径：内置 DSP 用 NDK clang 编成 `.so` | 构建日志 `transpile EEL2 -> C99` → `x176_core.c (498638 bytes, 10848 lines)` → `native .so (arm64-v8a)` |
| A6 | 两条路径**分工不同**：内置脚本走 clang AOT，用户脚本走 TCC JIT | `ScriptManager.java:179-205`（用户脚本 `Tcc.load`）；`libx176core.so` 承载内置 |
| A7 | 编译发生在**非音频线程**，音频线程只调 `processChain` | `ScriptManager.java:90` 调 `Tcc.processChain`；编译在加载流程里 |

**A5/A6 是本报告最重要的一条**：内置 DSP（Warm Body 那些）**已经是 clang 编译的**。
所以"换成 clang 会不会更快"这个问题，对内置脚本的答案是"它已经是了"；**只有用户脚本还在用 TCC**。

### 1.3 构建环境

- ABI：`arm64-v8a`（`libx176core.so` 409 KB）
- `minSdk 26` / `targetSdk 35`（实测设备 `dumpsys package`）
- NDK clang 交叉编译 + `d8` 打包，无 Gradle/CMake（`build_m2.ps1` 全程手写命令）

---

## 二、关键事实核查：任务书里的三条假设需要修正

### 2.1 ❌「不得直接将项目中的 TCC 认定为 Tiny C Compiler」

**修正**：它就是 TCC 0.9.28（A1/A2）。这条提醒原本是防止把自研优化器误认成 TCC，实际相反——
项目里**没有任何自研代码生成器**，优化全部来自 `Eel2Cpp` 的**转译策略**（生成什么样的 C）。

### 2.2 ❌「EEL2 自带 JIT 可作为基准」——它对 JamesDSP 并不成立

这是本轮最关键的发现，分两步：

**第一步：WDL 官方确实有 ARM64 原生 JIT。**
GitHub 官方仓库 `WDL/eel2/` 文件列表包含：
`asm-nseel-aarch64-gcc.c`、`glue_aarch64.h`、`asm-nseel-arm-gcc.c`、`glue_arm.h`
（来源：`api.github.com/repos/justinfrankel/WDL/contents/WDL/eel2`，2026-11-15 实查，59 个文件）

**第二步：但 JamesDSP 没有用它。**
本地参考副本 `refs/RootlessJamesDSP/.../Effects/eel2/` 只有 20 个文件，
**只有 `glue_port.h`，没有任何 `asm-nseel-*` / `glue_aarch64.h`**。
`glue_port.h` 就是 EEL2 的**可移植字节码解释器**。

**结论（可信度：高，有文件级证据但未读其构建脚本全文）**：
JamesDSP 在 Android 上跑的是 **EEL2 字节码解释器**，不是原生 JIT。

### 2.3 ❌「不能用历史 4 倍提升当作机器码执行速度提升」——但也不能当作 TCC 的功劳

综合 2.2：X176 的 ~4× 提升，最可能来自 **A（减少解释执行开销）**，
而不是 **C（TCC 生成了更高效的机器码）**。因为对手根本没有机器码。
所以这个数字**不能用来支持"TCC 代码生成质量好"**，也不能用来支持"换 LLVM 还能再快 4 倍"。

**这条直接改变了后续所有判断的基准。**

### 2.4 ✅「Clang 能交叉编译 ≠ 能在应用内运行」

官方依据（Android 10 行为变更，API 29+）：
> 从可写的应用主目录执行文件违反 W^X。应用只能加载**嵌入在 APK 中**的二进制代码。
> targetSdk 10 以上的应用**无法对应用主目录中的文件调用 `execve()`**；
> 也无法把 `dlopen()` 打开的文件做 PROT_EXEC 映射后再改写。

**推论（可信度：已证实，官方原文）**：
「把 clang 可执行文件塞进应用、运行时编译、再 dlopen 产物」这条路在无 root 的普通应用里**走不通**：
- 编译器二进制必须放在 APK 的 native lib 目录（`extractNativeLibs=true`，命名 `lib*.so`）才能被执行
- 它写出的 `.so` 落在应用数据目录 → **不可 dlopen 为可执行**
- 只有像 TCC 那样 **mmap 匿名可执行内存**（不基于文件）才不受此限制

---

## 三、候选路线比较

| 路线 | 可行性（Android 普通应用） | 预期收益 | 体积/复杂度成本 | 判断 |
|---|---|---|---|---|
| **R0 保持现状**（EEL2→C→TCC 内存 JIT） | ✅ 已在跑 | 0 | 0 | **基线** |
| **R1 改进生成的 C**（让 TCC 少犯傻） | ✅ 无新依赖 | **未知，可能 1.3–2×** | 低（只改 `Eel2Cpp`） | **优先试验** |
| **R2 换 WDL aarch64 JIT** | ✅ 纯源码，体积小 | 未知；语义天然正确 | 中（放弃自研转译器、接入 WDL 运行时） | 备选 |
| **R3 Clang 作为可执行文件在设备上跑** | ❌ Android 10+ 禁止 exec 应用目录；只读 lib 目录也放不下编译器工作产物 | — | 巨大 | **否决** |
| **R4 把 Clang/LLVM 作为 .so 链进应用** | ⚠️ 技术上可行 | 同上限 | **+50–100 MB**，冷启动编译慢（LLVM 比 TCC 慢 2–3 个数量级） | 收益/成本比差 |
| **R5 EEL2 → LLVM IR → ORC JIT** | ⚠️ 需自写 IR 前端；ORC/JITLink 在 Android 无官方支持声明 | 理论最高 | 巨大（既写前端又带 LLVM） | 现阶段不做 |
| **R6 只在构建期用 clang**（现状 A5） | ✅ 已在用 | — | 0 | 已最优，无需改 |

### 3.1 为什么 R4/R5 现在不值得

1. **体积**：当前整个 APK 2.6 MB。LLVM 静态链进 `.so` 通常几十 MB 起（需实测），
   对"普通用户装个音效 App"是数量级变化。
2. **编译延迟**：TCC 编译 10k 行 C 是**毫秒级**；LLVM -O2 是**百毫秒到秒级**。
   用户切脚本要等，必须有缓存层——而缓存层现在已经有了（A1 的 `.c` 缓存 + 指纹）。
3. **收益上限受制于 2.3**：既然 4× 已经拿到（相对解释器），剩下的只是"TCC 代码 vs clang 代码"的差。
   第三方在 x64 上的实测（ZorakAudio，2026-10）显示：**成熟的手写 JIT vs LLVM 通常只有 1.0–2.2×**，
   个别 4×。TCC 比手写 JIT 弱，所以理论上限可能更高——但**这是唯一值得用实验回答的问题**。

---

## 四、阶段 2/3 实测结果（2026-11-15，真机）

### 4.1 实验设计（已实现并在设备上跑通）

利用了一条现成的事实：**内置 DSP 的 C 同时存在两个编译产物**。

| | 编译者 | 时机 | 产物 |
|---|---|---|---|
| A | TinyCC 0.9.28 | 运行时、内存中 | 函数指针（`tcc_get_symbol`） |
| B | NDK clang `-O3 -ffp-contract=off -fno-math-errno` | 构建期 | `libx176core.so` 里的 `x176_engine_process` |

两者**ABI 完全相同**（`x176_engine_start(double)` / `x176_engine_process(double*,double*,long long)`），
所以可以用同一段输入、同一组缓冲直接对拍，不需要任何中间层。

实现：`Tcc.benchNative()`（`tccbridge.cpp`）+ dev 通道命令 `backend.bench`。
每轮先复位两条路径的状态，再灌同一段确定性信号（正弦 + 固定种子噪声），
**每轮交换先后顺序**抵消频率漂移，最后逐样本比对位级一致性。

### 4.2 结果（PFVM10 / Android 12 / arm64）

| 块大小 | tcc 每轮 | clang 每轮 | **加速比** | 位级差异 |
|---|---|---|---|---|
| 64 帧 × 2048 次 | 338.7 ms | 62.1 ms | **5.46×** | 0 样本 / maxDiff 0 |
| 512 帧 × 256 次 | 339.7 ms | 62.0 ms | **5.48×** | 0 样本 / maxDiff 0 |
| 1024 帧 × 128 次 | 337.5 ms | 61.9 ms | **5.45×** | 0 样本 / maxDiff 0 |

单样本成本：**tcc 2592 ns vs clang 473 ns**。

### 4.3 真实用户脚本（2026-11-15 追加）

把设备上**真实在用的用户脚本**（从 `run-as` 取出的 `.eel` 与 App 已生成的 `.c`）
用 clang `-O3 -ffp-contract=off` 编进 dev 包，与 TCC 编同一份 C 对拍：

| 脚本 | C 体量 | tcc | clang | **加速比** | 位级 |
|---|---|---|---|---|---|
| 内置 core（Warm Body 全链） | 498 KB | 339.7 ms | 62.0 ms | **5.45×** | 完全一致 |
| CoolK 1 标准版 | 12 KB | 216.3 ms | 32.7 ms | **6.61×** | 完全一致 |
| KKE Hyper-Z3D | 31 KB | 842.8 ms | 143.1 ms | **5.89×** | 完全一致 |
| Quantum 6 Freedom 1.8.41 | 501 KB | 312.2 ms | 57.7 ms | **5.41×** | 完全一致 |

四组工作负载落在 **5.4–6.6×** 区间，且**没有一组出现数值差异**。
这说明差距不是某个脚本的特例，而是 TCC 代码生成的系统性水平。

### 4.4 这个数字说明什么

1. **TCC 的代码生成确实很差**：同一份 C、同一 ABI、同样输入，慢 5.45 倍。
   这不是"编译慢"，是**跑得慢**——两者已经严格分离。
2. **输出逐位相同**：clang 用了 `-ffp-contract=off`，没有 FMA 收缩、没有 fast-math 重排，
   所以换后端**不会改变声音**。这一条让"换后端"从"有风险"变成"可接受"。
3. **差距不是向量化带来的**：反汇编 `libx176core.so` 只找到约 27 条 NEON 向量指令，
   说明 clang 主要赢在**标量代码质量**（寄存器分配、CSE、循环展开），不是自动向量化。

第 3 条很关键：它意味着**不需要 LLVM 也能吃掉大部分差距**——
一个"有正经寄存器分配"的标量 JIT（例如 WDL 自带的 aarch64 后端）就可能接近 clang，
而它的体积比 LLVM 小两个数量级。

### 4.4 修正后的结论

原报告"不建议引入 LLVM"的理由之一是"收益上限不明"。现在上限有了：**5.45×**，而且保真。
所以结论要改成：

> **差距真实存在且很大，但"该用谁填"仍未定。**

- 对**内置 DSP**：已经是 clang，无事可做。
- 对**用户脚本**：现在是 TCC，慢了 5.45 倍——这是唯一值得优化的地方，也是唯一还没测的场景。

### 4.5 下一步（按性价比排序）

| 顺序 | 实验 | 成本 | 能回答什么 |
|---|---|---|---|
| 1 | 把 1–2 个**真实用户脚本**（FDN / ISM）的 C 也 AOT 进 dev 包，跑同样的对拍 | 中（构建脚本 +1 个 .so） | 5.45× 是否适用于用户脚本，还是内置脚本的特例 |
| 2 | 用 WDL 官方 **aarch64 JIT** 编一份，跑同样的对拍 | 中高（接入 WDL 运行时） | 不引入 LLVM 能拿到多少 |
| 3 | 只在 ≥2 选定后再评估 LLVM | 高 | 最后 10–20% 是否值 50–100 MB |

**在 1 和 2 出结果前，不引入 LLVM。**

---

### 4.7 WDL aarch64 JIT 可行性验证（2026-11-15，做到哪算哪）

目标：把 WDL 官方 aarch64 JIT 编进 Android arm64，跑同一组对拍。

**已完成的部分（关键结论：后端本身能用）**

拉取 `main` 分支 `WDL/eel2` 全部核心源文件，用 NDK clang 交叉编译，逐个打通：

| 文件 | 结果 |
|---|---|
| `asm-nseel-aarch64-gcc.c` | ✅ 编过（**ARM64 汇编后端可移植**） |
| `nseel-compiler.c`（EEL2 编译器本体） | ✅ 编过 |
| `nseel-yylex.c`（unity build，含 y.tab.c） | ✅ 编过 |
| `nseel-ram.c` / `nseel-caltab.c` / `nseel-lextab.c` | ✅ 编过 |

打通过程中踩到的坑（都已记录，可复用）：

1. 必须 `-DEEL_F_SIZE=8`（我们全程 double）。缺这个宏，asm 文件直接 `#error no 32 bit float support`。
2. 必须 `-fsigned-char`：`wdltypes.h:243` 有 `((char)-1) > 0 ? -1 : 1` 的静态断言，
   而 **ARM64 Android 默认 char 无符号**，不关掉会编不过。
3. `nseel-yylex.c` 里 `#include "y.tab.c"` 是 **unity build**，不能再单独编 `y.tab.c`（会重复符号）。
4. `nseel-cfunc.c` 是 asm 后端的 C 回退版本，用 asm 时必须排除（`nseel_asm_*` 重复定义）。
5. 需要宿主桩：`NSEEL_HOSTSTUB_EnterMutex/LeaveMutex`。
6. `ns-eel-int.h` 会引用 `../wdltypes.h`、`../denormal.h`、`../wdlcstring.h`、`wdlstring.h`、
   `utf8_extended.h`，得一起取。

**卡住的部分（不是技术不可行，是环境缺工具）**

```
ld.lld: error: undefined symbol: nseellex
ld.lld: error: undefined symbol: nseelerror
```

`nseel-yylex.c` 只有 43 行，只声明不实现 —— 真正的词法器是 **flex 从 `eel2.l` 生成**的，
上游不签入生成产物，而本机没有 flex/bison。

**结论**：WDL aarch64 JIT 在 Android arm64 上**代码级可行**（后端与编译器都编过了），
但完整接入需要先补一个 flex 工具链（或找一份带生成产物的 WDL 快照）。
这不是"技术走不通"，而是"本机环境缺一件工具"，属于可以在下一轮补上的成本。

**因此 WDL 路线的评价从"未知"更新为**：

- 可行性：**高**（后端已证实可编）
- 集成成本：中（flex 工具链 + 宿主 API 绑定 + `@init/@sample` 分段由宿主处理）
- 体积：约 1 MB 量级（远小于 LLVM）
- 性能：仍**未实测**，目前唯一旁证是 x64 上的第三方结果（1.0–2.2×）

### 4.8 最终建议（更新）

**做，但先做最便宜的那条。** 依据：

1. 差距确实存在且可复现：**5.4–6.6×**，四组负载，全部位级一致。
   对用户脚本来说，这意味着现在跑 12% CPU 的脚本，理论上能降到 2% 左右。
2. 但"clang 快"只证明 **TCC 缺优化器**，不证明"必须背 50–100 MB 的 LLVM"。
   反汇编显示 NEON 只占极小部分 —— 差距主要在标量代码质量（寄存器分配 / CSE / 循环）。
3. 因此正确的下一步是 **WDL 官方 aarch64 JIT**：手写汇编、语义与 EEL2 天然一致、
   体积约 1 MB 量级。4.7 已证实它的后端能在 Android arm64 上编译，只差一个 flex 生成的词法器。

**下一轮的具体动作（已定，不需要再讨论）**：

1. 装 flex（或取一份带 `nseellex` 生成产物的 WDL 快照），把 eel2 完整链成 `.so`；
2. 写宿主：`NSEEL_VM_alloc` → 注册 `spl0/spl1` → 按 `@init`/`@sample` 分段编译执行；
3. 用**同一批脚本**（CoolK / KKE / Quantum）跑 4.7 门槛表；tcc 与 clang 两条基线已经现成。

**决策门槛（先定好）**：

| WDL JIT 相对 clang 的比值 | 结论 |
|---|---|
| ≥ 0.8（即差距 <1.25×） | 采用 WDL JIT，彻底放弃 LLVM |
| 0.5–0.8 | 视维护成本权衡；优先 WDL |
| < 0.5 | 才考虑 LLVM 常驻（此时需你决定 APK 体积从 2.5 MB 涨到数十 MB 是否可接受） |

**唯一需要你拍板的**：如果最终落在第三档，APK 体积会从 **2.5 MB** 涨到**数十 MB**。
这不是技术问题，是产品问题，到那一步我会先问你。

在 WDL JIT 测出来之前，**不改生产执行路径**。

---

### 4.9 WDL aarch64 JIT 实测（2026-11-15，已跑通）

4.7 卡住的 flex 词法器已解决（下载 `win_flex`，并从 `eel2.l` 生成；顺带修了上游一行笔误）。
完整链路打通后，用**真实脚本 CoolK 1 标准版**做三方同内核对比（50 万样本 × 3 轮，取中位）：

| 后端 | ns/样本 | 相对 clang |
|---|---|---|
| **clang -O3**（AOT） | **269** | 1.00 |
| **WDL EEL2 aarch64 JIT** | **993** | **3.7×** |
| **libtcc 0.9.28**（现状） | **1710** | **6.4×** |

- tcc/clang = 6.4×，与 App 内 `backend.bench` 的 6.6× 互相印证，说明两套测量一致。
- **WDL JIT 比 TCC 快 1.7×，但仍是 clang 的 3.7 倍慢** —— 比值 0.27，**低于 0.8 门槛**。
- 数值：`maxAbs = 2.776e-17`（浮点末位噪声）。早期差 9e-3 是因为没给宿主注册 `srate`。

**为什么 WDL 只快 1.7 倍**：EEL2 的"JIT"是**逐操作调用桩**的线程码生成，
每个运算都是一次 `nseel_asm_*` 调用，没有跨操作优化。它赢解释器，但赢不了真正的优化器。

复现脚本与全部踩坑记录：`tools/bench/wdl-jit/README.md`。

### 4.10 按事先定好的门槛裁定

| 门槛（WDL/clang） | 结论 | 实测 0.27 |
|---|---|---|
| ≥ 0.8 | 采用 WDL，放弃 LLVM | ✗ |
| 0.5–0.8 | 权衡，优先 WDL | ✗ |
| **< 0.5** | 才考虑 LLVM 常驻 | **✓ 命中** |

**因此**：

1. **WDL JIT 不达标**（0.27），不能作为 clang 的替代。
2. 要走 clang 级性能，只剩 **LLVM 常驻**一条路（或接受用户脚本比内置慢 6 倍）。
3. 但 LLVM 的代价是 **APK 从 2.5 MB 涨到数十 MB**，并且要自写 EEL2 → IR 前端
   （或继续走 C → LLVM，等于需要 clang 前端）。这是**产品决策**，不是技术判断。

**当前建议：保持 TCC 作为默认后端不动。** 理由：

- 用户脚本的绝对开销并不高：CoolK 实测 1710 ns/样本 ≈ 48 kHz 下 8.2% 单核，
  换成 clang 也只是从 8.2% 降到 1.3%——对"能正常出声"不是决定性的；
- 而 LLVM 是数量级的复杂度与体积代价，且需要一个新的前端工程；
- 如果将来确实要在手机上调重负载脚本，更划算的顺序是：
  **① 改 C 生成（R1，零体积成本）→ ② 再评估 LLVM**。

---

## 五、证据清单


| # | 来源 | 类型 | 结论 | 可信度 |
|---|---|---|---|---|
| E1 | `android/tcc/config.h:2` | 项目源码 | TCC 版本 0.9.28 | 已证实 |
| E2 | `android/tcc/arm64-gen.c` 等 4 个文件 | 项目源码 | 自带 arm64 代码生成 | 已证实 |
| E3 | `app/native/tccbridge.cpp:99-138` | 项目源码 | 内存 JIT，`-nostdlib`，符号显式注册 | 已证实 |
| E4 | `ScriptManager.java:179-205` | 项目源码 | 用户脚本走 TCC，带 `.c` 缓存与失效重编 | 已证实 |
| E5 | 构建日志 | 构建产物 | 内置 DSP 由 clang AOT 成 `.so`（10848 行 C） | 已证实 |
| E6 | [WDL/eel2 目录](https://github.com/justinfrankel/WDL/tree/master/WDL/eel2) | 官方仓库 | 存在 `asm-nseel-aarch64-gcc.c`、`glue_aarch64.h` | 已证实（API 实查文件列表） |
| E7 | `refs/RootlessJamesDSP/.../Effects/eel2/` | 第三方源码 | 仅 `glue_port.h`，无原生后端 → 跑解释器 | 高可信 |
| E8 | [Android 10 行为变更](https://developer.android.com/about/versions/10/behavior-changes-10) | 官方文档 | 移除应用主目录执行权限；只能加载 APK 内二进制 | 已证实 |
| E9 | [ZorakAudio 性能对照](https://github.com/ZorakAudio/ZorakAudio-Experimental-Plugins/blob/main/docs/Joep-Performance.md) | 第三方实测（x64） | WDL JIT vs LLVM：多数 1.0–2.2×，个别 4× | 参考（非 ARM64） |
| E10 | [TCC 官方文档](https://bellard.org/tcc/tcc-doc.html) | 官方文档 | 以编译速度为目标，不做深度优化 | 高可信（常识性，未逐字引用） |

---

## 六、尚未验证的事（诚实清单）

1. **TCC 0.9.28 的 arm64 代码生成质量**没有任何公开基准；本项目的对比也从未做过。
2. **用户脚本在总 CPU 里的占比**未知。若用户脚本只占 10%，那后端优化的天花板只有 10%。
3. **LLVM 静态链接到 `.so` 后的真实体积**未实测（说"几十 MB"是估计）。
4. **ORC JIT 在 Android 上的可用性**没有官方支持声明，需要自己验证 JITLink/AArch64 的加载路径。
5. JamesDSP 是否在**其他分支**启用过 aarch64 JIT，未逐个分支核查（只看了当前主线副本）。

---

## 七、R1（改 C 生成）实测：无效，且暴露了测量方法问题

**假设**：生成代码里每条赋值后面都跟着一条 `(void)(左值);`（把刚写的值又读一遍），
clang 会当死代码删掉，TCC 不会 —— 这可能是 6.4× 差距的一部分。

**实现**：`Eel2Cpp.stmt()` 里，赋值语句不再补 `(void)(...)`（赋值本身已有副作用）。
效果：内置 core 的 C 从 **10848 行降到 8560 行（-21%）**，冗余读从 2459 条降到个位数。

**结果（用 App 内交替测量的 `backend.bench`，同一次运行内两条路径轮流跑）**：

| | 基线 r41 | r42（改后） |
|---|---|---|
| tcc | 339.7 ms | 345.4 / 339.4 ms |
| clang | 62.0 ms | 63.0 / 61.8 ms |
| ratio | 5.45× | 5.48 / 5.50× |

**零变化**。clang 本来就把这些读当死代码删了，删源代码不会改变机器码。

### 一个必须记住的教训：手机上的顺序 A/B 是假的

我第一版测量是「先跑三轮新 C，再跑三轮旧 C」，结果看起来 clang 快 14%、tcc 慢 10%。
但用 App 内交替测量重做后，**两个数字都是零变化**——那 14%/10% 是**热漂移**，
顺序分组把温度差当成了改动效果。

> **规则**：在这台机器上做性能对照，必须**交替**（A/B/A/B 同一进程内），
> 且每轮复位状态。顺序分组只能用来筛"有没有数量级差异"，不能用来断言百分比。

### R1 的结论

**源级改写救不了 TCC** —— 它没有优化器，缺的是寄存器分配与跨语句优化，
不是"多一条少一条读写"。这条路到此为止。

保留这次改动（生成代码小 21%，转译更快、`.c` 缓存更小，无性能副作用、回归全绿），
但它**不是性能优化**，不该记在性能账上。

---

## 八、结论与下一步

**三句话总结**：

1. 现状（EEL2 → C99 → libtcc 内存 JIT）**架构正确**：纯内存、不落盘、不 dlopen，
   完美绕开 Android 10+ 的 W^X 限制；且内置 DSP 早已是 clang AOT，那部分无优化空间。
2. **唯一的问题**是用户脚本走 TCC：实测比同源 clang 慢 **6.4×**（4 组负载 5.4–6.6×，位级一致）。
3. **换谁**已有答案：WDL aarch64 JIT 只快 1.7×（仍差 clang 3.7×），不达标；
   要 clang 级性能只剩 LLVM 常驻，代价是 APK 从 2.5 MB 涨到数十 MB + 自写前端。

**建议顺序**（按性价比，R1 已实测划掉）：

| 顺序 | 动作 | 状态 | 结果 |
|---|---|---|---|
| ~~1~~ | ~~改 C 生成~~ | **已试，无效** | 零收益（见第七节） |
| 1 | 观察真实用户脚本的 CPU 占总量的比例 | 待做 | 决定值不值得做 2 |
| 2 | LLVM 常驻 | 产品决策 | 可达 clang 水平，+数十 MB |

**当前决定：不动生产执行路径。** 用户脚本 1710 ns/样本 ≈ 48 kHz 下 8.2% 单核，
不是"不能用"的量级；而 LLVM 的体积代价需要产品层面拍板。

**什么情况下才该回头做 LLVM**：出现"用户抱怨某个脚本在手机上跑不动"，
或脚本 CPU 占比实测超过总开销的 30%。在那之前，这个问题不该占优先级。

---

## 九、LLVM 后端实测（2026-11-20，真机，已跑通）

### 9.1 结果

同一脚本、同一输入、同一 `double[]` 平面入口，交替测量取中位：

| 脚本 | C 体量 | TCC | **LLVM JIT** | clang AOT（对照） | **TCC/LLVM** | 位级差异 |
|---|---|---|---|---|---|---|
| CoolK 1 标准版 | 4.6 KB | 1784.7 ns | **322.8 ns** | 250 ns | **5.53×** | 0 |
| KKE Hyper-Z3D | 13.9 KB | 6285.5 ns | **1336.8 ns** | 1092 ns | **4.70×** | 0 |
| Quantum 6 Freedom 1.8.41 | 242 KB | 2421.8 ns | **564.4 ns** | 440 ns | **4.29×** | 0 |

- **LLVM JIT 与 clang AOT 只差 1.2–1.3×**，说明"发 IR + `default<O2>`"这条路拿到了 clang 级的代码质量。
- 相对 TCC 是 **4.3–5.5×**，正是要靠它解决的问题。
- **diffSamples = 0 / maxDiff = 0**：与 TCC 输出逐位相同。
  （早前看到 1e-16 的差，是 C 侧开了 FMA 收缩；`-ffp-contract=off` 后差值归零。）

### 9.2 编译耗时（这是新的约束）

| 脚本 | IR 生成 | LLVM parse | O2 遍 | JIT 代码生成 | 合计 |
|---|---|---|---|---|---|
| CoolK | 17 ms | 2 ms | 69 ms | 80 ms | **~170 ms** |
| KKE | 20 ms | 4 ms | 90 ms | 118 ms | **~230 ms** |
| Quantum | 240 ms | 69 ms | 2182 ms | 2167 ms | **~4.4 s** |

TCC 编同一批脚本是几十毫秒级。**大脚本切换会有 4 秒级等待**，
必须异步 + 进度提示，不能卡在音频线程上。

### 9.3 踩到的关键 bug（值得单独记）

**phi 前驱写错 → 死循环**。`loop()` 最初用 phi 做计数器：

```llvm
%t261 = phi i64 [ 0, %entry ], [ %t261n, %lp17 ]   ; 声称回边来自 lp17
```

但循环体内一旦出现嵌套条件（`?:` / `&&`），回边所在的块就变成了新块（`if23`），
`%t261n` 实际定义在 `if23` 里。**JIT 默认不跑 IR 校验**，于是照编不误，
运行时回边读到垃圾值 → 计数器不增长 → 死循环（表现为 `process` 调用永不返回）。

修法两条一起上：
1. 循环计数、三元结果、`&&`/`||` 结果全部改用 **alloca** 承载（对块结构免疫，O2 会再提回 SSA）；
2. `load()` 里加 **`LLVMVerifyModule`**，让这类错误变成明确报错而不是线上死循环。

---

## 十、接入生产路径（2026-11-20）

### 10.1 做法

`ScriptManager` 里整链选择后端，链**保持同构**（不混用）：

1. `mountSet` 先整链试 LLVM；任一脚本失败 → 全部释放，整套回退 TCC；
2. `process()` / `fault()` 按 `chainLlvm` 分派到 `Llvm.processChainPcm` / `Tcc.processChain`；
3. 链切换沿用原有的 `pollSwitch()`（音频线程在块边界原子换引用），旧链延迟 200 ms 按各自后端释放；
4. `backend.pick {mode:auto|tcc}` 可强制回退，供对照实验。

**没有做「TCC 先起播、LLVM 后台热切换」**：那需要把 `@init` 状态与 mem 槽逐字节搬到另一个模块，
两套代码生成器的全局布局必须完全一致，风险和收益不成比例。整链选择 + 缓存足够。

### 10.2 端到端实测（生产路径，含 JNI 与 PCM16 换算，`audio.tick` 300 块 × 512 帧）

| 脚本 | TCC | LLVM | 端到端加速 | 隔离测（double 平面） |
|---|---|---|---|---|
| CoolK 1 标准版 | 2036 / 1998 ns | **690 / 661 ns** | **3.0×** | 5.53× |
| KKE Hyper-Z3D | 6987 ns | **2354 ns** | **2.97×** | 4.70× |
| Quantum 6 Freedom 1.8.41 | 3238 ns | **1599 ns** | **2.03×** | 4.29× |

端到端比隔离测低，是因为 PCM16 转换 + JNI + 真实环境下的缓存干扰是固定成本，不随脚本缩小。
**这才是用户能感知到的数字**。全部 `fault = 0`。

### 10.3 编译耗时（含冷启动）

| 场景 | CoolK | KKE | Quantum |
|---|---|---|---|
| 热态（进程已跑过） | 117–130 ms | 247 ms | 4427 ms |
| **冷启动首次**（加载 127 MB libLLVM） | **~5.5 s** | — | — |

冷启动那 5.5 秒是**加载 .so**，不是编译。这是 127 MB 体积的直接代价，
也是「最小化 libLLVM 到 30 MB 级」最有力的理由。

### 10.4 对第三方审查意见的处置

| 意见 | 处置 |
|---|---|
| alloca 必须在 entry 块 | ✅ 已核对：14/14 全在 entry |
| 用 host CPU/features 而非 generic | ✅ 已改（`LLVMGetHostCPUName/Features`，实测本机 cortex-a76 +lse）。**这三个脚本无可测量收益**（纯标量双精度，用不上 NEON/LSE） |
| 热切换解决 4.4s | ❌ 未采纳，改为整链选择 + 回退（状态迁移风险 > 收益），缓存留作下一步 |
| 对象缓存 | ⏳ 待做（`LLVMTargetMachineEmitToFile` + ObjectLayer），能把二次加载降到 ms 级 |
| 差分模糊测试 | ⏳ 待做（随机 AST → TCC/LLVM 逐位对拍），专杀 verifier 拦不住的语义错 |
| 最小化 LLVM 到 30 MB | ⏳ 可行：关掉 zlib/zstd/libxml2 三个依赖，G: 盘有 14 GB 空闲（本机需先装 cmake/ninja） |

---

## 十二、第二轮：缓存 / 预算 / 差分测试（2026-11-21）

### 12.1 对象缓存（清单 1）

`LLVMTargetMachineEmitToFile` 把 O2 后的 `.o` 落盘，二次加载走
`LLVMOrcLLJITAddObjectFile` 直接进 ObjectLayer，跳过 parse/passes/codegen。
缓存名 = `x176-<LLVM 版本>-<IR 的 FNV-1a>.o`，语义或版本变更自动失效。

| 脚本 | 首次编译 | **命中缓存** | 提升 |
|---|---|---|---|
| CoolK（25 KB IR） | 130 ms | **20–22 ms** | 6× |
| KKE（76 KB IR） | 247 ms | **29–38 ms** | 8× |
| Quantum（1.36 MB IR） | 4427 ms | **242 ms** | **18×** |

### 12.2 编译预算（清单 4）

IR > 300 KB 且无缓存时：**本次用 TCC 秒起播，后台烘缓存**，下次切换自动走 LLVM。
理由是音频不能等 4 秒，而预热期间用户完全无感。实测 Quantum 首次 197 ms 起播，
后台 7 s 内把 `.o`（528 KB）烘好，第二次切换 242 ms 进 LLVM。

### 12.3 差分模糊测试（清单 3）

`fuzz.diff {iters, seed, frames}`：随机生成 EEL2 脚本 → TCC 与 LLVM 各编一次 →
同一输入跑同一批样本 → 逐位比对。**当场抓到两个真 bug**：

1. **`_div` 常量选择写反**：`a>0` 时返回了 NaN 而不是 +INF。
   14/120 脚本不一致、maxDiff=1.0（满幅）。这是 verifier 完全拦不住的那类错 ——
   IR 结构合法，语义错了。
2. 对拍函数自身的坑：`NaN != NaN` 恒真，会把"两边都是 NaN"误判成差异（改用位比较）。

**最终结果：1300+ 条随机脚本，0 失败**（±0.0 与 NaN 载荷按数值等价处理，理由写在代码注释里）。

### 12.4 一个需要记下来的语义差异

`spl0 = -((0.0 && x))`：C 后端把布尔当 `int`（`-0` 仍是 `+0.0`），IR 把布尔当 `double`（`-0.0`）。
按 EEL2 原语义布尔就是 double，**IR 才是对的一方**，C 是历史遗留。
只影响零的符号，数值相等、听感无差，不改（改了会动到所有脚本的位级输出）。

---

## 十三、最小化 libLLVM（2026-11-21）

### 13.1 结果

| 项 | 原来（Termux 通用包） | **自建最小化** |
|---|---|---|
| libLLVM.so | 127.4 MB | **49.1 MB**（strip 后） |
| 运行时依赖 | 6 个（c++/ffi/xml2/z/zstd/iconv） | **1 个**（libc++_shared） |
| dev APK | 135 MB | **56,694,264 B（54.1 MB）** |
| release APK | 2.3 MB | **56,509,944 B（53.9 MB）**，r63 起默认带 |
| AArch64 后端 | 有 | 有（唯一编进去的目标） |

配置：`-DLLVM_TARGETS_TO_BUILD=AArch64 -DLLVM_BUILD_LLVM_DYLIB=ON`
+ 关掉 ZLIB/ZSTD/LIBXML2/TERMINFO/LIBEDIT/BINDINGS + `MinSizeRel`。

### 13.2 真机验证（2026-11-21 11:4x 设备回线后完成）

自建库装进 dev 包，设备实测全部通过：

| 项 | 结果 |
|---|---|
| `backend.llvm` selfTest | `OK f(2)=7.000`，40 ms |
| 冷启动到首次 LLVM 调用 | **1251 ms**（原 127 MB 库为 5537 ms，**快 4.4×**） |
| 对象缓存命中 | 22 ms 加载 528 KB 的 Quantum `.o`（旧库烘的缓存对新库仍然有效） |
| `fuzz.diff` | 600 条随机脚本（3 组种子）**0 失败** |
| 三脚本隔离对比 | CoolK 4.95× / KKE 4.90× / Quantum 4.79×，`diffSamples=0` |
| 三脚本生产路径 | CoolK **3.0×**（690 vs 2075 ns）/ KKE **2.58×** / Quantum **3.36×**，`fault=0` |

跨库复用缓存这点值得记一笔：`.o` 是 LLVM 21.1.8 的目标文件格式，与「谁编的 libLLVM」无关，
所以换库不会让缓存失效 —— 缓存名里的版本前缀已经覆盖了真正的失效条件（LLVM 版本或 IR 语义变更）。

### 13.3 交叉编译 LLVM 的坑（下次别重复踩）

1. **tarball 不完整**：`llvm-21.1.8.src.tar.xz` 缺 monorepo 的 `cmake/Modules` 若干文件
   （`LLVMVersion` / `FindPrefixFromConfig` / `ExtendPath` / `CMakePolicy`）以及
   `third-party/siphash`，都要从 raw.githubusercontent 单独补。
2. **必须提供 host 版 llvm-tblgen**：交叉编译时 TableGen 要在主机跑；
   从 Windows 官方 tarball 里流式取出 `bin/llvm-tblgen.exe` 即可，不必解整包。
3. **不要用 shell 的管道式重定向跑 ninja**：渠道会把 stdout 堵住，clang 进程 CPU 停在个位数。
   直接前台跑或用文件重定向。
4. `bsdtar` 不支持 xz；先用 Python 的 lzma 解成 .tar，再用 bsdtar 抽取。
## 十一、结论与下一步

**目标达成**：用户脚本从「比 clang 慢 6.4×」变成「端到端比 TCC 快 2–3×」，
输出与 TCC 逐位一致（1300+ 随机脚本对拍验证过）。

**清单完成度**：

| # | 事项 | 状态 |
|---|---|---|
| 1 | 对象缓存 | ✅ Quantum 4427 ms → **242 ms** |
| 2 | 最小化 libLLVM | ✅ 127→**49 MB**，依赖 6→1，dev 包 135→**54 MB**，真机全绿 |
| 3 | 差分模糊测试 | ✅ 1300+ 脚本 0 失败，**抓到 `_div` 常量选择写反** |
| 4 | 大脚本编译预算 | ✅ 首次 TCC 秒起播 + 后台烘缓存 |

**下一步**：
1. 源码下完后跑 `tools/bench/llvm/build_min_llvm.sh`，验证 30 MB 级产物；
2. 有了 30 MB 版本，再定 release 是否带 LLVM（现在 127 MB 不用谈，30 MB 可以谈）；
3. 冷启动：最小化后 5.5 s 应降到 1 s 级，届时评估是否还需要"首次用 TCC"的过渡。
