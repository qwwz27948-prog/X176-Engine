# X176 EEL 参数分区与用户可写区报告

> 读取对象：`C:\X176\android\app\assets\x176.eel`（应用内置 Warm Body 资产）  
> 版本：Quantum 6 Freedom 1.8.41 / Tuning: Warm Body v1  
> 规模：4,330 行，222,108 字节，104 个函数  
> SHA-256：`ebe09c112272cac0f9ae8e3576f1b013d9ced3d01e641daab2b878c2dbf59892`  
> 说明：`tmp_eel/Quantum_6_Freedom_1.8.41.eel` 是同一引擎的用户预设变体（4,494 行），节点与默认值不同，但本文的分区和 API 结论同样适用。

---

## 0. 结论先行

这份脚本不是“一个参数平铺的效果器”，而是三层结构：

1. **构建方写死的发动机**：节点处理顺序、M/S 框架、p[] 字段布局、内存基址、枚举、三份镜像引擎体、逐样本循环、安全钳位。这些不是用户旋钮。
2. **构建方开放给用户的调音面**：
   - 4 个 `PRE_*` 宏旋钮；
   - 4 个默认 EQ 节点的 20 个参数（mid/side 权重、频率、增益、Q）；
   - 7 个 `CONST_*` 全局量（输入/输出增益、宽度、相位、Hue、Damping、输出限幅）。
   三者合计 **31 个“正常用户参数”**。
3. **允许用户自行搭建的扩展区**：
   - Section 3 `Presets — Freedom 自由节点配置区`：写新 `node_begin / set_p_* / node_end`；
   - Section 3.6 `Spatial Bus 预设区`：写 `s_bus / s_add_* / s_finalize`；
   - 顶层 `PRE_* / CONST_*` 变量区：新增 UI 可识别的参数；
   - 以及脚本级的全部 `set_p_*` 参数（比 App 当前自动显示的更多）。

但 App 当前（r73）的 `EelParams.scan` 会把这份文件识别成 **51 个参数**，不是 31 个。多出的 20 个里：

- **19 个是构建方校准常数**（`SAFE_A/B`、各种 `*_SCALE`、平滑系数、`SOUND_C` 等），不是给普通用户调的；
- **1 个是运行时假阳性**：`BUS_ANY`。它在 `s_finalize()` 里会被重算，写在 824 行没有实际作用。

这是本报告最重要的结论：**“App 能扫到”不等于“构建方想给用户调”。**

“31 个正常用户参数”是依据构建方注释、变量命名和区块用途做出的意图判定，不是脚本里的强制白名单；脚本本身没有 `@ui` / `@hidden` 这类机器标记。

---

## 1. 全文件分区地图

