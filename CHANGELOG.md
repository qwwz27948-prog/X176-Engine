# X176 CHANGELOG

> 版本规则（2026-11-13 起换版号方案，详见 `RELEASE.md`）：
> `主.次.修订`（修订两位），verCode 由版本号推导。修订 +1 = `1.0.00` → `1.0.01`；
> 同一版本复验加 `rN`（`1.0.01r1`）；一整批新功能次 +1、修订归零 = `1.1.00`。
> 旧记录的 `1.2.x` 是切换前的编号，`1.0.00`（verCode 10000）在其之后。
> 每轮必须附 4 件证据：APK 路径+字节数+时间 / 构建日志尾 30 行且 exit 0 / 变更文件清单 / 3 条真机确认点。

## x1.0.00r132 · dev · 2026-12-05 默认内存检查档切到 safe（与 TCC fast 对齐）

### 1. 变更

| 文件 | 改动 |
|---|---|
| `ScriptManager.java` | `irMemCheck` 默认从 `full` 改为 `safe`：只去越界范围检查，保留 NaN/Inf 守卫（与 `translateLibFast` 一致）。`full`/`none` 仍可由 dev 通道 `script.memcheck` 切换 |
| `Eel2Cpp.java` | 2 参数 `translateLibIr` 仍显式走 `full`（诊断/对拍用）；生产路径走 3 参数 + `irMemCheck` |

### 2. 验证

- 设备 r131 A/B（同一脚本 `x176_v4_core`，`audio.tick` 200×512）：full 1,439.9 ns/帧 → safe 1,028.4（**-28.6%**）→ none 928.7（-35.5%），`fault=0`。
- safe 的语义边界：越界下标不再 fault；NaN/Inf 下标仍 fault。有效输入输出与 full 逐位一致。
- 构建：`build_m2.ps1 -Dev -Rev 132`，exit 0；APK 57,415,509 B，sha256 `16ff0248…9043d`，2026-12-05 12:34:07。
- PC 回归：PASS 155 / FAIL 2 / WARN 1；两项 FAIL 仍为 release r121 陈旧，不是本版回归。

## x1.0.00r131 · dev · 2026-12-05 内存检查分档：full / safe / none（dev 通道，默认 full）

### 1. 变更

| 文件 | 改动 |
|---|---|
| `Eel2Cpp.java` | `translateLibIr(src, mem, memCheck)` 三种 `_ix` 形态：`full`（有限性+越界，默认）、`safe`（只留有限性，与 `translateLibFast` 对齐）、`none`（直接 `fptosi`，无检查）。CLI 增加 `--ir-safe/--ir-none` 诊断入口 |
| `ScriptStore.java` | `.ll` 缓存头升级为 `//x176-ir3:<mode>:<srcSha>`；模式不同即失效，避免用错 IR |
| `ScriptManager.java` | `irMemCheck` 默认 `full`；`setIrMemCheck` 供 dev 通道切换，下次 mount 生效 |
| `DevChannel.java` + `DevSnapshot/StateJson` | 新增 `script.memcheck` 命令（`{"mode":"full|safe|none"}`）；`state.script.build.memCheck` 可见 |

> 默认仍是 `full`，正常路径语义不变。`none` 只用于可信脚本/A-B，越界或 NaN 下标不再置 fault。

### 2. 验证（PC，LLVM 22.1 代理，交替 5 轮）

| 模式 | Msamples/s | 相对 full | 输出 SHA-256 |
|---|---:|---:|---|
| full | 2.42 | — | `455f51cc929bb7fa` |
| safe | 2.60 | **+7.4%** | 同左 |
| none | 4.33 | **+78.9%** | 同左 |

- 有效输入下三种模式逐位一致；`none` 的差异只在非法下标行为。
- 构建：`build_m2.ps1 -Dev -Rev 131`，exit 0；APK 57,415,509 B，sha256 `5371e4cd…a4889`，2026-12-05 12:16:36。
- PC 回归：PASS 155 / FAIL 2 / WARN 1；两项 FAIL 仍为 release r121 陈旧，不是本版回归。
- 真机（OPPO PFVM10 / `x176_v4_core`，冷却后复测）：
  - 冷编译 r129 5,991 ms → r131 **4,041 ms（-32.5%）**；IR 2,184→1,594 KB（-27%），parse 155→85、passes 389→217、codegen 4,959→3,569 ms。
  - 热缓存 r129 291 ms → r131 **72–87 ms（-70%～-75%）**，`.ll` + `.o` 双缓存生效。
  - `audio.tick`（200×512，PCM16 链）：full 1,439.9 ns/帧 / safe 1,028.4（**-28.6%**）/ none 928.7（**-35.5%**），`fault=0`。
  - 热漂移实测：r131 首次冷编译 10,331 ms，静置 30 s 后 4,041 ms；设备 A/B 必须交替/冷却，CHANGELOG 用冷却后的稳定值。
  - 测完已切回 `memCheck=full`，设备保持默认语义。

## x1.0.00r130 · dev · 2026-12-05 安全收益第一批：死代码裁剪 + 热函数常量传播 + IR 缓存

### 1. 变更

| 文件 | 改动 |
|---|---|
| `Eel2Cpp.java` | `translateLibIr` 先做 AST 调用图可达性：只发射 `x_init`/`x_sample` 真正可达的函数；死函数的全局/local slot 自然不进入清零列表。再对「只从 `x_sample` 可达、从 `x_init` 不可达」的函数做常量传播（`substConst` + `fold`），避免在 `@init` 赋值前被调用的函数被错误替换。`deadFns` 统计保留 |
| `ScriptStore.java` | 新增 `.ll` 缓存（`IR_HDR = //x176-ir2:` + 源码 SHA-256 前 16 位）；`cachedIr/saveIr/looksLikeIr`。源码没变时 mount 不再重跑 Java 转译 |
| `ScriptManager.java` | `buildLlvmChain` 先读 `.ll` 缓存，未命中才 `translateLibIr` 并落盘 |
| `Eel2Cpp.java`（IR 文本） | GEP 从 `[700000 x double]` 全数组形式改为 `double` 指针形式（语义等价，1,625 处）；`d()` 用 `Long` 位运算手写十六进制替代 `String.format`（4,713 次/脚本） |

> 只动 LLVM 后端；TCC/C 后端与 `translateLibFast` 语义不变。没有改链接可见性、没有去 `_ix` 检查，运行语义与 r129 相同。

### 2. 验证（PC，LLVM 22.1 代理）

| 指标 | r129 基线 | r130 | 变化 |
|---|---:|---:|---:|
| IR | 1,385,285 B | 844,498 B | **-39.0%** |
| 其中：只裁死代码 | 1,385,285 B | 864,388 B | -37.6% |
| 其中：再压 GEP 文本 | 864,388 B | 844,498 B | -2.3% |
| IR 行 | 32,866 | 20,310 | -38.2% |
| 死函数 | 68 | 0（不发射） | — |
| 首次 parse | 355 ms | 197 ms | **-44.5%** |
| 轻量 passes | 2,814 ms | 1,651 ms | **-41.3%** |
| AArch64 codegen | 2,749 ms | 1,693 ms | **-38.4%** |
| 目标 .o | 519 KB | 297 KB | **-42.8%** |
| 运行时 | 2.45 Msamples/s | 2.60 Msamples/s | **+6.1%** |

- 逐位一致：同一输入下 r129 / r130（含 GEP 压缩）输出 SHA-256 相同（`cb6b3a96a5487715`），M 状态一致。
- 构建：`build_m2.ps1 -Dev -Rev 130`，exit 0；APK `out/x176-dev-x1.0.00r130.apk`，57,415,509 B，sha256 `186ef5bb…db587`，2026-12-05 01:01:09。
- PC 回归：`python tools/test/x176_verify.py --skip-native --skip-sec` → **PASS 155 / FAIL 2 / WARN 1**；两项 FAIL 与 r129 相同，均为 release r121 陈旧（缺 `libx176dsp.so` / dev≠release），不是本版回归。
- 真机：r129 基线已采集（冷 5,991 ms / 热 291 ms）；r130 正在安装，装好后用同一套 `script.recache` + `mount` 命令重跑冷/热对比。

## x1.0.00r129 · dev · 2026-12-05 编译链路仪表：把分阶段耗时暴露到 state.script

### 1. 变更

| 文件 | 改动 |
|---|---|
| `Eel2Cpp.java` | `translateLibIr` 记录 `javaMs / irKb / deadFns`（从 `x_init`/`x_sample` 做 AST 调用图可达性统计，仅诊断）；新增 `lastJavaMs/lastIrKb/lastDeadFns` 只读访问器 |
| `llvmbridge.cpp` | `gStats` 增加 `print / split / parse2 / emit / link` 分段；`compileObject` 累计二次 parse 耗时；不改变编译/运行路径 |
| `DevSnapshot.java` + `StateJson.java` | `script.build` 对象：`javaMs/irKb/parseMs/passesMs/printMs/splitMs/chunkParseMs/codegenMs/linkMs/cacheHit/deadFns/text` |
| `DevChannel.java` | 从 `ScriptManager.lastStats()` 解析各段毫秒数；不新增命令，`state` 直接可读 |

### 2. 验证

- 构建：`build_m2.ps1 -Dev -Rev 129`，exit 0；APK `out/x176-dev-x1.0.00r129.apk`，57,415,509 B，sha256 `0240ffe5…1bf022`，2026-12-05 00:34:39。
- PC 回归：`python tools/test/x176_verify.py --skip-native --skip-sec` → **PASS 155 / FAIL 2 / WARN 1**。两项 FAIL 均为 release 陈旧，不是本版回归：
  1. `ABI: libx176dsp.so missing from APK`——校验器扫的是 release r121（DspLib 加入前构建）；dev r129 的 zip 已含该 `.so`。
  2. `dev r129 != release r121`——默认只出 dev 包的既有状态。
- 真机基线（OPPO PFVM10 / Android 12 / arm64，端口 34915）：
  - 冷编译（`script.recache` 清 7 个 `.o` 后 `mount --chain x176_v4_core`）：`compileMs=5991`，其中 `javaMs=290 / parse=155 / passes=389 / print=137 / split=17 / codegen=4959(emit=4948, parse2=156) / link=22`；IR 2,184 KB，`deadFns=68`，`cacheHit=false`。
  - 热缓存：`compileMs=291`，`javaMs=250`，对象装载≈41 ms，`cacheHit=true`。
  - 结论：冷编译 83% 在 codegen；热缓存 86% 在 Java 转译——分别对应 r130 的 B1 与 B2。

> 本版只加仪表，不改任何音质、后端选择或缓存策略。所有新字段缺失时为 -1，不参与判定。

## 编辑器 v2 · R5 EEL2 语法高亮（工作树 · 未打包，待与 r122 一起出 dev）

### 1. 变更

| 文件 | 改动 |
|---|---|
| `EelLex.java`（新） | 行级分词器（纯 Java，PC 可测，零分配）：`//` 与块注释、双引号字符串（串内 `//` 不误判）、行首 `@` 段标记、数字（十进制/十六进制/科学）、EEL2 控制字；有界三件套 = 行长 ≤4096、token ≤256、无回溯无正则；`blockEnd` 廉价状态推进供逐行状态表用 |
| `CodeView.java` | ① 逐行块注释状态表 `hlState[]`（增量推进；`afterEdit` 只回退到受影响行、`setText` 清零）② 可视行逐 token 绘制：x 用「上一段实测宽」累加（每字符只测一次，总测量与整行 measureText 同阶）；单段行仍一次 drawText ③ 主题取色：控制字 `x_accent` / 数字 `x_accent_2` / 串 `x_glow_gold` / 注释 `x_text_3` / 段标记 `x_glow_purple`；`setHighlight` 开关（关闭 = 原整行路径） |
| `x_dialog_editor.xml` + `strings.xml` + `MainActivity` | 选区操作条首位 `ed_hl`「高亮」按钮：点击翻转 + alpha 1↔.45，落 `prefs editor_highlight`，重开恢复 |
| `TestMain.lexSection` | +12 项 `lex.*`：铺满无空洞/行注释/数字/标识符不抢色/控制字/串内 // /@段标记/块开合状态/blockEnd 一致/病态长行封顶/空行 |
| `CONTROL_MATRIX.md` | +P22（高亮开关）；prefs 表补 `editor_highlight`；统计 71→72 行、控件 75→76 |

### 2. 验证

- [E0] `python tools/test/x176_verify.py --skip-native --skip-sec` → JVM 段 **124 checks, 0 failed**（+12 项 `lex.*` 全过）；总 PASS 155 / FAIL 1 / WARN 2（唯一 FAIL 仍为另一窗口既有状态）。coverage 门禁：65 ids / 22 prefs。
- 开发期抓到并修掉：`blockEnd` 未处理 inBlock=true 入口 → 闭合行后「永远在注释里」（`lex.block.close` 哨兵）。
- 真机确认点（待下次 dev 包）：① 打开 x176.eel 看注释/数字/控制字取色是否四主题可读 ② 万行脚本上下滚动帧率对比高亮开/关 ③ `ed_hl` 开关重开后保持。

## 编辑器 v2 · R4 交互与效率（工作树 · 未打包，待与 r122 一起出 dev）

### 1. 变更

| 文件 | 改动 |
|---|---|
| `CodeView.java` | ① 选区拖拽手柄：两端圆头手柄（视觉 3.5dp / 触控 14dp），DOWN 命中即进手柄模式（不触发长按选择），拖选区头/尾独立调整，轻点不清选区（UP 守卫），端点滚出视口贴边钳制 ② 细滚动条：纵横两条 3dp 圆角条，纯算术零测量，内容超出才画 ③ `colAtX` 逐字累计宽度缓存（(line,ls,len) 三元组键 + 二分定位），拖选/点按不再每事件重复塑形；`afterEdit/setText/applyTextSize` 统一作废 |
| `MainActivity.showEditor` | ① 脏状态基线 `savedRev`（revision 判定，非全文比对）；状态栏「· 未保存」标记 ② 取消/返回键拦截 → 存草稿退出 / 丢弃改动 / 继续编辑 三选 ③ 草稿保护：`filesDir/editor-drafts/<名>.draft`；重开询问恢复（恢复后必脏）；保存成功/丢弃时清草稿 ④ 保存门控：无改动点保存 = Toast，不写盘不重编译 |
| `CONTROL_MATRIX.md` | +P20（手柄）+P21（退出确认/草稿）；V8 判据补手柄/滚动条抓帧；统计 69→71 行 |

### 2. 验证

- [E0] `python tools/test/x176_verify.py --skip-native --skip-sec` → JVM 段 **112 checks, 0 failed**（本轮无新增 PC 判据，纯交互改动）；总 PASS 143 / FAIL 1 / WARN 2（唯一 FAIL 仍为另一窗口既有状态）。
- 收尾自查修复：拖选区手柄松手会错误触发滚动惯性（fling 分支补 `handleDrag == 0` 守卫）。
- 真机确认点（待下次 dev 包）：① 双击选词后拖两端手柄改选区，轻点手柄选区不丢 ② 长文件右侧出现细滚动条且随拖动跟手 ③ 改一个字按返回 → 三选弹窗 → 存草稿 → 重开询问恢复且状态栏「未保存」；无改动点保存 Toast「无改动」。

## 编辑器 v2 · R3 查找与替换（工作树 · 未打包，待与 r122 一起出 dev）

### 1. 变更

| 文件 | 改动 |
|---|---|
| `TextBuffer.java` | 查找纯函数四件套（PC 可测）：`indexOf(needle, from, to, cs)` 朴素扫描 + 首字符快跳、支持跨行 needle；`lastIndexOf`；`countMatches`（封顶即停）；`regionMatches`（替换前校验选区恰是命中） |
| `CodeView.java` | ① 搜索态 `query/caseSensitive/matchCount`（命中不缓存：高亮只扫可视行、导航扫全文，编辑后 `afterEdit` 重算）② `setSearchQuery/findNext/findPrev`（回绕导航，`selectMatch` 统一落选区+滚动）③ `replaceCurrent`（非命中拒绝）/ `replaceAll`（**整篇一次替换、一步进撤销栈**）④ `onDraw` 命中底纹（每行 ≤64 处、病态长行跳过）⑤ `Listener.onSearch(idx, count)` |
| `x_dialog_editor.xml` + `strings.xml` | 两行搜索栏 `ed_findbar`（输入即搜 / `ed_find_case` Aa 切换 / ↑↓ 导航 / × 关闭清高亮 / `ed_find_stat` 第几处·共几处 / `ed_replace_input` + `ed_replace` + `ed_replace_all`）；底栏新增放大镜入口 `ed_find`（复用既有 `ic_search`） |
| `MainActivity.showEditor` | 搜索栏接线：TextWatcher 即输即搜、IME 搜索键=下一处、大小写切换灰度、`closeFindBar/showImeFor` 辅助；替换所有后 Toast 报数 |
| `TestMain.bufferSection` | +9 项 `buf.find.*`：基本/第二处/大小写/跨行/lastIndexOf/before 排除/封顶/regionMatches/空 needle |
| `CONTROL_MATRIX.md` | +P18（搜索栏）+P19（替换）；统计 67→69 行、控件 64→75（编辑器 13→24） |

### 2. 验证

- [E0] `python tools/test/x176_verify.py --skip-native --skip-sec` → JVM 段 **112 checks, 0 failed**（+9 项 `buf.find.*` 全过）；总 PASS 143 / FAIL 1 / WARN 2（唯一 FAIL 仍为另一窗口的 r122/r121 既有状态）。coverage 门禁：65 ids 全覆盖。
- 真机确认点（待下次 dev 包）：① 输入搜索词 → 可视行命中处有底纹、状态「1/n」随 ↑↓ 变化 ② 全部替换后 Ctrl+Z 一步还原 ③ 搜索栏关闭后高亮消失、输入法收起。

## 编辑器 v2 · R2 剪贴板与选择操作（工作树 · 未打包，待与 r122 一起出 dev）

### 1. 变更

| 文件 | 改动 |
|---|---|
| `TextBuffer.java` | 新增 `isWord(char)` 与 `wordRange(offset)` 纯函数（双击选词的词边界，PC 可测）；词尾非词字符向左锚定一格；CJK 连续段算一个词 |
| `CodeView.java` | ① 剪贴板四操作 `copy/cut/paste/selectAll/deleteSelection`（无选区复制/剪切走整行兜底；粘贴走 `coerceToText` 兼容非文本 clip；全部经 `replaceSelection` 自动进撤销栈）② 双击选词 / 三击选行（含换行）：`SystemClock.uptimeMillis` + 系统 `getDoubleTapTimeout` 判定，第四次点重新起算 ③ `Listener.onSelection(chars, lines)` 回调 ④ 硬键盘 Ctrl+C/X/V/A ⑤ 词判定统一收敛到 `TextBuffer.isWord`（去掉 CodeView 私有副本） |
| `x_dialog_editor.xml` + `strings.xml` | 常驻「选区操作条」（`ed_selbar`：复制/剪切/粘贴/全选/删除 + `ed_selinfo` 统计/提示），不可用置灰不跳动，无浮动弹窗 |
| `MainActivity.showEditor` | 五个按钮接线（`Haptics.tap`）；`onSelection` 联动 `ed_selinfo` 文本、粘贴按钮按剪贴板可用性、删除按钮按选区可用性灰度 |
| `TestMain.bufferSection` | +7 项 `buf.word.*`：词中/词尾锚定/非词空区间/第二词/CJK 段/文末/空文本 |
| `CONTROL_MATRIX.md` | +P16（选区操作条）+P17（多点选择）；P12 补 `ed_status` 字面量；统计 65→67 行、控件 54→64（编辑器 3→13） |

### 2. 验证

- [E0] `python tools/test/x176_verify.py --skip-native --skip-sec` → JVM 段 **103 checks, 0 failed**（+7 项 `buf.word.*` 全过）；总 PASS 134 / FAIL 1 / WARN 2。
  唯一 FAIL 仍为 `dev APK r122-dev != release r121`（另一窗口既有状态，非本轮缺陷）。coverage 门禁：62 ids / 8 views / 21 prefs 全覆盖。
- 真机确认点（待下次 dev 包）：① 双击选词后复制 → 系统剪贴板内容一致 ② 三击选行 → 删除 → 整行消失且 Ctrl+Z 一步还原 ③ 粘贴按钮在剪贴板为空时置灰。

## 编辑器 v2 · R1 撤销/重做基建（工作树 · 未打包，待与 r122 一起出 dev）

### 1. 变更

| 文件 | 改动 |
|---|---|
| `TextBuffer.java` | 操作日志式撤销/重做（逆回放，非快照）：打字/退格 450 ms 窗口合并、回车断链、深度封顶 600、记录字符总量封顶 2M；`replace` 返回 `EditInfo`（受影响行区间+行数变化+caret）；新增 `replaceNoRecord`/`recordExternal`/`revision()`/`clearHistory()` |
| `CodeView.java` | ① 撤销/重做接线（`undo`/`redo`/`canUndo`/`canRedo` + `Listener.onHistory`）② 组词整段只记一步（候选刷新不进取消栈）③ 行宽缓存 `lineW[]`：编辑只重测受影响行，修掉 maxLineW 只增不减导致的横向滚动虚大 ④ `setText` 直接接管缓冲区（去掉全文双拷贝）⑤ `scrollIntoView` 横向改实测宽度（修 CJK 漂移）⑥ 硬键盘扩展：Ctrl+Z/Y、Shift 扩选、Ctrl+←/→ 词移动、Home/End 两段式、PgUp/PgDn、Tab/Shift+Tab、ForwardDel、回车自动续缩进 ⑦ 上下键 sticky 列位 ⑧ 行号槽去掉每帧 measureText |
| `x_dialog_editor.xml` + `ic_undo/ic_redo.xml` + `strings.xml` | 底栏常驻撤销/重做按钮（无历史置灰不跳动，图标沿用 1.9 stroke 同族） |
| `MainActivity.showEditor` | `Listener` 匿名类接 `onHistory` 灰度按钮；点击 `Haptics.tap` |
| `TestMain.bufferSection` | +10 项：合并/基本/重做/清栈/回车断链/封顶/400 步 fuzz 全撤回原文/全重做回终态/revision 单调 |
| `CONTROL_MATRIX.md` | +P13/P14（撤销/重做）+P15（`btn_tune_lab`→`TuneLabActivity`，补历史缺口） |

### 2. 验证

- [E0] `python tools/test/x176_verify.py --skip-native --skip-sec` → JVM 段 **96 checks, 0 failed**；总 PASS 127 / FAIL 1 / WARN 2。
  唯一 FAIL 为 `dev APK r122-dev != release r121`（另一窗口 r122 dev-only 构建的既有状态，按 dev-only 发布规则不通过补 Release 消除）。
- 撤销方向 bug（removed/inserted 长度未交换导致撤销变再插入）由 `buf.undo.basic` 当场抓获后修复。
- 真机确认点（待下次 dev 包）：① 中文输入法打词 → Ctrl+Z 一次撤掉整个词 ② 删除超长行后横向滚动范围收敛 ③ 底栏撤销/重做按钮灰度随编辑联动。

## x1.0.00r123 · dev · 2026-12-04 合并发布：深度调参台真实化（r122）+ 脚本编辑器 R1–R5 升级

### 1. 合并内容

- r122 全部：调参台真实参数初始化、保存即写回（values 定点）、TYPE_* 枚举写回、arg 槽前导空白坐标修复
- 编辑器 R1：撤销/重做基建 + 键盘导航（修复撤销回放方向等 3 个既有问题）
- 编辑器 R2：剪贴板、选择操作、选区统计
- 编辑器 R3：查找替换（替换所有单次进撤销栈）
- 编辑器 R4：选区拖拽手柄、滚动条、脏状态保护（修复拖手柄松手误触发滚动惯性）
- 编辑器 R5：EEL2 语法高亮（新增 `EelLex` 分词器）
- 涉及源文件：`TextBuffer.java`、`CodeView.java`、`EelLex.java`、`MainActivity.java`（12-04 00:07–00:19 落盘）

### 2. 验证

- 构建 exit 0（`build-r123-dev.log`）；r122 的 Java 桌面写回测试与 node 映射测试均 ALL PASS（工装 `tools/test/eeltest`）
- R1–R5 验证门禁由编辑器开发窗口逐项通过（见其汇报）
- 真机确认点：① 调参台参数行 = 脚本真实值且保存产生 x176-backups 备份；② 编辑器撤销/重做、查找替换、语法高亮可用；③ 编辑器脏状态退出保护生效

## x1.0.00r122 · dev · 2026-12-03 深度调参台真实化：脚本参数初始化 + 保存即写回

### 1. 变更

| 文件 | 变更 |
|---|---|
| `EelCallParser.java` | ① 修复参数槽坐标偏移：数字位置此前按 raw span 起点 + trimmed indexOf 计算，参数前导空白（` 75`）会让写回覆盖错位；改为扣除前导空白后的真实起点。② `TYPE_*` 枚举槽现在暴露坐标与可编辑标记，支持类型写回 |
| `EelConfigWriter.java` | `applyValues` 支持 `"s"` 字符串槽（枚举替换），白名单校验 TYPE_LP/HP/PEAK_SVF/LO_SHELF/HI_SHELF/PEAK_BQ，非法值拒绝 |
| `tune/index.html` | ① 删除硬编码演示节点与假脏数据；挂载脚本时节点/频率/增益/Q/M/S 权重/EQ 类型全部从 `schema()` 真实解析（含 `系数 * PRE_*` 表达式增益换算）。② 主界面「保存并重编译」接通 `applyEdits`（values 定点写回）→ 轮询 `commitState` → 成功后同步槽基线；失败提示已回滚。③ 未挂载脚本标注「演示模式」；新增/删除节点提示走引擎面板（结构变更）。④ 会话恢复只回填页面偏好，节点参数以脚本为准 |

### 2. 验证

- 桌面测试（真实 Java 代码 + 真实 EEL 脚本）：20 个 EQ 槽坐标逐字符精确；freq/gain 系数/type/q 四类写回仅改目标 4 行；非法枚举拒绝原文不变；assigns 31 槽回归通过 — ALL PASS
- `node --check` 内联脚本语法通过
- 真机确认点：① 打开深度调参台，参数行数值应等于脚本 1288-1310 行（75/1.8×PRE_BASS/1.1 等）；② 改频率点保存，`x176-backups` 出现 .bak 且脚本行更新、编译通过；③ 改 EQ 类型保存后引擎面板刷新显示新类型

## x1.0.00r121 ? 2026-11-28?????????????????????

### 0. ??

r74?r120 ?????????????????????????????????LLVM ?????? TCC ??????????????? ?? ????????????

### 1. ??

| ?? | ?? |
|---|---|
| `BackendPolicy.java`??? | ????????????llvm/tcc/builtin?requested?fallback?????????PC ??? |
| `ScriptManager.java` | ???????unavailable / load_failed / warm_pending / exception / user_pref??? pending ??????????????? |
| `MainActivity.buildReport()` | engine ???? `backend  : ? requested=? fallback=? reason=? scope=chain` |
| `DevSnapshot / StateJson / DevChannel` | `state.script` ?? backend / requestedBackend / fallback / reason?CLI ?? |
| `build_m2.ps1` | `version.json` ??????????? `.build.json` + APK ? `assets/build_info.json`?`latest-*.json` ???`-ProvenanceGate off|warn|fail`?dev ?? rN????????? |
| `x176_verify.py` | 9/9 provenance??? + ????????dex ????????`buildReport()` ?????`verified_range` ???? |
| `verified_range.json` + ?????? | ?????? sidecar????? 12 ????????? ? ????? |
| `provenance_selftest.py`??? | ??????? 5 ???? sha256 / ?? / ???? / ??? |
| `ARTIFACT_FACTS.md` + ??????? | r112?r121 ?????sha256/??/??????????? |

### 2. ??

- APK?`out/x176-x1.0.00r121.apk`?56,850,048 B?03:13:00?sha256 `ab5100fb?`??dev?`out/x176-dev-x1.0.00r121.apk`?57,042,560 B?03:14:54?
- ???`build-r121.log` / `build-r121-dev.log` ? exit 0?version.json rev `120 ? 121`
- `x176_verify.py --skip-native --skip-sec`?PASS 116 / FAIL 1 / WARN 2??? FAIL ? `btn_tune_lab` ???? CONTROL_MATRIX?????????????????
- ?? `backend.*` 7 ????dex ? `requested=` / `scope=chain`?`buildReport()` ??????
- ????????????????????

```
backend  : llvm  requested=auto  fallback=false  reason=-  scope=chain
backend  : tcc  requested=auto  fallback=true  reason=llvm_unavailable  scope=chain
backend  : tcc  requested=tcc  fallback=false  reason=user_pref  scope=chain
```

- ???r120 ???????????????r121 ?????????????? `warn`????????? release ? `fail`??

---

## x1.0.00r73 — 2026-11-21（调参页就地编辑：不再必须弹窗才能改）

### 0. 问题

r71 识别器已能扫出 51 个参数，但调参页每一行只是只读快照，点行或「打开参数面板」
都会弹 `ParamSheet`，改值必须离开页面。用户质疑：参数已经列在主页，为什么还要弹窗。

### 1. 改动

| 文件 | 改动 |
|---|---|
| `MainActivity.buildParamRows` | 每行 = 名称 + 数字框 + 滑条；数字框与滑条互相驱动，改动写入 `tuneDraft` |
| `MainActivity` | 新增 `tuneFile/tuneParams/tuneBands/tuneDraft` 会话状态；`onTuneValueChanged` 实时重绘曲线并刷新计数 |
| `MainActivity.saveTuneDraft` | 只把草稿中变化的参数交给 `EelParams.apply`，写回后按原链路重编译挂载 |
| `activity_main.xml` | 新增悬浮条 `tune_action`（`btn_tune_revert` / `btn_tune_save`），仅本页有改动时出现；`content_tune` 底部留白 24→96dp 防遮挡 |
| `strings.xml` | 新增 `tune_revert`、`tune_save_recompile` |
| `CONTROL_MATRIX.md` | 补 M30–M32（就地编辑/放弃/保存）、S15（`row_mediawatch`）与 `MediaWatch` 组件（r72 漏登记，门禁此前红） |

