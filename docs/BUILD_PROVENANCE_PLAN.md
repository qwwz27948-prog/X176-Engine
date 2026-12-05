# 构建产物与变更记录的自动关联方案

> 状态：**阶段一已实施**（2026-11-28）。门禁按开发者决定先观察一个版本：r120 走 `warn`，r121 补齐小节后默认切为 `auto`（release 硬 FAIL、dev 告警）。
> 起因：`CHANGELOG.md` 最新条目为 **x1.0.00r73**（2026-11-21），而 `android/out/` 已产出 **r119**（2026-11-22 17:56）。
> 同期 `CB_STATUS.md` 顶部停在 2026-11-15（r32）。差异不是疏忽，而是「版本号写死在脚本、记录靠人工」在高速迭代下必然失效。
> 目标：让「产物 ↔ 版本 ↔ 变更记录」由构建流程强制关联，人工只负责写「为什么改」，不负责抄「改了什么产物」。

## 0. 当前进度（2026-11-28）

| 项 | 状态 | 证据 |
|---|---|---|
| `android/version.json` 单一版本源 | 已实施 | `build_m2.ps1` 读取；构建成功回写 rev（r120 实测 `119 -> 120`） |
| 产物元数据（旁挂 + APK 内） | 已实施 | `out/x176-x1.0.00r120.apk.build.json`、`assets/build_info.json` |
| 稳定 latest 指针 | 已实施 | `out/latest-release.json` / `latest-dev.json`（指针，不复制包） |
| CHANGELOG 门禁 | 已实施，观察结束 | `-ProvenanceGate auto|off|warn|fail`，默认 `auto`（release fail / dev warn）；`-CheckOnly` 可单独验 |
| 回归侧两条检查 | 已实施 | `x176_verify.py` 9/9 阶段；负向用例 `tools/test/provenance_selftest.py` |
| dev 包带 rN | 已实施 | 依赖审计见 `docs/V3_DEV_APK_NAME_AUDIT.md` |
| r74–r119 事实索引 | 已实施（事实部分） | `docs/ARTIFACT_FACTS.md`，由 `tools/test/artifact_facts.py` 从 `out/` 生成；只含文件事实 |
| 产物回填到 CHANGELOG 小节 | **未做** | 观察期内先记录在旁挂 JSON，避免自动改 180 KB 文档 |

---

## 1. 问题定位（对着代码）

| 现状 | 证据 |
|---|---|
| 版本号硬编码在构建脚本 | `build_m2.ps1:49-52`：`$verMajor = 1; $verMinor = 0; $verPatch = 0` |
| 修订号由命令行传入，默认 0 | `param(... [int]$Rev = 0 ...)`；漏传即产出无修订号包 |
| 产物命名只对 release 带 rN | `build_m2.ps1:55`：dev 包固定 `x176-dev-x1.0.00.apk`，每次覆盖 |
| 构建过程不读、不写变更记录 | 全脚本无 `CHANGELOG` 引用 |
| 无「产物元数据」 | APK 内只有 Manifest，无 sha256 / 源码摘要 / 工具链版本 |

后果：
1. 产物与记录脱节（r74–r119 无记录）；
2. dev 包无法判断是哪次构建（同名覆盖）；
3. 出了问题无法回溯「这个 APK 由哪套源码和工具链产生」。

---

## 2. 设计

### 2.1 单一版本源

新增 `android/version.json`：

```json
{ "major": 1, "minor": 0, "patch": 0, "rev": 120 }
```

- `build_m2.ps1` 读取它；`-Rev` 可覆盖但会在产物元数据里记 `rev_source: "cli"`。
- `versionCode = 10000*major + 1000*minor + 10*patch + rev`（沿用现有公式，避免降级安装）。

### 2.2 产物元数据（两份，内容一致）

1. **APK 内**：`assets/build_info.json`
2. **旁挂**：`out/x176-x<verName>.build.json`

字段：

```json
{
  "app": "com.x176.engine",
  "versionName": "1.0.00r119",
  "versionCode": 10119,
  "variant": "release",
  "builtAt": "2026-11-22T17:56:45+08:00",
  "apk": { "file": "x176-x1.0.00r119.apk", "bytes": 56849980, "sha256": "…" },
  "source": { "digest": "sha256:…", "files": 56, "newestMtime": "2026-11-22T13:03:22+08:00" },
  "toolchain": { "jdk": "…", "ndk": "r27c", "buildTools": "35.0.0", "aapt2": "35.0.0" },
  "flags": { "dev": false, "llvm": true, "revSource": "version.json" },
  "changelog": { "section": "x1.0.00r119", "present": true }
}
```

`source.digest` = 全部 `*.java`/`*.xml`/`*.cpp`/`*.c` 路径与 mtime 的稳定哈希（无 VCS，用这个替代 commit）。