| 行号 | 区块 | 归属 | 用户能否写 | 作用 |
|---|---|---|---|---|
| 1–418 | 文件头、维护规范、架构说明、更新日志 | 构建方 | 否 | 只读文档；LiveProg 会扫描注释，不能写裸 `@init` / `@sample` 字样 |
| 419–421 | `[SECTION 1]` / `@init` | 构建方 | 否 | 初始化段入口 |
| 422–428 | `CONST_*` 全局静态配置 | **用户设置** | **是** | 7 个全局量 |
| 430–469 | 安全上限、节点规模、内存基址、EQ 类型枚举 | 构建方 | 否 | 结构常量；改动需重算布局/重做验证 |
| 471–618 | `p[] / st[] / sat_st[] / apf_st[]` 字段命名表 | 构建方 | 否 | 固定字段索引；62–79 / 101–102 为空洞，新增字段只能用 105–109 |
| 621–674 | 派生数学常量、缩放、平滑系数 | 构建方校准 | 否（专家也不建议） | `SAFE_A/B`、`*_SCALE`、`*_COEFF_REF`、`*_K` 等 |
| 676–827 | 空间总线容量、内存、stage 字段、primitive 枚举 | 构建方 | 否 | `BUS_MAX / STAGE_MAX / TAP_MAX / BUS_POOL` 等 |
| 829–1131 | 节点 setter 实现（EQ、MS、塑形、Dyn、Spread、Warp、Filter、Flex） | 构建方 | 否 | 用户可“调用”，不可改函数体 |
| 1133–1257 | `node_begin / node_end / rebuild_active_list` | 构建方 | 否 | 工厂复位、活动表、三表分流 |
| 1259–1384 | `[SECTION 3]` 节点预设区 | **用户扩展** | **是** | PRE 旋钮、默认 4 节点、示例节点 |
| 1279–1282 | `PRE_BASS/BODY/MID/TOP` | **用户设置** | **是** | 4 个宏旋钮 |
| 1284–1334 | 默认 Warm Body 节点 + 注释示例 | **用户设置/扩展** | **是** | 节点 1–4；示例 5–7 默认注释关闭 |
| 1372–1374 | 初始化收尾线 / `rebuild_active_list()` | 构建方边界 | 否 | 节点配置写在此行之后会静默失效 |
| 1386–3437 | `[SECTION 3.5]` 空间总线引擎 + 配置 API | 构建方 | 调用，不修改 | `s_bus / s_add_* / s_curve / s_ism / s_roommodes` 等 |
| 3439–3631 | `[SECTION 3.6]` 空间总线预设区 | **用户扩展** | **是** | 两条总线、16 stage、示例 A–L；3631 行 `s_finalize()` |
| 3633–4188 | `[SECTION 4]` Atomic Core Engine | 构建方 | 否 | 单通道/双通道引擎，三副本同步纪律 |
| 4190–4330 | `[SECTION 5]` `@sample` 运行期 | 构建方 | 否 | 逐样本循环；不是用户配置区 |

`@init` 从 421 行开始，`@sample` 在 4192 行。App 的参数扫描只读取 `@sample` 之前的顶层数值赋值。

---

## 2. 构建方写死的部分

### 2.1 拓扑与处理顺序

文件在 198–204 行明确写了“固定不变（与 1.7.31 完全一致）”：

- 引擎拓扑：SVF 输入级 → 塑形/动态组 → APF → EQ 输出；
- spread / warp / filter_mix / filter_lp 挂在 Dyn 链下，需 `set_p_dyn` 启用载体；
- M/S 双通道框架与全局 Width / Phase / Gain 的行为。

这些不是通过某个参数打开的开关；改它们等于改音频基线。

### 2.2 内存布局与字段表

- `MAX_NODES = 10`、`NODE_STRIDE = 110`、`CH_OFFSET = 2000`；`M_P / M_S_MID / M_S_SIDE / M_SAT / M_AP / M_APF` 是固定基址。
- 452–455 行给了扩大 `MAX_NODES` 的唯一正确步骤：≤17 可直接改；>17 必须移动 `M_S_SIDE / M_SAT / M_AP / M_APF` 并调整 `CH_OFFSET`。
- 617–618 行明确：p[] 索引 62–79 / 101–102 / 105–109 是遗留空洞，不能随意复用；新增字段只能用 105–109。
- 总线侧 `S_BUF / S_ST / S_TAP / ... / S_TOP` 是一整张固定分区表；`BUS_POOL = 131072` 槽/总线，溢出时会截断并置 `S_OVERFLOW`。

### 2.3 枚举与调度

- `TYPE_LP / HP / PEAK_SVF / LO_SHELF / HI_SHELF / PEAK_BQ` 是 EQ 类型枚举；
- `S_T_TAP ... S_T_NOISE` 是总线 primitive 类型枚举；
- `s_run_bus()`（2287 行）是固定 22 路 dispatch；
- 新增 primitive 类型不是“写几行配置”能完成的：要扩枚举、扩 dispatch、扩内存与 stage 字段，并重做验证。

### 2.4 引擎函数与采样段

- `process_engine_atomic()`（3646 行）与 `process_engine_atomic_dual()`（3849 行）是声音本体；
- 三份引擎体必须同步修改（3637–3644 行），不能只改一份；
- `@sample` 4192–4330 是逐样本执行路径，任何用户配置都不应写在这里；
- LiveProg 没有运行期滑条/块段；改配置必须整文件重载并重跑 `@init`（1142–1143 行）。

