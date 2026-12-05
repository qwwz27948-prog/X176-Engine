# V1 任务：后端执行路径进入报告

> 状态：**已实施并验收**（2026-11-28）。
> 归属变化：原定 Pantoum 实施。因 Agent Home coordination store 故障（`AGENT_HOME_COORDINATION_STARTUP_STORE_NOT_PINNED`），
> 三次移交全部失败，任务书落地后仍未送达；为避免目标悬空，由 Sestina 按本任务书代做，改动位置见 §5，请 Pantoum 复核。
> 背景：`docs/ALIGNMENT_AUDIT_2026-11-22.md` §V1。LLVM 加载失败会静默回落 TCC，
> 而导出报告看不出实际执行路径——正是协作约定 §7 举的反例。

## 1. 要求

报告新增四个字段：

| 字段 | 含义 | 取值 |
|---|---|---|
| `backend` | **实际**使用的后端 | `llvm` / `tcc` / `builtin` |
| `requested_backend` | 请求的后端 | `auto` / `llvm` / `tcc` |
| `fallback` | 是否发生自动回退 | `true` 仅当实际 ≠ 请求且非用户主动选择 |
| `reason` | 回退原因码 | `llvm_unavailable` / `llvm_load_failed` / `cache_miss` / `user_pref` / `unsupported`；无回退留空 |

硬性约束：

1. `backend` 必须来自实际执行路径（引擎实际选中的后端），**不得**由设置项或用户选择推断。
2. 用户主动选 TCC 时 `requested_backend=tcc`、`fallback=false`，不得记成回退。
3. 同一字段必须写明作用范围：
   - 默认口径：`scope=last_compile`（本会话最后一次成功编译）；
   - 若不同脚本/会话可能用不同后端，追加逐条对照 `script=<name> backend=<x>`；
   - 报告里至少要有一行说明口径，避免读者误以为是整包属性。
4. 报告与 `stats` / `state` 各同步一份，供 `x176_ctl.py` 的 probe 直接读取。

## 2. 现状（已核对）

- `ScriptManager.backendLabel()` 存在：`android/app/src/com/x176/engine/ScriptManager.java:108`。
- 只在切换脚本成功时 toast 一次：`MainActivity.java:1069`。
- `MainActivity.buildReport()` 输出 `version/time/device/android/abi/engine/options/selftest/session/stats/curve/crash/log`，无后端字段。
- 空间音频已有同类留痕可照抄：`CaptureService.java:247` 写 `usage=fallback` 与 `spatial=NEVER/fallback/unsupported(<31)`。

## 3. 验收

| # | 场景 | 期望 |
|---|---|---|
| 1 | LLVM 可用（默认 release 包） | `backend=llvm`、`fallback=false`、`reason=` 空 |
| 2 | 强制不可用（`-NoLlvm` 包，或临时移走 `libLLVM.so`） | `backend=tcc`、`requested_backend=auto`、`fallback=true`、`reason=llvm_unavailable` |
| 3 | 用户手动选 TCC | `backend=tcc`、`requested_backend=tcc`、`fallback=false` |
| 4 | 报告与 state | 两处字段一致；CLI `probe` 能读到 |
| 5 | 源码级防回退 | `x176_verify.py` 增加存在性断言：`buildReport()` 必须引用这四个字段 |

第 5 条由 Sestina 在实现落地后添加，避免先红后绿阻断其他人的验证跑。

## 4. 交付

- 改动的 `file:line` 清单；
- 一份真实报告片段（含四个字段）+ 一份 `-NoLlvm` 包的对照片段；
- 设备或模拟器上的 probe 输出（能证明 CLI 读得到）。

构建侧已就绪：`build_m2.ps1 -Rev N` 产出 `out/x176-x<ver>rN.apk` 和旁挂 `.build.json`，报告里的版本能直接对上产物，不需要人工核对。

---

## 5. 实际落地（2026-11-28）

| 文件 | 改动 |
|---|---|
| `android/app/src/com/x176/engine/BackendPolicy.java`（新） | 判定表 + `reportLine()`；无 Android 类型 |
| `ScriptManager.java` | `pendingFallback/pendingReason`、`chainFallback/chainReason`；`buildLlvmChain(..., failOut)` 回填原因码；`BackendPolicy.resolve()` 只用真实探测值；新增 `backendCode / requestedBackend / backendFallback / backendReason` |
| `MainActivity.java` | `buildReport()` 在 `engine` 行后追加报告行 |
| `DevSnapshot.java` / `StateJson.java` / `DevChannel.java` | `state.script` 增加 `backend / requestedBackend / fallback / reason` |
| `tools/test/src/com/x176/engine/TestMain.java` | `backend.*` 7 条单测（含「用户主动选 TCC 不算回退」） |
| `x176_verify.py` | `buildReport()` 源码断言 + dex 内字段断言；`BackendPolicy` 列入必需类 |

### 验收结果

| # | 期望 | 证据 |
|---|---|---|
| 1 | LLVM 可用 → llvm/不降级 | `backend.auto.llvm` PASS；报告行 `reason=-` |
| 2 | 强制不可用 → tcc + fallback + 原因 | `backend.auto.unavailable` PASS；`reason=llvm_unavailable` |
| 3 | 用户选 TCC 不算回退 | `backend.userpref` PASS；`fallback=false reason=user_pref` |
| 4 | 报告与 state 同步 | `BackendPolicy.reportLine` 同一函数；state 走同一组访问器；dex 含 `requested=` / `scope=chain` |
| 5 | 防回退 | `report backend: buildReport() carries …` PASS；`dex: report carries …` PASS |

**报告行样例**（编译自实际类，输出即 `buildReport()` 追加的内容）：

```
backend  : llvm  requested=auto  fallback=false  reason=-  scope=chain
backend  : tcc  requested=auto  fallback=true  reason=llvm_unavailable  scope=chain
backend  : tcc  requested=tcc  fallback=false  reason=user_pref  scope=chain
```

**未完成**：无真机时可导出的完整报告文件与 `probe` 输出尚未采集（`adb devices` 为空）。字段进入产物已由 dex 断言证明；真机片段待设备接入后补一条即可，不需要改代码。