`ParamSheet` 保留，作为「搜索 / 全量面板」入口，不再是唯一调参路径。

### 2. 证据

- APK：`out/x176-x1.0.00r73.apk`（56,559,096 B，18:43:44）、`out/x176-dev-x1.0.00.apk`（56,743,416 B，18:44:31）
- 门禁：`coverage_check.py` PASS；`x176_verify.py --skip-native` PASS 107 / FAIL 0 / WARN 0
- 真机（r73-dev / 10073）：调参页 51 参数；拖 `PRE_BASS` 滑条 1.0→1.85，曲线低频段抬起，底部出现「保存并重编译（1 处）」
- 保存后 `state.json`：`PRE_BASS=1.85`，脚本 242,033→242,035 B，重编译 7.8 s；改回 1.0 后 242,034 B
  （原文件混有 1 处 LF，`EelParams.apply` 统一为 CRLF，+1 B；其余行尾与注释不变）

---

## x1.0.00r72 — 2026-11-21（切歌事件驱动：把「未劫持出声」从 0.2–0.5 s 压到约 0.1 s）

### 0. 问题与根因

r70 把轮询压到 800 ms 后，空响应基本消失，但**少部分从 0 秒就出声的歌**仍有
0.2–0.5 s 的未劫持出声，且「声音偏大、带空间感」。根因与空响应完全不同：

| # | 事实 | 证据 |
|---|---|---|
| R1 | gapless 切歌时采集**不断流**，音频侧毫无信号 | r70 连切 12 首：`gaps=0`、`loudAgeMs ≤16 ms` |
| R2 | 会话枚举只有 dumpsys 轮询，新会话最快也要等下一次 poll | 稳态 800 ms / 热档 250 ms |
| R3 | 这段窗口里原声在响、我们的处理声也在响 → 同一段音频叠加 | 约 +6 dB，且原声走系统音效、处理声不走 → 音色割裂 |

结论：**要根治必须有时钟之外的信号源**。dumpsys 没有流式模式（`--monitor` / `-m`
实测都被忽略，直接输出全量 dump），所以改用媒体会话事件。

### 1. 改动

| 文件 | 改动 |
|---|---|
| `MediaWatch`（新增） | `NotificationListenerService` + `MediaSessionManager`：订阅会话列表与每个 controller 的 `onPlaybackStateChanged` / `onMetadataChanged`，变化即刻唤醒 SessionMuter |
| `MediaWatch` | `getActiveSessions(ComponentName)` **必须传自己的 ComponentName**：传 null 会退回 `MEDIA_CONTENT_CONTROL` 检查并抛 SecurityException（第一版就栽在这里，且异常被吞导致「已连上但 events=0」） |
| `MediaWatch` | 过滤「只是进度在推进」的重复回调：仅状态位变化或位置明显倒退才唤醒；`pos` 前后值进诊断 |
| `SessionMuter` | `kick()` 事件唤醒 + 350 ms 去抖 + 1.2 s 热档 + 唤醒后 150 ms×3 快跑重试；`MIN_POLL_GAP` 热档期放宽到 100 ms |
| `SessionMuter` | `kickTrack()` / `avoiding()`：疑似切歌时开一个 600 ms 降让窗口，**poll 一旦确认全部压住立刻解除**（绝不多静一毫秒） |
| `CaptureService` | 新增 `avoid`：降让时输出压到 **−12 dB**（不是全静音，避免又变成空白）；`overlap` 保留全静音（挂载失败时防长期双声） |
| `CaptureService` | 静音器启动时主动 `MediaWatch.nudge()`（进程重启后系统未必已重绑） |
| `SettingsActivity` / 布局 / 字符串 | 新增「切歌提速（通知使用权）」一行：状态、说明、跳系统设置；`onResume` 重读（用户可能刚授权/撤销） |
| `AndroidManifest` | 声明 `MediaWatch`（`exported=true` + `BIND_NOTIFICATION_LISTENER_SERVICE`） |

**权限边界**：通知使用权是用户可在系统设置里自行授予的普通权限，**不需要 adb/root**；
`MediaWatch` 刻意不实现 `onNotificationPosted`，不读取任何通知内容。

### 2. 真机实测（PFVM10 / Android 12 / 酷我，release 与 dev 同代码）

| 指标 | r70 | r72 |
|---|---|---|
| 切歌唤醒 | 无（只能等轮询） | 每次切歌 6 次会话事件，去抖后 2 次有效唤醒 |
| `hijackMs`（信号→新会话压掉）中位 | 200–500 ms（用户实测） | **60–118 ms** |
| `avoidMs`（降让持续）中位 | — | **≈110 ms**，与接管窗口对齐 |
| 长尾 700–1300 ms | 未知 | `attachLoudAge` 同时为 557–5828 ms ⇒ **那段时间采集侧没有声音**（播放器缓冲），不是原声泄露 |

`attachLoudAge` 是这一轮新增的关键判据：attach 完成时「距上次检测到有声」的毫秒数。
接近 0 才是真泄露；很大说明之前是缓冲静音，用户本来就听不到。

### 3. 已知限制

- 通知使用权被 force-stop 后系统不会主动重绑（实测需 `disallow+allow` 触发）；
  App 内 `nudge()` 在正常运行时有效，用户侧兜底是设置项里关一次再开一次。
- 降让依赖 `onMetadataChanged` 作为切歌信号；纯本地播放器若不更新元数据，只剩轮询兜底。
- 未做长时间（>1 h）连续切歌的功耗测量。

### 4. 产物

| 包 | 字节数 | 时间 |
|---|---|---|
| `x176-x1.0.00r72.apk` | 56,555,000（53.9 MB） | 2026-11-21 18:14 |
| `x176-dev-x1.0.00.apk` | 56,739,320（54.1 MB） | 2026-11-21 18:09 |

构建：`build_m2.ps1 -Rev 72`（release 默认带 LLVM）与 `-Dev -Rev 71`，均 exit 0。
真机确认：`versionName=1.0.00r72`、前台服务 1 个、`DUMP: granted=true`、
`PROJECT_MEDIA: allow`、我们自己的 `AudioTrack(USAGE_UNKNOWN)` `state:started`、
`MediaWatch` 在 live listener 列表。

> 构建期间磁盘一度写满（`Dispose` 报「进程空间不足」）。原因不是项目本身：
> 7 个残留 `clang++` 持有已删除文件的句柄 + `llvmbuild` 里 1.75 GB 的中间库。
> 清理后恢复 9.7 GB。**副作用：`llvmbuild/build5` 的 `libLLVM.so` 与全部 `.a` 已删**，
> 若要重新链接 libLLVM 需重跑交叉编译（`android/llvm/lib` 的成品不受影响）。

---



## x1.0.00r71 — 2026-11-21（调参识别器升级：Quantum 从 0 → 51 个可调参数）

### 0. 问题与根因

「可视化调参」页对 Quantum 显示 **0 参数 · 4 节点**，参数面板直接弹「没有可调参数」。
脚本本身标注齐全，问题全在 `EelParams`：

| # | 缺陷 | 证据 |
|---|---|---|
| R1 | `lines()` 用 `split("\n")` 保留行尾 `\r`，而 `ASSIGN` 用 `matches()` + `$` 收尾；Java 的 `$` 不把裸 `\r` 当行终止符 → CRLF 脚本每条赋值都失配 | Quantum/KKE/CoolK 全为 CRLF，扫描结果 0；内置 `assets/x176.eel` 为 LF，旧规则能扫出约 34 个 |
| R2 | 只收 `PRE_* / CONST_*` 和「有注释且最多 24 个」的普通赋值，完全不认 `set_p_eq(...)` 节点参数 | 75Hz / +1.8dB / Q1.1 这些最像旋钮的数字从未出现在列表里 |
| R3 | `apply()` 用 `'\n'` 拼回，保存一次就把 CRLF 变 LF；同一行多个数字时先改的左下标会让后面的替换错位 | `set_p_eq` 一行 3 个数字、`node_begin` 一行 2 个 |

### 1. 改动

| 文件 | 改动 |
|---|---|
| `EelParams` | 匹配前 `bare()` 去行尾 `\r`；`apply()` 按原文件行尾（LF/CRLF）写回并保留 BOM；同一行多参数按 `numStart` **从右往左**替换 |
| `EelParams` | 识别面扩为四段：`PRE_*` → 节点参数 → `CONST_*` → 带 `//` 注释的调音常量；取消 24 个上限 |
| `EelParams` | 新增 `structural()`：`TYPE_* / M_* / S_* / *_MAX|MIN|NMAX|SLOTS|STRIDE|OFFSET|POOL` 不当作旋钮 |
| `EelParams` | `set_p_eq` / `node_begin` 的数字绑成 `N{id}_FREQ|GAIN|Q|MID|SIDE`，表达式里只换数字：`1.8 * PRE_BASS` → `N1_GAIN * PRE_BASS`，曲线随滑条实时联动 |
| `EelParams` | `range()` 按名字给建议行程：频率以当前值 4 倍居中、dB ±、Q、权重 0–2、`*_SR`、`*_COEFF`、`*_SCALE` 等 |
| `TuningCurveView` / `ParamSheet` | 节点权重由 `double` 改为表达式后，两处只读引用改为 `Eval.run` / `anySide`，UI 与交互未动 |
| `tools/test/TestMain` | `params.generic_cap`（断言 24 上限）改为 `params.no_generic_cap`（断言 30 全收） |

`comment()` 同时收紧：只认真正的 `//` 注释，分号后的后续语句不再被当成标签（否则 `k = 0.0; loop(...)` 会变成假参数）。

### 2. 识别结果（离线实测，同一份 Java 代码）

| 脚本 | 行尾 | 旧 | 新 |
|---|---|---|---|
| Quantum 6 Freedom 1.8.41 | CRLF | 0 | **51**（4 PRE + 20 节点 + 7 CONST + 20 调音常量） |
| assets/x176.eel | LF | ≈34 | **51** |
| KKE_Hyper-Z3D | CRLF | 0 | **10** |
| CoolK_1_标准版 | CRLF | 0 | **2** |

回写校验：改 `PRE_BASS=1.75` + `N1_FREQ=120`，只有这两个数字变化，`1.8 * PRE_BASS` 表达式与注释原样保留，CRLF 行尾保留。

### 3. 产物与门禁

- `x176-x1.0.00r71.apk` 56,542,712 B（2026-11-21 17:22），构建 exit 0。
- `x176-dev-x1.0.00.apk` 56,727,032 B（2026-11-21 17:23），version `1.0.00r71-dev(10071)` 与 release 一致。
- `x176_verify.py --skip-native`：**PASS 107 / FAIL 0 / WARN 0**（含 `params.scan 51`、`params.apply_isolated`、`params.no_generic_cap`）。
- `coverage_check.py`：**PASS**。

### 4. 待真机确认（本轮 adb 100.111.220.17:35451 连接被拒，未执行）

1. 导入 Quantum → 调参页显示「51 参数 · 4 节点」，参数快照不再是空列表。
2. 参数面板拖 `PRE_BASS` 1.0 → 1.3、`N1_FREQ` 75 → 120，曲线低频段随之变化。
3. 保存后脚本里只有目标数字变化、CRLF 未被改写，重启应用后数值保留。

> 说明：r69/r70 的切歌观测与轮询改动仍在工作树内，r71 一并包含。

---

## x1.0.00r69/r70 — 2026-11-21（dev）：切歌缺口先测后改，轮询 3 s → 0.8 s

### 0. 为什么要先测

用户报告「切到下一首有 0.5–2 s 空响应」。代码里能控的只有轮询节奏与 attach 耗时，
但**没有观测就无法判断主因**，所以这一轮先加观测、再改行为，两步都在 dev 包。

### 1. 新增观测（r69，只记录不改行为）

| 指标 | 含义 | 位置 |
|---|---|---|
| `loudAtMs` / `silentBlocks` | 音频侧「多久没出声」，5.33 ms/块 | `CaptureService`（在**脚本处理之前**取峰） |
| `gaps` / `lastGap` / `maxGap` / `p50` / `p95` | 会话归零→恢复 的区间，>5 s 归为 `idle`（暂停） | `SessionMuter` |
| `churn` / `churnAgeMs` / `attachAgeMs` | 会话集合变化次数与「变化→静音挂上」的间隔 | 同上 |
| `pollLast` / `pollMax` / `attachLast` | 单次 dumpsys 耗时、DP 建链同步耗时 | 同上 |
| 命令 `gap.stats` | 一次读全 | `DevChannel` |

### 2. 实测（PFVM10 / ColorOS 12 / 酷我音乐 / Quantum 脚本运行中）

| 场景 | 结果 |
|---|---|
| 12 次「下一首」（每次都换歌） | `gaps=0`，`loudAgeMs` 始终 ≤16 ms —— **采集从未断流** |
| 真实会话变化 | `sessionId 48305 → 48337`，`churn=1→3` |
| 重挂延迟 | `churnAgeMs ≈ attachAgeMs`（一发现就挂上），约 **0.4 s** |
| 暂停 3 s | `silentBlocks` 涨到 768，`gaps=1 lastGap=506 ms` —— 会话真的消失时检测器有效 |
| 恢复播放 | `muted=1 wanted=1 ducked=false`，`loudAgeMs=12` |

### 3. 改动（r70）

| 文件 | 改动 |
|---|---|
| `SessionMuter` | 轮询从「前 10 s 800 ms / 之后 3000 ms」改为 **稳态 800 ms、会话变化后 3 s 内 250 ms 热档**；睡眠按 100 ms 分片，**采集断流刚发生时立刻醒来一次**；最小间隔 200 ms，避免暂停时把 dumpsys 打满 |
| `SessionMuter` | 缺口统计区分「切换缺口（≤5 s）」与「用户暂停（>5 s）」；`attachAge` 记录挂载完成时刻 |
| `CaptureService` | 处理前求峰，暴露 `loudAtMs/silentBlocks`；不改变任何音频行为 |
| `DevChannel` | 新增 `gap.stats` |

### 4. 结论与修正（重要）

- **轮询确实是主因**：实测 `poll=27–72 ms`、`attach=19–45 ms`，而旧实现最长要等 **3000 ms** 才轮询。
  改后稳态 10 s 内 15 次轮询（约 1.5 次/s，原来约 0.33 次/s），最坏未发现窗口 3 s → **0.8 s**。
- **但「0.5–2 s 空白」在本机未能复现**：酷我切歌时采集不断流，因此不存在"既无处理声也无原声"。
  该现象更可能来自播放器自身的缓冲/换源停顿（S1），属应用外部，X176 无法消除。
- 因此方案 B 的目标需要改写为：**把可控的重挂窗口从 0–3 s 压到 ≤0.8 s，并在采集断流时立刻响应**；
  而不是"保证任何播放器切歌都不停顿"。

### 5. 产物

- `x176-dev-x1.0.00.apk` 56,718,840 B（2026-11-21 17:14），构建 exit 0。
- **未出 release**：本轮只改了观测与轮询节奏，需要用户用真实播放器复测后再定是否进 release。

---

## x1.0.00r68 — 2026-11-21（脚本后端可见性 + 让导入的脚本真正跑 LLVM）

### 0. 问题与根因

用户反馈：手机 UI 导入脚本后状态永远显示「设备内编译（TCC）」，无法把已跑 TCC 的脚本改成 LLVM。
不是 LLVM 不可用，而是四层叠加，且每一步都没有错误提示：

| # | 层 | 证据 |
|---|---|---|
| R1 | 导入档位文案把主路径写成 TCC | `MainActivity` 导入选项原先写「即时编译（TCC · 设备内）」 |
| R2 | 状态行两处**硬编码**「设备内编译（TCC）」，全库没有读 `chainLlvm` | 旧 `refreshScriptDetail()` |
| R3 | 同步编译预算 300 KB，Quantum 的 IR 是 **1.36 MB**（5.7×）→ 首次必 TCC，warm 完不自动重挂 | `LLVM_INLINE_LIMIT`、`warmInBackground` |
| R4 | `warmCache` **谎报成功**：emit 失败时文件已删，函数只看句柄非 0 就返回 true | `llvmbridge.cpp` warmCache |

R4 是「怎么切都是 TCC」的直接原因：日志写 `llvm warm ok`，`hasCached` 却永远 false，
于是每次切回都重新 warm 一次、又回退 TCC，形成闭环且零提示。

### 1. 改动

| 模块 | 改动 |
|---|---|
| `ScriptManager` | `LLVM_INLINE_LIMIT` 300 KB → **4 MB**；新增 `backendLabel/statusLine/lastRun/lastIrKb/lastStats/clearObjectCache`；`pollSwitch` 之外在编译完成时落盘 `sb_backend/sb_ms/sb_ir_kb/sb_at`，进程重启后显示「上次：LLVM JIT · 3 分钟前」 |
| `ScriptManager` | `warmInBackground` 烘好 `.o` 后**自动重挂一次**（gen 未变 + 同 IR 只试一次），把 >4 MB 的脚本从 TCC 自动换成 LLVM |
| `MainActivity` | 状态行改读真实后端；导入档位文案改为「设备内编译（推荐）· 优先 LLVM JIT · 5–10 秒」；导入回调补 `refreshScriptEmpty + syncScriptLabel + refreshScriptDetail`；长按新增**「重新编译（LLVM）」**（清 `.o` → 重编 → 报实际后端）；无 DUMP 时状态行追加「缺少 DUMP（原声未静音）」，点击进设置页授权 |
| `ScriptStore` | `CACHE_HDR` → `//x176-src2:`（转译器版本位，旧产物一次性重转）；`rebuild()` 改走 `saveC()`，修掉「编辑器保存后丢指纹、每次重转」 |
| `llvmbridge.cpp` | `warmCache` 以**产物文件是否存在**为准，emit 失败返回 false 并删残留 |
| `DevChannel` | 新增 `script.status`、`script.recache`（与长按重编同一条代码路径，带 coldMs 计时） |
| `Llvm.java` | 更正过期注释（r63 起 release 默认带 `libLLVM.so`） |

### 2. 真机证据（Android 12 / PFVM10 / 端口 43783）

| # | 场景 | 结果 |
|---|---|---|
| 1 | UI 状态行（导入 Quantum 后） | `已就绪 · LLVM JIT · 199 ms · IR 1330 KB · 缓存命中` |
| 2 | 清缓存后冷编译 | `7864 ms`（parse 71 + passes 2522 + codegen 5142），无 OOM |
| 3 | 引擎运行中 | `engine.active=true`、`script.state=running`、`mounted=1`、`backend=LLVM JIT` |
| 4 | 静音链路 | `muted=1 wanted=1 ducked=false backend=binder-audio`，`ps` 无 shizuku |
| 5 | 撤销 DUMP | 状态行出现「缺少 DUMP（原声未静音）」，点击可进授权页 |
| 6 | 静态验收 | `x176_verify.py --skip-native` → **PASS 107 / FAIL 0 / WARN 0** |

### 3. 已知限制

- 冷编译 7.86 s 超过 dev 通道 5 s 响应窗口（`ui.act` 会报 UI_TIMEOUT），但不影响 UI：编译在
  `x176-script-build` 线程，音频线程继续跑旧链，块边界才换。
- `>4 MB` 的「warm 后自动重挂」路径本轮未造出样本，只做了代码级保证（有 gen/去重护栏）。
- 手动「重新编译（LLVM）」的 UI 入口本轮只验证了同路径的 `script.recache`，未在真机上长按点击。

### 4. 产物

| 包 | 字节数 | 时间 |
|---|---|---|
| `x176-x1.0.00r68.apk` | 56,534,520（53.9 MB） | 2026-11-21 16:34 |
| `x176-dev-x1.0.00.apk` | 56,718,840（54.1 MB） | 2026-11-21 16:33 |

构建：`build_m2.ps1 -Rev 68` 与 `-Dev -Rev 68`，均 exit 0。

---

## x1.0.00r67 — 2026-11-21（运行期彻底去掉 Shizuku：一次性 DUMP + 裸 binder 会话枚举）

### 0. 问题与根因

熄屏后 Shizuku 停止 → `AudioSessions.started()` 每次轮询都要起一个
`sh -c "dumpsys audio | grep ..."` → 枚举失败 → `SessionMuter` 熔断
（`everMuted=false` 时 `ducked=true`）→ 输出让路，用户听到的是未经处理的原声。

RJDSP 之所以不受影响，不是因为它会保活，而是因为它**首次授权时把两条状态写进了系统库**：
`pm grant <pkg> android.permission.DUMP` 与 `appops set <pkg> PROJECT_MEDIA allow`。
之后它用裸 binder 读 `audio` 的 dump，运行期再也不碰 Shizuku。

### 1. 方案：同构 + 三处硬化

| 环节 | 实现 |
|---|---|
| 取服务句柄 | `NativeBinder.getService()`：JNI 调 `android.os.ServiceManager.getService`，不经过 hiddenapi 校验，不引入第三方豁免库 |
| 读 dump | `DumpPipe`：`transact(0x5f444d50, data, reply, FLAG_ONEWAY)` + `O_NONBLOCK` 轮询 + 400ms 硬超时 + 512KB 上限 |
| 解析 | `SessionParser`：按「配置行 + 后续 3 行」聚合，兼容 `sessionId:` / `session:` / `Session ID:` 与 `started|playing|active` |
| 回退 | `SessionSource`：`binder-audio` → `binder-media.audio_policy` → `shizuku` → `none`；失败即 `duck`，绝不静默双声 |
| 生命周期 | `START_STICKY` + `engine.desired` + 177「点一下」通知（token 是 binder，跨进程死不可重投） |
| FGS | 补 `FOREGROUND_SERVICE_MEDIA_PLAYBACK`；类型被拒时回退 `mediaPlayback`，不再崩溃 |
| 收尾 | `releaseAll` 先 `unregisterCallback` 再 `projection.stop()`，避免 onStop 自噬；`reopenRecord` 按 SUBMIX/投屏分支重开 |

### 2. 真机验证（PFVM10 / Android 12 / 端口 43373）

| # | 项 | 结果 |
|---|---|---|
| 1 | `auth.status` | `dump=True projectMedia=True ready=True backend=binder-audio` |
| 2 | `session.probe`（Shizuku 未运行） | `count=1 elapsedMs=31 stats=audio bytes=45477 ms=28 configs=11 parsed=1` |
| 3 | `mute.status` | `muted=1 wanted=1 ducked=false everMuted=true attachFail=0 noControl=0 polls=13` |
| 4 | `ps -A` | 只有 `com.x176.engine`，**没有 shizuku** |
| 5 | 前台服务 | `isForeground=true foregroundId=176` |
| 6 | **熄屏 49 分钟** | PID 仍为 31068；`state.json` mtime = 当前时间；`polls` 13 → **998**；`muted=1/wanted=1` 未掉 |
| 7 | release r67 冒烟 | `ACTION_RESUME` 无触摸自动起链；`isForeground=true`；界面输入 **-3 dB** / 输出 **-6 dB** / 版本 `1.0.00R67` |
| 8 | 进程崩溃恢复 | `am crash` 后服务被系统重建，通知 `id=177` 标题「X176 需要你点一下」/ 正文「投屏授权已失效，点击恢复处理」；再次 `ACTION_RESUME` 后 `isForeground=true`、pid 18470 |

结论：**Shizuku 完全不运行时，会话枚举、原声静音、处理输出全部正常；熄屏 49 分钟服务未死、静音未掉。** 这是本轮的核心验收。

> 注：ColorOS 的 `dumpsys audio` 里 `muted player piids` 为空是正常的——它统计的是 AudioService 的
> 音量策略静音，不是 `DynamicsProcessing` 效果。静音是否生效以 `mute.status` 的 `muted/everMuted` 为准。

### 3. 本轮踩到的两个真机事实

- `sessionId:0` 是系统提示音（SoundPool/Notification）的正常形态，不是格式失配。
  首版把它记成 mismatch，会误触发降级；已改为「有字段但为 0 → 静默跳过」。
- **无线 adb 在熄屏后必然断开**：锁屏 2 秒后 `adb connect` 返回 `Connection refused`，
  mDNS 也发现不到。熄屏存活测试只能靠设备端 `debug/state.json` 的 mtime（每 250ms 原子替换）
  或 USB 连接，不能靠远程 adb 盯着。

### 4. 限制（写进产品事实，不是缺陷）

- 手机重启后需要点一次「需要你点一下」通知（未申请 `SYSTEM_ALERT_WINDOW`）。
- `DUMP` 是实质性权限：只用于读播放会话，不读音频内容、不上传；设置页已明示。
- 熄屏测试的观测通道本身会断：锁屏 2 秒后无线 adb `Connection refused`、mDNS 消失。
  这与 App 无关；本次改用设备端 `debug/state.json` 的 mtime（250ms 心跳）+ `mute.status.polls` 取证，
  结论是服务在熄屏 49 分钟内持续存活。

### 5. 产物

| 包 | 字节数 | 时间 |
|---|---|---|
| `x176-x1.0.00r67.apk` | 56,530,424（53.9 MB） | 2026-11-21 14:35 |
| `x176-dev-x1.0.00.apk` | 56,710,648（54.1 MB） | 2026-11-21 14:34 |

构建：`build_m2.ps1 -Rev 67`（release 默认带 LLVM）与 `-Dev -Rev 67`，均 exit 0。
本地验收：`x176_verify.py --skip-native` → **PASS 107 / FAIL 0 / WARN 0**（native 与安全扫描本轮 skip）。

---

## x1.0.00r63 — 2026-11-21（release 默认带 LLVM；构建脚本被误删后重建并逐位校验）

### 0. 决策依据：先量代价，再定带不带

把 LLVM 打进 release 做了一版候选包（53.8 MB）先量数，三个选项摆出来：

| 方案 | 体积 | 取舍 |
|---|---|---|
| A 不带 | 2.33 MB | 用户脚本全走 TCC，LLVM 只在 dev 里验证 |
| B 带 | 53.8 MB | 用户脚本快 2–3×，一次性下载成本 |
| C 按需下载 | 2.33 MB + 50 MB | 装完还要等一次下载，离线用户更糟 |

候选包实测：冷启动到首次 LLVM 调用 **603 / 627 ms**（热态两次），首次安装后首启约 4.2 s
（dex/oat 预热，一次性），logcat `x176llvm: cache: hit 93ms` 确认 release 里确实走 LLVM。

**结论：选 B。** 一次性体积换常驻的 2–3× 提速；C 把等待挪到用户第一次用，体验更差。

### 1. release 从此带 LLVM

上一轮定下的体积策略在这里落地：**release 默认打包自建最小化的 libLLVM（49 MB）**，
版本名不加任何后缀（`1.0.00r63`），需要瘦包时用 `-NoLlvm`（约 2.3 MB）。

| 包 | 字节数 | 说明 |
|---|---|---|
| `x176-x1.0.00r63.apk` | 56,509,944（53.9 MB） | core 0.4 + tcc 0.5 + llvm 桥 1.0 + libLLVM 49.1 + libc++ 1.4 |
| `x176-dev-x1.0.00.apk` | 56,694,264（54.1 MB） | 同上 + dev 通道 + 三份 bench 目标文件 |

`x176_verify.py` 的版本比对原本只去掉 `-dev` 后缀，现在同时去掉 `-llvm`：
变体后缀不代表版本差异，verCode 必须一致（10063 = 10063）。

### 2. 事故与恢复：`build_m2.ps1` 被截断为 0 字节

我在一次批量替换里写错了一行（`open(p,'w').write(None)`：`open(w)` 先把文件清空，
`write(None)` 再抛异常），而项目无 VCS、无备份、卷影副本也没开——脚本当场归零。

恢复方式：按**现成产物反推**，再用**行为验证**确认等价：

1. `llvm-readelf -d` 读每个 `.so` 的 `NEEDED`（core 只依赖 libm/dl/c → 无 libc++ → `-static-libstdc++`）
2. `llvm-nm` 看导出符号，确认 bench 目标文件是链进 `libx176tcc.so`（`bs0_start` / `x176_bench_count`）
3. 从 `build_bench.ps1`、`tcc/build_tcc.ps1` 取编译参数模板
4. 用 `dlopen` 同时加载「线上包里的 core」与「新编的 core」，跑 8192 帧同一输入逐位比对

这一步抓到两个不写进脚本就必错的参数：

| 参数 | 不写的后果 |
|---|---|
| `-ffp-contract=off`（core 编译） | 输出末位不同：3775/16384 个样本差 1 ULP（2.8e-17） |
| `-DCONFIG_TCC_PREDEFS=1`（libtcc 编译） | 运行时 `include file 'tccdefs.h' not found`，TCC 路径整个不可用 |

补上这两条后：`eqcore` 输出 **diff=0/16384、A/B 哈希相同**，TCC 路径也恢复正常。
脚本里已写明「如果 .so 与线上包不逐位一致就是参数没对齐」这条自检标准，并留了 `tools/bench/llvm/eqcore.c`。

另外两处踩坑也修了：
- `Remove-Item -Recurse` 会被安全策略当成批量删除拦掉 → 改用 `[System.IO.Directory]::Delete`
- 原生命令的 stderr（javac/d8/apksigner 都会打提示）在 `ErrorActionPreference=Stop` 下会被当致命错误 → `Run` 内部统一并流后只看退出码

### 3. 真机验证（设备 43373）

| 项 | 结果 |
|---|---|
| `backend.llvm` selfTest | `OK f(2)=7.000` |
| 三脚本隔离对比 | CoolK **5.83×** / KKE **4.78×** / Quantum **5.04×**，`diffSamples=0` |
| 三脚本生产路径 | KKE **3.37×** / Quantum **3.50×**（CoolK 1.24×，本轮机器热漂移，非同口径） |
| `fuzz.diff` | 400 条 × 2 组种子，**0 失败** |
| release r63 冒烟 | 版本 `1.0.00r63`，libLLVM 命中对象缓存 37 ms，无崩溃 |