### 2.5 安全钳位

这些是构建方写的“防炸边界”，不是用户参数：

| 行 | 常量 | 作用 |
|---:|---|---|
| 431 | `MS_W_MAX = 4.0` | M/S 权重上限 |
| 432 | `FILTER_RES_MAX = 0.7` | Filter LP 共振上限 |
| 433 | `SPREAD_AMT_MAX = 0.95` | Spread 环增益 < 1 |
| 434 | `WARP_STRETCH_MAX = 1.0` | Warp 拉伸上限 |
| 435 | `APF_FB_MAX = 0.9` | APF 反馈上限 |
| 436 | `SPREAD_COLOR_MAX = 5.0` | 防 exp 溢出 |

此外，每个 setter 内部还有频率 / Q / 增益 / 延迟等钳位，例如 `set_p_eq` 的频率 20–SAFE_SR_LIMIT、Q 0.1–24、增益 −120–24 dB。这些钳位是构建方对“任何用户输入”的兜底，不应被 UI 绕过。

### 2.6 构建方校准常数：App 能扫到，但不是用户旋钮

App 的启发式把“带行内注释、非结构名”的顶层赋值收进“高级参数”。这份文件里有 19 个这样的校准量：

| 行 | 名称 | 性质 |
|---:|---|---|
| 636 | `SQ2_INV` | 1/√2 数学常数（LR4） |
| 637 | `SAFE_A` | SVF 输入尺度；改动即变声 |
| 638 | `SAFE_B` | 组合系数幅值域；改动即变声 |
| 642 | `EQ_DAMPING_SCALE` | Damping 映射缩放 |
| 643 | `HUE_EVEN_BASE_SCALE` | Hue/Even 基础量缩放 |
| 644 | `SHARP_BASE_SCALE` | Sharp 基础量缩放 |
| 645 | `COMB_BASE_SCALE` | Comb 基础量缩放 |
| 646 | `SPREAD_AMT_SCALE` | Spread 缩放 |
| 647 | `WARP_STRETCH_SCALE` | Warp 拉伸缩放 |
| 650 | `WARP_WRAP_AMT` | Wrap 系数 |
| 651 | `WARP_XSAW_SCALE` | Warp x_saw 缩放 |
| 654 | `SMOOTH_REF_SR` | 校音基准采样率 |
| 656 | `DAMP_SMOOTH_COEFF_REF` | Damping 平滑系数 |
| 657 | `DC_FILTER_COEFF_REF` | DC 滤波系数 |
| 658 | `EVEN_SMOOTH_COEFF_REF` | Even 平滑系数 |
| 664 | `SAW_DECAY_K` | Saw 塑形衰减 |
| 666 | `SHARP_SOFT_K` | Sharp 软限幅 |
| 667 | `WARP_XSAW_FRAC` | Warp 分数混入 |
| 689 | `SOUND_C` | 声速 343 m/s（房间几何物理常量） |

这些量改动会改变音色基线或验证结果，不应作为普通用户滑条。尤其是 `SAFE_A/B`，注释本身写着“改动即变声”。

第 20 个 `BUS_ANY`（824 行）是运行时派生量：`s_finalize()` 会按总线启用状态重新计算它，直接改 824 行没有效果。它应被排除在 UI 参数之外。

---

## 3. 构建方开放给用户的调音面

### 3.1 四个 `PRE_*` 宏旋钮（脚本明确写“旋钮”）

| 行 | 名称 | 默认 | 作用 | 语义 |
|---:|---|---:|---|---|
| 1279 | `PRE_BASS` | 1.0 | 75 Hz 钟形增益的倍率 | 1=默认，0=关闭该段，>1=加重 |
| 1280 | `PRE_BODY` | 1.0 | 250 Hz 低架增益的倍率 | 同上 |
| 1281 | `PRE_MID` | 1.0 | 3.3 kHz 钟形增益的倍率 | 同上 |
| 1282 | `PRE_TOP` | 1.0 | 6.3 kHz 钟形增益的倍率 | 同上 |

这 4 个是文件里唯一被直接称为“旋钮”的用户参数。

