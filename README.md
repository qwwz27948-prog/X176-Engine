# X176 Engine

**Real-time audio DSP engine for Android, driven by EEL scripts.**

一个跑在 Android 上的实时音频处理引擎：效果链由 EEL 脚本描述，引擎在设备侧把脚本转译成原生代码后加载，不做逐样本解释执行。自带可视化调参台，参数调整实时生效。

<p align="center">
  <img src="docs/images/frequency-response.png" width="235" alt="频响曲线与节点编辑">
  <img src="docs/images/tune-panel.png" width="235" alt="实时测量与参数面板">
  <img src="docs/images/solo-node.png" width="235" alt="单节点独奏与变更回退">
</p>

当前版本：`1.0.00r132-dev`（versionCode 10132）

---

## 能做什么

- **EEL 脚本驱动**：效果链以 EEL 脚本声明，脚本库可热加载，不重新编译 APK
- **可视化调参**：频响曲线上直接拖节点，单条效果链 51 项参数，滑条 / 数值 / 曲线三种操作
- **深度调参台**：工程保存、参数快照、Morph 渐变（两组参数之间平滑过渡）
- **实时分析**：30 秒滚动测量、CENTS / PEAK / TILT / DR 等指标
- **只读不写回**：调参结果导出到系统「下载」目录，不擅自改写系统音效配置

## 下载与安装

到 [Releases](releases) 页面下载最新 APK。

- 包名：`com.x176.engine`
- 最低系统：Android 8.0（API 26）
- 目标系统：Android 15（API 35）
- 当前构建为 `dev` 变体，使用调试签名，仅供体验与开发测试，不适合日常主力使用

安装前请在系统设置中允许「安装未知来源应用」。

> 提示：本应用需要「通知使用权」以感知切歌事件；可选启用 Shizuku 以省去每次投屏授权。不启用也能正常使用。

## 从源码构建

本项目**不使用 Gradle / AGP / Maven**，走自研构建链：

```
aapt2 → javac → NDK clang（native）→ d8 → zipalign → apksigner
```

转译器对拍另有一条路径，用 `zig cc` 编译同一份 C 做机器码对照。

### 环境要求

| 组件 | 版本 |
|---|---|
| JDK | 17+ |
| Android SDK Build-Tools | 35.0.0 |
| Android Platform | android-35 |
| Android NDK | r27c |
| Python | 3.10+（脚本工具链） |

### 步骤

1. 配置工具链路径（二选一）：
   - 命令行传参：`-Jdk <path> -Sdk <path> -Ndk <path> -Py <path>`
   - 或在 `android/local.properties` 写 `jdk.dir` / `sdk.dir` / `ndk.dir` / `python.exe`
2. 执行构建：

```powershell
powershell -ExecutionPolicy Bypass -File android/build_m2.ps1 -Dev -Rev <n>
```

产物输出到 `android/out/`，同时生成同名 `.build.json`，内含版本号、源码摘要（digest）与 APK 的 SHA-256。

### 校验

```powershell
python tools/test/x176_verify.py
```

---

## 目录结构

| 路径 | 内容 |
|---|---|
| `android/app/src` | 应用 Java 源码 |
| `android/app/src-debug` | 调试变体附加代码（探针） |
| `android/app/native` | C++ 引擎与桥接层（DSP、TCC、LLVM bridge） |
| `android/app/assets` | 随包资源，含 EEL 脚本与调参页面 |
| `android/app/res` | Android 资源（布局、图标、字体） |
| `android/m1` | EEL → C++ → exe 转译与对拍工具链 |
| `android/tcc` | TinyCC 源码（LGPL-2.1，见 [NOTICE](NOTICE)） |
| `core` | 引擎核心素材：HRIR 数据、EEL 参考实现、前端校验脚本 |
| `eel` | EEL 脚本源文件 |
| `tools` | 构建辅助、产物校验、范围检查脚本 |
| `docs` | 设计说明、模块文档与使用说明 |

## 状态

`dev` 阶段，版本号随内部修订递增（当前 r132）。接口与脚本格式仍可能变动，不保证向后兼容。

## 致谢

- EEL 脚本语法源自 ViPER / JamesDSP 生态，`eel/X176_Freedom_*.txt` 在此基础上修改
- **TinyCC** — 片上编译器，LGPL-2.1，源码见 `android/tcc/`
- **Google Sans / Lora** — SIL Open Font License 1.1
- **LLVM** — Apache-2.0 WITH LLVM-exception（仅 dev 构建分发）

完整第三方声明见 [NOTICE](NOTICE)。

## 授权

本仓库代码采用 **MIT** 许可，见 [LICENSE](LICENSE)。第三方组件遵循各自许可，见 [NOTICE](NOTICE)。

---

*本仓库以源码形式公开，二进制发行版通过 Releases 分发，不进入版本历史。*