`x176_verify.py --skip-native`：**PASS 107 / FAIL 0 / WARN 0**，baseline 已按新体积更新
（apk_bytes 56,509,944、c_lines 8559）。
## x1.0.00r62 — 2026-11-21（自建最小化 libLLVM：127 MB → 49 MB，冷启动快 4.4×）

清单第 2 项完成。Termux 的通用 libLLVM 只有 AArch64 一个后端用得上，其余全是行李。

**做了什么**

- 用 NDK r27c 交叉编译 LLVM 21.1.8，只留 AArch64：
  `-DLLVM_TARGETS_TO_BUILD=AArch64 -DLLVM_BUILD_LLVM_DYLIB=ON`，
  关掉 ZLIB / ZSTD / LIBXML2 / TERMINFO / LIBEDIT / BINDINGS，`MinSizeRel`，`llvm-strip --strip-all`
- 运行时依赖从 6 个降到 **1 个**（只剩 libc++_shared），5 个 `.so` 从包里移除
- dev APK：**135 MB → 53.9 MB**；release 不变（2.33 MB，不含 LLVM）

**真机验证（设备 46855 端口回线后）**

| 项 | 结果 |
|---|---|
| `backend.llvm` selfTest | `OK f(2)=7.000`，40 ms |
| 冷启动到首次 LLVM 调用 | **1251 ms**（原 127 MB 库 5537 ms，**4.4×**） |
| 对象缓存命中 | 22 ms 加载 528 KB 的 Quantum `.o`（旧库烘的缓存对新库仍有效） |
| `fuzz.diff` | 600 条 × 3 组种子，**0 失败** |
| 三脚本隔离对比 | CoolK 4.95× / KKE 4.90× / Quantum 4.79×，`diffSamples=0` |
| 三脚本生产路径 | CoolK **3.0×**（690 vs 2075 ns）/ KKE 2.58× / Quantum 3.36×，`fault=0` |

**交叉编译踩的坑**（详见 `docs/COMPILER_BACKEND_AUDIT.md` §13.3）

1. `llvm-21.1.8.src.tar.xz` 缺 monorepo 的 `cmake/Modules`（LLVMVersion / FindPrefixFromConfig /
   ExtendPath / CMakePolicy）和 `third-party/siphash`，都要单独从 raw.githubusercontent 补
2. 交叉编译必须在主机跑 TableGen：从 Windows 官方 tarball 流式取出 `llvm-tblgen.exe`
3. 用 shell 管道式重定向跑 ninja 会把 stdout 堵死（clang CPU 停在个位数），要直接重定向到文件

**产物**

| 文件 | 字节数 | sha256（前 24） |
|---|---|---|
| `android/out/x176-x1.0.00r62.apk` | 2,438,428 | `96556d7c72ea7bdb766f1e36…` |
| `android/out/x176-dev-x1.0.00.apk` | 56,550,904（53.9 MB） | `ac6eb6d0c01f0d5768b1191d…` |

真机确认点：① `backend.llvm` selfTest = `OK f(2)=7.000`；② 三脚本 `diffSamples=0` 且 `fault=0`；
③ `fuzz.diff` 600 条 0 失败；④ 冷启动首次 LLVM 调用 1251 ms（约 4.4× 提升）。

## x1.0.00r61 — 2026-11-21（对象缓存 / 编译预算 / 差分模糊测试：抓到一个真 bug）

清单四项，三项完成并验证，一项卡在网络。

### 1. 对象缓存 ✅

`LLVMTargetMachineEmitToFile` 把 O2 后的 `.o` 落盘，二次加载走 `LLVMOrcLLJITAddObjectFile`
直接进 ObjectLayer，跳过 parse/passes/codegen。缓存名含 LLVM 版本与 IR 的 FNV-1a，自动失效。

| 脚本 | 首次编译 | 命中缓存 | 提升 |
|---|---|---|---|
| CoolK | 130 ms | **20–22 ms** | 6× |
| KKE | 247 ms | **29–38 ms** | 8× |
| Quantum | 4427 ms | **242 ms** | **18×** |

### 2. 编译预算 ✅

IR > 300 KB 且无缓存时：**本次用 TCC 秒起播，后台烘缓存**，下次切换自动走 LLVM。
实测 Quantum 首次 197 ms 起播（原本要等 4.4 s），后台 7 s 内烘好 528 KB 的 `.o`，
第二次切换 242 ms 进 LLVM（执行 1232 ns vs TCC 2621 ns）。

### 3. 差分模糊测试 ✅ —— 抓到一个真 bug

`fuzz.diff {iters, seed, frames}`：随机生成 EEL2 → TCC 与 LLVM 各编一次 → 同输入逐位比对。

**抓到的 bug**：IR 的 `_div` 常量选择写反 —— `a > 0` 时返回 NaN 而不是 +INF。

```llvm
; 错误版本：a>0 时 %lt=false，select 落到 NaN 分支
%i1 = select i1 %gt, double 0x7FF0..., double 0xFFF0...
%i2 = select i1 %lt, double %i1,     double 0x7FF8...   ; ← 这里把 +INF 换成 NaN
```

表现：14/120 随机脚本不一致、maxDiff = 1.0（满幅）。**verifier 完全拦不住** ——
IR 结构合法，是语义错。这正是当初建这个对拍工具的用途。

另一个是对拍工具自己的坑：`NaN != NaN` 恒真，会把"两边都是 NaN"误判成差异（改用位比较）。

**最终：1300+ 条随机脚本 × 多组种子，0 失败**（±0.0 与 NaN 载荷按数值等价处理）。

### 4. 最小化 libLLVM（~30 MB）⏳ 卡在网络

本机到 GitHub 被限速到 ~25 KB/s，源码 74 MB 下了一小时才 44 MB。
一键构建脚本已写好：`tools/bench/llvm/build_min_llvm.sh`
（只编 AArch64，关掉 zlib/zstd/libxml2/terminfo，产物预计 30 MB 级、依赖只剩 libc++）。
源码下完后可直接跑。

### 5. 顺手做的

- **启动后台预加载 libLLVM**：127 MB 的 dlopen 要 5 秒，挪到 App 启动的后台线程，
  不让用户第一次切脚本去等。
- 构建脚本加 `-BuildDir` 参数（`build-m2` 被外部进程占用时可以换目录）。

### 产物

| 包 | 大小 |
|---|---|
| `android/out/x176-x1.0.00r61.apk` | 2,438,428 B（release，不含 LLVM） |
| `android/out/x176-dev-x1.0.00.apk` | 141,895,507 B（dev，含 LLVM） |

```
x176_verify.py --skip-native   PASS 99  FAIL 0
fuzz.diff（1300+ 随机脚本）      0 失败
audio.tick（三脚本）             fault = 0，缓存命中后 20–242 ms 加载
```

---

## x1.0.00r55 — 2026-11-20（接进生产路径：用户脚本端到端快 2–3×）

### 改动

`ScriptManager` 整链选择后端（链保持同构）：

1. `mountSet` 先整链试 LLVM，任一脚本失败 → 整套回退 TCC；
2. `process()` / `fault()` 按 `chainLlvm` 分派到 `Llvm.processChainPcm` / `Tcc.processChain`；
3. 链切换沿用原有 `pollSwitch()`，旧链延迟 200 ms **按各自后端**释放；
4. `backend.pick {mode:auto|tcc}` 可强制回退（对照实验/排障）。

**没做热切换**：把 `@init` 状态与 mem 槽搬到另一个模块，要求两套代码生成器的全局布局逐字节一致，
风险大于收益。整链选择 + 缓存足够。

### 端到端实测（生产路径，含 JNI 与 PCM16 换算）

| 脚本 | TCC | LLVM | 加速 | 隔离测 |
|---|---|---|---|---|
| CoolK 1 标准版 | 2036 ns | **690 ns** | **3.0×** | 5.53× |
| KKE Hyper-Z3D | 6987 ns | **2354 ns** | **2.97×** | 4.70× |
| Quantum 6 Freedom 1.8.41 | 3238 ns | **1599 ns** | **2.03×** | 4.29× |

全部 `fault = 0`、`processed = blocks`。端到端低于隔离测，是 PCM16 转换 + JNI +
真实缓存干扰的固定成本 —— **这才是用户能感知到的数字**。

### 编译耗时

| 场景 | CoolK | KKE | Quantum |
|---|---|---|---|
| 热态 | 117–130 ms | 247 ms | 4427 ms |
| 冷启动首次（加载 127 MB 库） | **~5.5 s** | — | — |

### 采纳第三方审查

- ✅ alloca 全在 entry 块（已核对 14/14）
- ✅ 用 `LLVMGetHostCPUName/Features` 替掉 generic（实测本机 cortex-a76 +lse；
  **这三个脚本无可测量收益**，纯标量双精度用不上 NEON/LSE）
- ❌ 热切换 → 改为整链选择（理由见上）
- ⏳ 对象缓存 / 差分模糊测试 / 最小化 libLLVM（下一轮）

### 产物

| 包 | 大小 |
|---|---|
| `android/out/x176-x1.0.00r55.apk` | 2.4 MB（release，不含 LLVM） |
| `android/out/x176-dev-x1.0.00.apk` | 138,558 KB（dev，含 LLVM） |

```
x176_verify.py --skip-native   PASS 99  FAIL 0
audio.tick（三脚本 × 双后端）   全部 processed=blocks，fault=0
```

---

## x1.0.00r50 — 2026-11-20（LLVM 后端跑通真机：比 TCC 快 4.3–5.5×，逐位一致）

### 结果

同一脚本、同一输入、同一 `double[]` 入口，交替测量取中位：

| 脚本 | TCC | **LLVM JIT** | clang AOT | 加速比 | 位级 |
|---|---|---|---|---|---|
| CoolK 1 标准版 | 1784.7 ns | **322.8 ns** | 250 ns | **5.53×** | 0 差异 |
| KKE Hyper-Z3D | 6285.5 ns | **1336.8 ns** | 1092 ns | **4.70×** | 0 差异 |
| Quantum 6 Freedom 1.8.41 | 2421.8 ns | **564.4 ns** | 440 ns | **4.29×** | 0 差异 |

**LLVM JIT 与 clang AOT 只差 1.2–1.3×** —— "发 IR + `default<O2>`"确实拿到了 clang 级代码质量。

### 修掉的关键 bug：phi 前驱写错导致死循环

`loop()` 最初用 phi 做计数器，但循环体内出现 `?:` / `&&` 时，回边所在的块会变成新块，
phi 的前驱名就对不上。**JIT 默认不校验 IR**，于是安静地生成"回边读垃圾值"的代码 ——
运行时表现是 `process` 永不返回（114% CPU 空转）。

修法：
1. 循环计数、三元结果、`&&`/`||` 结果全部改用 **alloca**（对块结构免疫，O2 会提回 SSA）；
2. `Llvm.load()` 加 **`LLVMVerifyModule`** —— 这类错误以后会直接报错，不再变成死循环。

### 新的约束：编译耗时

| 脚本 | 合计 |
|---|---|
| CoolK（4.6 KB） | ~170 ms |
| KKE（13.9 KB） | ~230 ms |
| Quantum（242 KB） | **~4.4 s** |

TCC 是几十毫秒级。大脚本切换必须异步 + 进度提示。

### 工程细节

- libLLVM 的依赖名要改：Android 只解压 `lib/*.so`，`libz.so.1` / `libzstd.so.1` / `libxml2.so.16`
  **根本不会被安装**。改名为无版本名，并在 `.so` 里原地改写 `DT_NEEDED` 字符串（变短才好补）。
- `LLVMVerifyModule` 在 `llvm-c/Analysis.h`，别只 include `Core.h`。
- `Llvm.loadStats()` / `backend.llvm {stage:"ir"}` / logcat 标签 `x176llvm` 三件套，
  把"哪里卡住"从猜测变成测量。

### 产物

| 包 | 大小 | 说明 |
|---|---|---|
| `android/out/x176-x1.0.00r50.apk` | 2.4 MB | release，不含 LLVM，行为不变 |
| `android/out/x176-dev-x1.0.00.apk` | 138,554 KB | dev，含 libLLVM 后端 |

### 验收

```
x176_verify.py --skip-native   PASS 99  FAIL 0
backend.llvm（三个真实脚本）    全部 ok=true，diffSamples=0
```

---

## x1.0.00r43 — 2026-11-20（LLVM 后端落地：IR 发射器 + ORC JIT 桥 + 双包拆分）

### 做了什么

按「加重 Clang 比例」的要求，把用户脚本的编译后端从 TCC 迁向 LLVM。三块：

**1. `Eel2Cpp.translateLibIr()`（IR 发射器，新增约 640 行）**

复用同一棵 AST 与同一套语义（模糊相等 1e-5、`_div/_mod/_pow/_truth/_ix`），
只是目标从 C 换成 LLVM IR 文本。生成策略是「clang -O0 的形态」——
变量全用 alloca / 全局变量、循环用 phi —— 交给 `default<O2>` 做 mem2reg / SROA / GVN。

不接 clang 前端的原因：clang 的库再加 100 MB 级，而 IR 我们自己就能发。

**2. `llvmbridge.cpp`（JNI 桥）+ `Llvm.java`**

`LLVMParseIRInContext` → `LLVMRunPasses("default<O2>")` → ORC LLJIT → Lookup → 函数指针。
导出与 `Tcc` **完全相同的 ABI**（`x176_engine_start/process`），上层按句柄选后端。

**3. 构建：dev 才带 LLVM**

| 包 | 体积 | 内容 |
|---|---|---|
| release | **2,377 KB** | 只有 core + tcc，行为与 r42 一致 |
| dev | **136,606 KB** | 额外带 `libLLVM.so`(127 MB) + 6 个依赖 + `libx176llvm.so` |

依赖：libc++_shared / libffi / libxml2.16 / libz.so.1 / libzstd.1 / libiconv。

### 打通记录（都是真金白银的坑）

1. `llvm-c` 头文件不在 Termux 的 `llvm` 包里，得从 `llvm/llvm-project` 按 `llvmorg-21.1.8` 逐个取。
2. 两个「构建期生成」的文件必须手写：`llvm/Config/llvm-config.h` 和四个 `.def`。
   **宏名还各不相同**：`LLVM_TARGET` / `LLVM_ASM_PRINTER` / `LLVM_ASM_PARSER` / `LLVM_DISASSEMBLER`。
3. 初始化少一个 `LLVMInitializeAArch64AsmPrinter()` 就报
   **"Target does not support MC emission"** —— 错误信息完全没提 AsmPrinter。
4. IR 里必须用不透明指针 `ptr`（LLVM 17+ 已移除 `double*` 写法）。
5. `d8` 直接传所有 `.class` 会把 cmd 命令行撑爆（报「命令行太长」而不是编译错误）；
   改成先打 jar 再 dex。
6. `jar.exe` 在 JBR 里没有（JBR 是 JRE），用 .NET 的 `ZipFile.CreateFromDirectory` 代替。

### 验证状态（诚实）

| 项 | 状态 |
|---|---|
| IR 生成（覆盖用户函数 / loop / 三元 / 全部 10 个内置函数 / mem[] / 复合赋值） | ✅ 在真机 clang 上编成 arm64 目标文件 |
| IR 语义与 C 路径逐位一致 | ⏳ **待设备**（`/tmp/eq` 对比程序已编好，等设备上线跑） |
| LLVM ORC JIT 能在设备上执行 | ✅ 已单独验证过（`f(2.0)=7.000`） |
| 应用内 `Llvm.selfTest()` | ⏳ **待设备**（设备 21:47 起离线，10060 超时） |

### 产物

| 包 | 大小 | sha256 |
|---|---|---|
| `android/out/x176-x1.0.00r43.apk` | 2,434,332 B | `ad39425602ea77e668b85f455b2f58dc…` |
| `android/out/x176-dev-x1.0.00.apk` | 139,884,164 B | `8299341dada8b736df25097bfdd48dda…` |

### 验收

```
x176_verify.py --skip-native   PASS 99  FAIL 0  WARN 3  SKIP 4
```

（`WARN 3` 里含「libx176llvm.so 未打包」——release 不带 LLVM 属预期，
检查脚本已把该库标为可选后端。）

---

## x1.0.00r42 — 2026-11-15（转译器去掉冗余读回：C 小 21%，性能无变化）

### 改动

生成代码里每条赋值后面都跟着一条 `(void)(左值);` —— 把刚写进去的值又读一遍。
根因是 `Eel2Cpp` 的 `expr()` 在**发射赋值语句的同时**把左值字符串返回，
`stmt()` 又把它包成 `(void)(...)`。

现在赋值语句不再补这一层（赋值本身已有可观察副作用）。

内置 core 的生成结果：**10848 行 → 8560 行（-21%）**，`x176_core.c` 498.6 KB → 426.7 KB。

### 性能：零变化（诚实记录）

用 `backend.bench`（同一进程内交替跑两条路径）对比 r41：

| | r41 | r42 |
|---|---|---|
| tcc | 339.7 ms | 345.4 / 339.4 ms |
| clang | 62.0 ms | 63.0 / 61.8 ms |
| ratio | 5.45× | 5.48 / 5.50× |

clang 本来就把这些读当死代码删了，删源代码不改变机器码。

**⚠️ 测量方法教训**：第一版 A/B 是「先跑三轮新 C，再跑三轮旧 C」，
结果看起来 clang 快 14%、tcc 慢 10% —— 用交替测量重做后**两者都是零变化**。
那 14%/10% 是**热漂移**。手机上的顺序分组对比不可用于断言百分比。

### 保留理由

不是性能优化，是**产物变小**：生成代码 -21%，转译更快、`.c` 缓存更小、diff 更干净。
回归全绿，无行为变化。

### 产物

| 包 | 大小 | 版本 | sha256 |
|---|---|---|---|
| `android/out/x176-x1.0.00r42.apk` | 2,413,852 B | 1.0.00r42 | `7069AF181605E4618B59BB76AC96AA48B5AFF01034D412ECE682F5BF14416EEA` |
| `android/out/x176-dev-x1.0.00.apk` | 2,594,076 B | 1.0.00r42-dev | `50EB65EBD151881DCD0011E6B5D05BFA7BF91F7DB06628E1236E8B647AF7351E` |

### 验收

```
x176_verify.py --skip-native   PASS 99  FAIL 0  WARN 2  SKIP 4
coverage_check.py              PASS
backend.bench（内置 core）      diffSamples = 0（与 r41 逐位一致）
```

---

## x1.0.00r41 追加 — 2026-11-15（WDL aarch64 JIT 实测：比 TCC 快 1.7×，仍差 clang 3.7×）

### 做了什么

把 WDL 官方 EEL2（`main` 分支）完整链到 arm64 跑起来，做**三方同内核对比**：
同一段 DSP、同一设备、同一输入，clang -O3 / libtcc / WDL JIT 各跑一遍。

打通的关键（详见 `tools/bench/wdl-jit/README.md`）：

- 上游不签入 flex 生成的词法器 → 下载 `win_flex` 自己生成；`eel2.l:93` 有个上游笔误
  （`&yylval` 应为 `*yylval`），新版 flex 的 bison-bridge 下编不过
- `-DEEL_F_SIZE=8`、`-fsigned-char`（ARM64 Android 默认 char 无符号，触发 wdltypes.h 静态断言）
- `nseel-yylex.c` 是 unity build；`nseel-cfunc.c` 是 asm 的 C 回退要排除
- `@init` 必须用 `NSEEL_CODE_COMPILE_FLAG_COMMONFUNCS` 编译，否则用户函数对 `@sample` 不可见
- 宿主必须注册 `srate`，否则脚本系数全错（数值差从 9e-3 消到 2.8e-17）

### 实测（PFVM10 / Android 12 / 真实脚本 CoolK 1 标准版 / 50 万样本 × 3 轮取中位）

| 后端 | ns/样本 | 相对 clang |
|---|---|---|
| clang -O3（内置 DSP 走的就是这条） | **269** | 1.00 |
| WDL EEL2 aarch64 JIT | **993** | **3.7×** |
| libtcc 0.9.28（用户脚本现状） | **1710** | **6.4×** |

`tcc/clang = 6.4×` 与 App 内 `backend.bench` 的 6.6× 互相印证。
数值差异 `maxAbs = 2.776e-17`（浮点末位），无功能差异。

### 裁定（按事先定好的门槛，不是事后解释）

| 门槛（WDL/clang） | 结果 |
|---|---|
| ≥0.8 采用 WDL | ✗ |
| 0.5–0.8 权衡 | ✗ |
| **<0.5 才考虑 LLVM** | **✓ 实测 0.27** |

**原因**：EEL2 的"JIT"是逐操作调用桩的线程码生成，每个运算一次 `nseel_asm_*` 调用，
没有跨操作优化——它赢解释器，赢不了真正的优化器。

**决定**：保持 TCC 为默认后端不动。用户脚本 1710 ns/样本 ≈ 48 kHz 下 8.2% 单核，
不构成"不能用"。若将来要压，顺序是：①改 C 生成（零体积）→ ②再评估 LLVM。
**LLVM 的 APK 体积（2.5 MB → 数十 MB）是产品决策，需要先问。**

### 产物

无 APK 变更（本轮只加测量设施与文档）：
`docs/COMPILER_BACKEND_AUDIT.md`、`tools/bench/wdl-jit/`（基准源码 + 复现步骤）。

---

## x1.0.00r41 — 2026-11-15（编译后端对照实验：TCC 慢 5.4–6.6×，位级一致）

### 做了什么

给 dev 包加了一条 **`backend.bench`**：同一份 C，`libtcc`（运行时 JIT）与
`clang -O3 -ffp-contract=off`（构建期 AOT）各编一遍，同输入、同 ABI、同缓冲直接对拍，
每轮交换先后顺序、复位状态，最后逐样本比对位级一致性。

**公平性的前提**：两条路径编译的是**同一段 C 文本**，且导出同一 ABI
`x176_engine_start(double)` / `x176_engine_process(double*,double*,long long)`。

### 实测（PFVM10 / Android 12 / arm64）

| 负载 | C 体量 | tcc | clang | 加速比 | 位级 |
|---|---|---|---|---|---|
| 内置 core（Warm Body 全链） | 498 KB | 339.7 ms | 62.0 ms | **5.45×** | 一致 |
| CoolK 1 标准版 | 12 KB | 216.3 ms | 32.7 ms | **6.61×** | 一致 |
| KKE Hyper-Z3D | 31 KB | 842.8 ms | 143.1 ms | **5.89×** | 一致 |
| Quantum 6 Freedom 1.8.41 | 501 KB | 312.2 ms | 57.7 ms | **5.41×** | 一致 |

块大小 64 / 512 / 1024 帧三次复测，比值稳定在 5.45–5.48（内置），非噪声。

### 结论（详见 `docs/COMPILER_BACKEND_AUDIT.md`）

- TCC **缺优化器**，不是"编译慢"，是"跑得慢"——两者已严格分离。
- 差距来自**标量代码质量**（反汇编里 NEON 只占极小部分），所以**不必背 LLVM**也有可能追上。
- 下一步：接 **WDL 官方 aarch64 JIT**（约 1 MB）跑同一组对拍，门槛事先定好：
  ≥0.8 采用 WDL；<0.5 才考虑 LLVM 常驻。**在此之前不改生产执行路径。**

### 工程改动

| 文件 | 改动 |
|---|---|
| `app/native/tccbridge.cpp` | `benchNative()` / `benchScriptCount()`（弱符号，release 下自动为空）；`libx176tcc.so` 通过 DT_NEEDED 依赖 core |
| `Tcc.java` | 两个 native 声明 |
| `DevChannel.java` | `backend.bench` 命令（dev 专用） |
| `build_m2.ps1` | ① dev 打开 `--debug-mode`（`run-as` 可取设备脚本）；② dev 把 `bench/c/*.c` 用 clang 编成对照对象并链进 tcc 库；③ tcc 链接加 `-lx176core` |
| `bench/c/` | 三个真实用户脚本的 C（dev 专用，**release 不含**） |

### 踩到的两个构建脚本坑

1. `Run $exe @(args) + $arr` 在 PowerShell 里是**表达式相加**，不是参数拼接 —— 结果 tcc 库根本没生成，
   而 APK 仍"构建成功"（只是少了 562 KB）。已改为先合并数组再调用，并在检查清单里加"核对 `.so` 数量"。
2. 编辑时把 `Step "..."` 与 `if (...)` 粘成一行，整块 `if` 被当成字符串参数吞掉 —— 同样是静默少产物。

### 产物

| 包 | 大小 | 版本 | sha256 |
|---|---|---|---|
| `android/out/x176-x1.0.00r41.apk` | 2,413,852 B | 1.0.00r41 | `B278EEFF6392715817B89E4F76A05A65C692A9F221D1E6D8E223DCFB0CC92703` |
| `android/out/x176-dev-x1.0.00.apk` | 2,594,076 B | 1.0.00r41-dev | `8F8EA4D7DFF82D2FE802A00D5D1403119C0EC94A21F8E23294AF8B5F9EC4A242` |

### 验收

```
x176_verify.py --skip-native   PASS 99  FAIL 0  WARN 1  SKIP 4
coverage_check.py              PASS
真机 backend.bench             4 组负载全部 ok=True，diffSamples=0
release 包内 .so                libx176core.so + libx176tcc.so（无 bench 对象）
```

---

## x1.0.00r34 — 2026-11-15（合并收口：编辑器在新主题下闪退修复）

### r33 发生了什么

r33 是把「编辑器线（r21–r23）」与「新 UI 线（r23 夜色紫 → r24 → r27 → r32）」**直接编成一版**：
源码层面本来就合在一起（`showEditor` 仍由脚本行触发，`CodeView` 仍在布局里），编译一次即过。

**但真机一打开编辑器就崩**：

```
Resources$NotFoundException: Drawable x_editor_bg
  Can't find ColorStateList from drawable resource ID #0x7f060032
    at GradientDrawable.updateGradientDrawableSolid
    at View.<init> → CodeView.<init>(CodeView.java:109)
    → MainActivity.showEditor(1130)
```

原因：r23 我给正文加的 `x_editor_bg.xml` 里写了 `<solid android:color="?attr/x_card_bg"/>`。
**新主题把 `x_card_bg` 改成了 drawable 引用**（`@drawable/x_card_glass` / `x_card_book` / `x_card_paper`），
`GradientDrawable` 试图把它当 ColorStateList 解析 → 抛异常。编译期 aapt2 不报错，只有运行时炸。

### 修复

- 删除 `x_editor_bg.xml`，正文不再挂自定义背景（弹窗本身已有 `?attr/x_sheet_bg`）
- 布局里留一条注释说明原因，避免以后有人再挂上去
- `CodeView` 内部用 `Themes.color(...)` 读的 `x_text / x_card_edge / x_accent` 都是 `format="color"`，不受影响

### 真机验证（PFVM10 / Android 12 · adb over TCP）

```
打开路径：脚本库 → 全部脚本与操作 → 长按「Quantum 6 Freedom 1.8.41」→ 编辑 EEL2 源码
结果：正常打开，无崩溃；正文从顶部开始、无空白带；
      底部「行 1/4495 · 列 1」+ 取消 / 保存并编译；行号 1–42 可见
```

### 版本号说明

CHANGELOG 里有两处 `x1.0.00r23`（编辑器线与新 UI 线各自编号撞车）。
不追溯改历史，但从本版起统一按单一序列继续：**r33 → r34**。

### 产物

| 包 | 大小 | verCode / 版本 | sha256 |
|---|---|---|---|
| `android/out/x176-x1.0.00r34.apk` | 2,675,996 B（2026-11-15 13:23:42） | 10034 / 1.0.00r34 | `9A452AC2A4AEE60D56FDC42145513C8859CC4249E1175081BEE720F8551C3A69` |
| `android/out/x176-dev-x1.0.00.apk` | 2,745,628 B（2026-11-15 13:20:52） | 10034 / 1.0.00r34-dev | `9F6B0F086B56245457F24DAD6318655DCC85AF3BEB7A7EB6F500D155848D3BC` |

r33 的两个包已删除（会崩，避免误装）。

### 验收

```
x176_verify.py --skip-native   PASS 99  FAIL 0  WARN 1  SKIP 4
coverage_check.py              PASS
check_modules.py               卡 1 / 覆盖 7% / 断链 0
真机                           r34 已安装，编辑器可正常打开
```

---

## x1.0.00r32 — 2026-11-15（真机闪退修复 + 首屏排版/配色收口）

### 反馈
真机（adb over TCP `100.111.220.17:35451`）一启动就闪退；装上新 UI 后首屏还出现：点火卡状态文字整段消失、
chips 行一层白雾、电平读数常亮告警色。

### 根因
1. **闪退**：`TuningCurveView` 是包私有 `final class`，且只有 `(Context)` 构造器；XML 里用
   `<com.x176.engine.TuningCurveView>` 反射找 `(Context, AttributeSet)` → `NoSuchMethodException` → FATAL。
2. **状态文字 0 宽**：`hold_ring` 用 `match_parent` 放在 `wrap_content` 的 FrameLayout 里，
   `View.onMeasure` 在 `AT_MOST` 下返回 `specSize`，把父容器撑到整行宽（实测 624px），
   同行 `tv_hero_status` 被压成 `658,29-658,66`（0 宽）。
3. **白雾**：`chip_scroll` 的 `foreground=@drawable/x_chip_fade` 是两个整层渐变叠加，
   透明度复利后几乎不透明的 `x_bg` 盖住了整条 chip 行（实测 y≈905–950 全宽偏亮）。
4. **读数常红**：`X.Text.Value` 的 `textColor=x_accent_2`，`-120 dB` 也按强调色渲染。