### 3.2 默认 4 个节点的 EQ / 权重参数（20 个）

| 节点 | 行 | 类型 | 频率 | 增益 | Q | mid 权重 | side 权重 |
|---:|---:|---|---:|---|---:|---:|---:|
| 1 | 1288 | `TYPE_PEAK_SVF` | 75 | `1.8 × PRE_BASS` | 1.1 | 1.0 | 0.0 |
| 2 | 1297 | `TYPE_LP` | 250 | `1.0 × PRE_BODY` | 0.6 | 1.0 | 0.0 |
| 3 | 1304 | `TYPE_PEAK_SVF` | 3300 | `−2.0 × PRE_MID` | 0.8 | 1.0 | 1.25 |
| 4 | 1310 | `TYPE_PEAK_SVF` | 6300 | `−1.2 × PRE_TOP` | 1.0 | 1.0 | 1.25 |

App 会把每个节点的 mid、side、频率、增益、Q 各拆成一个参数；其中“增益”是基础系数（1.8 / 1.0 / −2.0 / −1.2），而 `PRE_*` 是再乘一层的宏。所以实际增益 = 基础系数 × PRE 倍率。**同一个音色有两个可调入口**，UI 需要明确这是“基础值 + 宏倍率”，否则用户会疑惑为什么改了两处都变。

### 3.3 七个 `CONST_*` 全局量

| 行 | 名称 | 默认 | 作用 | 说明 |
|---:|---|---:|---|---|
| 422 | `CONST_IN_GAIN_DB` | 0.0 | 输入增益（dB） | 纯线性增益 |
| 423 | `CONST_OUT_GAIN_DB` | −1.2 | 输出增益（dB） | 注释明确“嫌小声可调回 0” |
| 424 | `CONST_WIDTH_COMP` | 0.0 | 全局宽度补偿 | 负值会被钳到 0 |
| 425 | `CONST_PHASE_DISP` | 0.0 | 相位偏移 | 一阶全通系数，钳在 ±0.95 |
| 426 | `CONST_HUE_GLOBAL` | 0.0 | 全局 Hue 叠加 | 进入 Even/Hue 基础量 |
| 427 | `CONST_DAMPING` | 0.0 | 全局阻尼 | 仅 Dyn 载体消费，改动即变声，属于高级设置 |
| 428 | `CONST_OUT_LIMIT` | 0.0 | 输出软限幅开关（0/1） | 启用总线后建议设为 1 |

这 7 个是全局、与具体节点无关的用户设置；其中 `CONST_DAMPING` 更接近“高级音色设置”，不是基础增益类旋钮。

### 3.4 脚本级用户可调，但 App 当前不会自动显示的部分

`set_p_*` 的其余参数也是开放给预设作者的，但 `EelParams.parseNodes()` 只解析：

- `node_begin(idx, mid, side)` 的权重；
- `set_p_eq(idx, type, freq, gain, q)` 的频率/增益/Q。

它不会自动扫描这些 setter 的参数：

| 函数 | 用途 |
|---|---|
| `set_p_comb / even / odd / sharp / hue / sq / tri / saw / fold / tone` | 各类塑形模块 |
| `set_p_apf` | 全通相位染色 |
| `set_p_dyn` | Dyn 链载体 |
| `set_p_spread / warp` | 空间扩展 / 扭曲 |
| `set_p_filter_mix / filter_lp` | Mix/LP 滤波 |
| `set_p_flex / flex_index` | Flex 模块 |
| `set_p_send` | 节点 → 总线发送量 |

如果要把这些值暴露到 App 参数面板，最稳的做法是新增一个顶层 `PRE_*` 变量，再在 setter 里乘/引用它，例如：

```eel
PRE_ODD = 0.3; // 奇次谐波强度

node_begin(5, 1.0, 1.0);
  set_p_odd(5, PRE_ODD, 1.0, 1.0, 1.0);
node_end(5);
```

App 会识别 `PRE_ODD`，但不会识别 `set_p_odd` 里的 0.3 字面量。

---

## 4. 用户可自行写入的区域

### 4.1 新节点：Section 3，1276–1372 行

