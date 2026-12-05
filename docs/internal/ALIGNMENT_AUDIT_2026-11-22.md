# 工程落地对齐审查（2026-11-22）

> 依据：《X176 工程 AI 协作原则与方案设计约定》+ `AGENTS.md`
> 方法：只读代码与产物，逐条对照「禁止静默降级」「证据分级」「记录自动关联」。
> 结论：**4 处实际不合规、2 处表述不严谨、1 处正面样例可复制**。

---

## 一、实际不合规（需要修）

### V1. 后端执行路径没有进入报告 —— 与约定 §7 的示例逐字重合

- **事实** `[E2]`：`MainActivity.buildReport()` 输出的字段只有 `version/time/device/android/abi/engine/options/selftest/session/stats/curve/crash/log`，**没有当前是 LLVM 还是 TCC**。
- **旁证** `[E2]`：`ScriptManager.backendLabel()` 已存在（`ScriptManager.java:108`），但只在切换脚本成功时 `toast` 一次（`MainActivity.java:1069`）。
- **影响**：LLVM 加载失败静默回落 TCC 时，导出的报告无法说明实际执行路径——正是约定里举的第一个反例。
- **修法**（小）：报告增加两行
  ```
  backend  : LLVM JIT | TCC | 内置引擎
  backend  : reason=<load_failed|cache_miss|user_pref|unsupported>  since=<时间>
  ```
  并在 `stats`/`state` 同步一份，供 CLI 探针读取。
- **门禁**：设备 E2E 断言报告含 `backend  :`；PC 侧对 `buildReport()` 源码做存在性检查（弱检查，防回退）。
- **归属**：app 源码负责人；我提供验收脚本。

### V2. 版本 / 产物 / 变更记录三者脱节

- **事实** `[E0]`：`CHANGELOG.md` 最新条目 `x1.0.00r73`（2026-11-21），`android/out` 已到 `x1.0.00r119`（2026-11-22 17:56）。
- **影响**：无法回答「r119 改了什么」；违反约定 §12「不依赖人工记忆」。
- **修法**：见 `docs/BUILD_PROVENANCE_PLAN.md`（版本单一源 + `build_info.json` + 缺记录即构建失败 + 自动回填产物事实）。
- **门禁**：`x176_verify.py` 两条（记录存在性、元数据一致性）。

### V3. dev 包同名覆盖，无法回溯到具体修订

- **事实** `[E0]`：`out/` 只有一个 `x176-dev-x1.0.00.apk`（56,743,416 B，2026-11-21 18:44），而 release 已到 r119。
- **影响**：调试通道包到底是哪版代码，无法判定；与「未验证不得冒充已验证」直接冲突。
- **修法**：dev 包命名带 rN（`x176-dev-x1.0.00r119.apk`），沿用 `-KeepApks` 清理。
- **门禁**：`x176_verify.py` 的 dev 检查增加「dev 与 release 的 verCode 必须一致」——已有，但同名覆盖会让它长期指向旧包，改名后才会真正生效。

### V4. 能力「验证状态」缺失，容易被读成「已验证」

- **事实** `[E2]`：`PLAN.md` 与 `RELEASE.md` 只写整包级 `105 PASS`，没有按能力标注 `verifiedRange`；`CONTROL_MATRIX.md` 有 99 项检查，但没有把「哪些在真机验过」逐项标出。
- **影响**：任何一项能力都无法回答「在哪些设备/系统上真的可用」，与约定 §6、§8 冲突。
- **修法**：`CONTROL_MATRIX.md` 每行增加 `verified: {device, sdk, rom, rev}`；`x176_verify.py` 只校验格式，不校验内容真伪。
- **归属**：矩阵维护者；我提供校验器。

---

## 二、表述不严谨（需要改口，不需要改代码）

### C1. 「平台边界」此前未标证据级别

- 我已把 `docs/XMCA_v0.4_接口草案.md` §11.2 改为带 `E1/E2/E4` 的表。
- 其中 **E4 一条**：目标设备上跨 App 共享内存的真实吞吐/延迟——实现前必须真机实测，不能按「应该够」推进。