### 改动
| 文件 | 改动 |
|---|---|
| `src/com/x176/engine/TuningCurveView.java` | 类与构造器改 `public`，补 `(Context, AttributeSet)` |
| `src/com/x176/engine/HoldRingView.java` | 圆环改**胶囊轮廓**描边（`Path` + `PathMeasure` 取片段画进度），跟随按钮宽高，缩放围绕中心 |
| `src/com/x176/engine/MainActivity.java` | 新增 `fitHoldRing()`（按 `btn_toggle` 实测宽高 +4dp×2 设环尺寸）、`setHeroStatus()`（按 ` · ` 拆状态名/副行）；`applyFpsState` 空文案兜底 `— fps`；电平读数常态 `x_text`、`> -6 dB` 才转 `x_accent_text` |
| `res/layout/activity_main.xml` | 点火卡首行改「圆点 + 状态名 + 副行」两行块；`hold_ring` 改 1dp 占位 + `center` + `clipChildren=false`；`tv_hero_pill` 加 `singleLine`/`ellipsize`/`maxWidth=118dp`；去掉 `chip_scroll` 的 `x_chip_fade` 前景；`tv_in_db`/`tv_out_db` 显式 `?attr/x_text` |
| `res/drawable/x_chip_fade.xml` | 删除（无引用） |
| `res/values/strings.xml` | `engine_idle` → `未启用 · 直通`；`crash_found` → `上次异常`（原 `上次启动异常 · 已记录` 会把版本胶囊撑宽、挤掉状态名） |

### 证据
```
adb connect 100.111.220.17:35451          已连接（真机 720×1600）
logcat（r27）                              FATAL NoSuchMethodException: TuningCurveView.<init>[Context, AttributeSet]
build_m2.ps1 -Rev 32                       exit 0 · java 43 · libx176core.so 409 KB
  release                                  x176-x1.0.00r32.apk · 2,676,070 B · 12:42:56
  dev                                      x176-dev-x1.0.00.apk · 2,745,702 B
sha256                                     AD8A81F1…27F0CE9B
coverage_check.py                          PASS（57 ids / 8 views / 21 prefs）
x176_verify.py --skip-native               PASS 99  FAIL 0  WARN 1  SKIP 4（1.793e6 → 2.676e6 体积 WARN 为历史遗留）
logcat -b crash（r32 启动后）              无 FATAL
```

### 真机确认点（截图）
- 纸页主页：`Claw/final-paper.png` —— 状态两行（未启用 / 直通）+ 版本胶囊 + fps 胶囊有内容，chips 白雾消失，`-120 dB` 转墨色。
- 纸页调参页：`Claw/final-tune-paper.png` —— 曲线卡（35 参数 · 4 节点）、参数快照列表、导航选中态正常。
- 三页切换 + 四套主题切换：书页 → 暮光紫 → 纸页，均即时换色、无重启、无 FATAL；紫色为悬浮胶囊导航，纸/书为贴底平导航。

### 未覆盖
- 长按蓄力进入增益微调的真机手势未逐帧录屏验证（环已贴合按钮轮廓，逻辑沿用 r24）。
- 横屏仍为底部导航 + 居中阅读列，未做 `.screen.land` 侧栏。

---

## x1.0.00r27 — 2026-11-15（新 UI 落地：三页骨架 + 纸质/紫色导航分支 + 切换真正可见）

### 反馈

`x176-v6-paper.html` / `x176-v6-violet.html` 两套定稿演示已经通过，但 App 里还是老的单页长滚：
没有底部导航、没有章节头、调参与脚本挤在同一页；切主题只剩颜色变化，看不出是两套设计。
要求把新 UI 和「切换」真正落地，并允许顺带加动效、修 bug。

### 改动

| 面 | 之前 | 现在 |
|---|---|---|
| 结构 | 单页长滚（页头 → 引擎 → 电平 → 调参 → 诊断 → 操作） | **三页**：主页（引擎 / 电平 / 调音 / 会话）、调参（曲线 / 参数快照）、脚本库（脚本 / 操作） |
| 导航 | 无 | 底部 3 项：`nav_home` / `nav_tune` / `nav_lib`，选中态落 `prefs.tab`，重建后恢复 |
| 章节 | 卡片直排 | 章节头 = 图标 + 中文 + 英文小字 + 渐隐细线 + 右侧元信息（对应 v6 `sec-head`） |
| 引擎卡 | 状态 + 大按钮 + EQ + 链 | **点火卡**：48dp 电源键（保留长按微调 / 点火环）+ 状态 + 版本胶囊 + EQ + 链 + 落款（48 kHz · 缓冲 · 挂载数） |
| 纸质导航 | — | 贴底实色纸面 + 1dp 发丝线 + 顶部 2dp 墨线标记（无圆角、无浮起） |
| 紫色导航 | — | 悬浮胶囊玻璃条（左右 14dp / 底 10dp）+ 选中淡紫玻璃片 + 18dp 投影 |
| 调参页 | 无独立页 | 曲线卡（`TuningCurveView` 读当前脚本 `EelParams.bands`）+ 脚本名 / 参数·节点数 +「打开参数面板」+ **参数快照**（`param_list`：逐行名称 + 当前值，点行直接进面板） |
| 调音卡 | 全局三条滑块埋在长页中段 | 按 v6 回到主页「调音 Global」段（增益 / 延时 / 混合 + 静音原声），位置在电平与会话之间 |
| 脚本库 | 脚本行 + 2×2 操作挤在长页 | 独立页：脚本行（可展开）+「全部脚本」入口 + 2×4 操作网格 + 计数副标题 |

### 动效

- **切页**：内容 12dp 上浮 + 232ms 淡入；再点当前页回到顶部。
- **导航**：纸质墨线 0.2→1 弹性入场；紫色玻璃片随选中切换；图标 `Motion.pop` + 标签 0.35→1 淡入。
- **曲线**：进调参页 80ms 延迟 + 340ms 淡入。
- **毛玻璃**：三页各自挂滚动监听，只在当前页上报进度，避免互相打架。
- 导航项统一 `Motion.pressable`（缩放 + 轻触反馈）。

### 修掉的 bug

- `activity_main.xml` 里 **`card_tune` 重复**（章节行与卡片同 id）：`findViewById` 恒取到章节行，
  禅模式藏的是一行文字而不是参数卡。章节行改为无 id，`card_tune` 只留卡片。
- 禅模式 `ZEN_CARDS` 仍指向已搬走的 `row_script` / `card_tune` / `card_actions`，等于空转；
  改为 `chip_scroll` / `card_level` / `card_diag` / `nav_bar`（禅模式真正只剩引擎卡）。
- `activity_settings.xml` 三处 `@color/x_chip_text` **在 `values/` 里并不存在**（此前靠增量构建缓存
  侥幸通过）；改成 `?attr/x_text_2`，并把 `MainActivity.makeChip` 的选中色改成代码构造
  `ColorStateList`（选中 = `x_accent_text`）。
- 底部 inset 原先只垫在 `scroll` 上；改为导航栏自己吃 inset（高度 = 62dp + 手势条），
  三页共用，横屏不再出现内容被手势条压住。

### 证据

```
coverage_check.py                  PASS（57 ids / 8 views / 20 prefs）
build_m2.ps1 -Rev 27               exit 0 · java 44 · libx176core.so 409 KB
  APK                              x176-x1.0.00r27.apk · 2,676,070 B · 1.0.00r27(10027)
x176_verify.py --skip-native       PASS 99  FAIL 0  WARN 1（APK 体积超阈值，历史遗留）  SKIP 4
sha256：release 1090A623…9C168A6
```

### 未覆盖

- 真机：当前无设备连接，三页布局与两套导航分支的**实际渲染**没有截帧证据；只证明了
  资源解析（aapt2 link 通过）、id 装配（147 个 `R.id` 全部可解析）与门禁全绿。
- 脚本库「多脚本卡片列表」仍复用已有选择面板（`showScriptPicker`），没有把演示里的
  长列表逐条重画成静态卡片；挂载语义不变。

---

## x1.0.00r24 — 2026-11-15（字体收口：纸质全 Lora、紫色全 Google Sans，删掉第二字族）

### 反馈

两套纸面主题、两套紫色主题的字体覆盖不全：标题是一种字、正文是一种、读数/小字又是第三种
（纸质 = Cormorant + 思源宋体 + IBM Plex Mono + 龙藏；紫色 = Inter + IBM Plex Mono）。
演示里定稿的是「每套主题只有一个字族」，所以要按演示把字体铺满，不留第二族。

### 改动

| 面 | 之前 | 现在 |
|---|---|---|
| 纸质（书页 / 纸页） | Cormorant 标题 + Noto Serif SC 正文 + IBM Plex Mono 读数 + 龙藏题记 | **Lora 400/600/700**，中文（思源宋体 400/600/700）**并入同一个 TTF** |
| 紫色（夜色 / 暮光） | Inter 400/500/600/700 + IBM Plex Mono 读数 | **Google Sans 400/500/600/700**，中文走系统黑体回退 |

- **纸质单字族**：`make_app_fonts.py` 重写为统一生成器——下载 Lora（西文子集）与
  Noto Serif SC（按 App 可见中文子集），把 CJK 的字形 / 度量 / cmap 手工并进 Lora，
  产出 `lora_paper_regular / semibold / bold.ttf`（各约 269 KB，cmap 920，中文缺失 0）。
  `X176.Book` / `X176.Paper` 的 `android:fontFamily` → `@font/lora_paper`。
- **紫色单字族**：`google_sans_regular / medium / semibold / bold.ttf`（Google Fonts
  的 Google Sans，西文子集，各约 59 KB），`X176.Night` / `X176.Twilight` → `@font/google_sans`。
- **`Themes` 六个取字口全部指向当前主题唯一字族**：`display` / `cjkDisplay` / `serif` /
  `serifStrong` / `mono` / `script`。
- **样式层**：`X.Text.Value` / `X.Text.Mono` 去掉 `@font/ibm_plex_mono`，改成继承主题字族 +
  `android:fontFeatureSettings="tnum"`（读数等宽，数字跳动不抖）。
- **自绘文本**：`AxisView` 的 dB 刻度、`TuningCurveView` 的坐标文字、设置页诊断框原先是
  系统默认字（换主题也不变），现在都走主题字族。
- **弹层分支**：`ParamSheet` 里 `Typeface.DEFAULT_BOLD` / `MONOSPACE` 的三处降级分支删除，
  统一取主题字族。
- **退役并删除**：`cormorant_garamond_semibold`、`zcool_xiaowei_regular`、`long_cang_regular`、
  `ibm_plex_mono_*`、`inter_*`、`noto_serif_sc_*` 共 13 个文件与 3 个 font-family XML；
  `make_inter_fonts.py` 删除（能力已并入 `make_app_fonts.py`）。

### 客观边界（为什么不能说「100% 覆盖所有文字」）

1. **Lora 与 Google Sans 都没有中文字形**。Android 没有 CSS 那样逐字指定回退链的能力，
   所以纸质把思源宋体的字形直接并进了 Lora（这就是"同一个文件"的意义，中文也是 Lora 字族的
   一部分）；紫色按设计稿约定中文回退系统黑体，这部分不是 Google Sans。
2. **子集口径**：中文只打包"资源字符串 + Java 字面量"里出现过的 639 个字（缺字 0）。
   用户自己产生的文本——脚本名、预设名、EEL 代码、输入框里的生僻字——不在子集内，会回落到
   系统字体。要彻底消除这一条，只能把整套思源宋体（约 8 MB）塞进 APK，与当前体积取舍不符。
3. **唯一保留系统等宽字的地方是 `CodeView`**（脚本编辑器）。代码缩进/列号对齐靠等宽，
   换成 Lora 会错位；它不是"第二字族"，是功能约束。

### 产物

| 包 | 大小 | verCode / 版本 | sha256 |
|---|---|---|---|
| `android/out/x176-x1.0.00r24.apk` | 2,654,998 B（2026-11-15 11:44:54） | 10024 / 1.0.00r24 | `AFD69B6F706E956ECE37E83F993918E4613B96B1BFF6C0CC4309418E26466FDC` |

比 r23 小 176,506 B：删掉的旧字库（≈1.33 MB）多于新增的两套单字族（≈1.15 MB）。

### 验收

```
build_m2.ps1 -Rev 24                    exit 0 · java 43 · libx176core.so 409 KB
build_m2.ps1 -Dev -Rev 24               exit 0 · x176-dev-x1.0.00.apk 2,724,630 B
APK 内 res/font                         仅 9 个文件（2 个 font-family XML + 7 个 TTF），无旧字库残留
make_app_fonts.py                       lora_paper_* cmap 920 / 中文缺失 0；lora 竖直度量 1006/-274 覆盖 CJK bbox -89..852
coverage_check.py                       PASS（52 ids / 8 views / 20 prefs）
x176_verify.py --skip-native            PASS 99  FAIL 0  WARN 1（APK 体积超出 10% 阈值，预期内）  SKIP 4
```

### 待真机确认

- 四套主题各截一帧：标题、正文、读数、状态栏、面板小字是否同一字面。
- 字体缩放 1.3 / 2.0 下 Lora 行高是否仍不截断（衬线字面 x-height 比 Inter 小）。

---

## x1.0.00r23 — 2026-11-15（夜色紫 / 暮光紫主题落地：Inter 字面 · 26dp 卡片 · 极光底）

### 反馈

演示（`index-v4c-violet.html`）里两套紫色主题的观感比应用里更"整"：西文字面是 Inter、
卡片更圆、底色带极光；应用里切到夜色紫/暮光紫仍旧是系统 Roboto + 24dp 平底。

### 根因

两套紫色主题沿用了 `X176.Base` 的历史落地：

| 项 | 应用里（r22） | 演示里（v4c） |
|---|---|---|
| 西文/数字字面 | 系统 `sans-serif`（Roboto） | Inter 400/500/600 |
| 卡片圆角 | `x_r_card` = 24dp | 26dp |
| 屏幕底色 | `x_screen` 纯竖向渐变 | 渐变 + 两处极光晕 |

### 改动（只动主题层，结构 / 交互零改动）

- **Inter 字面**：新增 `res/font/inter.xml` 与 `inter_regular/medium/semibold/bold.ttf`
  （Google Fonts 可变字体 Inter[opsz,wght] 静态实例化 + 西文子集，每个约 41 KB；
  中文继续走系统 Noto Sans CJK 回退，不把中文字库塞进 APK）。
  `X176.Night` / `X176.Twilight` 增加 `<item name="android:fontFamily">@font/inter</item>`，
  书页（Noto Serif SC）与纸页（系统衬线）不受影响。
- **卡片圆角 24dp → 26dp**：`x_tokens.xml` 的 `x_r_card`。只被 `GlassCardDrawable` 与
  `card.xml` 引用，即只作用于两套紫色主题；书页/纸页各自用独立 drawable。
- **极光底**：新增 `x_screen_night.xml` / `x_screen_twilight.xml`（渐变 + 两处 radial 光晕），
  `X176.Night` / `X176.Twilight` 各自把 `x_screen_bg` 指到新 drawable。
  夜色：左上 `#8B5CF6`、右下 `#C084FC`；暮光：顶部 `#C084FC`、左下 `#F0ABFC`。
  设置页仍用 `x_screen` 纯渐变（与书页/纸页的设置页保持一致）。
- 新增 `android/make_inter_fonts.py`，记录字重的实例化与子集口径，可重跑。

### 产物

| 包 | 大小 | verCode / 版本 | sha256 |
|---|---|---|---|
| `android/out/x176-x1.0.00r23.apk` | 2,831,504 B（2026-11-15 09:35:22） | 10023 / 1.0.00r23 | `61AEB6264FF65BD6A4827E209A449F3AC99B138B7FD5A8D45883573F41546EFB` |
| `android/out/x176-dev-x1.0.00.apk` | 2,901,136 B（2026-11-15 09:37:09） | 10023 / 1.0.00r23-dev | `DD2A738FBDA7741C8A24F2E6FBA946DA52753B1BEC1CE71722E1697ED2708051` |

### 验收

```
x176_verify.py --skip-native   PASS 99  FAIL 0  WARN 1  SKIP 4
  WARN apk_bytes 1.79 MB -> 2.83 MB (+57.9%)：字库与 tcc 常驻，非本版新增（+4 个 Inter 子集 ≈ 166 KB）
```

**本版未改结构**：主页 / 调参弹层 / 脚本库仍是 r22 的单页 + 弹层，演示里的三页骨架没有并进来。

### 待真机确认

1. 设置→主题 切到夜色紫、暮光紫：西文与数字是否变成 Inter（x-height 更高、字腔更方），中文仍是系统中文字体。
2. 切到书页、纸页：字形与圆角应完全没有变化（回归项）。
3. 紫色两套在页面留白处是否能看到左上/右下的极光晕；`26dp` 卡片在调参弹层与脚本库里是否没有被裁角。

---

## x1.0.00r23 — 2026-11-15（编辑器重排：正文权重最大化 + 字号随屏宽自适应）

### 反馈

r22 虽然铺满了，但"怪"：正文硬切到屏幕右缘、底部按钮浮在一片空白上没有归属、状态行是空的。

### 改动（我的部分）

| 项 | 内容 |
|---|---|
| 字号自适应 | `CodeView.onSizeChanged`：按**目标列数 52** 反推字号（比例由实测 `charW / textSizePx` 得出，不假设 0.6），夹在 `[10.5sp, 15sp]`。只在**宽度**变化时重算（旋转/分屏），输入法弹出只改高度不触发 |
| 底部操作条 | 单行 40dp：左侧状态 `行 120/9188 · 列 3`（可点跳转），右侧「取消」+「保存并编译」；不再让按钮浮着 |
| 正文底 | 新增 `x_editor_bg`（卡片底色 + 1dp 描边 + 10dp 圆角），替换虚线框 —— 满屏时虚线读起来像"加载中" |
| 边距 | 根布局 6dp，编辑器左右不再被 16dp 挤压 |
| 状态行空白的 bug | 监听器挂得比 `setText` 晚，初始那次光标回调被丢了；改为**先挂监听再 setText** |
| 文案 | `ed_save`：「保存并重新编译」→「保存并编译」（窄屏放不下） |

### 需要说明：本次构建的源码树里还有别人的改动

打包时发现 `r23` 比 `r22` 少了 73 KB，查证后确认**不是本版改动造成的**，而是这棵源码树在今天 11:43–12:12 被改过一轮：

```
仅 r22 有：res/font/cormorant_garamond_semibold.ttf、ibm_plex_mono_*、long_cang_regular.ttf、
           noto_serif_sc_*、zcool_xiaowei_regular.ttf        ← 整套字体被换掉
仅 r23 有：ic_home/ic_ledger/ic_level/ic_stack、x_nav_paper/violet、x_screen_night/twilight
           （新的底部导航与屏幕背景）
activity_main.xml   -12 KB（重写）
res/font 现在是 google_sans_* + lora_paper_*
```

也就是说 **r23 的包里同时包含这轮主题/字体/导航改造**。如果那是计划内的，没问题；如果不是，请说一声，我可以只重出编辑器部分的补丁版。

### 产物

| 包 | 大小 | verCode / 版本 | sha256 |
|---|---|---|---|
| `android/out/x176-x1.0.00r23.apk` | 2,676,144 B（2026-11-15 12:15:23） | 10023 / 1.0.00r23 | `16A01A1FB5220CD6DD4B709A16876751F869EDDFB3C326D4E1ABEF058D3377BE` |
| `android/out/x176-dev-x1.0.00.apk` | 2,745,776 B（2026-11-15 12:16:12） | 10023 / 1.0.00r23-dev | `5449B44696F0EA3D4DC678E27FDFB3792527DD8CD3F4B0AF65142294A1A94006` |

### 验收

```
x176_verify.py --skip-native   PASS 99  FAIL 0  WARN 1  SKIP 4
coverage_check.py              PASS
```

**真机截图未取到**：调试端口在 00:15 之后失效（`connect` 10061 拒绝，重连超时被安全策略拦截）。
本版需装机后目视确认。

### 待真机确认

1. 字号是否随屏宽自适应（720×1600 上应比 12.5sp 略大或相当，一屏约 52 列）。
2. 底部操作条是否贴合、状态行是否有内容（打开即有「行 1/N · 列 1」）。
3. 右侧不再硬切：横向滚动到底应能看全最长行。

---

## x1.0.00r22 — 2026-11-15（编辑器真·铺满：删掉标题行与顶部状态行）

### 反馈

r21 虽然改成全屏，但顶部仍有一大块空白没被利用。

### 根因

布局里除了标题，还有一条**空的状态行**在吃高度，加上三处边距：

| 占用 | 高度（约） |
|---|---|
| 标题行 `ed_title` | 24dp |
| 状态行 `ed_status`（未回调前是空的，但照样占位） | 20dp + 4dp margin |
| 编辑器 `marginTop` | 10dp |
| 根布局 `paddingTop` | 14dp |
| 合计 | **≈ 72dp ≈ 3 行代码** |

### 改动（源码优先）

- **删掉标题行**：脚本名在列表页已有，编辑页不再为它单独占一行
- **状态行下沉**到底部按钮行的左侧，小字、单行、超出省略：
  `Quantum 6 Freedom 1.8.41 · 行 120/9188 · 列 3 · 288 KB`
- 根布局内边距 `16/14/16/16` → `8/6/8/8`；编辑器 `marginTop` 10dp → **0**
- 按钮改 `wrap_content + minWidth`，把横向空间让给状态行

编辑器现在从内容区顶部**一直铺到底部按钮行**，中间不再有空白带。

### 产物

| 包 | 大小 | verCode / 版本 | sha256 |
|---|---|---|---|
| `android/out/x176-x1.0.00r22.apk` | 2,749,078 B（2026-11-15 00:12:56） | 10022 / 1.0.00r22 | `05274C448F55856428CE62A7681B8EF8ADAA44F9B625DBEF601968CC5CEB3062` |
| `android/out/x176-dev-x1.0.00.apk` | 2,818,710 B（2026-11-15 00:13:50） | 10022 / 1.0.00r22-dev | `6BE260EBACB4DB3DFDF71F8E33189E5BC861F2CC087E2C78032263F5A9C1AAD3` |

### 验收

```
x176_verify.py --skip-native   PASS 99  FAIL 0  WARN 1  SKIP 4
check_modules.py               卡 1 / 覆盖 7% / 断链 0
```

**真机截图未取到**：打包完成后无线调试端口失效（`connect` 被拒），设备当前仍是 r21。
本版需装机后目视确认。

### 待真机确认

1. 顶部是否已经没有空白带，源码是否从最上方开始。
2. 底部状态行是否够看清（小字 + 省略号），点它仍可跳转到行。
3. 输入法弹出时是否仍正常压缩（r21 的行为不能被破坏）。

---

## x1.0.00r21 — 2026-11-14（点击不再跟随滚动 · 编辑器全屏 · 模块卡基础设施）

### 改动

| 项 | 内容 |
|---|---|
| 点按行为 | `ACTION_UP` 里去掉 `scrollIntoView()` —— 点击点本来就在可视区内，再"滚进视野"会让画面莫名跳一下。只有程序性移动（方向键 / 输入法提交 / 跳转到行）才滚 |
| 编辑器布局 | 弹窗从「78% 高 + 居中」改为**全屏**；`SOFT_INPUT_ADJUST_RESIZE`，输入法弹出时压缩编辑区而不是顶走窗口 |
| 新增 `MODULES/` | 模块卡体系：`README.md`（方法论）+ `editor.md`（第一张真实卡） |
| 新增 `tools/check_modules.py` | 校验卡片引用的文件是否还存在，并输出**覆盖缺口清单**（= 给下一个接手者的待办列表） |

### 模块卡为什么不用"功能文档"的形式

功能描述会腐烂，代码里也能读到。真正值钱的是三样，而且都能被机器校验：

1. **失败模式** —— 这模块历史上怎么坏过（例如 `measureText` 第三参传错、等宽假设、隐藏的递归）
2. **必跑命令 + 判据** —— 唯一能防"改完感觉良好"的东西
3. **不要做的事** —— 硬规则（UI 线程不许转译、不许假设某行短）

`check_modules.py` 当前输出：1 张卡 / 41 个源文件 / 覆盖 7% / 断链 0。
那 38 个缺口不是"欠债"，是**可执行的任务清单**。

### 产物

| 包 | 大小 | verCode / 版本 | sha256 |
|---|---|---|---|
| `android/out/x176-x1.0.00r21.apk` | 2,749,078 B（2026-11-14 23:58:34） | 10021 / 1.0.00r21 | `0D5BD078F22059803A2A7AA2A86FE9442C945FB54A84A245C16A34E0E8CE4124` |
| `android/out/x176-dev-x1.0.00.apk` | 2,818,710 B（2026-11-14 23:59:11） | 10021 / 1.0.00r21-dev | `8FEBDEe27A2F94B5A6836DB66A1543B2B79BB1430E9438F9C395DF82BF3F4C4C` |

### 验收

```
x176_verify.py --skip-native   PASS 99  FAIL 0  WARN 1  SKIP 4
check_modules.py               卡 1 / 覆盖 7% / 断链 0
真机（PFVM10 / Android 12）      r21 已安装并启动正常
```

### 待真机确认

1. 编辑器全屏后，输入法弹出时编辑区是否正常收缩（不被键盘遮住）。
2. 点按是否只移动光标、画面不动。

---

## x1.0.00r20 — 2026-11-14（编辑器卡死真凶：measureText 的第三个参数是 count，不是 end）

### 真凶（r16、r17 两轮卡死都是它）

```java
paint.measureText(char[] text, int index, int count)   // 第三参是字符数
```

我一直把**结束下标**当第三个参数传：

```java
textPaint.measureText(raw, s, e);          // ✗ e 是 end
textPaint.measureText(raw, i, i + 1);      // ✗ 每字宽度变成 i+1 个字符的宽度
```

后果：
- 行首偏移大时 `measureText` 会读到数组之外 → `ArrayIndexOutOfBoundsException`（小文件直接崩）
- 20 万字符的文件：索引 0 + count 29 万 → **要求塑形 29 万字符**，单次秒级 → UI 线程钉死

r17 加的「512 字符上限 + 40 万预算」只是在治症状，参数错了照样越界/超时。

### 修复

- `widthOf()`：改为 `measureText(raw, s, n)` / `measureText(raw, s, min(MEASURE_CAP, n))`
- `colAtX()`：改为 `measureText(raw, i, 1)`
- 保留 r17 的有界策略（512 字符上限、40 万预算、8192 二分上限），它仍是必要的保护

### 新增：`editor.bench` 调试命令（dev 包）

编辑器性能必须能反复测量，而不是靠人打开大文件凭感觉。命令参数 `{"chars":N,"longline":0|1}`，
返回 `bufferMs / viewMs / setTextMs / lines`。

### 真机实测（PFVM10 · Android 12 · 720×1600）

```
2,000 字符      71 行     buffer 0ms   view 1ms   setText  10ms
200,024 字符   6,149 行   buffer 18ms  view 0ms   setText 193ms
200,000 字符   1 行       buffer 2ms   view 1ms   setText  23ms   （单行超长）
300,001 字符   9,188 行   buffer 8ms   view 1ms   setText 262ms   （≈ 内置脚本体量）
ANR 计数 0
```

对比 r16/r17 的「打开即卡死」：现在是**百毫秒级**，且单行 20 万字符只要 34ms。

### 产物

| 包 | 大小 | verCode / 版本 | sha256 |
|---|---|---|---|
| `android/out/x176-x1.0.00r20.apk` | 2,749,078 B（2026-11-14 23:48:27） | 10020 / 1.0.00r20 | `90AA93DC11CF0DB0BE884FDF5E7A2B2C4130CAA863536113632FB13E18A68DFF` |
| `android/out/x176-dev-x1.0.00.apk` | 2,818,710 B（2026-11-14 23:47:14） | 10020 / 1.0.00r20-dev | `7A4DA0241005B42550DDA8B3BDA0C3F55D72C6E24BD5A57CB3BB6A003E9E0D4E` |

### 验收

```
x176_verify.py --skip-native   PASS 99  FAIL 0  WARN 1  SKIP 4
真机 editor.bench（见上表）      全部 ok=True，无 ANR
```

### 待真机确认

1. 打开那个超长脚本是否已顺畅（本版目标）。
2. r16 修的横向滑动 / 光标对齐是否仍然正常（`measureText` 修正后会**更准**，之前是超长区间算出来的宽度）。

---

## x1.0.00r17 — 2026-11-14（热修 r16：宽度测量无界，打开超长文本卡死）

### 根因（r16 引入，我的责任）

r16 为了「按实测宽度定位」，在 `replaceContent()` 里给**每一行**做了一次 `measureText`：

```java
for (int i = 0; i < buf.lineCount(); i++) {
    float w2 = textPaint.measureText(buf.raw(), buf.lineStart(i), buf.lineEnd(i));   // 无上界
}
```

两个问题叠加：

1. 10k 行 = 10k 次塑形调用；
2. **如果文本是「很长但行数很少」的形态（例如单行 20 万字符），单次 `measureText` 就要塑形整行**
   —— 一次调用秒级，UI 线程当场钉死。

r16 里 `LONG_LINE_CHARS` 只保护了**绘制**路径，测量路径完全没设防。

### 修复

- 新增 `widthOf(s, e)`：**单次测量最多 `MEASURE_CAP = 512` 字符**，超出按比例外推（×1.15 留余量）
- `replaceContent` 增加**全局预算** 40 万字符：预算用尽后按 `字符数 × 2.1 × charW` 取上界
  （CJK 最宽约 2×，只会高估不会低估滚动范围），保证打开时的工作量有界
- `xInLine` / `colAtX` / `afterEdit` 全部改走 `widthOf`
- `firstVisibleInLine`：行超过 `BISECT_CAP = 8192` 字符时直接按平均字宽估算，不做二分
- 打开耗时 > 100 ms 时打一行日志（`x176: CodeView.load … 行 … 字符`），下次有问题直接看数字