这是最明确的用户扩展区。推荐骨架：

```eel
node_begin(5, 1.0, 1.0);                         // 节点号 1..10；mid/side 权重
  set_p_eq(5, TYPE_PEAK_SVF, 1200, 3.0 * PRE_X, 0.9);
  set_p_odd(5, 0.2, 1.0, 1.0, 1.0);
  set_p_send(5, 0, 0.35, 0.0);                   // 送到总线 0
node_end(5);
```

规则：

- 节点号 1–10，可跳号；`MAX_NODES = 10`。
- `node_begin` 必须是该节点第一个调用，会清零参数与状态、写入默认 EQ 和权重。
- 只写要启用的模块；未调用 = 关闭。
- `node_begin(n, 0, 0)` 的节点会被 `rebuild_active_list()` 过滤，不进采样段。
- 所有节点配置必须写在 1374 行 `rebuild_active_list();` 之前；写在之后参数会写入内存但不会进入处理表，静默失效。
- 新增节点数量增加会消耗算力；默认 Warm Body 只有 4 个节点是有意的。

### 4.2 新参数：顶层变量区（`PRE_*` / `CONST_*`）

要新增一个 App 可识别的参数，建议放在 1279 行 `PRE_*` 区块，或 422 行 `CONST_*` 区块：

```eel
PRE_AIR = 1.0; // 空气感：6.3kHz 以上的辅助量
```

识别规则（与 `EelParams.java` 一致）：

- 必须是 `@sample` 之前的顶层赋值；
- 必须有数字字面量（可带符号/小数/科学计数）；
- 建议带行内 `//` 注释，否则只会被当作普通变量，不会进入“高级参数”；
- 不能以 `S_` / `s_` / `_` 开头；
- 不能使用结构名：`TYPE_*`、`M_*`、`G_*`、`*_SLOTS`、`*_STRIDE`、`*_OFFSET`、`*_POOL`、`*_MAX`、`*_MIN`、`*_NMAX`、`MAX_NODES`、`*_[A-Z]?N`；
- 不要在函数体内部或 `@sample` 后赋值；
- 注释不要出现裸 `@init` / `@sample` 字样（LiveProg 全文扫描注释）。

严格说，App 的“高级参数”启发式也会识别任何带注释的非结构名（例如普通的 `FOO = 1.0; // ...`）。但为了表达构建方意图，新增用户参数应优先用 `PRE_*` 或 `CONST_*` 前缀；不要把内部校准量混进用户区。

### 4.3 新总线 / 新房间：Section 3.6，3439–3631 行

这是第二个明确的“积木区”。推荐骨架：

```eel
s_bus(0, 1.0, 0.5, 0.5);              // 总线 0；输入/返回 mid/返回 side
s_bus_src(0, 3, 0);                   // src=3 主路全声，rep=0 叠加
s_add_bq(0, 1, 90, 0.707, 0.0, 1.0, 0.0);
s_add_tap(0, 4, 1.0, 1.0, 0.0, 1, -1, 0.0);
s_finalize();                         // 必须最后
```

可用能力：

- 23 个 `s_add_*` primitive：TAP、DIFF、LOOP、APD、MOD、FDN、MSX、BAND、DECO、ITD、RESO、AIR、DOP、TABLE、MUL、ENV、DOM、BQ、USERBQ、XOVER、DYN、TRANS、NOISE；
- 配置期生成器：`s_ism*`（镜像声源）、`s_roommodes`（房间模态）；
- 辅助写入器：`s_tap`、`s_fdn_line`、`s_band`、`s_band_pan`、`s_xo`、`s_curve`；
- 输入路由：`s_bus_src(bus, src, replace)`；
- 节点发送：`set_p_send(node, bus, mid, side)`（写在节点 block 内）。

边界：

