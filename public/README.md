<!-- ============================================================================
  【本地备注 · 本段为 HTML 注释，GitHub 渲染时不可见】
  这份 public/README.md 是「对外 README」：写给第一次接触项目的第三方访客，
  内容只讲项目是什么、怎么装、怎么构建，不写内部约定。
  它不是维护说明 —— 目录归属、构建约束、哪些文件能动、哪些不能动、
  改了要重构建什么，一律以根目录 README.md 与 AGENTS.md 为准。
  刻意不与根目录 README.md 合并：两份文档面向不同读者，混在一起两边都难读。
  ============================================================================ -->
> **📌 关于这份文档**：本页是面向**外部访客**的项目介绍，不是维护手册。涉及目录职责、构建约束、可改动范围等内部约定，以仓库根目录 `README.md` 与 `AGENTS.md` 为准。

# X176 Engine

**Real-time audio DSP engine for Android, driven by EEL scripts.**

一个跑在 Android 上的实时音频处理引擎：效果链由 EEL 脚本描述，引擎在设备侧把脚本转译成原生代码后加载，不做逐样本解释执行。自带可视化调参台，参数调整实时生效。

当前版本：`1.0.00r132-dev`（versionCode 10132）

---

## 能做什么

- **EEL 脚本驱动**：效果链以 EEL 脚本声明，脚本库可热加载，不重新编译 APK
- **可视化调参台**：单条效果链 51 项参数，滑条、数值输入、频响曲线三种操作方式
- **深度调参台**：工程保存、参数快照、Morph 渐变（两组参数之间平滑过渡）
- **分析仪**：实时频响与电平可视化
- **只读不写回**：调参结果导出到系统「下载」目录，不擅自改写系统音效配置

## 下载与安装

到 [Releases](../../releases) 页面下载最新 APK。

- 包名：`com.x176.engine`
- 最低系统：Android 8.0（API 26）
- 目标系统：Android 15（API 35）
- 当前构建为 `dev` 变体，使用调试签名，仅供体验与开发测试，不适合日常主力使用

安装前请在系统设置中允许「安装未知来源应用」。

## 从源码构建

本项目**不使用 Gradle / AGP / Maven**，走自研构建链：

```
aapt2 → javac → Eel2Cpp（Java 转译器）→ clang → d8 → zipalign → apksigner
```

### 环境要求

| 组件 | 版本 |
|---|---|
| JDK | 17+ |
| Android SDK Build-Tools | 35.0.0 |
| Android Platform | android-35 |
| Android NDK | r27c |
| Python | 3.10+（脚本工具链） |

### 步骤

1. 修改 `android/build.ps1` 顶部的 `$jdk` 与 `$sdk` 路径为你本机的实际位置
   （仓库里保留的是开发机路径，直接跑会失败）
2. 确认 `android/app/src/com/x176/engine/eel/Eel2Cpp.java` 与 `m1/` 下的转译脚本可执行
3. 执行构建：

```powershell
powershell -ExecutionPolicy Bypass -File android/build.ps1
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
| `core` | 引擎核心素材：HRIR 数据、EEL 参考实现、前端校验脚本 |
| `eel` | EEL 脚本源文件 |
| `tools` | 构建辅助、产物校验、范围检查脚本 |
| `docs` | 设计说明与模块文档 |

> 想了解各目录的职责边界与改动风险，请读根目录 `README.md`。

---

## 状态

`dev` 阶段，版本号随内部修订递增（当前 r132）。接口与脚本格式仍可能变动，不保证向后兼容。

## 致谢

- EEL 脚本语法源自 ViPER / JamesDSP 生态，`eel/X176_Freedom_*.txt` 在此基础上修改
- 字体 `lora_paper_*.ttf` 基于 Lora 字体族
- 参考实现与对比对象见 `docs/` 中的说明

## 授权

<!-- 待项目所有者确定后填写：作者原创部分采用何种许可、第三方组件各自的许可条款 -->
授权条款待补充。在明确之前，请勿将本仓库代码用于商业分发。

---

*本仓库以源码形式公开，二进制发行版通过 Releases 分发，不进入版本历史。*