### 产物

| 包 | 大小 | verCode / 版本 | sha256 |
|---|---|---|---|
| `android/out/x176-x1.0.00r17.apk` | 2,749,078 B（2026-11-14 23:31:48） | 10017 / 1.0.00r17 | `0EE1CFC10796F5C64736227E01B7D4CC635E4C57EB0B3345B8838A9705413521` |
| `android/out/x176-dev-x1.0.00.apk` | 2,814,614 B（2026-11-14 23:32:25） | 10017 / 1.0.00r17-dev | `DC15B455E8F425A745C1AA0DE2E9412E1B6BFE2B028DD89C79AF243C52599C0C` |

### 验收

```
build_m2.ps1 -Rev 17              exit 0 · java 43
build_m2.ps1 -Dev -Rev 17         exit 0 · java 51
x176_verify.py --skip-native      PASS 99  FAIL 0  WARN 1  SKIP 4
```

native step 仍无法执行（MSVC `vcvars` 调用 `reg.exe` 被本机安全策略拦截），本轮同样未触碰 EEL / C。

### 待真机确认

1. 打开 20 万字符脚本是否不再卡死（这是本轮唯一目标）。
2. 若仍慢，取一行日志：`adb logcat -s x176 | grep CodeView.load`，把毫秒数发我。
3. r16 修的两个显示问题（横向滑动、光标对齐）是否仍然保持修复状态。

---

## x1.0.00r16 — 2026-11-14（编辑器：按实测宽度定位 + 视口裁切）

### 真机反馈

1. 横向滑动时文本位置频繁偏移，新出现的文本补不满文本框、右侧留大片空白，"像文本在生长"。
2. 输入法/系统的箭头与光标实际位置不一致。

### 根因（两处同一个假设）

**`Typeface.MONOSPACE` 只保证 ASCII 等宽。** 脚本里的中文注释会落到 CJK 回退字体，
实际 advance 不等于 `charW`，于是：

- 渲染：先按 `skip = (scrollX-left)/charW` 跳前缀，再以 `skip*charW` 定位 →
  每换一次起点，前缀的宽度误差就变一次 → 文本"生长"、右侧补不满
- 光标/点击/选区：全都用 `col*charW` → 与真实字位错开
- 另外 clip 用的是**内容坐标**，横向滚动时文字会滑到行号槽下面

### 修复

| 位置 | 改动 |
|---|---|
| `onDraw` 正文 | 不再按字符数跳前缀：**整行交给 Canvas**，用**屏幕坐标** `clipRect(leftX,0,w,h)` 裁视口；仅当单行 > 4096 字符时退化为「按实测宽度二分找起点 + 每帧最多绘 2048 字符」 |
| 新增 `xInLine()` / `colAtX()` / `firstVisibleInLine()` | 全部用 `Paint.measureText` 实测宽度 |
| 光标 / 选区端点 / 点击定位 | 统一走实测宽度（中英混排行不再错位） |
| `contentW()` | 滚动范围改用**实测最长行宽**（打开时量一次，编辑时只量改动行） |
| `commitText` | 尊重 `newCursorPosition`（>0 相对末字、<=0 相对起点），输入法算出的光标与实际一致 |

### 产物

| 包 | 大小 | verCode / 版本 | sha256 |
|---|---|---|---|
| `android/out/x176-x1.0.00r16.apk` | 2,749,078 B（2026-11-14 23:26:02） | 10016 / 1.0.00r16 | `CBD5494E5CB7BA420FB9484B13AF0C8AF9269750692C02E6384ECB55ACEF3414` |
| `android/out/x176-dev-x1.0.00.apk` | 2,814,614 B（2026-11-14 23:26:39） | 10016 / 1.0.00r16-dev | `4834EC465A019589BF1AB468D7F6A75BB39B318E22E847C16CFF718955BDE2A0` |

### 验收

```
build_m2.ps1 -Rev 16              exit 0 · java 43
build_m2.ps1 -Dev -Rev 16         exit 0 · java 51
x176_verify.py --skip-native      PASS 99  FAIL 0  WARN 1  SKIP 4
coverage_check.py                 PASS（53 id / 8 View / 20 prefs）
```

**native golden 本轮未执行**：`cl.exe` 启动失败（exit 2），原因是 MSVC 的 `vcvars` 内部调用
`reg.exe` 被本机安全策略黑名单拦截 —— 环境限制，不是代码问题。本轮只改 Java UI，
未触碰 `x176.eel` 与生成的 C，native 哈希不应变化；环境放开后需补跑一次。

### 待真机确认（3 条）

1. 横向滑动是否已稳定、右侧是否铺满（拼长行 / 含中文注释的行）。
2. 光标与点击是否对齐（中英混排行、行尾）。
3. 方向键左右移动是否与视觉字位一致。

---

## x1.0.00r15 — 2026-11-14（虚拟化编辑器：20 万字符不再重排全文）

### 根因（回顾 r14 之前的定位）

1. 保存时在 **UI 线程**调 `Eel2Cpp.translateLibFast(src)` 全文转译 —— 20 万字符秒级到十几秒。
2. 打开时 `EditText.setText(20 万字符)`：原生 EditText **不做视口虚拟化**，要为全文构建 `StaticLayout`。
3. `summary()` 把整个文件又读一遍数行。

### 新增

**`TextBuffer`** —— 编辑器文本模型：可变 char 缓冲 + **增量行索引**（`lineStarts`，编辑只重算受影响区，尾部整体平移）。纯 Java，PC 侧可 fuzz。
踩到的坑：受影响区末尾的 `'\n'` 同时是「尾部第一行」的换行，扫描上界要 `tailNewStart-1`，否则整篇行数 +1。

**`CodeView`** —— 自绘虚拟化编辑器（v1 范围：纯文本 / 等宽 / 水平滚动不折行 / 跳转到行）：

- 只绘制可视行；**长行也只绘制可视字符段**（`skip = (scrollX-left)/charW`），单行 20 万字符同样不会拖垮一帧
- 零分配取字：`TextBuffer.raw()` + `Canvas.drawText(char[], from, count, …)`
- 行号槽、当前行底纹、选区矩形、光标闪烁（500 ms）
- 触摸：点=定位光标并唤起输入法，拖=滚动（带惯性），长按后拖=选择
- 输入法：自定义 `InputConnection`；`setComposingText` 维护组词区间（否则中文越打越多）；编辑动作与硬键盘共用 `handleKey()`，**避免 `sendKeyEvent → View.onKeyDown` 递归**

### 改动

| 文件 | 改动 |
|---|---|
| `TextBuffer.java` | 新增（含 `raw()` 零分配入口） |
| `CodeView.java` | 新增（渲染 + 输入 + 滚动 + 跳转） |
| `x_dialog_editor.xml` | `EditText` → `com.x176.engine.CodeView` |
| `MainActivity` | 编辑器换用 CodeView；**保存不再阻塞 UI**（已挂载走后台编译，未挂载起线程重转）；状态栏显示「行/列/KB」，点击可跳转到行 |
| `CONTROL_MATRIX.md` | 新增 V8（CodeView）、P12（跳转到行） |
| `TestMain` | 新增 `bufferSection`：13 项（含 6000 次随机编辑 fuzz 对拍 StringBuilder） |

### 产物

| 包 | 大小 | verCode / 版本 | sha256 |
|---|---|---|---|
| `android/out/x176-x1.0.00r15.apk` | 2,744,982 B（2026-11-14 23:09:57） | 10015 / 1.0.00r15 | `DD4D828E355BEC83A678B7FB588844351C6A40B634CD2E14814C560D0456FC35` |
| `android/out/x176-dev-x1.0.00.apk` | 2,814,614 B（2026-11-14 23:10:30） | 10015 / 1.0.00r15-dev | `17F554438040F837CBC9C87FFFA2B3503BF93109AE79D3879B49F63EE91FDF97` |

### 验收（离线部分）

```
build_m2.ps1 -Rev 15        exit 0 · java 43
build_m2.ps1 -Dev -Rev 15   exit 0 · java 51
x176_verify.py              PASS 121  FAIL 0  WARN 1
coverage_check.py           PASS（53 id / 8 View / 20 prefs）
TextBuffer fuzz             6000 次随机编辑 vs StringBuilder：文本/行数/lineOf 零差异
TextBuffer 规模             20 万字符 / 10,001 行；中部插入 2000 次共 76 ms（单次 38 µs）
native golden               0x2F709164665F6B4E（未变）
```

### 待真机确认（r15 是自绘编辑器的第一版，预期需要迭代）

1. 打开 20 万字符脚本：是否秒开、滚动是否跟手。
2. 中文输入法：组词、候选、退格是否正常（`setComposingText` 路径最容易出问题）。
3. 长按选择 / 光标定位是否准确（等宽字体的 `charW` 是按 `"M"` 量的）。
4. 保存后重新挂载：编译结果与改动前一致。

---

## x1.0.00r14 — 2026-11-14（输出属性对齐 RootlessJamesDSP：这是空间感的真凶）

### 定位过程（方向被用户纠正过一次，记下来避免重走）

前两轮方向都错了：先怀疑系统空间音频 API（Android 12 上根本没有），又怀疑音源/设备级音效。
用户给了决定性对照：**同一台机器、同一首歌，RootlessJamesDSP 没有空间感，X176 有**。
既然 JamesDSP 也走 `AudioPlaybackCapture`，那音源与设备全局音效都被排除，问题必在本应用的输出侧。

对照源码（`refs/RootlessJamesDSP/.../RootlessAudioProcessorService.kt:586-593`）发现两处硬差异：

| | RootlessJamesDSP | X176（r13 及以前） |
|---|---|---|
| usage | `USAGE_UNKNOWN` | `USAGE_MEDIA` |
| contentType | `CONTENT_TYPE_UNKNOWN` | `CONTENT_TYPE_MUSIC` |
| 允许被采集 | `ALLOW_CAPTURE_BY_NONE`（API 29+） | 未设置（默认 ALL） |

两条都能产生「空间感」：

1. **设备级音效链（耳机音效 / 空间音效 / 杜比）通常只挂在 media/music 流上**。
   声明成 MEDIA + MUSIC 就等于主动投递进那条链；JamesDSP 用 UNKNOWN 绕开了它。
2. **采集端匹配 `USAGE_MEDIA/GAME/UNKNOWN`，而输出自己就是 MEDIA** —— 存在采到自己输出的风险。
   输出→采集→处理→再输出的回路，每轮叠一个缓冲延迟，听感正是梳状滤波 + 房间混响，
   与挂哪个脚本、是否级联都无关，完全符合「只要在运行就有」。

### 修复

`CaptureService.buildTrack`：

- 输出改为 `USAGE_UNKNOWN` + `CONTENT_TYPE_UNKNOWN` + `FLAG 0`（对齐 JamesDSP）
- API 29+ 追加 `setAllowedCapturePolicy(ALLOW_CAPTURE_BY_NONE)`，堵掉自采回路
- API 32+ 再叠 `SPATIALIZATION_BEHAVIOR_NEVER`（判据已从 31 修正为 32）
- 整段 `try/catch`：属性被任何机型拒绝都退回最简构造，**保证会话起得来**
- 诊断区「输出属性」显示实际采用的组合：`usage=UNKNOWN+noCapture+spatialNEVER`

### 产物

| 包 | 大小 | verCode / 版本 | sha256 |
|---|---|---|---|
| `android/out/x176-x1.0.00r14.apk` | 2,728,598 B（2026-11-14 22:22:39） | 10014 / 1.0.00r14 | `DFE5EF20A12269BD24A55508C072E404878F304169F65F0C05343954386BD1FF` |
| `android/out/x176-dev-x1.0.00.apk` | 2,798,230 B（2026-11-14 22:23:20） | 10014 / 1.0.00r14-dev | `C0A9A098D8E93C2ACDC2C05978098148327F6100FD787531156F6769B08FAB46` |

### 验收

```
build_m2.ps1 -Rev 14        exit 0 · java 41
build_m2.ps1 -Dev -Rev 14   exit 0 · java 49
x176_verify.py              PASS 108  FAIL 0  WARN 1  31.9 s
native golden               hash=0x2F709164665F6B4E（未变）
```

### 真机确认点（3 条）

1. 能正常启用（不报投屏会话被拒）；诊断区「输出属性」显示 `usage=UNKNOWN+noCapture+spatialNEVER`。
2. **空间感应消失**——这是本轮的主要目标。
3. 若仍在：说明还有第三条通路，下一步应对比两者的采集端配置
   （`AudioPlaybackCaptureConfiguration` 的 matching usage 与 `AudioRecord` 参数）。

---

## x1.0.00r13 — 2026-11-14（热修 r12：调了 API 32 的方法，Android 12 上必崩）

### 根因（r12 引入，我的责任）

r12 为了拒绝系统空间化，在 `buildTrack` 里调了
`AudioAttributes.Builder.setSpatializationBehavior(...)`，判据写成了 `SDK_INT >= 31`。

**这个方法实际是 API 32（12L）才有的**——SDK 自带的 `platforms/android-35/data/api-versions.xml` 写得很清楚：

```
<method name="setSpatializationBehavior(I)Landroid/media/AudioAttributes$Builder;" since="32"/>
```

真机是 **Android 12 / API 31（ColorOS 12.1 / PFVM10）**，于是 `NoSuchMethodError` 从 `buildTrack`
抛出 → 初始化流程中断 → 会话被拆 → `MediaProjection.Callback.onStop` 触发，
用户看到的就是「系统拒绝了投屏会话」。r12 里这条调用**没有 try/catch**，所以必崩。

### 修复

- 判据改为 `>= 32`，并在 `buildTrack` 里对这次建轨整体加 `try/catch Throwable`：
  任何机型拒绝该属性都退回普通属性重建一次，**保证会话一定能起**。
- 新增 `spatialMode` 状态（`NEVER` / `fallback` / `unsupported`），诊断区「输出属性」按实况显示，
  不再无条件宣称「已拒绝系统空间化」。
- `prepareTrack()` 只做记录、不判失败：快速通道没命中时 AudioTrack 是未初始化状态，
  调用方原本有「重建两次」的重试逻辑，一抛异常就把重试跳过了。

### 附带结论（重要，影响后续方向）

Android 12 **没有** Spatializer API（那是 12L 起才有的），所以本机听到的「空间感」
**不可能来自系统空间音频 API**。应用侧已实测干净：

```
PC 上喂 L == R 进内置引擎：MAXDIFF=3.9e-8 · RMSDIFF=7e-10 · CORR=1.000000000
```

剩下的可能只有两条：**音源本身已被空间化**（播放器自带音效）或 **设备级音效**
（ColorOS 耳机音效 / 杜比全景声，作用在 HAL 层，应用无法关闭）。r13 在 API 31 上会如实显示
「系统空间化不可控（API < 32）」，即 app 侧没有可用手段。

### 产物

| 包 | 大小 | verCode / 版本 | sha256 |
|---|---|---|---|
| `android/out/x176-x1.0.00r13.apk` | 2,728,598 B（2026-11-14 22:09:05） | 10013 / 1.0.00r13 | `88830AFCB1D45CA1E8070FB177879F3BC245FB66285EF49E19E6CE99B1CF4938` |
| `android/out/x176-dev-x1.0.00.apk` | 2,798,230 B（2026-11-14 22:09:38） | 10013 / 1.0.00r13-dev | `4FBCB5AF1E6F6389BE41512D7AD52E7D54F7A3AD9D2E524019D767F2A9A834B5` |

### 验收

```
build_m2.ps1 -Rev 13        exit 0 · java 41
build_m2.ps1 -Dev -Rev 13   exit 0 · java 49
x176_verify.py              PASS 108  FAIL 0  WARN 1  35.2 s
native golden               hash=0x2F709164665F6B4E（未变）
```

### 真机确认点（3 条）

1. 装 r13 后能正常启用（不再报投屏会话被拒）——这是本版唯一目标。
2. 诊断区「输出属性」在 Android 12 上应显示 **系统空间化不可控（API < 32）**，属预期。
3. 若空间感仍在，请在系统里关掉 ColorOS 的耳机音效 / 杜比，再用同一首歌对比；
   若关掉后消失，则确认是设备级音效，与本应用无关。

---

## x1.0.00r12 — 2026-11-14（系统空间音频把应用输出又虚拟化了一次）

### 根因

先说排除掉的：**引擎侧是干净的**。PC 上把左右完全相同的信号喂进内置引擎（与设备同一份 C），
输出 `MAXDIFF=3.9e-8`、`RMSDIFF=7e-10`、`CORR=1.000000000` —— 左右严格同步，
链路里没有任何宽度（M/S）、相位（全通）或串扰、延迟处理。

问题在应用**之外**：`AudioTrack` 用的是 `USAGE_MEDIA` + `CONTENT_TYPE_MUSIC`，且没有拒绝系统空间化。
Android 13+（API 31+）会把这类流投进 Spatializer / 头部追踪管线，**应用写完 PCM 之后再做一个 HRTF**
（耳机与蓝牙场景尤其明显）。

这正好解释两个现象：
- **无论挂哪个脚本都有空间感** —— 加工发生在应用输出之后，与脚本内容无关；
- **只要在运行就有** —— 只要有音频输出，系统就会加工，PC 侧也复现不出来（PC 没有这个管线）。

### 修复

| 文件 | 改动 |
|---|---|
| `CaptureService.buildTrack` | API 31+ 调 `AudioAttributes.Builder.setSpatializationBehavior(SPATIALIZATION_BEHAVIOR_NEVER)`，明确拒绝系统二次加工；< 31 保持原样 |
| `CaptureService` 诊断输出 | 新增「输出属性」一行：`USAGE_MEDIA / MUSIC · 已拒绝系统空间化`（< 31 显示「系统空间化不可控」）；日志同步 `spatial=NEVER` |

### 产物

| 包 | 大小 | verCode / 版本 | sha256 |
|---|---|---|---|
| `android/out/x176-x1.0.00r12.apk` | 2,728,598 B（2026-11-14 22:00:53） | 10012 / 1.0.00r12 | `BBAE496B2A7D23AF03B2B03A3F26E4265A6D84C7B3CA8F10317A315EE983ED77` |
| `android/out/x176-dev-x1.0.00.apk` | 2,798,230 B（2026-11-14 22:01:28） | 10012 / 1.0.00r12-dev | `794A32DAC51847F70BBB8AE38BF836B354549ABB891BB8DFA352453F058BBFE5` |

### 验收

```
build_m2.ps1 -Rev 12        exit 0 · java 41
build_m2.ps1 -Dev -Rev 12   exit 0 · java 49
x176_verify.py              PASS 108  FAIL 0  WARN 1  33.0 s
  · native fast/safe        hash=0x2F709164665F6B4E（未变，DSP 没动）
dex 校验                     r12 命中新字符串 2 处；r11 为 0 处（确认改动真的进包）
PC 侧左右一致性探针           MAXDIFF=3.9e-8 / CORR=1.000000000（引擎无空间处理）
```

### 真机确认点（3 条）

1. 装 r12 后，诊断区「输出属性」应显示 **已拒绝系统空间化**。
2. 若空间感**消失** → 就是系统空间化，本版已修好。
3. 若**仍然存在** → 空间来自音源本身（播放器自带的耳机音效 / 系统对上游应用的加工），
   与本应用无关；这种情况下换任何播放器都会有，可用同一首歌在别的 app 里对比确认。

---

## x1.0.00r11 — 2026-11-14（切换链路的三个「静默失效」+ 缓存只信 mtime）

### 根因

三条独立缺陷，症状都是「切了脚本，声音却不是那个脚本的」：

1. **换链只在 `MODE_FULL` 里做**（`CaptureService:629`）：测试音 / 旁路模式下 `pendingChain` 会一直挂着，
   切回完整链路才安装 —— 用户看到的就是「切了没反应」。
2. **名字先改、链后装、失败不回滚**（`MainActivity:919` vs `ScriptManager:100`）：卡片名在 `writeMount`
   里乐观改成刚点的那个，而 `activeName()` 只在真正换链成功后才更新。编译失败 / 请求被取代时，
   **卡片显示脚本二，实际还在跑脚本一**，没有任何提示。
3. **缓存命中只比 mtime**（`ScriptStore.cachedC`）：`.c` 被设成比 `.eel` 新 1 ms。替换脚本时若保留了原
   mtime（复制 / 解压 / 某些编辑器），就会拿旧产物编出「新名字、旧行为」，且完全静默。

另外：让路状态只写在诊断区，且不区分「换链让路 120 ms」和「原声静音未生效」——
后者意味着**脚本根本没进链路，听到的是系统原声**，这一条此前完全没暴露。

### 修复

| 文件 | 改动 |
|---|---|
| `CaptureService.java` | `pollSwitch()` 提到模式分支之外（任何模式都允许换链）；新增 `duckReason`；`stats` / `status` 区分两种让路，并明写「此时听到的是系统原声」 |
| `MainActivity.java` | 新增 `syncScriptLabel()`：编译结束按 `mounted()` / `activeName()` 校正卡片名，失败时 toast 原因；`refreshScriptDetail` 的状态行追加「输出让路（原因）」 |
| `ScriptStore.java` | `.c` 首行写 `//x176-src:<源码 sha256 前 16 位>`；`cachedC` 先验指纹再验产物，不符即重转（对外仍返回纯 C，调用方无感） |
| `ScriptManager.java` | `useBuiltin()` 清 `lastError` / `levelReport`，切回内置不再挂着上一个脚本的报错 |
| `dev/UiDriver.java` | `row_theme_mist` → `row_theme_book` / `row_theme_paper`；**dev 包因此恢复可构建**（此前一直停在 r1 就是因为这个 id 已下线） |
| `tools/device/CONTROL_MATRIX.md` | S9 更新为 night / twilight / book / paper；新增 P11 动作面板内部件（`action_grip` / `action_row` / `action_cancel`） |
| `tools/test/.../TestMain.java` | 缓存用例改按新格式构造；新增 `store.miss_src_changed`（内容变、mtime 保持 → 必须 MISS） |

### 产物

| 包 | 大小 | verCode / 版本 | sha256 |
|---|---|---|---|
| `android/out/x176-x1.0.00r11.apk` | 2,728,598 B（2026-11-14 21:34:33） | 10011 / 1.0.00r11 | `AE3F3FAC5D557F362D048C734B48B95651B4488B895404107D40B871C452F21A` |
| `android/out/x176-dev-x1.0.00.apk` | 2,798,230 B（2026-11-14 21:36:08） | 10011 / 1.0.00r11-dev | `BEEC9935A8EF0D3893DA83BB31EFD3F0B5F58008A52CF5B03AD2F5B17D218AC7` |

### 验收

```
build_m2.ps1 -Rev 11        exit 0 · java 41 · libx176core.so 409 KB
build_m2.ps1 -Dev -Rev 11   exit 0 · java 49
x176_verify.py              PASS 108  FAIL 0  WARN 1  33.0 s
  · native fast/safe        hash=0x2F709164665F6B4E（未变）
  · coverage_check.py       PASS（53 id / 7 View / 20 prefs）
  · WARN 仅 apk_bytes +52.2%（纸页主题字体资产，既有基线，非本轮引入）
```

### 真机确认点（3 条）

1. 切到任意纯 EQ 脚本后，**诊断区「脚本」行**应与卡片名一致；不一致说明链没装上。
2. 播放时看脚本卡状态行：若出现「输出让路（原声静音未生效）」，则听到的是**系统原声**，
   空间感与本 app 无关（这一条是本轮新增的可观测性）。
3. 在测试音模式下切脚本，再切回完整链路：应立刻是新脚本，不需要再切一次。

---

## x1.0.00r10 — 2026-11-14（修复脚本面板手势被内层吞掉）

### 根因

r9 给脚本条目加分隔线时，把条目根节点改成外层容器，`clickable` / `focusable` 留在了内层行。
`MainActivity` 的 `GestureDetector` 挂在外层，触摸 DOWN 被内层 `clickable` 消费，
外层 `OnTouchListener` 收不到事件 —— 单击、双击、长按全部失效，B 动作 sheet 与 C 调参面板因此不可达。

### 修复

- `x_sheet_script_item.xml`：`clickable` / `focusable` 移回外层根节点，内层行只负责排版。
- `X.Widget.Ghost` 背景从固定 `@drawable/ripple_ghost` 改为 `?attr/x_ghost_bg`：截屏里“更换脚本”不再在纸页上显示为暗色圆角按钮。
- 主页副标题字距 .06 → .02、字号 10 → 9.5sp，避免“全局音频处理”折出单字行。
- 诊断复制里的主题改为名称（纸页 / 书页工程），不再是主题数字。

### 产物

| 包 | 大小 | verCode / 版本 | sha256 |
|---|---|---|---|
| `C:\X176\android\out\x176-x1.0.00r10.apk` | 2,724,502 B | 10010 / 1.0.00r10 | `903D822EA2563ABFD572A11E21A773FC0A466839B4DB58E3A1D653316B8E1F97` |

`build_m2.ps1 -Rev 10` exit 0，已通过 QQ“我的手机”发送（2.60 MB 已发送）。

**真机确认点**：

1. 脚本面板单击可切换、双击可改名、长按应弹出 B 动作 sheet（主操作左侧橙线、删除 danger 色、取消）。
2. B 中“可视化调参”进入 C：底部 sheet、纸面滑条/旋钮、墨线 + 橙活动段曲线、保存按钮为工程橙。
3. 主页“更换脚本”变成纸面方角线框按钮；副标题不再出现单字换行。

---

## x1.0.00r9 — 2026-11-14（书页工程主题 · B 动作 sheet · C 调参面板纸面化）

> 本轮只做 UI：主题体系、两处弹层、字体子集。未改 DSP / 采集 / TCC 主链。

### A. 主题：晨雾退场，书页工程接替槽位 2

- 新主题 `X176.Book`（书页工程）：旧纸 `#EDE3CE`、深褐文字、**Claude 工程橙 `#C96442` / `#D97757`**、双细线页头、小方角、粗纸纹 + 霉点 + 淡 Q 水印。
- `Themes.BOOK = 2` 沿用原 `MIST` 槽位；升级后原晨雾用户自动落到书页工程，首次运行还会主动切一次（`book_intro`，带 260ms 淡入）。
- 布局中所有纸面 drawable 从 `@color/p_*` 改为 `?attr/x_*`，纸页 / 书页工程共用一套结构。
- 纸页保留，但调成**骨白 + 青墨**：`#F1EEE6 / #FAF7F0 / #56756B`，与书页工程的暖旧纸 + 工程橙明确区分。
- 新增 `x_accent_text`：浅色主题的小号强调文字改走青墨深色 / 工程橙深色，避免 9–12sp 文字对比度不足。
- 字体子集按当前可见文案重切（618 个 CJK 字形，Long Cang 也改为全套可见字形），新增“书页工程 / 旧纸承墨，工程有度。”不再缺字。

### B. 脚本动作菜单改为底部纸面 sheet

`MainActivity.showScriptActions()` 不再使用 `AlertDialog`；新增 `ActionSheet` + `x_sheet_actions` / `x_sheet_action_item`：

- 顶栏：抓握条 → 脚本名（纸页用 C02 小薇）→ 介绍；
- 行：图标 + 名称 + 说明；主操作“可视化调参”带 2dp 左强调线、浅色底与 chevron；
- 危险项“删除脚本”用主题 danger 色；底部分隔线 + 取消；
- 滑入动画、条目错峰、底部导航 inset 自适配；纸页 / 书页工程均走主题 drawable。

### C. 调参面板纸面化（B/C 演示中的 C）

`ParamSheet` + `TuningCurveView`：

- 面板改为底部 sheet（92% 高、抓握条、C02 标题、C05 题记、关闭按钮）；
- 搜索框、参数值框、分隔线、滑条轨道/旋钮、取消/保存按钮全部换为主题资源；浅色主题滑条终于不再是默认紫色；
- 曲线：纸面分支为墨色底线 + 工程橙（或青墨）活动段、虚线侧声道、无紫色渐变填充；数字/标签用 IBM Plex Mono；
- 参数名 Mono、标题小薇、题记 Long Cang，和主页排版统一。

### 产物

| 包 | 大小 | verCode / 版本 | sha256 |
|---|---|---|---|
| `C:\X176\android\out\x176-x1.0.00r9.apk` | 2,724,502 B | 10009 / 1.0.00r9 | `8645B1D7503E8263B3686F90D2B6957B7D4F713535BE842A1C405F401A6C1883` |

构建日志 `build-paper-r9.log`；`build_m2.ps1 -Rev 9` exit 0。已通过 QQ“我的手机”发送（2.60 MB 已发送）。

**变更文件（主要）**：`Themes.java`、`MainActivity.java`、`SettingsActivity.java`、`Diag.java`、`EqView.java`、`ChainView.java`、`ParamSheet.java`、`TuningCurveView.java`、新增 `ActionSheet.java`；`x_tokens.xml`、`attrs.xml`、`themes.xml`、`strings.xml`、`activity_main.xml`、`activity_settings.xml`、`x_sheet_scripts.xml`、`x_sheet_script_item.xml`、`x_dialog_editor.xml`；新增 `x_screen_book`、`x_card_book`、`x_hero_book/on`、`x_header_rule_book`、`x_sheet_bg_paper/book`、`x_dialog_paper/book`、`x_swatch_book` 等 drawable；重切 7 个字体文件。

**真机确认点（待截图）**：

1. 首次打开应直接进入“书页工程”：暖旧纸、工程橙 CTA、双线页头；设置页四套主题里不再有晨雾。
2. 长按脚本 → 底部动作 sheet：主操作左侧橙线、删除为 danger 色、取消可关；再次打开调参面板，滑条/数字框/曲线应为纸面而非默认紫色。
3. 切到“纸页”：骨白底、青墨强调、单细线页头；同一组 B/C 弹层和主页优化仍在，只是颜色变冷。

