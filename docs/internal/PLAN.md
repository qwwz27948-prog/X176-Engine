# X176 开发方向与长期计划

> 面向：本项目所有维护者（含不进群聊的人）。
> 这份文件只做**导航与规则**，细节一律以引用文件为准——避免同一件事写两遍然后漂移。
> 最后更新：2026-11-15 · 当前发布包 **x1.0.00r32**（verCode 10032）

## 一句话方向

把「终端控制」做成**与手机操作完全等价**的一条路：命令走 UI 同一入口、波形可抓帧、
每条操作都可断言，并让覆盖率由脚本核对而不是靠人记。

## 当前事实（别把计划当现状）

| 项 | 状态 |
|---|---|
| 发布包 | `android/out/x176-x1.0.00r32.apk`，verCode 10032 / 2,676,070 B / sha256 `AD8A81F1…27F0CE9B` |
| PC 侧回归 | `tools/test/x176_verify.py` = **PASS 99 / FAIL 0 / WARN 1 / SKIP 4**（r32；WARN 为 APK 体积阈值历史遗留） |
| 调试通道 | 只在 `-Dev` 包（`app/src-debug`）；release dex 无 `DevChannel` |
| PC 侧 CLI | `tools/device/x176_ctl.py` selfcheck **23 PASS** |
| 控制面矩阵 | `tools/device/CONTROL_MATRIX.md` **v3**：54 控件；行为与覆盖项逐行见文（`coverage_check.py` 核对 57 id） |
| 覆盖率门禁 | `tools/device/coverage_check.py` = PASS（57 id / 8 View / 21 prefs） |
| 真机验证 | **已恢复**：adb over TCP `100.111.220.17:35451`；r32 已装，纸页/暮光/书页切换与三页导航已截图（`Claw/final-paper.png` 等） |

## 阶段

| 阶段 | 内容 | 状态 |
|---|---|---|
| P0 | 控制面矩阵 + 覆盖率门禁（v3） | **完成** 2026-11-13 |
| P1 | 注入器（MotionEvent 序列）+ 12 条全局不变量 + 覆盖率账本 | **进行中**：t13 驱动层已派（Pantoum），t14 不变量/抓帧、t15 runner/账本 依赖 t13 |
| P2 | 传输层评估：文件协议 vs 常驻 socket（先量基线再定） | 待设备 |
| P3 | 覆盖补全：失败路径 F / 状态 ST / 环境 EN / 生命周期 LF / 冲突 IX / 入口 N | 未开始 |
| P4 | 分层执行：smoke（~15 条）/ full（100 条）/ nightly（环境 pairwise） | 未开始 |
| P5 | 脚本编辑器：20 万字符不卡（打开 / 输入 / 保存） | 已完成（r20–r23，模块卡见 `MODULES/editor.md`） |
| P6 | 编译执行后端：审计 + 路线比较 + `backend.bench` 对照实验 | 阶段 0/1 完成（`docs/COMPILER_BACKEND_AUDIT.md`）；阶段 2 未开始 |

## 硬规则（违反即返工）

1. **单一行为路径**：能走 UI 同一入口的，绝不另写一套逻辑；纯 CLI 旁路只允许出现在明确标 B 的场景。
2. **不造假 PASS**：A/B/C 分级照矩阵执行；B/C 只能标 SKIP + 人工项，不许进 PASS 分母。
3. **矩阵同步**：新增/修改任何控件、自绘 View、prefs 键、外部入口，必须同步 `CONTROL_MATRIX.md`；
   `python tools/device/coverage_check.py` 不过就是红，不许绕。
4. **release 隔离**：调试通道与探针只进 `-Dev`；release dex 出现 `DevChannel` / `cmd.jsonl` / `resp.jsonl` 即失败。
5. **证据优先**：结论必须附可复现命令与关键输出；「应该可以」不算结论。

## 文档索引

| 文件 | 作用 |
|---|---|
| `tools/device/CONTROL_MATRIX.md` | **唯一细节源**：每个控件/行为/视图的驱动方式、等价等级、验证判据、不变量、状态机、入口补全 |
| `tools/device/coverage_check.py` | 覆盖率门禁：布局 id / View / prefs 键是否都进了矩阵 |
| `tools/device/CLI_PLAN.md` | 调试通道 v4/v5 的命令集与实现状态 |
| `tools/device/DATA_CONTRACT.md` | 判据与字段契约（什么数据能判过） |
| `tools/test/DEVICE_CHECKLIST.md` | 真机验收清单（E/A/B/C/D 各组，记录模板） |
| `tools/device/AUDIO_BLACKBOX.md` | 安卓音频黑盒手册：分层可观测出口、闭环自检、受控 A/B 归因法 |
| `tools/device/EDITOR_PERF.md` | 脚本编辑器性能计划：20 万字符卡顿的根因、分期方案、验收判据 |
| `CB_STATUS.md` | 按时间倒序的进展与证据 |
| `CHANGELOG.md` / `RELEASE.md` | 版本记录与发布说明 |

## 维护规则（长期更新靠机制，不靠自觉）

- **改 UI/行为** → 同步矩阵对应行 + 跑 `coverage_check.py` + 在 `CB_STATUS.md` 记一条。
- **改判据或字段** → 先改 `DATA_CONTRACT.md`，再改实现，最后回填矩阵的「验证方式」列。
- **新增外部入口**（通知、快捷方式、深链、分享…）→ 进矩阵第十节 N 组，默认必须有负向用例。
- **矩阵体积**：超过 400 行或 40 KB 就拆成 `MATRIX_UI.md`（行为）/ `MATRIX_COVERAGE.md`（覆盖），
  本文件只保留索引，避免一份文档长到没人读。
- **计划失效**：任一阶段方向变化，先改本文件的阶段表，再改细节文档；不允许只改细节。

## 未决事项

- 传输层是否换成常驻 socket：需要先量「文件协议单命令耗时」，收益不明显就保留现状。
- 真机轮次的启动条件：以用户决定为准（当前暂停）。
- `probe` 能力是否随正式包发布：默认**不发布**，只留 `-Dev`。
