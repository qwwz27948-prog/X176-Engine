# X176 目录规范

> 目的：让任何接手的人或模型，在 30 秒内判断「这个文件归谁、能不能动、坏了怎么办」。
> 约定：**应用产物**与**协作工具**物理隔离；历史与一次性产物一律进 `_archive`，根目录不允许堆放散件。

## 一、应用本体（动了要重构建/重测）

| 目录 | 内容 | 备注 |
|---|---|---|
| `android/` | 应用源码、资源、构建脚本、`out/` 产物 | 自研构建链：aapt2 → javac → Eel2Cpp → clang → d8 |
| `eel/` | EEL 脚本源 `X176_Freedom_1_8_41_WarmBody_Maintain.txt` | 被 `android/m1/*.py`、`android/build_java.ps1`、`tools/test/x176_verify.py` 引用；**改路径必须同步改这 6 处** |
| `core/` | 引擎核心素材（HRIR 数据、前端 `check.js`、参考图） | 运行期素材，非工具 |
| `tools/` | 构建/分析用 Python 工具（转译、校验、探针、设备控制） | `tools/x176_eel_tools.py` 是转译器依赖，路径硬编码于 `android/m1/` |
| `llvmbuild/` | LLVM 构建缓存（约 3.7GB） | CMake 缓存内含绝对路径，**不要移动或改名**，否则需重新 configure |
| `toolbox/` | 单文件工具（`res.py` 资源获取器） | 独立于构建链 |

## 二、交付与归档

| 目录 | 内容 |
|---|---|
| `release/apk/` | 历史 APK（m2 → m150、bench/probe 等），只读归档 |
| `docs/` | 设计/审计/说明文档；`docs/modules/` 为子系统模块卡 |
| `shots/` | 截图与验收证据 |
| `design/` | UI 设计稿、原型、字体样张 |
| `refs/` | 外部参考（RootlessJamesDSP 对比、契约审查） |
| `decomp/` | 反编译参考产物 |
| `logs/` | 运行日志（网关、签到、磁盘工具审计日志） |
| `assets/` | 协作侧素材（`agent-avatars/` 头像插件资源） |

## 三、协作与运维（不属于应用，删了不影响构建）

| 目录/文件 | 内容 |
|---|---|
| `scripts/` | 运维脚本：`scan-disk.ps1`（磁盘扫描）、`fast-del.ps1`（并行删除）、`qq-*.ps1`（QQ 通知/收文件）、`cb-send.ps1`、`ask-trae.ps1`、`check_ui.ps1` |
| `agent-home-fix/`、`transparent-desktop/` | CodeBuddy 插件工程（有 `.codebuddy-plugin` 注册，**不要移动**） |
| `.codebuddy/`、`.tooling/` | 本地 Agent 配置与工具链缓存 |
| `AGENTS.md` | 执行层协作约定（证据分级、阻断分类、收尾自检），**必须在根目录** |
| `CHANGELOG.md` | 版本变更记录，**必须在根目录** |

## 四、历史区

`_archive/` 下按用途分：`backup/`（改前备份）、`probe/`（一次性探测脚本）、`tmp/`（`tmp_apk`、`tmp_ref`、`tmp_eel` 迁入）、`YYYY-MM/`（按月归档）。**这里的文件默认不再使用**，但保留可追溯。

## 五、操作约定

1. **根目录只允许**：`AGENTS.md`、`CHANGELOG.md`、本 README 与上述一级目录。新增散件先想清楚归属，不要堆在根。
2. **备份命名**：改前备份统一 `文件名.bak-YYYYMMDD`，并放入 `_archive/backup/`。
3. **日志命名**：`logs/<系统>-<日期>.log`；工具自身日志写 `logs/`，不写脚本目录。
4. **临时产物**：一律落在 `_archive/tmp/`，任务结束即清或归档。
5. **移动 EEL 源 / 工具脚本前**：先 `rg` 全仓引用，改完必须跑一次转译冒烟：
   ```powershell
   python android\m1\eel2cpp.py
   ```
   成功标志：`wrote ...\out\gen\x176_host.cpp` 且退出码 0。
6. **磁盘清理**：先 `scripts\scan-disk.ps1` 看账目，再 `scripts\fast-del.ps1 -DryRun` 预览，最后真删。