---

## x1.0.00r1 — 2026-11-14（控制面 P1-a：ui.act 七种操作 + idle 屏障）

> 复验轮次包：功能与 x1.0.00 相同，新增的是**仅 -Dev 包**的控制面驱动层。
> 走 `rN` 而不是重切 1.0.00，是因为 1.0.00 已发设备且被独立复核，同版本不能有两个 sha256。

### A. `ui.act`（仅 dev）

新增 `android/app/src-debug/com/x176/engine/dev/UiDriver.java`：

| op | 行为 |
|---|---|
| `click` | DOWN → 40 ms → UP |
| `long` | 按住 `ViewConfiguration.getLongPressTimeout() + 50` ms |
| `double` | 两次 tap，间隔 `getDoubleTapTimeout() / 2` |
| `slider` | `setProgress(to, true)`，走 `fromUser=true` 的同一条回调 |
| `drag` | 先按住 `holdMs`（默认 350），再分 10 步移动 `dy` |
| `swipe` | 8 步 × 15 ms 快速滑动 |
| `text` | `setText` + `setSelection`，触发同一批 TextWatcher |

全部在主线程执行，调用线程用 latch 等结果；结束后按 idle 屏障（连续 3 帧 `getDrawingTime`
不变 + 主线程队列空闲）再返回，2 s 超时回 `UI_TIMEOUT`。id 白名单从 `CONTROL_MATRIX.md`
生成 55 条静态 `switch`，未知 id 回 `ID_NOT_FOUND`。

### B. 修掉 resp.jsonl 被拆行

`StateJson.resp` 原样嵌入 `state` 字符串；state 里若有换行（从文件读、格式化输出），
一条 resp 会变成两行，CLI 按行解析直接判非法 JSON。现在写入前统一去掉 `\r` / `\n`。

### C. 契约校验器

`contract_check.py` 的 `validate_resp` 增加 ui.act 校验：缺 `action`、未知 op、
slider 缺 `from/to`、非契约错误码，四种都判 FAIL；selfcheck 17 → 22 项。

### 产物

| 包 | 大小 | verCode / 版本 | sha256 |
|---|---|---|---|
| `x176-x1.0.00r1.apk` | 1,813,711 B | 10001 / 1.0.00r1 | `0273D4D6…5E24` |
| `x176-dev-x1.0.00.apk` | 1,879,247 B | 10001 / 1.0.00r1-dev | `D34E7049…7507` |

`x176_verify.py` **108 PASS / 0 FAIL / 0 WARN**；native fast/safe `hash=0x2F709164665F6B4E fault=0`。
未装机，真机手感待恢复 ADB 后验。

---

## x1.0.00 — 2026-11-13（脚本卡背景 bounds 根因修复 · 新版号方案首个包）

> 版本号方案从本版起切换为「主.次.修订」（修订两位），verCode 由版本号推导。
> `1.2.5` 已发设备，冻结；`1.0.00` 是切换后的第一个包。

### A. 根因：自定义 Drawable 缺 ConstantState，被多个宿主共用

`GlassCardDrawable` 没有实现 `getConstantState()`（返回 null）。它被 `ripple_card_glass`
当作 `<item>` 的子 drawable 使用，而 `RippleDrawable` 的 ConstantState 会被 `Resources`
缓存；再次 inflate 时走的是 `LayerState` 的拷贝构造：

```java
// AOSP LayerDrawable.ChildDrawable(orig, owner, res)
final ConstantState cs = dr.getConstantState();
if (cs == null) {
    clone = dr;   // 同一个实例，共享 bounds
    Log.w(LOG_TAG, "Invalid drawable added to LayerDrawable! Drawable already " +
            "belongs to another owner but does not expose a constant state.");
} else {
    clone = cs.newDrawable(res);
}
```

于是主页脚本卡与设置页 3 张 `ripple_card_glass` 卡片共用同一个 `GlassCardDrawable`。
每个视图 layout 时都会 `background.setBounds(...)`，**最后 layout 的那个视图覆盖 bounds**，
其余卡片就按别人高度画背景 —— 这就是「进设置页再返回，脚本卡背景只画到标题行下方」的成因。
直接使用 `x_card_glass` 的卡片不受影响：ConstantState 为 null 时 Resources 不缓存，
每次 inflate 都是新实例。

### B. 修法

- `GlassCardDrawable` 实现 `getConstantState()`，返回不可变快照 `GlassState`
  （radius / hair / surface / hairColor / edgeColor），`newDrawable()` 按同样参数造独立实例。
- 每个宿主拿到自己的 drawable，bounds / alpha 互不影响；ripple 行为不变。

### C. 新增回归门禁

`x176_verify.py` 第 1 步新增 `check_drawable_states()`：
任何 `res/drawable*` 里**嵌套在 ripple / layer-list / selector / inset 中**的自定义
`<drawable class="...">`，其 Java 类必须声明 `getConstantState()`；缺了就 FAIL。
这样同类问题不会再靠截图发现。

### 证据

1. APK：`C:\x176\android\out\x176-x1.0.00.apk` · **1,813,711 B** · 2026-11-13 20:22:32
   verCode **10000** / versionName **1.0.00**
   sha256 `9585B09E94D51A465B2FA50D590A29032307F58C88D7872E6396F15EB8881DC3`
2. 构建：`build_m2.ps1` **exit 0**，javac 40 文件 → C 498638 B / 10848 行 → `libx176core.so 409 KB`
3. 包校验：`aapt2 dump badging` = 10000/1.0.00，minSdk 26 / target 35 / arm64-v8a；
   `apksigner verify` exit 0；`zipalign -c 4` exit 0
4. dex：`GlassState` / `getConstantState` / `newDrawable` FOUND；
   `DevChannel` / `cmd.jsonl` / `resp.jsonl` / `events.jsonl` 全部 absent（release 无调试通道）
5. 本地验证：`x176_verify.py` **105 PASS / 0 FAIL / 0 WARN / 36.3 s**
   （104 → 105 是新增的 drawable 门禁）；native fast+safe `hash=0x2F709164665F6B4E fault=0` 未变
6. dev 包：`x176-dev-x1.0.00.apk` · 1,862,863 B · versionName `1.0.00-dev`
   sha256 `9EAB75EC295335E112A28E7B1C820D05D8520C5AD5AE7476A4CA87AF77FDE523`
   （2026-11-13 23:25 重打：`ProtoSelfCheck` 样例里的版本号从 `1.2.4-dev/1124` 同步为 `1.0.00-dev/10000`，
   旧 sha `CD659AB3…` 作废）
   dex 含 `DevChannel` / `Probes` / `cmd.jsonl` 等全套调试通道，且不再含 `1.2.4-dev` 字样

### 说明

`UI_FINDINGS.md` 第 5–7 条（脚本卡 42dp / 折叠态 48dp / 展开区落在背景外）是同一个根因，
本版一并修；真机仍按 `DEVICE_CHECKLIST.md` 的 E1 / E8 复核。

---

## x1.2.5 — 2026-11-13（展开区高度回稳 · 死代码清理 · 版本号试点）

- `MainActivity.animateScriptDetail` 结束时落回终态（展开 → `WRAP_CONTENT`，收起 → 高度 0 + GONE），
  不再把 `lp.height` 停在做动画那一下的像素值上；切换动画时先摘引用再 `cancel`，
  避免旧动画的 `onAnimationEnd` 回写新状态。
- 删除 1.2.4 遗留的无调用点方法 `MainActivity.writeDownloads()`。
- `build_m2.ps1` 试推 verCode 1125 / versionName 1.2.5。
- 证据：APK 1,809,615 B / sha256 `34A8382446ED3D38D968AFCA0AE9A4F43264A6734BCA112BC85FB278264C0C89`；
  `x176_verify.py` 104 PASS / 0 FAIL；真机截图见 `tools/device/UI_FINDINGS.md` 第 6–7 条。

---

## x1.2.4 — 2026-11-07（报告重复导出不再堆同名副本）

### A. 「保存报告」连点会堆 (1)(2)(3)
- 根因：`MainActivity.writeDownloads()` 每次都 `insert` 一条新的 MediaStore 行，系统遇到同名自动改名
  → 下载里出现 `x176_m2_report.txt`、`x176_m2_report (1).txt`、`(2)`……用户分不清哪份是新的。
- 修法：新增 `DownloadsIo.save()`：
  - 先按 `DISPLAY_NAME` 查 `Downloads` 里已有的那一行，命中就 `openOutputStream(uri, "wt")` **截断覆盖**；
  - 同名文件不是本应用建的 → 覆盖会抛 `SecurityException`，这时才退回「新建一行」，不跟别的应用抢文件；
  - 返回文案区分「已覆盖 下载/xxx」与「已保存到 下载/xxx」，用户知道旧文件被替换了。
- 顺带：`App` 崩溃时写 `x176_crash.txt` 走同一条路（崩溃多次也不会堆副本）。
- 影响面：只改导出落盘方式，不动报告内容、不动 DSP/脚本链路。

### 证据
1. APK：`C:\x176\android\out\x176-x1.2.4.apk` · **1,805,440 B** · 2026-11-07 09:40:26（verCode 1124 / versionName 1.2.4）
   sha256 `5B0564B0867E03763BDD6307C19236963D3A3C3DDEA0C092085ABA0C3AA7C135`
2. 构建：`build_m2.ps1` **exit 0**（aapt2 → javac 37 文件 → Eel2Cpp 498638 B / 10848 行 → clang → d8 → 打包 → zipalign → apksigner verify），`libx176core.so : 409 KB`
3. 变更文件：`DownloadsIo.java`（新增）、`MainActivity.java`、`App.java`、`build_m2.ps1`（版本号）
4. 本地验收：`x176_verify.py` **102 PASS / 0 FAIL / 0 WARN**；native fast+safe `hash=0x2F709164665F6B4E fault=0`；
   `aapt2 dump badging` → `versionCode='1124' versionName='1.2.4'`；`apksigner verify` → Verifies（v2）；`zipalign -c 4` OK；
   dex 内含新串（`已覆盖 下载/` / `已保存到 下载/`）
5. 真机待验：连点三次「保存报告」→ 下载里只有一份 `x176_m2_report.txt`，内容为最后一次；第二次起提示「已覆盖」

### 说明
x1.2.3 已通过 QQ 发到手机但未在真机验证；本版是**同一条线的补丁**，设备验证请统一用 1.2.4，避免两个二进制共用版本号。

---

## x1.2.3 — 2026-10-30（调参面板可用性 · 崩溃记录单一来源）

### A. 调参面板：搜索 / 单参复位 / 改动计数
- **问题**：X176 有 69 个可调参数，面板只能靠滚动找；改过哪些、能不能回到原值全靠记。
- 顶部新增搜索框，按名称或注释实时过滤（大小写不敏感，空串 = 全部显示）；
- 每个被改过的参数右侧出现「↺」徽标，点一下回到脚本里的原值，并立即触发一次应用；
- 顶部出现「已修改 N 项 · 点击全部复位」，整组回滚一次完成。
- 三条路径都复用既有的「250 ms 防抖 → 后台写回 → `mountSet` 重挂载」，没有新增第二条保存通道。

### B. 崩溃记录两个入口内容不一致
- 根因：`App` 同时写 `files/last_crash.txt`（时间/版本/线程/异常类）与 `getExternalFilesDir/crash.txt`（多 step/device 两行），
  而 `MainActivity.lastCrash()` 只读后者、`copyDiag()` 只读前者 —— 同一个崩溃，报告里和「复制诊断」里内容不一样。
- 修法：`lastCrash()` 统一优先读 `files/last_crash.txt`，缺失时再回退外置那份。

### C. 源码注释乱码
- `App.java:34` 的类注释是 GBK/UTF-8 双重编码后的乱码（`宕╂簝钀界洏…`），已恢复为中文。

### 证据
1. APK：`C:\x176\android\out\x176-x1.2.3.apk` · **1,801,344 B** · 2026-10-30 17:33:53（verCode 1123 / versionName 1.2.3）
   sha256 `D0051523A1E351088A95A9F2FBEB76BE4F93B0C5AC05841C97EA93974D98F713`
2. 构建：`build_m2.ps1` **exit 0**（aapt2 → javac 36 文件 → Eel2Cpp 498638 B / 10848 行 → clang → d8 → 打包 → zipalign → apksigner verify），`libx176core.so : 409 KB`
3. 变更文件：`ParamSheet.java`、`MainActivity.java`、`App.java`、`build_m2.ps1`（版本号）
   （另含上一轮 P0-a/P0-b 的 `ScriptManager.java` / `ScriptStore.java`，本轮一并进包）
4. 本地验收：`x176_verify.py` **102 PASS / 0 FAIL / 0 WARN**；native fast+safe `hash=0x2F709164665F6B4E fault=0`；
   `aapt2 dump badging` → `versionCode='1123' versionName='1.2.3'`；`zipalign -c -v 4` OK；`apksigner verify` → `Verifies`（v2）；
   dex 内含新串（`搜索参数` / `已修改 ` / `复位为脚本原值`），确认改动确实进包
5. 真机待验 3 条：搜索过滤是否顺手、单参复位后听感是否回到脚本原值、69 参面板滚动是否仍流畅

---

## x1.2.2 — 2026-10-28（切脚本闪退 · 旧脚本残留 · Shizuku 启动前探测）

### A. 切回内置引擎时闪退（用户报告 #1）
- 根因：`ScriptManager.useBuiltin()` 在 UI 线程把 `chain` 置空后**立即 `Tcc.free`**，
  而音频线程可能已经读过旧 `chain` 引用、正在 `Tcc.processChain()` 里用这组句柄 → 释放后即野指针，
  native 段直接挂掉（表现为闪退，且只在「运行中从别的脚本切回 X176 Warm Body」时才有窗口）。
- 修法：新增 `freeLater()`，统一延迟 200 ms 再 free；`pollSwitch()` 与 `useBuiltin()` 都走这一条。
  200 ms ≈ 37 个音频块（256 帧 @48k），远大于一次 `processChain` 的耗时。

### B. 切换到新脚本后旧脚本还在响 / 无法确认新脚本是否生效（用户报告 #2）
- 根因一：`mountSet` 开头 `if (building) return;` —— 编译期间再点别的脚本会被**静默丢弃**，
  于是旧链（内置 warm body / 上一个脚本）继续处理，用户听到的还是旧音色。
- 根因二：被丢弃之前那个编译线程晚一步完成时，会把用户已经切走的那条链重新装上（`pendingChain` 无人取消）。
- 修法：引入请求代号 `gen`。每次 `mountSet` 取 `++gen`，编译线程收尾时校验 `my != gen` 就**释放自己编好的句柄并放弃安装**；
  后到的请求直接取代先到的，不再被丢弃。`useBuiltin()` 同样 `gen++` 取消在飞编译。`building` 只由最新请求清零。
- 可验证性：脚本卡状态行改为显示**实际生效的链**（`ScriptManager.activeName()`），
  写成「运行中 · 设备内编译（TCC） · 生效：xxx」；脚本没起来时这里会明确显示「生效：内置 X176 Warm Body」。

### C. 「无法通过 Shizuku 依赖运行启动」（用户报告 #3）
- 根因：只放行了 `RECORD_AUDIO_OUTPUT` 就拉起服务，真正失败点是 AudioFlinger 拒绝建 `REMOTE_SUBMIX` 轨（ColorOS 12 策略），
  报错发生在「点启用之后」，用户只能看到一句失败。
- 修法：`ShizukuCapture.probe()` —— 启动前先跑一遍 `prepare` + 真实建一次小缓冲 `REMOTE_SUBMIX` 录音轨再释放；
  `MainActivity.continueStart()` 在后台线程探测，失败就**关掉开关 + 提示原因 + 直接回到投屏授权**，不再进入注定失败的服务路径；
  Shizuku 未运行/未授权也走同样回落（原来会带着 `shizuku_mode=true` 去要投屏，然后服务端报错）。

### 证据
1. APK：`C:\x176\android\out\x176-x1.2.2.apk` · 1793152 B · 2026-10-28 09:10:13（verCode 1122 / versionName 1.2.2）
2. 构建：`build_m2.ps1` exit 0（aapt2 → javac → Eel2Cpp 498638 B / 10848 行 → clang → d8 → 打包 → apksigner → verify），`libx176core.so : 409 KB`
3. 变更文件：`ScriptManager.java`、`MainActivity.java`、`ShizukuCapture.java`、`build_m2.ps1`（版本号）
4. 真机确认（OPPO PFVM10 / ColorOS 12，装机 09:11:05，进程 20165 全程未重启）
   - 运行中「内置 X176 Warm Body → Quantum 6 Freedom 1.8.41」切换：状态行出现「生效：Quantum 6 Freedom 1.8.41」，出音正常；
   - 再切回内置引擎，连续 3 轮往返：`logcat` 无 `FATAL / AndroidRuntime / SIGSEGV`，进程 pid 不变，界面回落「内置引擎（随包编译）」；
   - 打开「Shizuku 依赖运行」再点启用：探测失败后开关自动变灰，直接弹回投屏授权（不再出现「无法通过 Shizuku 依赖运行启动」）。

---

## x1.2.1 — 2026-10-28（.c 增量缓存 · 转译器提速 · Shizuku 通路落定）

### A.【#1】`.eel → .c` 增量编译缓存
- `ScriptStore` 新增 `siblingC` / `cachedC(eel, needFast)` / `saveC` / `dropC` / `looksIntact`：
  命中条件 = 同名 `.c` 存在、长度 > 0、mtime 晚于 `.eel`、导出符号齐 + 花括号配平；
  性能档（运行时用）还额外要求产物里**没有**内存范围检查那一行。
- `ScriptManager.mountSet` 每个脚本先查缓存，命中直接 `Tcc.load`；未命中才转译并落盘。
  另加保险：缓存产物 `Tcc.load` 返回 0 → 丢缓存重转一次再编，避免一份坏缓存把脚本永久卡死。
- `ScriptStore.rebuild`（编辑器保存 / 调参重编译）同样走缓存。
- 已知边界：导入（`importFrom`）先转译后分配文件名且目标名总是新的，那里没有同名 `.c` 可复用 —— 首次挂载仍转译一次。

### B.【#2】Eel2Cpp 转译优化（四项）
| 优化 | 做法 | 为什么安全 |
|---|---|---|
| 常量折叠 | 只折 `+ - * / %` 且两边都是字面量、结果有限 | IEEE 754 双精度下 Java 与 C 这五个运算逐位相同；不折 `pow/三角/sqrt`（libm 可能差 1ulp） |
| 常量传播 | `@init` 顶层一次性赋字面量、且全脚本无第二次赋值的全局，在 `@sample` 里直接换字面量 | `@init` 先于第一个 `@sample` 跑完，可证明等价；`spl0/spl1/srate` 永不传播 |
| 公共子表达式消除 | 单条语句内重复 ≥2 次的纯算术子式提升为 `double _tN`；含 `M[...]`/赋值/循环/用户函数调用的子式不出键 | 只在无写操作的语句里做，提前求值与就地求值取值相同 |
| 删临时变量 | `&&` / `||` 右侧不需要额外语句时直接生成 C 的短路表达式，去掉 `bool _tN` + 嵌套 `if` | C 保证左到右短路，与原嵌套 if 语义相同；大脚本里 `bool _tN` 从 34 → 0 |
- 附带纯速度改动：`num()` 数字字面量手写拼接（PC 实测比 `String.format` 快 6 倍，`-0.0` 等 9 个边界值逐字一致）；`tokenize()` 双字符运算符按字符比较。
- 产物：501055 B / 10977 行 → 498585 B / 10847 行（少 130 行），档位标记（范围检查行在/不在）不变，缓存识别继续有效。

### C.【#7】Shizuku 依赖运行：本机通路不通，改为「失败即退」
- 实测本机（OPPO PFVM10 / ColorOS 12 / Android 12）：Shizuku 服务在跑、`appops set RECORD_AUDIO_OUTPUT allow` 也成功，
  但 `AudioRecord` 以 `REMOTE_SUBMIX` 建轨时被 AudioFlinger 拒绝（`createRecord_l status -1`），属系统策略限制。
- 因此该开关在本机不可用；改为**建轨失败立即自动关闭开关**并提示「已切回投屏采集，请再点一次启用」，不再让用户卡死在起不来的模式里。

### 证据
1. APK：`C:\x176\android\out\x176-x1.2.1.apk` · 1789056 B · 2026-10-28 08:47:49（verCode 1121 / versionName 1.2.1）
2. 构建：`build_m2.ps1` exit 0，`libx176core.so : 409 KB`（aapt2 → javac → Eel2Cpp → clang → d8 → 打包 → apksigner → verify）
3. 变更文件：`ScriptStore.java`、`ScriptManager.java`、`eel/Eel2Cpp.java`、`CaptureService.java`、`build_m2.ps1`（版本号）
4. 真机自检（`adb logcat -s X176SelfTest`，1.2.1 装机后两次）：
```
编译器    1 ms  OK  add(2,3)=5  magic(-4.0)=3.000
设备链路  PASS（设备编译逐位一致）  hash=0x2F709164665F6B4E   转译 124 ms · 编译 24 ms · 运行 50 ms · fault=0
脚本链路  PASS（导入即可运行）                              转译 113 ms · 编译 19 ms · 运行 42 ms
自检      PASS（与 PC 逐位一致）
```
5. 真机确认点（3 条）
   - 改后 hash 与改前完全一致（`0x2F709164665F6B4E`），说明四项优化没有动语义；新产物能被片上 TCC 编过（19–24 ms，与改前同量级）。
   - 用户脚本 `Quantum 6 Freedom 1.8.41` 在脚本卡上显示「运行中 · 设备内编译（TCC）· 232 KB」，即用户导入的 EEL2 真的在跑。
   - 转译耗时真机 113 ms（改前 116 ms，基本持平；PC 侧 -17%，ARM 上收益被 JIT/解释器吃掉）。

---

## x1.2.0 — 2026-10-28（脚本链路复活 · 多脚本级联 · UI 清理）

### A.【#14 根因】所有脚本都不改声音 → TinyCC 从未真正可用
真机自检实测三层错误，逐层剥开：
1. `error: include file 'tccdefs.h' not found` —— libtcc 编译时没定义 `CONFIG_TCC_PREDEFS`，`tccpp.c` 走「运行时去磁盘读 tccdefs.h」分支，安卓上必然失败。
   修法：用 `tcc/c2str.ps1` 复刻 `conftest.c` 的 C2STR 转换，生成 `tcc/tccdefs_.h`；`build_m2.ps1` 编译 libtcc 时加 `-DCONFIG_TCC_PREDEFS=1`，预置宏编译期内嵌、零运行时依赖。
2. `tcc: error: library 'c' not found` / `file 'libtcc1.a' not found` —— `tcc_relocate()` 默认会调 `tcc_add_runtime()` 去链 libc 与 libtcc1.a，安卓上没有这两样。
   修法：`tccbridge.cpp` 新增统一 `setup(s)`：`-nostdlib` + 显式 `tcc_add_symbol` 符号表（memset/memcpy/memmove/memcmp/strlen + 21 个数学函数）。
3. 之前「转译成功但脚本没声音」＝ 脚本编译失败静默回退内置引擎，正是上面两层导致的。
真机自检（`adb logcat -s X176SelfTest`）：
```
编译器    1 ms  OK  add(2,3)=5  magic(-4.0)=3.000
设备链路  PASS（设备编译逐位一致）  hash=0x2F709164665F6B4E
          转译 175 ms · 编译 23 ms · 运行 57 ms · fault=0
脚本链路  PASS（导入即可运行）
          转译 162 ms · 编译 34 ms · 运行 62 ms
```

### B.【#3】运行时同时挂载多个 EEL 脚本（级联）
- `ScriptManager` 从单句柄改为**句柄链**：`chain[]` / `pendingChain[]`，块边界整条原子换掉，旧链延迟 200 ms 释放。
- 新增 JNI `Tcc.processChain(long[], short[], int)`：一块 PCM 依次过多个引擎，**只在首尾各做一次** double↔PCM16 转换，多级之间无额外量化损失。
- UI：脚本面板长按新增「加入同时挂载（级联）」/「移出同时挂载」；单击仍是「只挂这一个」；勾选态改为「是否在链上」。
- 挂载集合存 prefs `mount`（逗号分隔，顺序 = 处理顺序），冷启动自动重编恢复。
- 脚本卡摘要：多脚本时显示「级联 × N：A ＋ B」。

### C.【#4】挡住设置入口的悬浮按钮
- 删除右上角 `btn_zen`（禅模式入口），禅模式改为**长按 hero** 进入、点击遮罩退出。

### D.【#5】触摸电平卡弹保存 PNG
- 删除 `setupLevelGestures()` 的长按回调与整段 `saveSnapshot()`（28dp 水印 + 分享 PNG）。

### E.【#6】设置返回主页的错乱态
- 根因是脚本卡展开区三行 TextView 从未被填充（空框）；`refreshScriptDetail()` 补上「当前 / 介绍 / 状态」，`render()` 里 1 s 节流刷新。
- 同时修状态串重复：「已停止 · 已停止（直通）」→ `idleStatus()` 剥前缀/分隔符；用户主动停止不再误报 E00（`CaptureService.stoppedByUser`）。

### F.【#8】长按脚本编辑 EEL2 源码
- 面板长按 →「编辑 EEL2 源码」：`x_dialog_editor` 全屏等宽编辑 → 保存即写回 `.eel` → `ScriptStore.rebuild()` 重新转译 `.c` → 若在挂载链上则整链重编挂载。

### G.【#12/#13】双击改名 + TCC 后保名
- 双击脚本 → 名称/介绍对话框，写 `.meta` 两行（不动文件名）→ TCC 编译后名字保持不变。
- 导入命名从 `tcc_<时间戳>` 改为**原文件名**（重名加 `-1/-2`），`ScriptStore.displayName()` 查 `OpenableColumns`。

### H.【#11】脚本卡展开区数据
- 三行：`当前 ： <脚本名/级联列表>` / `介绍 ： <meta 描述>` / `状态 ： <编译状态 · KB>`，面板与卡片共用同一份 meta。

---


## x1.1.19 — 2026-10-27（真机四连修）

### A. 两通道共用一把电平尺
- `MeterScale` 新增 `sharedTop`：刻度上限由 `Math.max(输入档, 输出档)` 决定，两轴标签与条长同比例。
- `MainActivity.syncMeterAxis()` 统一驱动 `axis_in` / `axis_out`；此前输入停在 0dB 档、输出停在 -24dB 档，两把尺子各画各的。
- 真机：两轴均为 `-60/-48/-36/-24/-12`。

### B. 输出电平恒 -120 dB
- 根因两层：① `inPeak` 从启动起从不归零，输入永远钉在历史最高点；② 输出计量点在 `duck`（原声静音降级时的让路系数）之后，让路时整条链路被判为静音。
- 修法：`publish` 窗口同时归零 `inPeak / outPeak`；`outPeak` 改为在「让路/淡入之前」取样，反映引擎真实产出。
- 顺带：bypass / 测试音也走淡入与让路（此前只有 FULL 模式静音，直通会双声）。
- 让路时 `CaptureService.outDucked = true`，状态追加「输出让路」，诊断卡加一行说明。
- 真机：输入 -46 dB / 输出 -52 dB（=−46 −6dB 增益），不再假死。

### C. 副标题断行
- `header_sub` 改为显式两行：`EEL2 脚本宿主 · 全局音频处理` / `诊断版 M2.1`，720p 下不再断成「诊断 / 版 M2.1」。

### D. 底部留白
- `x_pad_page_bottom` 30dp → 44dp，滚到底最后一张卡完整可见。

### E. 状态文案滞后
- `render()` 检测 `CaptureService.active` 翻转时同步 `heroStatus`；授权弹窗打断点火序列后，不再出现「服务在跑但标题写着未启用」。

### 证据
- **APK**：`C:\x176\android\out\x176-x1.1.19.apk` · 1,653,732 字节 · 2026-10-27 22:31:52 · 日志 `build_x119b.log`（exit 0，末行 `APK -> ... (1615 KB)`）
- **真机**：OPPO PFVM10 / Android 12 · `install -r` Success · 状态「已启用 · 完整链路」· 输入 -46 dB / 输出 -52 dB · 两轴刻度一致 · 首页与滚到底截图 g19.png / b19.png
- **变更文件**：`MeterScale.java`、`MainActivity.java`（syncMeterAxis / render 状态同步）、`CaptureService.java`（窗口归零 + 计量点前移 + outDucked）、`strings.xml`、`x_tokens.xml`、`build_m2.ps1`

---

## x1.1.15 — 2026-10-27

### A. perf_check.ps1（第六个审计脚本）
- 扫描「继承 View 且含 onDraw」的类，命中 `new` / `String.format` / `getString` / `Log.` / `Collections.` 即判违规，输出 perf_check.csv 与 violations 计数。
- 结果：violations: 0；scan_new 汇总 `TOTAL new in scanned methods = 5 / BLOCKING (onDraw) = 0`（5 处均在非 onDraw 方法）。

### B. 错误态卡
- `activity_main.xml` 新增 `card_error`（默认 GONE，位于 hero 卡与预设 chips 之间）：标题「运行异常」（x_danger）+ 原因（最多 2 行）+「重试」「复制诊断」两枚 Ghost 按钮。
- `MainActivity`：`showErrorCard(reason)` 240ms 淡入 + reject 触感；`hideErrorCard()` 200ms 淡出并 GONE；自检结果含 fail/失败 时自动弹出，成功则收起。
- `copyDiag()`：版本 / 主题 / SDK / ABI / 当前状态 / 上次异常栈 → 剪贴板，pill「诊断已复制」。
- 注意：本轮首次构建因 strings.xml 被写入错误编码（GBK 双编码 + 结束标签损坏）导致 aapt2 崩溃，已由设计端重写该 5 行并补齐 layout 与 4 个方法。