**自指约束（实现时确认）**：APK 内的 `assets/build_info.json` 里 `apk.sha256` 必须是 `null`——把最终哈希写进包内会改变该哈希本身。旁挂 `.build.json` 才是权威值，两边共享字段（版本、variant、rev、source.digest）必须一致，由 `x176_verify.py` 校验。原方案写的「两份内容一致」在哈希这一点上不可能成立，按此修正。

### 2.3 变更记录门禁（观察期 warn，随后 fail）

构建开始时（不是结束后）解析版本，得到标签 `x<verBase>r<rev>`：

1. 在 `CHANGELOG.md` 查找 `^## x<verBase>r<rev>`，兼容 `## x1.0.00r69/r70` 这种合并小节。
2. 找不到时按 `-ProvenanceGate` 处理：

| 取值 | 行为 | 用途 |
|---|---|---|
| `auto`（默认） | dev/test → 同 `warn`；release → 同 `fail` | 观察期结束后启用 |
| `off` | 只打印，不标记 | 紧急排查 |
| `warn` | 打印 WARNING，产物照出，`build_info.changelog.present=false` | 本地/dev 构建 |
| `fail` | 抛错退出，不产出 APK | 正式 release |

观察期（r120）已结束：r120 缺小节时只告警，r121 写了小节并通过。因此默认值改为 `auto`——release 缺小节直接拒绝出包，dev 仍然只告警。

3. 找到时把 `present=true` 与命中的标题写进元数据。产物事实（sha256/字节/时间）写在旁挂 JSON 与 `latest-*.json`，回填 CHANGELOG 留到门禁转 `fail` 的版本再做（自动改大文档的风险高于收益）。

早期设计里的「默认阻断 + `-AllowUnrecorded` 放行」已被上面三档取代：开发者明确要求先观察一个版本，不能让检查阻断日常调试构建。


### 2.4 dev 包命名

改为 `x176-dev-x1.0.00r119.apk`（含 rN）。
理由：同名覆盖导致无法回溯；`out/` 已有 `-KeepApks` 清理策略，保留最近 N 个即可。
兼容：`x176_verify.py` 的 `latest_dev_apk()` glob 为 `x176-dev-x*`，仍然匹配。

### 2.5 回归侧检查（`x176_verify.py`）

新增两条：

1. **记录一致性**：最新 release APK 的 `versionName` 必须在 `CHANGELOG.md` 有对应小节；`build_info.changelog.present` 为 false 则 FAIL（除非显式 `--allow-unrecorded`）。
2. **元数据一致性**：APK 内 `assets/build_info.json` 的 `apk.sha256` 必须等于实际文件哈希；`versionCode/versionName` 必须与 `aapt2 dump badging` 一致。

两条都是纯本机检查，不依赖设备。

---

## 3. 历史欠账（r74–r119）处理

无 VCS、无历史元数据，**不可事后编造改动说明**。采用如实标注：

在 `CHANGELOG.md` 增加一节：

```
## 未记录区间：r74 – r119（2026-11-21 – 2026-11-22）

> 该区间的变更说明缺失。以下为产物事实（文件、大小、时间、sha256），
> 由脚本从 out/ 读取生成，不含推测的改动内容。
```

逐条列出 `out/` 里仍存在的 rN 包（`-KeepApks` 可能已删部分，缺的如实写「已被清理」）。
此后从 r120 起由门禁保证。

---

## 4. 实施步骤（约 0.5–1 天）

| 步骤 | 内容 | 验收 |
|---|---|---|
| 1 | 新增 `version.json`，构建脚本读取；`-Rev` 覆盖记录来源 | 产物名与 versionCode 与旧行为一致 |
| 2 | 生成 `build_info.json`（APK 内 + 旁挂） | 两份内容一致，sha256 与实际文件一致 |
| 3 | 加变更记录门禁 + 产物回填 | 删掉小节后构建失败；补上后成功并回填 |
| 4 | dev 包带 rN | 连续两次构建生成两个文件，不覆盖 |
| 5 | `x176_verify.py` 加两条检查 | 负向：篡改 sha256 / 删除小节 → FAIL |
| 6 | 生成 r74–r119 事实索引 | 只含文件事实，无推测 |

---

## 5. 负向验证（必须做，否则门禁是摆设）

1. 临时删除 `## x1.0.00r120` 小节 → 构建必须失败并给出确切小节名。
2. 篡改旁挂 `sha256` → `x176_verify.py` 必须 FAIL。
3. 用旧包名（无 rN）冒充 → 版本一致性检查必须 FAIL。
4. `-AllowUnrecorded` 放行后 → `build_info.changelog.present=false` 必须在 APK 内可查。

---

## 6. 不做什么

- 不引入 Git（项目当前无 VCS；引入是独立决策）。
- 不自动生成「改了什么」的自然语言描述（那是人的判断，机器只能记事实）。
- 不强制 `CB_STATUS.md` 与版本一一对应（它是汇报流，不是版本账本）；但要求每个版本至少有一条 CHANGELOG 小节。
