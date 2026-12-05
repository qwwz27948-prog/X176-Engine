# 性能基线与测量方法

本文件记录可复现的性能指标、测量方法和历史数据，用于每版发布前做回归对比。

## 一、已建立的微基准：`audio.tick`

### 测什么

单线程连续调用 `ScriptManager` 的处理链，测**每帧耗时**，不涉及 AudioRecord/AudioTrack
的真实 IO，因此不受设备音频硬件抖动影响，适合做版本间对比。

### 怎么测

通过 dev 通道下发（dev 变体才有）：

```jsonc
{ "cmd": "audio.tick", "frames": 512, "blocks": 200 }
```

- `frames` 默认 512 —— 单块帧数
- `blocks` 默认 200 —— 重复块数
- 输出：总耗时与每帧 ns
- 脚本：`x176_v4_core`（内置引擎，与随包脚本同源）

### 指标定义

| 指标 | 含义 |
|---|---|
| ns/帧 | 处理 512 帧音频的耗时 ÷ 512 |
| fault | 生成代码触发的越界/非法下标计数，必须为 0 |

## 二、内存检查档位的实测数据

r131 在真机上做的 A/B（同一脚本、同一次构建的两档），r132 把默认档切到 `safe`：

| 档位 | ns/帧 | 相对 full | 语义 |
|---|---|---|---|
| `full` | 1,439.9 | — | 所有下标都检查 |
| `safe` | 1,028.4 | **-28.6%** | 去掉越界范围检查，保留 NaN/Inf 守卫 |
| `none` | 928.7 | -35.5% | 全部关闭（仅诊断用） |

`fault = 0`，且 `safe` 与 `full` 的有效输入输出逐位一致。

> 结论：`safe` 用 28.6% 的性能换来了「越界不再崩溃、NaN/Inf 仍然拦截」，
> 因此 r132 起默认使用 `safe`。

## 三、当前基线（r132）

| 项 | 数值 | 备注 |
|---|---|---|
| ns/帧（safe） | **1,028.4** | 回归警戒线：超过 1,150（+12%）需排查 |
| ns/帧（full） | 1,439.9 | 诊断模式参考值 |
| APK 体积（dev） | 57,415,509 B | 含 libLLVM（约 49 MB） |
| APK 体积（dev，无 LLVM） | 约 2.4 MB | `-NoLlvm` + release 变体 |
| 采样率 | 48,000 Hz | 固定 |
| 块大小 | 512 帧 | 约 10.7 ms/块 |

## 四、尚未建立、但应当补的指标

| 指标 | 为什么重要 | 采集方式（建议） |
|---|---|---|
| **端到端延迟 RTL** | 用户真实感知的是「输入到输出」的毫秒数，微基准测不到 | 用脉冲信号（单样本阶跃）从 AudioRecord 回环到 AudioTrack，测峰值到达时间 |
| **CPU 占用** | 移动端功耗敏感，ns/帧不等于整机负载 | `adb shell top -H -p <pid>` 采样音频线程 30 秒取均值 |
| **音频线程欠载（xrun）** | 一旦超时就是爆音，比平均耗时更关键 | AudioRecord `getOverrunCount()` / AudioTrack `getUnderrunCount()` |
| **冷启动到出声** | 首次使用的体验 | `bootMs` 已在 `Report.SessionStats` 中记录 |
| **内存峰值** | LLVM 后端会占较多内存 | `adb shell dumpsys meminfo <pkg>` 取 PSS |

这些指标目前只有 `bootMs` 与 `fpsAvg` 被记录（见 `Report.java`），其余需要真机手工采集。

## 五、每次发布的记录模板

把下表复制到 Release 说明或 CHANGELOG 对应版本段落：

```text
设备：<型号> / Android <版本> / ABI <arm64-v8a>
构建：<versionName> (versionCode <n>)
audio.tick：<ns/帧>  fault=<0>
APK：<字节数>  sha256=<前 16 位>
对比上版：<±x%>（警戒线 ±12%）
```

## 六、回归纪律

1. 任何触碰 `ScriptManager` / 转译器 / DSP 链的改动，发布前必须跑一次 `audio.tick`
2. 超过基线 12% 视为回归，需在 CHANGELOG 中说明原因或回退
3. `fault != 0` 视为阻断问题，不允许发布
4. 微基准与真机指标（RTL / xrun）必须同时看 —— 微基准变快但 xrun 上升，说明是调度问题而非计算问题