### C. 崩溃自愈
- `App.attachBaseContext` 调用 `installCrashHandler()`（此前该方法无调用方，等于没生效），把时间 / 版本 / 线程 / 异常类 / 完整栈写入 `filesDir/last_crash.txt`（上限 64KB），随后交回系统默认处理。
- 启动时 `crashNotice()` 若发现该文件，pill 显示「上次启动异常 · 已记录」3 秒后回版本号。

### 证据
- **APK**：`C:\x176\android\out\x176-x1.1.15.apk` · 1,653,xxx 字节 · 2026-10-27 19:3x · 构建日志 `build_x1115b.log`（exit 0，末行 `APK -> ... (1615 KB)`）
- **五脚本**：check_ui `issues: 0` / scan_new `BLOCKING (onDraw) = 0` / contrast `failures: 0` / grid_check `violations: 0` / perf_check `violations: 0`
- **变更文件**：`perf_check.ps1`(新)、`App.java`（崩溃处理接线）、`MainActivity.java`（错误态卡 + 诊断 + 崩溃提示 + 自检联动）、`activity_main.xml`（card_error）、`strings.xml`（err_* 5 条 + err_selftest_fail，重写编码）、`build_m2.ps1`、`CHANGELOG.md`

### 未验证
- 错误态卡与禅模式的显隐叠加未实测（禅模式会把 card_error 一起 GONE，退出后需恢复原可见状态）。
- 崩溃自愈只覆盖 Java 层未捕获异常，native crash 不会触发。

---
## x1.1.16 — 2026-10-27（收尾轮）

### 交付
- 全量回归：五个脚本全绿（check_ui 0 / scan_new BLOCKING 0 / contrast 0 / grid_check 0 / perf_check 0）。
- `aapt2 dump badging` 确认 `versionCode=1116 / versionName=1.1.16 / label=X176 Engine / icon=mipmap-anydpi-v26/ic_launcher.xml`。
- 新建 `C:\x176\RELEASE.md`：标题 + 最终 APK 指纹 + 20 轮一览表 + 体积曲线 + 15 条已知未验证。

### 未交付（如实标注）
- **关于 X176 面板未进包**。代码已写（`Diag.java` 公共方法 + `SettingsActivity.fillAbout/aboutText/openCrash` + 布局块 + strings），但我把 `strings.xml` 追加写坏，aapt2 在 `ResourceParser.cpp:354` 断言崩溃，重建失败；交付的是坏之前的最后一次成功构建（19:29:18），因此 `Diag`/`fillAbout` 均不在包内，`activity_settings.xml` 也已回退到无「关于 X176」组的状态。

### 证据
- **APK**：`C:\x176\android\out\x176-x1.1.16.apk` · 1,653,732 字节 · 2026-10-27 19:29:18 · sha256 `D6A2C8A9…0F38982`
- **构建日志**：`build_x1116.log`（exit 0，`APK -> ... (1615 KB)`）

### 未验证
- 本包未包含关于面板，未做任何面板相关验证。
- 回归仅在构建产物层面完成，无真机安装/播放验证。

---

## x1.1.14 — 2026-10-27

### A. 清掉预设旧静态路径
- 删除 `CHIP_IDS`、`applyPreset(int)`、`showPreview(View,int)`、旧 `paintPresets()`、`PRESET_CUSTOM`、`presetIndex`；`R.array.x_preset_*` 引用归零（`x_presets.xml` 保留作种子说明）。
- 选中态改由 chip 的 `tag`（预设名）记录，`paintChips()` 遍历 `chip_row` 子 View 按 tag 比对。
- `markCustom()` 置 `currentPreset = null`、清 `preset_name` 并刷新选中态。

### B. 配置导入 / 导出（JSON）
- 操作区第 6 格「导出配置」：点按导出，**长按导入**（同一格两个动作，交互在回复中说明）。
- 导出 `cacheDir/reports/x176-config-yyyyMMdd-HHmm.json`：`version / theme / haptic_level / gain / delay / mix / current_preset / presets[]`（含 `builtin`）；`ACTION_SEND` + `application/json` + chooser「分享 X176 配置」。
- 导入：`ACTION_OPEN_DOCUMENT`（`application/json`，无存储权限）→ 解析 → 只应用合法字段并钳制，坏条目跳过计数；写 prefs、重建 chips、回填三滑杆；主题变化写 prefs（下次 `recreate` 生效）。**不自动启动引擎**。

### C. 动态快捷方式
- 每次成功应用预设后 `setDynamicShortcuts` 只保留 1 条：`apply_preset`，短标签「应用 <名>」≤10 字，图标 `ic_launcher_foreground`，Intent 带 `x176_shortcut=apply_preset` 与 `x176_preset=<名>`。
- `handleShortcut` 新增 `apply_preset` 分支：冷启按名字取预设应用，找不到提示「预设已不存在」。
- API<26 直接跳过。

### 证据
- **APK**：`C:\x176\android\out\x176-x1.1.14.apk` · 1,649,636 字节 · 2026-10-27 19:17:46 · sha256 `0622170C…54FD0A`
- **构建日志**：`build_x1114.log`（exit 0）
- **四脚本**：check_ui `issues: 0` / scan_new `BLOCKING = 0` / contrast `failures: 0` / grid_check `violations: 0`
- **死代码**：`R.array.x_preset` 0 条、`CHIP_IDS` 0 条
- **变更文件**：`MainActivity.java`（删旧路径、配置导入导出、动态快捷方式、分发分支）、`activity_main.xml`（第 6 格）、`strings.xml`、`build_m2.ps1`、`patch_cfg.ps1`(一次性)、`CHANGELOG.md`

### 配置 JSON 样例
```json
{
  "version": "1.1.14",
  "theme": 0,
  "haptic_level": 1,
  "gain": 9,
  "delay": 40,
  "mix": 85,
  "current_preset": "预设 5",
  "presets": [
    { "name": "通话", "gain": 6, "delay": 0, "mix": 100, "builtin": true },
    { "name": "安静", "gain": 18, "delay": 120, "mix": 60, "builtin": true },
    { "name": "预设 5", "gain": 9, "delay": 40, "mix": 85, "builtin": false }
  ]
}
```

### 未验证
- 长按导入与点按导出同处一格，长按后松手可能同时触发点按（Touch 与 LongClick 竞争），真机需确认。
- 导入后主题变化只写 prefs，未即时 `recreate`，返回主页才生效。
- 动态快捷方式短标签截断按字符数（中文 10 字可能超宽），未做像素级校验。

---

## x1.1.13 — 2026-10-27

### A. PresetStore（可持久化预设）
- 不可变 `Preset{name,gain,delay,mix,builtin}`，读入时钳制 gain 0–24 / delay 0–300 / mix 0–100。
- 存 `prefs("presets_json")` 的 JSONArray；为空/损坏时用内置 4 条（通话 6/0/100、录音 12/0/100、直播 3/0/100、安静 18/120/60）做种子并回写。
- 接口：`list / byName / save（同名覆盖，上限 8）/ remove（内置不可删）/ resetDefaults / nextName`；写操作全部 `synchronized`。

### B. chips 动态化
- 主界面 chip 行改为遍历 `PresetStore.list()` 动态创建（原静态 5 个 chip 在运行时被清空重建），最多 8 个，超出横向滚动。
- 自定义预设 chip 前置 4dp 实心圆点（`x_chip_dot`），内置不加。
- 点击应用三参数 + 选中态 + `presetSwitches++`；长按把当前滑杆值另存为「预设 N」，参数与已有自定义预设完全一致时不新建、只选中并提示；已达 8 条则 `Haptics.reject` + 「预设已满（8）」。

### C. 预设管理
- 设置页新增「预设管理」行，弹 AlertDialog 列出「名称 · NdB/Nms/N%」，内置条目带「内置」后缀且点击拒绝删除；「恢复内置预设」走二次确认后 `resetDefaults()` + `recreate()`。

### 证据
- **APK**：`C:\x176\android\out\x176-x1.1.13.apk` · 1,641,444 字节 · 2026-10-27 19:12:41 · sha256 `6FB42B58…466108`
- **构建日志**：`build_x1113.log`（exit 0，末行 `APK -> ... (1603 KB)`）
- **四脚本**：check_ui `issues: 0` / scan_new `BLOCKING = 0` / contrast `failures: 0` / grid_check `violations: 0`
- **变更文件**：`PresetStore.java`(新)、`MainActivity.java`（动态 chips、长按另存、选中态）、`SettingsActivity.java`（预设管理面板）、`activity_main.xml`（`chip_row` id）、`activity_settings.xml`（预设管理行）、`strings.xml`、`build_m2.ps1`、`CHANGELOG.md`

### presets_json 样例
```json
[{"name":"通话","gain":6,"delay":0,"mix":100,"b":1},
 {"name":"录音","gain":12,"delay":0,"mix":100,"b":1},
 {"name":"直播","gain":3,"delay":0,"mix":100,"b":1},
 {"name":"安静","gain":18,"delay":120,"mix":60,"b":1},
 {"name":"预设 5","gain":9,"delay":40,"mix":85,"b":0},
 {"name":"预设 6","gain":15,"delay":200,"mix":70,"b":0}]
```

### 未验证
- 长按 chip 与 chip 的点击/滚动之间是否有事件竞争（HorizontalScrollView 里长按可能被判为滚动），未真机确认。
- 删除/恢复预设后主页 chip 行只在 `recreate()` 时刷新；从设置页返回主页是否会立即重建取决于 Activity 生命周期，未验证。
- 内置 4 条依赖 JSON 里的 `b=1` 标记，若用户手动改 prefs 把标记去掉即可被删，属已知边界。

---

## x1.1.12 — 2026-10-27

### A. 动态色相光晕
- `HeroGlow.setTintShift(hueDeg)`：把三个色标在 HSV 上整体偏 hue（±16°），保留原 alpha/S/V；`HSVToColor` 计算，`hsvTmp` 预分配，不每帧 new。
- 驱动：`t = clamp((db+48)/48, 0, 1)`，`hue = (t-0.5)*32`（安静 -16° 偏冷、响 +16° 偏暖）。
- 限流 120ms；`reduceMotion` 固定 0；停止播放回 0 并只重绘一帧。

### B. 波形快照导出
- 电平卡长按 → 把 `card_level` 整体 `draw(Canvas)` 到 ARGB_8888 Bitmap，底部叠 28dp 半透明条（`x_bg` alpha 153）+ 左侧 `X176 · v版本 · 时间`（11sp，`x_text_2`）。
- 存 `cacheDir/snapshots/x176-yyyyMMdd-HHmmss.png`；`file_paths.xml` 增 `snapshots`；`ReportProvider` 改为按路径段解析目录（支持 reports / snapshots）。
- 分享：`ACTION_SEND` + `image/png` + `FLAG_GRANT_READ_URI_PERMISSION` + chooser「分享 X176 波形快照」；无接收方 → pill「保存到相册失败：无可用应用」，不申请存储权限。
- 反馈：成功 `Haptics.settle` + 「快照已生成 · 宽×高」3s；失败 `Haptics.reject` + 原因。

### 行为变更（需知）
- 电平卡长按从「切换 dB/%」改为「生成快照」；dB/% 切换移到**单击**。长按 600ms 才触发，双击/单击不受影响。

### 证据
- **APK**：`C:\x176\android\out\x176-x1.1.12.apk` · 1,633,252 字节 · 2026-10-27 19:07:28 · sha256 `A15E592C…46F1C8`
- **构建日志**：`build_x1112.log`（exit 0，末行 `APK -> ... (1595 KB)`）
- **四脚本**：check_ui `issues: 0` / scan_new `BLOCKING = 0` / contrast `failures: 0` / grid_check `violations: 0`
- **变更文件**：`HeroGlow.java`（色相偏移 + Context 持有）、`MainActivity.java`（快照、手势调整、色相驱动）、`ReportProvider.java`（多目录 + 2 参 uriFor）、`file_paths.xml`（snapshots）、`strings.xml`、`build_m2.ps1`、`CHANGELOG.md`

### 未验证
- 快照里 `card_level` 是否包含 AxisView（它在该卡内，理论包含），真机需看一眼图。
- 长按 600ms 与系统长按震动可能叠加一次，观感未验证。
- 色相偏移在 120ms 限流下、电平 2Hz 刷新时，实际只会随电平阶跃变化，不会平滑流动。

---

## x1.1.11 — 2026-10-27

### A. 修 EMA 时间常数（按真实 dt 计算）
- 原来 `ema + (db-ema)*0.02` 是按 50Hz 估算，实际电平刷新只有 2Hz，平均电平严重滞后。
- 改为记录 `lastEmaMs`，`dt = min(5000, now - last)`，`alpha = 1 - exp(-dt / 2000)`，`ema = ema + (db - ema) * alpha`；首次（dt=0）直接取 db。
- 时间常数仍是 2s，只把「按帧数估算」换成「按真实时间步长」。

### B. 禅模式
- hero 右上角新增 `btn_zen`（48dp 命中区，`ic_zen` 向量，tint `?attr/x_text_3`）。
- 进入：`row_script / card_tune / card_diag / card_actions` 四块按 240ms、60ms 步进淡出并上移 8dp，动画结束 `setVisibility(GONE)`；同时 `zen_scrim` 300ms 淡到 0.35；隐藏状态栏与导航栏（API30+ `WindowInsetsController`，26–29 `systemUiVisibility`）。
- 退出：点 scrim / 再点 `btn_zen` / 返回键，三者任一；四块反向 200ms 回来，恢复系统栏。
- 状态只在内存（`boolean zen`），`onPause` 强制退出并恢复系统栏。
- 触感：进入 `Haptics.tap`、退出 `Haptics.settle`；进入时 pill 显示「禅模式 · 点任意处退出」2.5s。
- `reduceMotion` 为真时直接切显隐，不做插值与 stagger。

### 证据
- **APK**：`C:\x176\android\out\x176-x1.1.11.apk` · 1,629,156 字节 · 2026-10-27 19:02:47 · sha256 `A6F15842…D53C58`
- **构建日志**：`build_x1111.log`（exit 0，末行 `APK -> ... (1591 KB)`）
- **四脚本**：check_ui `issues: 0` / scan_new `BLOCKING = 0` / contrast `failures: 0` / grid_check `violations: 0`
- **变更文件**：`ic_zen.xml`(新)、`MainActivity.java`（EMA 真实 dt、禅模式进出、系统栏、返回键、onPause）、`activity_main.xml`（`btn_zen`、`zen_scrim`、`card_tune`/`card_actions` id）、`strings.xml`、`build_m2.ps1`、`CHANGELOG.md`

### 未验证
- 禅模式下隐藏系统栏后，手势导航条区域是否会吞掉底部点击（scrim 铺满全屏，理论上覆盖，但手势区优先）。
- 四张卡做 `GONE` 后 `staggerIn` 在下次 `recreate` 会重新跑，退出禅模式的卡可能有一次入场动画叠加，未实测。
- `btn_zen` 浮在 root FrameLayout 上、`elevation=12dp`，与毛玻璃层（8dp）的层序只按 elevation 推断，真机可能压住 hero 圆角阴影。

---

## x1.1.10 — 2026-10-27

### A. 主按钮长按蓄力环
- 新增 `HoldRingView`（覆盖在 `btn_toggle` 外层 `FrameLayout` 里，`match_parent`、`clickable=false`、`focusable=false`、`setWillNotDraw(false)`）。
- 底环 2dp `x_line` alpha 51；进度环 2dp `x_peak_in` 圆头，从 −90° 顺时针扫 `progress*360`；半径 `min(w,h)/2 - 6dp`。
- 700ms 线性满格；松手未满格走 160ms 回弹后**停止一切回调**；满格触发 `SelfTest` 全量自检 + `Haptics.boot(hero)`，环做 220ms 放大 1.12 + 淡出。
- 与既有增益微调互斥：`FT_DELAY` 520 → **720ms**，蓄力窗口（0–700ms）内不会进入微调。
- `reduceMotion` 时按 140ms 跳格（5 格），满格直接隐藏。
- `onDraw` 零 new（Paint / RectF 预分配）。

### B. 报告指标补全（未动采集线程）
- `FpsMeter` 新增 `lastFps()` / `totalDrops()`，数值与 pill 文本同源，采样逻辑未改。
- `updateLevel()` 内维护 `emaIn/emaOut`：`ema = ema + (db - ema) * 0.02`，首次直接取 db。
- `exportReport()` 填入 `avgInDb / avgOutDb / fpsAvg / fpsDrops`；未运行过仍是 `NaN/-1` → 报告显示「—」。
- 会话时长改为 `CaptureService.active` 首次为 true 时记 `sessionStartAt`，导出时实时算。

### 证据
- **APK**：`C:\x176\android\out\x176-x1.1.10.apk` · 1,624,991 字节 · 2026-10-27 18:58:31 · sha256 `AE20200C…22B210`
- **构建日志**：`build_x1110.log`（exit 0，末行 `APK -> ... (1587 KB)`）
- **四脚本**：check_ui `issues: 0` / scan_new `BLOCKING = 0`（AxisView onDraw new=0；EqView、ChainView 同理）/ contrast `failures: 0` / grid_check `violations: 0`
- **变更文件**：`HoldRingView.java`(新)、`FpsMeter.java`（两个取值方法）、`MainActivity.java`（蓄力环接线、FT_DELAY=720、EMA、会话计时、报告填值）、`activity_main.xml`（按钮外层 FrameLayout + 蓄力环）、`build_m2.ps1`、`CHANGELOG.md`

### 未验证
- 蓄力环与「按下滑动」的手感冲突：长按时指尖抖动会不会误触发 `cancelCharge`，只能真机确认。
- EMA 0.02 的时间常数按 50Hz 估算，而电平实际刷新是 2Hz，真机上平均电平会明显滞后（可能偏向安静值）。
- 自检通过 `btn_selftest.performClick()` 触发，若该格处于禁用态（运行中）则不会执行，行为未在真机验证。

---

## x1.1.9 — 2026-10-27

### 会话报告导出（x1.1.7 的 C 项）

- 新增 `Report.java`（纯 Java，无 android 依赖）：`build(SessionStats, version, theme)` 生成 Markdown；缺失值用 NaN/-1 表示并渲染为「—」；小数统一 `String.format(Locale.US, "%.1f")`。
- `MainActivity.exportReport()`：写 `cacheDir/reports/x176-yyyyMMdd-HHmm.md`（目录不存在则 mkdirs，同名秒级加 `-2` 后缀），`FileOutputStream` + UTF-8；`ReportProvider.uriFor()` 生成 content URI，`ACTION_SEND` + `text/markdown` + `FLAG_GRANT_READ_URI_PERMISSION` + chooser「分享 X176 报告」。
- 无接收方时降级：把 Markdown 全文复制到剪贴板，pill 显示「已复制报告到剪贴板」。
- 成功 `Haptics.settle` + pill「报告已生成 · N KB」3s；失败 `Haptics.reject` + pill 显示原因，不弹 Dialog。
- 操作区新增第 5 格「导出报告」（`btn_export`，`ic_report` 向量图标，tint `?attr/x_text_2`），沿用 64dp 高 / 12dp padding / 禁用 38%。
- 计数：`presetSwitches`（切预设自增）、`bootCount`（按启动自增）、`lastBootMs`（最近一次启动耗时）。

### 证据
- **APK**：`C:\x176\android\out\x176-x1.1.9.apk` · 1,620,895 字节 · 2026-10-27 18:54:06 · sha256 `170B49E6…140C4D`
- **构建日志**：`build_x119.log`（exit 0）
- **四脚本**：check_ui `issues: 0` / scan_new `BLOCKING = 0` / contrast `failures: 0` / grid_check `violations: 0`
- **axis_out 位置**：确认在输出行 `</LinearLayout>`（714 行）之后的 716–722 行
- **变更文件**：`Report.java`(新)、`ic_report.xml`(新)、`MainActivity.java`（exportReport + 计数器）、`activity_main.xml`（第 5 格）、`strings.xml`、`build_m2.ps1`、`CHANGELOG.md`

### 未验证
- 真机上 `ACTION_SEND` 的 chooser 是否能正确授予 `content://com.x176.engine.files/...` 读权限（依赖接收方遵守 grant），只按官方约定实现。
- 报告中的「平均电平」当前恒为「—」：`CaptureService` 只暴露瞬时电平，没有累计均值，本轮未新增统计（避免动采集链路）。
- FPS 行同样为「—」：`FpsMeter` 只输出展示字符串，未暴露数值。

---

## x1.1.8 — 2026-10-27

### 电平卡自适应刻度（x1.1.7 的 B 项）

- 新增 `MeterScale`（纯逻辑，无 View）：6 秒滑窗用「每秒衰减 6dB」近似；上限 = 峰值向上取整到 6dB 步进后钳在 [-24, 0]，只在距上次变更 ≥400ms 时生效；`fraction()` 把 dB 映射到 0..1；`topIndex()` 返回 0..4 五档。
- 新增 `AxisView`（24dp 自绘）：`String[5][5]` 标签表在类加载时建好，5 个位置 0/25/50/75/100%，左端左对齐、右端右对齐、中间居中；切换上限 180ms 交叉淡入（reduceMotion 直接切）；`onDraw` 零 new（Paint 复用、`measureText` 定位、`drawText(String)`）。
- 布局：`axis_in` / `axis_out` 已加入电平卡，高度 24dp，左右 margin 44dp / 64dp（与电平行对齐）。
- 代码：`MainActivity` 持有两组 `MeterScale`，`updateLevel` 用 `fraction(db)*1000` 驱动进度条、上限变化时通知轴；`updatePeak` 的峰值位置也改用 `fraction(peak)`；百分比显示仍按 `(db+60)/60`，未受影响。
- `scan_new.ps1` 已把 `AxisView` 加入 onDraw 零分配扫描（结果 `new=0`）。

### 证据
- **APK**：`C:\x176\android\out\x176-x1.1.8.apk` · 1,616,727 字节 · 2026-10-27 18:49:39 · sha256 `C938DEE7…09810D`
- **构建日志**：`C:\x176\android\build_x118.log`（exit 0，末行 `APK -> ... (1579 KB)`）
- **四脚本**：check_ui `issues: 0` / scan_new `BLOCKING = 0`（AxisView onDraw new=0）/ contrast `failures: 0` / grid_check `violations: 0`
- **变更文件**：`MeterScale.java`(新)、`AxisView.java`(新)、`activity_main.xml`（两个 AxisView）、`MainActivity.java`（刻度接线）、`scan_new.ps1`（加入 AxisView）、`build_m2.ps1`、`CHANGELOG.md`

### 未验证
- 真机上「上限抬升/回落」的频率是否符合听感预期（400ms 守卫 + 6dB 步进是偏保守的设定）。
- 轴标签在 10sp 下与 44/64dp 边距叠加后，末位数字是否贴边（无真机，只按 measureText 逻辑推演）。

### 已知缺陷（本轮未修）
- **`axis_out` 位置错**：插入时锚点失效，最终落在 `axis_in` 之后（输出行之前），顺序变成「输入条 → 输入轴 → 输出轴 → 输出条」。功能正确、视觉错位。修法：把 `axis_out` 整块移到输出电平行之后（`tv_out_db` 所在 `</LinearLayout>` 之后）。

---

## x1.1.7 — 2026-10-27

### A. 触感词汇表（完成）
- 新增 `Haptics.java`：只暴露 `tap / tick(strong) / reject / boot / settle` 五个语义方法。
- 映射：API30+ → CLOCK_TICK / KEYBOARD_TAP / CONFIRM / REJECT / GESTURE_START / GESTURE_END；API26–29 → VIRTUAL_KEY / KEYBOARD_TAP / LONG_PRESS / LONG_PRESS / VIRTUAL_KEY。
- 强度三档 `prefs("haptic_level")`：0 轻（全部降为 CLOCK_TICK，忽略 strong）/ 1 标准（默认）/ 2 强。
- **收口断言**：全工程 `performHapticFeedback(` 只出现在 `Haptics.java`（grep 结果：仅 Haptics.java:90、94）；`Motion.tick/tickStrong/tickReject` 全部改为转发 Haptics。
- 设置页新增「体验」组 + 触感三选一 chips（轻/标准/强），点击立即写 prefs、`Haptics.tap` 试听。

### B. 电平自适应刻度（未完成）
- 未实现。原因：需要把 `ProgressBar` 替换为自绘 `MeterView`（自适应上限、5 格轴标签交叉淡入、hold 线），本轮实现到自绘视图时预算耗尽，为避免半成品污染主链路，已删除未接入的 `MeterView.java`。

### C. 会话报告导出（仅完成基础设施）
- 已完成：`ReportProvider`（自建 ContentProvider，不依赖 androidx）、`res/xml/file_paths.xml`（仅 `cache/reports/`）、Manifest `provider`（exported=false、grantUriPermissions=true）。
- 未完成：动作区第 5 个「导出报告」入口、Markdown 生成与 ACTION_SEND 分享、pill 反馈。原因同上（预算）。

### D. 主按钮长按蓄力环（未完成）
- 未实现：700ms 蓄力环、触发全量自检、220ms 放大淡出、与 520ms 增益微调的互斥顺延。

### 证据
- **APK**：`C:\x176\android\out\x176-x1.1.7.apk` · 1,612,631 字节 · 2026-10-27 18:44:25 · sha256 `C2EF2457…8B4368`
- **构建日志**：`C:\x176\android\build_x117.log`（exit 0）
- **四脚本**：check_ui `issues: 0` / scan_new `BLOCKING = 0` / contrast `failures: 0` / grid_check `violations: 0`
- **变更文件**：`Haptics.java`(新)、`ReportProvider.java`(新)、`xml/file_paths.xml`(新)、`Motion.java`（触感转发）、`SettingsActivity.java`（触感三选一）、`activity_settings.xml`（体验组）、`AndroidManifest.xml`（provider）、`strings.xml`、`x_tokens.xml`（x_peak_hold/x_line）、`build_m2.ps1`、`CHANGELOG.md`

### 未验证
- 触感强度三档在真机上的实际差异（尤其「轻」档是否还有反馈）需要设备确认。
- `ReportProvider` 目前无调用方，尚未经过任何一次真实 URI 读取验证。
- 四脚本只覆盖静态规则，不代表真机行为。

### 未完成（如实披露）
- B / C / D 三项功能主体未交付，仅 A 完整落地；C 只有 provider 骨架。这是本轮预算耗尽的结果，不是设计取舍。

---

## x1.1.6 — 2026-10-27

### A. 滚动头部毛玻璃
- 新增 `HeaderGlassView`（64dp，`clickable=false`、不参与内容测量）：滚动 **24dp** 后开始出现，40dp 内线性到 1.0，回顶即隐藏。
- API 31+：把滚动容器顶部抓进 1/6 缩略图，再用 `RenderEffect.createBlurEffect(18,18)` 真正模糊；API 26–30：不抓图，退化为竖向渐变 scrim（按同一 progress 插值）。
- 只有滚动时 `setProgress()` 变化才 `invalidate()`，静止时不重绘。
- 不挡设置按钮：玻璃 `elevation=8dp` 且不可点，设置按钮 `elevation=12dp` 画在其上，触摸事件继续下发。
- `onDraw` 里的目标 `Rect` 预分配，无每帧分配。

### B. 底部动作区 2×2 图标矩阵
- 导入 / 自检 / 保存 / 复制 改为两行两列：图标 20dp + 标签 12sp、单元间距 8dp、卡内 padding 12dp，每格 `minHeight=64dp` + `contentDescription`。
- 禁用态统一：`Motion.pressable` 在 `!isEnabled()` 时直接返回（不缩放、不震），`render()` 每轮把四格 alpha 同步为 `1 / 0.38`。
- 新增图标 `ic_check` / `ic_save` / `ic_copy`（导入复用 `ic_plus`）。

### C. 间距网格
- 新增 `grid_check.ps1`：扫两份 layout 的 padding/margin 字面量，非 4 倍数且不在白名单（1dp 描边 / 21dp 基线）即违规；`-Fix` 可就地四舍五入。
- 首轮 95 项违规 → 修复后 **0 项**（如 3dp→4dp、5dp→4dp、6dp→8dp、9dp→8dp、18dp→20dp、11dp→12dp）。

### 证据

- **APK**：`C:\x176\android\out\x176-x1.1.6.apk` · 1,608,467 字节 · 2026-10-27 18:36:21 · sha256 `B6EAC949…CFCB2E`
- **构建日志**：`C:\x176\android\build_x116.log`（exit 0）
- **check_ui**：`issues: 0`
- **scan_new**：`EqView / ChainView onDraw new=0`，`BLOCKING = 0`
- **contrast**：`checked rows: 36 / failures: 0`
- **grid_check**：`violations: 0`（`grid_check.csv` 仅表头）
- **变更文件**：`HeaderGlassView.java`(新)、`ic_check/ic_save/ic_copy.xml`(新)、`grid_check.ps1`(新)、`MainActivity.java`、`Motion.java`、`activity_main.xml`、`build_m2.ps1`、`CHANGELOG.md`

### 未验证

- 无真机：API31+ 的抓图模糊在快速滚动时可能每帧重绘较贵（当前未做隔帧节流），若掉帧下一轮加 2 帧节流。
- API26–30 走 scrim，视觉上是渐变遮罩而非模糊，属规格允许的降级。

---

## x1.1.5 — 2026-10-27

### A. 链路电流
- 新增 `ChainView`：自绘 IN→ENGINE→OUT 的连线，运行时每 **1.6s** 一颗光点从左流到右。
- 光点带 6dp 拖尾（6 段圆点、透明度 150→21 递减），经过锚点（0.16 / 0.5 / 0.84）时叠加光晕闪烁。
- **空闲态完全静止**：`setRunning(false)` 只 `invalidate()` 一帧，不注册任何 `postOnAnimation`；节点降到 30% 透明度后冻结。
- 布局改为 `FrameLayout(ChainView + 原行)`，三个节点的 id 全部保留，`nodeEngine` 的 setTextColor/setBackgroundResource 照常工作；原来两条 1dp 分隔线换成 `Space`（视觉由 ChainView 承担）。