- `BUS_MAX = 2`，**合法总线号只有 0 和 1**。示例 L（3482 行）以及文件头 408–412 行的“三总线多段接法”写了总线 2；`s_bus(2, ...)` 会被钳到 1，和总线 1 撞车。如果确实要 3 条总线，必须改 `BUS_MAX` 并重算 S_ 内存。
- `STAGE_MAX = 16`：每条总线最多 16 个 stage。
- `TAP_MAX = 64`、`FDN_N_MAX = 16`、`MOD_MAX = 8`、`ENV_MAX = 8`、`XO_BAND_MAX = 4`、`MODE_MAX = 32`、`BAND_MAX = 4`、`BAND_ORD_MAX = 4`、`DECO_N_MAX = 8`、`CURVE_N = 256`。
- `s_finalize()` 必须最后调用（3631 行）；之后写的总线配置不会生效。
- 湿路径很容易冲过 0 dBFS；启用总线时建议把 `CONST_OUT_LIMIT` 设为 1。
- 运行期读头、环增益等已有硬钳位，但用户仍要为自己的参数组合负责。

### 4.4 不可由用户扩展的部分

以下不属于“预设区”，不能靠改写 Section 3/3.6 完成：

- 新增 primitive 类型 / 新 dispatch 分支；
- 新增 p[] 字段（真空洞只有 105–109，且属维护者级改动）；
- 改节点引擎拓扑、三份镜像引擎体、采样段；
- 改内存基址、总线容量、节点上限；
- 引入未验证的 EEL 内建函数（`tanh`、`log`、`rand` 等）；
- 在 `@sample` 里写用户配置。

这些需要构建方改引擎并重新验证，不属于用户可写区。

---

## 5. 当前 App 的参数面板 vs 构建方意图

`EelParams.scan` 是一个“发现式”解析器，不是白名单。它对着这份文件实际返回 51 项：

| 来源 | 数量 | 构建方意图 | 建议 |
|---|---:|---|---|
| `PRE_*` | 4 | 用户宏旋钮 | 正常显示，优先分组 |
| 节点 EQ/权重 | 20 | 用户节点参数 | 按节点分组显示；说明“基础值 × PRE 宏” |
| `CONST_*` | 7 | 用户全局设置 | 正常显示；`CONST_DAMPING` 可归“高级” |
| 校准常数 | 19 | 构建方校准 | 不建议作为普通滑条；如要保留，放“维护/实验”并加警告 |
| `BUS_ANY` | 1 | 运行时派生量 | 应排除；改它无效 |
| **合计** | **51** | **31 个正常用户参数 + 20 个非用户项** | |

完整的 51 行清单见同目录：`x176-eel-visible-params.csv`。

### 5.1 其他需要注意的意图错位

1. **节点增益双重入口**：`N1_GAIN=1.8` 与 `PRE_BASS` 都会影响同一个增益；UI 若不说明，用户会以为两个滑条重复。
2. **只读字段**：`set_p_eq` 里的 `P_EQ_FREQ_HZ` 只记录展示，引擎不读取（861 行注释）；它不是运行期参数。
3. **EQ 增益为 0 ≠ 节点静音**：EQ 输入级同时是塑形链供料，注释在 855 行明确说明。用户把增益拉到 0 仍可能听到塑形模块。
4. **APF 单独启用恒静音**：APF 处理的是节内其他模块的 `out_sum`，只开 APF 没有供料（949–952 行）。
5. **旧式预设**：1.7.31 预设可以不用 `node_begin/node_end`，但必须用 `set_p_ms` 给权重；新式预设建议始终用工厂复位。
6. **节点/总线配置的位置**：1374 与 3631 是两条“静默失效线”；这两处比参数本身更容易让用户困惑。

---

## 6. 一页速查：想改什么，去哪里