### C2. 我此前把「只承诺两个宿主版本」当成建议

- 已在 v0.4 §6.3 改为四态（Verified / Partial / Unverified / Unsupported），并明确 `Unverified` 允许装配。
- 「最近两个版本」只作为**当前测试优先级**，不再作为支持上限。

---

## 三、正面样例（应复制）

- **空间音频降级留痕** `[E2]`：`CaptureService.java:247` 在 spatial 不可用时打 `usage=fallback` 标签，并把 `spatial=NEVER / fallback / unsupported(<31)` 写进状态。
- 这正是 §7 要求的形态：**降级可见、原因可查**。后端回退（V1）应照此办理。

---

## 四、门禁落地顺序

| 顺序 | 门禁 | 依赖 | 工作量 |
|---|---|---|---|
| 1 | 报告含 `backend` + 原因 | app 改动（V1） | 0.5 h |
| 2 | 版本/记录一致性 | 构建脚本改动（V2） | 0.5–1 d |
| 3 | dev 包带 rN | 构建脚本（V3） | 10 min |
| 4 | 矩阵 `verified` 字段格式校验 | 文档 + 校验器（V4） | 2 h |

前 3 项都是本机可验证、不需要真机的。第 4 项只校验格式，不判断真伪。

---

## 五、本轮没有做的事

- 没有改任何 app 源码（V1 的修法待授权/归属确认）。（当时状态；2026-11-28 已获批准并实施，见 §六）
- 没有改构建脚本（V2/V3 需先确认是否动 `build_m2.ps1`）。
- 没有替任何人决定版本号或发布节奏。

---

## 六、处理状态（2026-11-28）

| 项 | 状态 | 证据 |
|---|---|---|
| V1 报告后端 | **已实施并验收**（Sestina 代做） | `BackendPolicy` + `buildReport()`；`backend.*` 7 条单测；dex 含四字段；详见 `docs/V1_BACKEND_REPORT_TASK.md` §5 |
| V2 记录门禁 | 已落地，观察期 `warn` | `build_m2.ps1 -CheckOnly` 三路径实测；r120 真实构建 exit 0 |
| V3 dev 包 rN | 已落地 | `docs/V3_DEV_APK_NAME_AUDIT.md`；`out/latest-dev.json` 指针 |
| V4 verified 字段 | 已落地（改为 sidecar） | `tools/device/verified_range.json` + `verified_range_check.py`（12 条自检） |

### V1 的验收点（给 Pantoum）

1. 报告含 `backend` / `requested_backend` / `fallback` / `reason` 四个字段；
2. `backend` 取**实际执行路径**，不得由用户选项推断；
3. 字段描述范围必须写明：报告描述的是「本会话最后一次成功编译」还是「逐脚本」，若多脚本可能不同，需逐条列出；
4. 负向验证：让 LLVM 不可用（`-NoLlvm` 包或临时移走 `libLLVM.so`），报告必须出现 `fallback=true` 与原因码，而不是仍写 LLVM。

### V4 的做法修正

原计划在 `CONTROL_MATRIX.md` 每行加 `verified:` 字段。实施时改为独立 sidecar（`tools/device/verified_range.json`，按矩阵 id 索引），原因：

- 矩阵是人读的规格表，机器字段混进去后容易在编辑时被改坏；
- sidecar 可做「孤儿检查」（id 不在矩阵里就报错），格式错误能稳定拦住；
- 校验器明确声明「格式通过 ≠ 真机验过」，避免绿色 PASS 被误读。

矩阵本身未改，`verified_range.json` 当前只有 1 条 `Implemented` 形状样例，空范围是**如实状态**，不是遗漏。

### V2 的观察期约定

默认 `-ProvenanceGate warn`。观察一个版本后，正式 release 改为 `fail`，本地/dev 仍走 `warn`。切换只需改脚本默认值或调用参数，不改逻辑。