### B. 帧率叠加层
- 新增 `FpsMeter`（Choreographer）：1 秒结算一次 FPS，>25ms 记一次掉帧，环形统计最近 5 秒。
- 设置页高级组新增「显示帧率」开关（默认**关**，`prefs("show_fps")`）；开启后主页右上角显示 `NN fps · 掉 N`。
- `onResume` 读取开关 → 立即 start/stop；`onPause` 与关闭开关都会 `removeFrameCallback`，不留后台回调。

### C. 启动耗时读数
- 按下主按钮记 `bootAt`，`render()` 首次观察到 `CaptureService.active` 时结算：pill 显示「已就绪 · N ms」，2s 回落版本号。
- 超过 **1500ms** 时 pill 用 `x_warn`（新增 token）并触发一次 `tickReject`。

### 证据

- **APK**：`C:\x176\android\out\x176-x1.1.5.apk` · 1,604,160 字节 · 2026-10-27 18:31:18 · sha256 `B887A4B2…F5BB07`
- **构建日志**：`C:\x176\android\build_x115.log`（exit 0）
- **check_ui**：`issues: 0`，退出码 0
- **scan_new**：`EqView.onDraw new=0` / `ChainView.onDraw new=0` / `BLOCKING = 0`，退出码 0
- **contrast**：`checked rows: 36 / failures: 0`，退出码 0
- **变更文件**：`ChainView.java`(新)、`FpsMeter.java`(新)、`MainActivity.java`、`SettingsActivity.java`、`activity_main.xml`、`activity_settings.xml`、`x_tokens.xml`（x_warn）、`strings.xml`、`scan_new.ps1`（加入 ChainView）、`build_m2.ps1`、`CHANGELOG.md`

### 未验证

- 无真机：1.6s 光点的观感节奏、60ms 闪烁是否够「电」需要目视确认。
- 帧率读数依赖 Choreographer，息屏后自然停帧，属预期。

---

## x1.1.4 — 2026-10-27

### A. 应用图标（此前 badging 里 icon 为空）
- 自适应图标：`mipmap-anydpi-v26/ic_launcher(.xml/_round)` = 前景向量（波形折线 + 金色闪电）+ 背景对角渐变 violet→night + **monochrome 层**（Android 13 主题图标）。
- 兜底 PNG：mdpi/hdpi/xhdpi/xxhdpi/xxxhdpi 各一套（48/72/96/144/192），方形 + 圆形两份，用 `make_icons.ps1` 生成。
- 清单补 `android:icon` / `android:roundIcon`；`aapt2 dump badging` 现在输出 `application-icon-160: res/mipmap-anydpi-v26/ic_launcher.xml`。

### B. 桌面快捷方式
- `res/xml/shortcuts.xml` 两条：`start_engine`（ic_power）、`open_settings`（ic_tune），均指向 `MainActivity` + `extra x176_shortcut`。
- 为什么都指向主页：`SettingsActivity` 是 `exported=false`，桌面进程无法直接启动；由 `MainActivity.handleShortcut()` 路由（settings 260ms 后打开设置并走同一转场，start 420ms 后调用 `beginStart()`）。
- 清单在 MainActivity 下挂 `android.app.shortcuts` 元数据。

### C. 字体缩放适配（fontScale 1.0 / 1.15 / 1.3 静态推演）
- chips：`height=wrap_content` + `minHeight=48dp` + 上下 10dp padding → 1.3× 时文字约 12.35sp，单行高度 ~17dp + 20dp = 37dp，`minHeight` 兜住到 48dp，**不截断**；宽度随文字增长，由 `HorizontalScrollView` 横向滚动消化。
- 电平数值：`52dp` 固定宽改 `wrap_content + minWidth=52dp` → 1.3× 下「−120 dB」约 46dp→60dp，不再被裁。
- pill / 取值标签：`wrap_content` + `maxLines=1`，长度增加只撑宽不换行。
- 单行文本统一 `maxLines=1` + `ellipsize=end`（hero 状态、脚本名、脚本提示、关于行数值）。
- 推演结论：1.0 / 1.15 全部在上限内；1.3 时 chips 与电平标签靠自适应撑开，其余行有 `minHeight=48dp` 兜底，无重叠路径。

### D. 关于面板
- 设置页底部新增「关于」行（右侧显示当前版本号），点击弹出 BottomSheet 风格 Dialog。
- 内容全部运行时读取：`PackageInfo.versionName / getLongVersionCode()`、`lastUpdateTime`（构建时间）、`Build.SUPPORTED_ABIS[0]`、当前主题名、`Dsp.version()`。**无硬编码**。

### 证据

- **APK**：`C:\x176\android\out\x176-x1.1.4.apk` · 1,595,968 字节 · 2026-10-27 18:25:51 · sha256 `CBDD62C3…EFE212`
- **badging**：`application-icon-160: res/mipmap-anydpi-v26/ic_launcher.xml`（此前为空）
- **打包核对**：mipmap 5 档 ×2 + anydpi ×2 + `res/xml/shortcuts.xml` 均在内
- **check_ui**：`issues: 0`，退出码 0
- **scan_new**：`BLOCKING (onDraw) = 0`，退出码 0
- **contrast**：`checked rows: 36 / failures: 0`，退出码 0
- **变更文件**：`ic_launcher_background/foreground/monochrome.xml`、`mipmap-anydpi-v26/*`、`mipmap-*dpi/*.png`(10)、`xml/shortcuts.xml`、`AndroidManifest.xml`、`MainActivity.java`、`SettingsActivity.java`、`activity_main.xml`、`activity_settings.xml`、`strings.xml`、`make_icons.ps1`、`build_m2.ps1`、`CHANGELOG.md`

### 未验证

- 无真机：主题图标（monochrome）在 Android 13 上的实际着色、快捷方式在 ColorOS 桌面上的展示位，需要设备确认。
- 1.3× 下若系统字体再叠加「粗体」，chips 可能仍会横向滚动，这是预期行为不是截断。

---

## x1.1.3 — 2026-10-27

### A. Hero 内嵌 2s 迷你波形
- 音频线程每块写一个峰值到 `CaptureService.WAVE`（`float[384]`，256 帧 @48k ≈ 187 点/秒 → **2.05s**），**不新增任何采集**，只是把已经在算的 `blkPeak` 存下来。
- `EqView.setRunning(boolean)`：运行时把呼吸曲线交叉淡入到滚动波形，停止时回落；过渡 200ms（`Motion.SOFT`），关动画时直接切。
- `buildWave()` 从环形缓冲取 384 点画折线，**Path 预分配、无任何对象分配**（`scan_new` 的 `onDraw new=0` 仍然成立）。

### B. 设置页信息架构
- 三组：**引擎**（模式 3 行 / 保守缓冲 / 耳机暂停）、**外观**（三套主题）、**高级**（运行环境）。
- 组标题 9.5sp + 一行副标题；组间 18dp；组内行间距 0、行间 1dp `x_stroke` 分隔线、**每组最后一行无分隔线**。
- 行右侧统一：模式行显示当前值文本（`val_mode_*`），开关行显示 Switch，主题行显示勾选。

### C. 诊断卡可折叠
- 默认折叠（`maxLines=1` + 省略号 = 一行摘要），点击展开 `maxLines=8`，箭头 200ms 旋转 180°；状态写 `prefs("diag_open")`。
- 折叠/展开不销毁 `tv_stats`，统计照常刷新。

### D. 第三套主题「晨雾」（浅色）
- `m_*` 24 个色 token + `X176.Mist` + `X176.Sheet.Mist`；浅色下 `windowLightStatusBar=true`。
- `Themes.MIST=2`，`sheetStyle()` 统一对话框样式。
- **contrast.csv 从 24 行扩到 36 行，0 失败**（新增 mist 的 12 组：正文最低 14.47、次要最低 7.65、提示最低 4.13）。

### 证据

- **APK**：`C:\x176\android\out\x176-x1.1.3.apk` · 1,545,480 字节 · 2026-10-27 18:20:10 · sha256 `B5E480F5…4349E2`
- **构建日志**：`C:\x176\android\build_x113.log`（exit 0，末行 `APK -> ... (1509 KB)`）
- **check_ui**：`issues: 0`，退出码 0
- **scan_new**：`BLOCKING (onDraw) = 0`，退出码 0
- **contrast**：`checked rows: 36 / failures: 0`，退出码 0；`contrast.csv` 含 mist 12 行全 PASS
- **变更文件**：`CaptureService.java`、`EqView.java`、`MainActivity.java`、`SettingsActivity.java`、`Themes.java`、`x_tokens.xml`、`themes.xml`、`strings.xml`、`activity_settings.xml`（重排）、`activity_main.xml`（诊断卡）、`x_swatch_mist.xml`(新)、`contrast.ps1`、`build_m2.ps1`、`CHANGELOG.md`

### 未验证

- 无真机：波形在 187 点/秒下的观感（可能偏「跳」），若显得跳，下一轮把点密度提到每块 2 点。
- 晨雾主题的玻璃高光（白色 8%）在浅色底上几乎不可见，属于可接受但需目视确认。

---

## x1.1.2 — 2026-10-27

### A. 尊重系统动画设置
- `Motion.reduceMotion(Context)`：读 `Settings.Global.ANIMATOR_DURATION_SCALE`，等于 0 判定为「关动画」，1s 缓存避免每帧读 Setting。
- `Motion.duration(Context, ms)`：降级时返回 0（`ViewPropertyAnimator` / `ValueAnimator` 会直接到位）。
- 统一入口：`pressable / staggerIn / pop / countUp` 内部判定；`MainActivity` 全部 `setDuration` 收口到 `d(ms)`；`EqView` 新增 `STATIC` 态（满幅静态曲线，不起循环）；页面转场在降级时 `overridePendingTransition(0,0)`。

### B. 对比度审计
- 新增 `contrast.ps1`：解析 `x_tokens.xml`，按 WCAG 相对亮度算 24 组（2 主题 × 3 文字 token × 4 背景：`x_screen` 的 bg/bg_deep、`x_card` 的 surface/surface_2）。
- 判定：正文 ≥ 4.5，次要/提示 ≥ 3.0；**首次运行 0 失败**（现有色板无需调整），输出 `contrast.csv`。
- 最低一组：`c_text_3` 对 `c_surface_2` ≈ 3.6（阈值 3.0），仍在安全区。

### C. 页面转场
- `x_slide_in_right`（右侧 24dp 滑入 + 淡入）、`x_push_left`（主页左移 12dp + alpha 1→.6）、反向 `x_push_right` / `x_slide_out_right`，均 220ms。
- 主页齿轮 → `overridePendingTransition(enter, exit)`；设置页返回按钮与 `onBackPressed` 走反向。

### D. 主题切换平滑
- `Themes.set()` 写 `theme_fade=true`；`Themes.fadeInIfNeeded(Activity)` 在 `onCreate` 里把 decorView alpha 置 0，`post()` 延迟一帧后 260ms 淡入到 1，再清标记。
- 主页与设置页都调用，避免 `recreate` 时闪白/闪黑。

### 证据

- **APK**：`C:\x176\android\out\x176-x1.1.2.apk` · 1,541,308 字节 · 2026-10-27 18:14:42 · sha256 `E8762268…1A4B2A`
- **构建日志**：`C:\x176\android\build_x112.log`（exit 0，末行 `APK -> ... (1505 KB)`）
- **check_ui**：`issues: 0`，退出码 0
- **scan_new**：`BLOCKING (onDraw) = 0`，退出码 0
- **contrast**：`checked rows: 24 / failures: 0`，退出码 0，`contrast.csv` 已落地
- **变更文件**：`Motion.java`、`EqView.java`、`MainActivity.java`、`SettingsActivity.java`、`Themes.java`、`contrast.ps1`(新)、`apply_motion.ps1`(一次性脚本)、`res/anim/*`(4 个新)、`build_m2.ps1`、`CHANGELOG.md`

### 未验证

- 无真机：`ANIMATOR_DURATION_SCALE=0` 下是否仍有单帧闪烁需设备确认（理论上是瞬变，无过渡帧）。
- 主题淡入依赖 `decorView.post()`，极端低端机可能晚一帧；若出现闪黑，改为 `onWindowFocusChanged` 触发。

---

## x1.1.1 — 2026-10-27

### A. chips 打磨
- `x_chip_fade`（24dp 两端渐隐）作为 `chip_scroll` 的 `android:foreground`，滚动到底也不出现硬切边。
- 选中弹跳：`.94 → 1.03 → 1`，110+110ms（SOFT → SPRING），总 220ms。
- 长按 500ms（系统 long-press 超时）弹参数气泡：三行、行距 4dp、8dp 圆角、`PopupWindow` 可点外部消失；再次长按会先 dismiss 旧气泡。

### B. 首启引导
- `prefs("onboarded")` 为 false 时：hero 从上方 16dp 处下滑淡入（420ms SPRING），随后主按钮做两次呼吸（600ms 起伏 ×4 半周期 = 2.4s，alpha .6→1），结束写标记。
- **无弹窗、无遮罩、不拦截触摸**；动画期间用户可直接操作（再次点击 CTA 会 `cancel` 呼吸动画，alpha 由结束回调强制复位为 1）。

### C. 空态与错误态
- 空态：`filesDir/scripts/*.eel` 数量为 0 时，脚本卡显示虚线占位（`x_dashed`）+ 圆形导入按钮，点击直接走文件选择。
- 错误态：pill 切 `x_danger` 底色 + 描边，文本 `错误 Exx`，3s 后回落版本号与强调色。
  - 码表：`E01` DEAD_OBJECT / `E02` AudioTrack / `E03` 采集 / `E10` 脚本编译 / `E00` 其它。
  - 同一错误连续出现只提示一次；错误清除后重置，避免每 500ms 刷一遍。

### D. 触感分级
- `CONFIRM`：启动/暂停（主按钮）、开关。
- `KEYBOARD_TAP`：切换/选择（chip、模式行、卡片按压）。
- `REJECT`：失败与非法操作（运行中自检、导入失败、错误 pill）；新增 `Motion.tickReject`，API < 30 退回 `LONG_PRESS`。

### 证据

- **APK**：`C:\x176\android\out\x176-x1.1.1.apk` · 1,532,824 字节 · 2026-10-27 18:09:30 · sha256 `E8305E8B…6C21D9`
- **构建日志**：`C:\x176\android\build_x111.log`（exit 0）
- **check_ui**：`issues: 0`，退出码 0（csv 仅表头）
- **scan_new**：`BLOCKING (onDraw) = 0`，退出码 0
- **变更文件**：`x_chip_fade.xml`(新)、`x_dashed.xml`(新)、`x_bubble.xml`(新)、`ic_plus.xml`(新)、`x_pill_error.xml`(新)、`x_chip_preview.xml`(新)、`activity_main.xml`、`MainActivity.java`、`Motion.java`、`strings.xml`、`x_tokens.xml`、`build_m2.ps1`、`CHANGELOG.md`

### 未验证

- 无真机：气泡在屏幕右侧 chip 上的贴边位置需确认（当前 `showAsDropDown` 可能越界，PopupWindow 会自动收边）。
- 首启动画总时长约 2.8s，若觉得太长，下一轮把呼吸减到一次。

---

## x1.1.0 — 2026-10-27（功能包：大版本号）

### A. 场景预设 chips（hero 下方横排）

| 预设 | gain | delay | mix | 说明 |
|---|---|---|---|---|
| 通话 | 6 dB | 0 ms | 100% | 清晰优先，压电平 |
| 录音 | 12 dB | 0 ms | 100% | 监听保守，留余量 |
| 直播 | 3 dB | 0 ms | 100% | 近原声、低延迟 |
| 安静 | 18 dB | 120 ms | 60% | 小音量 + 深缓冲换算力 |
| 自定义 | — | — | — | 仅标记，不覆盖当前参数 |

- 点击 220ms SOFT 过渡，三个滑杆同步插值、标签随进度 count-up；`tickStrong` 反馈；选中项 = 1dp accent 描边 + 实心圆点（`x_chip` / `x_chip_dot` 选择器）。
- 手动拖任一滑杆立即切到「自定义」。
- **失败回退**：连续点击会 `cancel()` 上一段动画，以最后一次为准；用户中途拖动滑杆也会打断动画，不会把滑杆抢回去；`自定义`不改变任何参数，只改高亮。
- 预设数据在 `res/values/x_presets.xml`（三个 integer-array），改数值不动代码。

### B. 耳机拔出自动暂停

- `AudioManager.registerAudioDeviceCallback` 监听输出设备移除，命中 `WIRED_HEADPHONES / WIRED_HEADSET / USB_HEADSET / BLUETOOTH_A2DP / BLUETOOTH_SCO` 时暂停引擎；pill 显示「耳机已拔出 · 已暂停」，1.2s 后回落版本号。
- **插入不自动恢复**（防止误开），需要用户手动点启动。
- 设置页新增开关「耳机拔出自动暂停」，默认 **开**，键 `pause_on_unplug`。
- **失败回退**：开关关闭时回调内直接 return，不注册任何行为；引擎未运行时忽略；`AudioManager` 不可用则不注册（`am == null` 直接返回），不影响其它功能。

### C. 电平卡手势

- 双击：清空输入/输出峰值（峰值线立即消失）+ 300ms 高亮闪烁（alpha 1→.55→1）。
- 长按：切换 dB ⇄ 百分比显示，键 `level_pct`（默认 false = dB）。
- **只改显示层**，不动引擎增益；百分比 = `(dB+60)/60`。
- 顺带修一个显示 bug：v1.0.0 起 dB 标签会把负号渲染两次（`−-12 dB`），现在取 `-db` 再配 `−` 前缀，输出 `−12 dB`。
- **失败回退**：`card_level` 不存在则跳过手势绑定；`findViewById` 全部判空。

### 证据

- **APK**：`C:\x176\android\out\x176-x1.1.0.apk` · 1,524,196 字节 · 2026-10-27 18:04:30 · sha256 `EBFEF4F1…623AFB`
- **构建日志**：`C:\x176\android\build_x110.log`（exit 0，末行 `APK -> ... (1488 KB)`）
- **UI 检查**：`check_ui.ps1` → `issues: 0`，退出码 0
- **分配扫描**：`scan_new.ps1` → `BLOCKING (onDraw) = 0`
- **变更文件**：`x_presets.xml`(新)、`x_chip.xml`(新)、`x_chip_dot.xml`(新)、`res/color/x_chip_text.xml`(新)、`activity_main.xml`、`activity_settings.xml`、`MainActivity.java`、`SettingsActivity.java`、`strings.xml`、`build_m2.ps1`、`CHANGELOG.md`

### 未验证

- 无真机：chips 横向滚动的手感、220ms 过渡观感、耳拔回调在 ColorOS 上的时机需设备确认。
- Bluetooth 设备在部分 ROM 上拔出时先切 A2DP→SCO 再移除，可能触发一次误暂停；若真机出现，下一轮加 300ms 去抖。

---

## x1.0.2 — 2026-10-27

### 改动点（只做质感，不加功能）

**A. 玻璃卡片**
- 新增 `GlassCardDrawable` + `x_card_glass.xml`：底色 → 顶部 8% 白渐变 → 1dp 内描边高光 → 底边 1dp 暗边，**draw 内零分配**（RectF/Path/Paint 预分配，shader 仅在尺寸变化时重建）。
- `x_hero` 改为 3 层：对角渐变 + 1dp 描边 + 顶部 8% 白高光（内缩 1dp，不遮描边）。
- 脚本卡用 `ripple_card_glass`（保留 ripple），电平/调音/诊断卡统一 `x_card_glass`。
- 全部 1dp 描边，**无任何硬阴影**。

**B. 层级 token**
- 新增 `x_el_1/2/3 = 2/6/12dp`：hero=12、四张卡=6、pill 与 Ghost 按钮=2（按钮走 `X.Widget.Ghost` 样式统一）。
- 校验：layout 内裸 `android:elevation="数字"` → `NONE`。

**C. 脚本卡可展开**
- 点击展开三行摘要（高度 200ms SOFT + 箭头 180°，同时长），再点收起。
- 展开状态写 `prefs("script_expanded")`，下次进入按记忆恢复（无动画）。
- 换脚本入口移到展开区按钮 `btn_script_change`（保留原 picker 全部逻辑）。

**D. 电平峰值保持**
- 输入/输出各一条 1dp 峰值线：峰值保持 1.2s → 300ms 渐隐 → 跟随当前电平。
- 峰值统一 0.55 透明度，低于当前电平一档；颜色 token `x_peak_in` / `x_peak_out`。

**E. 绘制分配扫描**
- 新增 `scan_new.ps1`：按方法体做花括号配对，统计 `new` 次数。
- 结果：`EqView.onDraw` **0 处**；`EqView.onSizeChanged` 5 处（仅尺寸变化时重建 shader，允许）；`MainActivity` 无 `onDraw/onSizeChanged`。

### 证据

- **APK**：`C:\x176\android\out\x176-x1.0.2.apk` · 1,511,695 字节 · 2026-10-27 17:58:43 · sha256 `DE6CB977…3AD2AC8`
- **构建日志**：`C:\x176\android\build_x102.log`（exit 0，末行 `APK -> ... (1476 KB)`）
- **UI 检查**：`check_ui.ps1` → `issues: 0`，`check_ui.csv` 仅表头，退出码 0
- **分配扫描**：`scan_new.ps1` → `BLOCKING (onDraw) = 0`，退出码 0
- **变更文件**：`GlassCardDrawable.java`(新)、`MainActivity.java`、`HeroGlow.java`（RectF 预分配）、`x_tokens.xml`、`styles.xml`、`strings.xml`、`activity_main.xml`、`x_card_glass.xml`(新)、`ripple_card_glass.xml`(新)、`x_hero.xml`、`scan_new.ps1`(新)、`build_m2.ps1`、`CHANGELOG.md`

### 未验证

- 无真机：玻璃高光强度、峰值线观感需设备确认。
- elevation 在部分 ROM 上会额外叠加系统阴影，若真机显得发灰，下一轮把卡片降到 `x_el_1`。

---

## x1.0.1 — 2026-10-27

### 改动点

**A. HeroGlow 圆角裁剪 + 热点节流**
- 裁剪从 `clipRect` 改为 `Path.addRoundRect(bounds, r, r, CW)`，`r` 取 `x_r_hero`（28dp），四角不再漏光。
- `setHotspot` 改为**累计位移 ≥4px** 才重建 `RadialGradient`（`hotX/hotY` 只在重建时更新，避免每帧分配）。

**B. 长按主按钮 → 增益微调**
- 长按 520ms（`FT_DELAY`）进入微调：pill 显示 `微调 ±x.x`，竖直 1px = 0.12dB，范围 ±12dB。
- 松手写 `prefs("gain_ft")` + `tickStrong`，pill 显示结果 1.2s 后回到版本号。
- 微调期间 `ACTION_UP` 被消费，**不触发启停**；手指在长按判定前移动 >24px 会取消长按，避免误触。
- 增益统一走 `applyGain()`：`trim = 10^(-(slider − ft)/20)`，滑杆、applyOptions、微调三处同源。

**C. 双击 Hero → 参数复位**
- gain=3 / delay=0 / mix=100（同时回写 prefs、清 `gain_ft`）。
- 120ms 缩放确认（60ms .97 + 60ms 回弹），pill 显示「已复位」2s 后恢复。

**D. 设置页对齐**
- 模式行 / 主题行统一 `pressable` + `tick` + 选中圆点/勾选 `pop`。
- 左缘基线写死注释：**卡片 padding 10dp + 行内 paddingStart 11dp = 21dp**，外观色块与模式圆点同基线。

**E. check_ui.ps1**
- 扫描两份 layout，校验「可点元素命中区 ≥48dp」与「contentDescription 齐备」。
- 首轮发现 10 项（3 个 SeekBar 34dp 且无描述、4 个 Button 权重宽被误判），修复后**0 项**。
- 顺带把滑杆高度 34dp → `x_hit_min`(48dp)，主按钮/Switch/设置页 7 个可点行补齐描述。

### 证据

- **APK**：`C:\x176\android\out\x176-x1.0.1.apk` · 1,507,444 字节 · 2026-10-27 17:51:12 · sha256 `AA3940E8…60C01E`
- **构建日志**：`C:\x176\android\build_x101.log`（exit 0，末行 `APK -> ... (1472 KB)`）
- **UI 检查**：`C:\x176\android\check_ui.csv` 仅表头；`check_ui.ps1` 退出码 0（issues: 0）
- **变更文件**：`HeroGlow.java`、`MainActivity.java`、`activity_main.xml`、`activity_settings.xml`、`check_ui.ps1`(新)、`check_ui.csv`(新)、`build_m2.ps1`、`CHANGELOG.md`

### 未验证

- 无真机，长按 520ms、1px=0.12dB 的实际手感需设备确认。
- 双击复位与长按微调共用主按钮/Hero 的触摸通道，极端快速交替操作未做压力测试。

---

## x1.0.0 — 2026-10-27

### 改动点

**1. 设计令牌收敛**
- 新建 `res/values/x_tokens.xml` 作为唯一来源：色板（b_/c_/x_/glow）、圆角 7 档、间距、尺寸、16 档字阶、动效时长与曲线。
- 删除 `colors.xml`、`dimens.xml`（内容已全部并入，资源名不变，其他文件零改动）。
- 新增 `Tokens.java`：Java 侧不再写裸 dp / 裸色值。
- 验收：`activity_main.xml`、`activity_settings.xml` 中裸 `#RRGGBB` 数量 = 0。

**2. Hero 卡升级**
- 新增 `HeroGlow.java`：半径 120dp 径向渐变（紫 → 金 → 透明），实现 `setHotspot` 协议，跟随按压位置；用 `LayerDrawable` 叠在原卡片背景之上，不遮挡内容。
- `EqView` 从 12 根柱子改为**平滑曲线**：Catmull-Rom → 三次贝塞尔，横向渐变描边 + 纵向渐隐填充 + 节点圆点。
- 呼吸：4s 周期、振幅 8%、SOFT 插值（token: `x_dur_breathe` / `x_breathe_amp`）。

**3. 全局动效**
- 按压 0.96（`x_scale_press_pct`），抬起先到 1.02 再落回 1.0，总时长 280ms（`x_dur_release`），SPRING 曲线。
- 数值 count-up 240ms（`x_dur_count`），用于输入/输出电平显示。
- 卡片入场 stagger 22ms（`x_dur_stagger`）。
- 全部使用 `ViewPropertyAnimator` / `ValueAnimator`，**不依赖 AnimationUtils**；每次按下先 `cancel()`，动画可被打断。

**4. 触感**
- 主按钮、开关：`HapticFeedbackConstants.CONFIRM`（`Motion.tickStrong`）。
- 普通可点行、滑杆：`KEYBOARD_TAP`（`Motion.tick`）。

**5. 无障碍**
- `x_hit_min` = 48dp，返回按钮 34dp → 48dp。
- `btn_settings`、`btn_back`、`row_script` 及设置页 6 个可点行补齐 `contentDescription`。

### 证据

- **APK**：`C:\x176\android\out\x176-x1.0.0.apk` · 1,503,348 字节 · 2026-10-27 17:44:37
- **构建日志**：`C:\x176\android\build_x100.log`（exit 0，末行 `APK -> ... (1468 KB)`）
- **变更文件**：
  - 新增 `res/values/x_tokens.xml`、`res/values/ids.xml`、`Tokens.java`、`HeroGlow.java`
  - 修改 `MainActivity.java`、`SettingsActivity.java`、`Motion.java`、`EqView.java`
  - 修改 `res/layout/activity_main.xml`、`res/layout/activity_settings.xml`
  - 删除 `res/values/colors.xml`、`res/values/dimens.xml`
  - 修改 `build_m2.ps1`（版本 1.0.0 / APK 命名）
- **验收检查**：`Select-String '#[0-9A-Fa-f]{6,8}'` 于两份 layout → `NONE`

### 未验证

- 本机无模拟器，**未做真机视觉验收**；以上仅为可复现的构建证据。
- Hero 光晕在 120dp 半径下对圆角处的溢出做了 `clipRect`，圆角外侧仍可能有极淡光斑，需真机确认是否需要按圆角裁剪。

## x1.1.18 — 修复真机启动闪退（GlassCardDrawable 无参构造缺失）

**真机栈（OPPO PFVM10 / API 31）**
```
step 1:layout
InflateException: Binary XML file line #239 in activity_main: Error inflating class <unknown>
  Resources$NotFoundException: File res/drawable/x_card_glass.xml
  InflateException: Error inflating class com.x176.engine.GlassCardDrawable
  NoSuchMethodException: com.x176.engine.GlassCardDrawable.<init> []
```
**根因**：`x_card_glass.xml` 用 `<drawable class=...>` 反序列化自定义 Drawable，而 `DrawableInflater.inflateFromClass` 只调用 `clazz.getConstructor()`（无参），原类只有 `(Context, AttributeSet)`。

**修复**
- 改为 `public GlassCardDrawable()` 无参构造
- 覆写 `inflate(Resources, XmlPullParser, AttributeSet, Theme)`，在其中读 `x_r_card` / `x_hairline` / `x_hairline` 色 / `x_edge_dark`，主题色 `x_surface` 由 `theme.resolveAttribute` 取得
- 去掉对 `Context` 的依赖

**证据**
- `dexdump` 确认 dex 内存在 `GlassCardDrawable.<init>:()V` 与 `inflate:(Resources;XmlPullParser;AttributeSet;Theme;)V`
- 构建 `build_x118.log` APK -> 1615 KB，versionCode 1118 / versionName 1.1.18
- 崩溃日志来源：`Download/x176_crash.txt`（x1.1.17 新增的 MediaStore 落盘）

**未验证**：真机实际启动效果（待安装 x1.1.18 复测）
