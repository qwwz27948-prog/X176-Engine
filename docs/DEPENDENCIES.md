# 依赖与工具链清单

本文件记录构建与运行所依赖的全部外部组件、版本、来源与许可，供供应链审计使用。

## 构建期依赖

| 组件 | 版本 | 用途 | 来源 | 许可 | 是否随产物分发 |
|---|---|---|---|---|---|
| JDK | 17+（开发机为 PyCharm 内置 JBR 21） | 编译 Java、apksigner | JetBrains Runtime / 任意 OpenJDK | GPL-2.0 + Classpath Exception | 否 |
| Android SDK Build-Tools | **35.0.0** | aapt2、d8、zipalign、apksigner | Android SDK（sdkmanager） | Android SDK Terms | 否 |
| Android Platform | **android-35** | `android.jar` 编译期 API | Android SDK | Android SDK Terms | 否 |
| Android NDK | **r27c** | clang / clang++ / llvm-strip 交叉编译 native | Android SDK | Apache-2.0（含 LLVM 例外） | 否（仅编译产物） |
| Python | **3.10+**（开发机 3.14.3） | m1 转译链、tools 校验脚本 | python.org / 系统包管理 | PSF-2.0 | 否 |
| zig（`ziglang`） | 随 pip 包 `ziglang` | `build_java.ps1` 中对拍链路的 C/C++ 编译器 | PyPI `ziglang` | MIT（zig 自身） | 否 |
| TinyCC | 见 `android/tcc/VERSION` | 片上即时编译（libx176tcc.so） | github.com/TinyCC/tinycc（源码随仓库提供） | **LGPL-2.1** | **是** — 静态链接进 `libx176tcc.so` |
| LLVM | 随 NDK r27c | `dev` 构建的 `libLLVM.so`（实验后端） | Android NDK 附带 | Apache-2.0 WITH LLVM-exception | **是** — 仅 dev 构建 |

## 运行期随包资源

| 资源 | 文件 | 许可 |
|---|---|---|
| Google Sans | `res/font/google_sans_*.ttf`（4 个） | SIL OFL 1.1，见 `res/font/OFL-GoogleSans.txt` |
| Lora | `res/font/lora_paper_*.ttf`（3 个） | SIL OFL 1.1（保留字体名 "Lora"），见 `res/font/OFL-Lora.txt` |
| HRIR 数据 | `core/hrir/`（368 个 .wav） | 项目自有素材 |

## 产物中的 native 库

`dev` 构建的 APK 内含：

| 库 | 体积 | 说明 |
|---|---|---|
| `libx176core.so` | 约 411 KB | 引擎核心（AOT 编译的用户脚本） |
| `libx176dsp.so` | 约 387 KB | DSP 处理链 |
| `libx176tcc.so` | 约 661 KB | TinyCC 片上编译器（**含 LGPL 组件**） |
| `libx176llvm.so` | 约 1.0 MB | LLVM 桥接层 |
| `libLLVM.so` | 约 49 MB | LLVM 本体（仅 dev） |
| `libc++_shared.so` | 约 1.4 MB | NDK C++ 运行时 |

`release` 构建不含 `libLLVM.so`（可用 `-NoLlvm` 出瘦包，约 2.4 MB）。

## 许可合规要点

1. **TinyCC (LGPL-2.1)**：以静态链接方式进入 `libx176tcc.so`，因此随二进制分发**完整对应源码**（`android/tcc/`）与许可文本（`android/tcc/COPYING`），并提供构建脚本 `android/tcc/build_tcc.ps1` 以保证可重新链接。详见 `NOTICE`。
2. **字体 (OFL-1.1)**：随仓库分发许可文本；Lora 未使用保留字体名。
3. **LLVM (Apache-2.0)**：仅在 dev 构建分发，`NOTICE` 已声明。

## 版本核对方法

```powershell
# 工具链实际路径与版本
powershell -File android/build_m2.ps1 -CheckOnly

# 构建期写进 APK 旁的 .build.json，记录 jdk / ndk / buildTools / minSdk / targetSdk
cat android/out/x176-dev-x1.0.00r132.apk.build.json
```