| 想做的事 | 写在哪里 | 是否用户可写 | App 会自动显示吗 |
|---|---|---|---|
| 调整默认四段音色 | `PRE_BASS/BODY/MID/TOP`（1279–1282） | 是 | 是 |
| 改某节点频率/增益/Q/权重 | 对应 `node_begin / set_p_eq`（1284–1334） | 是 | 是（基础值 + 权重/频率/增益/Q） |
| 改输入/输出增益、宽度、相位、限幅 | `CONST_*`（422–428） | 是 | 是 |
| 加一个新 EQ 节点 | Section 3，1374 行之前 | 是 | 会显示该节点的 EQ/权重（若用 set_p_eq） |
| 加一个奇次/偶次/Comb 节点 | Section 3，1374 行之前 | 是 | 不会自动显示 setter 参数；需包一层 `PRE_*` |
| 加一个新总线/房间 | Section 3.6，3631 行之前 | 是 | 不会显示；总线参数不是顶层标量 |
| 加一个新的 UI 旋钮 | 顶层赋值，建议 `PRE_*` | 是（脚本作者级） | 是（按扫描规则） |
| 改 `SAFE_A/B`、`*_SCALE`、平滑系数 | 621–674 | 技术上可写，意图上是校准 | 会误显示为高级参数；不建议 |
| 改节点/总线容量、内存布局 | 430–827 | 否（维护者级） | 不会显示 |
| 加新 primitive 类型 | 枚举 + dispatch + 引擎 | 否（维护者级） | 不会显示 |
| 在运行期滑条调参 | `@sample` | 否 | 不适用；LiveProg 无滑条，需整文件重载 |

---

## 7. 建议的“意图标注”方案

如果下一步要把这份脚本接入更明确的 UI 或用户编辑器，建议在文件里建立显式区块标记，而不是继续依赖注释启发式：

```eel
// [USER KNOBS]
PRE_BASS = 1.0; // @ui slider 0..3 step 0.01 | ...
PRE_BODY = 1.0; // @ui slider ...
// [USER NODES]
...
// [USER BUS]
...
// [BUILDER CALIBRATION] 以下不要显示为普通用户参数
SAFE_A = 0.001;
...
```

这样 App 可以在扫描时按区块决定“普通 / 高级 / 隐藏”，而不需要靠名字和注释猜测。当前这份文件的构建方意图，已经能通过 Section 3 / 3.6、`PRE_*` 和注释读出来；但它还不是机器可判定的契约。

---

## 附录 A：节点 setter 与总线 primitive 速查

### 节点 setter（定义在 856–1131 / 1192 行）

`set_p_eq`、`set_p_ms`、`set_p_comb`、`set_p_even`、`set_p_apf`、`set_p_odd`、`set_p_sharp`、`set_p_hue`、`set_p_sq`、`set_p_tri`、`set_p_saw`、`set_p_fold`、`set_p_tone`、`set_p_dyn`、`set_p_spread`、`set_p_warp`、`set_p_filter_mix`、`set_p_filter_lp`、`set_p_flex_index`、`set_p_flex`、`set_p_send`。

### 空间总线 primitive（定义在 2333–3382 行）

`s_add_tap`、`s_add_diff`、`s_add_loop`、`s_add_apd`、`s_add_mod`、`s_add_fdn`、`s_add_msx`、`s_add_band`、`s_add_deco`、`s_add_itd`、`s_add_reso`、`s_add_air`、`s_add_dop`、`s_add_table`、`s_add_mul`、`s_add_env`、`s_add_dom`、`s_add_bq`、`s_add_userbq`、`s_add_xover`、`s_add_dyn`、`s_add_trans`、`s_add_noise`；配置期生成器 `s_ism*` / `s_roommodes`；辅助写入器 `s_tap`、`s_fdn_line`、`s_band`、`s_band_pan`、`s_xo`、`s_curve`。

### 当前 App 扫描边界

- 扫描范围：`@sample` 之前的顶层赋值；
- 不扫：`S_*`、`s_*`、`_*`、`spl0/spl1/srate/os`；
- 结构过滤：`TYPE_*`、`M_*`、`G_*`、`*_SLOTS`、`*_STRIDE`、`*_OFFSET`、`*_POOL`、`*_MAX`、`*_MIN`、`*_NMAX`、`MAX_NODES`、`*_[A-Z]?N`；
- 节点只扫 `node_begin` 与 `set_p_eq`；
- 无法区分“用户旋钮”和“构建方校准常数”；这是 51 vs 31 的根源。

复现：

```bash
cd C:/X176
python docs/eel_param_scan.py android/app/assets/x176.eel
```

它只读文件、不改脚本；输出 51 项识别结果。人工意图分类结果在 `docs/x176-eel-visible-params.csv`。