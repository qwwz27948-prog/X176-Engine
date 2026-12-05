# X176 for Android · 发布说明

## 版本号方案（2026-11-13 起生效）

对外可见的版本号压回三段短格式：**`主.次.修订`**（修订两位补零），从 **`1.0.00`** 起，
接在老的 `1.2.5` 之后。

| 情况 | 版本号怎么动 | 例子 |
|---|---|---|
| 多个新功能 或 多个 bug 修复 | 修订 +1 | `1.0.00` → `1.0.01` |
| 同一版本只修特定 bug 并复验 | 版本号不动，加 `rN` | `1.0.01` → `1.0.01r1` → `1.0.01r2` |
| 一整批新功能（次版本） | 次 +1，修订归零 | `1.0.xx` → `1.1.00` |

- `N` 记的是**复验轮次**，不是修了几个问题：一轮里修一个还是一堆，都算同一个 `rN`。
- `versionCode` 由版本号自动推导（`10000×主 + 1000×次 + 10×修订 + N`），不再手工维护。
  `1.0.00 = 10000` 大于 `1.2.5 = 1125`，覆盖安装不会触发 `INSTALL_FAILED_VERSION_DOWNGRADE`；
  每个 `rN` 包的 verCode 也各不相同，能直接盖装。
- 出复验包：`powershell -ExecutionPolicy Bypass -File build_m2.ps1 -Rev 1`。
- 工程位置：`android/build_m2.ps1` 顶部的 `$verMajor / $verMinor / $verPatch`，改这三个数即可。

---

## x1.0.00r1 — 2026-11-14

**一句话**：控制面驱动层落地——终端可以像手指一样点、长按、双击、拖滑条、拉面板、输入文字；
仅 `-Dev` 包携带，正式包零残留。

### 新增

- **`ui.act` 七种操作**（`src-debug/.../dev/UiDriver.java`）
  `click` / `long` / `double` / `slider` / `drag` / `swipe` / `text`，全部派发真实 `MotionEvent`，
  长按与双击阈值取 `ViewConfiguration` 而不是写死；动作结束后等 idle（3 帧无重绘 + 队列空闲）
  再回响应，超时 2 s 报 `UI_TIMEOUT`。
- **id 白名单 55 条**：从 `CONTROL_MATRIX.md` 生成静态 `switch`，未知 id 直接 `ID_NOT_FOUND`，
  不接受类名或反射目标。
- **`resp.jsonl` 单行保证**：state / probe / action 写入前去掉换行，避免一条响应被拆成两行。

### 验证

| 项 | 结果 |
|---|---|
| `javac`（dev 47 文件 / release 40 文件） | exit 0 |
| `build_m2.ps1 -Dev -Rev 1` / `-Rev 1` | exit 0 / exit 0 |
| `apksigner` / `zipalign -c 4` | 两个包均 exit 0 |
| release dex | 无 `UiDriver` / `DevChannel` / `ui.act` / `cmd.jsonl` / `resp.jsonl` |
| dev dex | 上述 token 全部存在 |
| 7 个 op 协议形状（JVM，无设备） | PASS 7 / FAIL 0 |
| `contract_check.py resp` / `selfcheck` | PASS / 22 PASS |
| `x176_verify.py` | 108 PASS / 0 FAIL / 0 WARN |
| native 自检 hash | `0x2F709164665F6B4E`（未变） |

### 已知未覆盖

- 真机手感（长按是否触发、双击间隔是否被接受、drag 350 ms 是否落在微调窗口）要等 ADB 恢复。
- idle 判定用「3 帧无重绘 + 队列空闲」，纯属性动画（不产生绘制）不会被等待；出现这类状态时
  需要在对应 op 里补 `Animator` 检查。
- `invariants`（I1–I9/I12）与 `ui.frame` 是下一阶段（t14）。

---

## x1.0.00 — 2026-11-13

**一句话**：修掉「进设置页再返回，脚本卡背景比内容矮一截」；根因是自定义卡片背景 drawable 被多个视图共用。

### 改了哪些

1. **脚本卡 / 设置页卡片背景**
   `GlassCardDrawable` 补上 `getConstantState()`。它被 `ripple_card_glass` 当作子 drawable 使用，
   而 `RippleDrawable` 的 ConstantState 由系统缓存；没有 ConstantState 的子 drawable 会被
   `LayerDrawable` **按引用共享**给所有宿主，最后 layout 的视图会把 bounds 覆盖成自己的尺寸。
   现在每个视图各拿一份独立实例，背景尺寸永远等于自己的视图高度。

2. **回归门禁**
   `tools/test/x176_verify.py` 第 1 步新增一项检查：凡是嵌套在 ripple / layer-list / selector /
   inset 里的自定义 `<drawable class="...">`，Java 类必须实现 `getConstantState()`。
   本版起，这类问题在 PC 侧就会被拦下。

### 验证

```
build_m2.ps1              exit 0（javac 40 文件 / libx176core.so 409 KB）
aapt2 dump badging        versionCode 10000 / versionName 1.0.00，minSdk 26 / target 35 / arm64-v8a
apksigner verify          exit 0
zipalign -c 4             exit 0
dex                       GlassState / getConstantState FOUND；DevChannel 等调试通道 absent
x176_verify.py            105 PASS / 0 FAIL / 0 WARN / 36.3 s
native fast+safe          hash=0x2F709164665F6B4E fault=0（未变）
```

产物：`C:\x176\android\out\x176-x1.0.00.apk` ｜ **1,813,711 B** ｜ 2026-11-13 20:22:32
sha256：`9585B09E94D51A465B2FA50D590A29032307F58C88D7872E6396F15EB8881DC3`

### 版本说明

`1.2.5` 已发到设备，冻结不再重打；`1.0.00` 是「主.次.修订」新方案的首个包
（verCode 10000 > 1125，可直接覆盖安装）。

### 真机要确认

- 脚本卡：展开 → 收起 → 展开 → 进设置 → 返回，背景完整包住图标与提示行（E1）
- 设置页三张可点卡片各自背景高度正确、互不影响（E8）
- `adb logcat | grep "Invalid drawable added to LayerDrawable"` 应无输出

---

## x1.2.5 — 2026-11-13

最终 APK：`C:\x176\android\out\x176-x1.2.5.apk`
字节数：**1,809,615 B** ｜ 构建时间：2026-11-13 19:38:46 ｜ verCode 1125 ｜ versionName 1.2.5
sha256：`34A8382446ED3D38D968AFCA0AE9A4F43264A6734BCA112BC85FB278264C0C89`

**本版内容**
1. **脚本卡展开区高度不再被钉死**：`animateScriptDetail` 结束后落回终态（展开 → `WRAP_CONTENT`，
   收起 → 高度 0 且 GONE）。此前动画结束会把 `lp.height` 停在做动画那一下的整数像素上，之后永不恢复，
   摘要变长就被上一轮的像素高度裁掉。同时加了「重入保护」——连点时先摘引用再 cancel，
   不会被旧动画的 `onAnimationEnd` 回写旧终态。
2. **删除死代码** `MainActivity.writeDownloads()`（1.2.4 遗留，无调用点，`saveReport` 直接走 `DownloadsIo.save`）。
3. **版本号推进到 1125**，让 1.2.4 那次「同名不同字节」的问题不再延续（见下方勘误）。

**验收**（本机）
- `build_m2.ps1` exit 0；`libx176core.so` 409 KB；APK 1767 KB
- `x176_verify.py` **104 PASS / 0 FAIL / 0 WARN**（47.0 s）；baseline 无指标越界
- native fast/safe `hash=0x2F709164665F6B4E fault=0`（DSP 未动，语义未变）
- `versionCode='1125' versionName='1.2.5'`；`apksigner verify` 通过；`zipalign -c 4` 通过
- dex 内含 `detailAnim` / `settleScriptDetail` / `rotateScriptChevron`，**不含** `writeDownloads`，
  无 `DevChannel` / `resp.jsonl` / `cmd.jsonl` / `events.jsonl` / `Probes` 残留

**真机待验**：`tools/test/DEVICE_CHECKLIST.md` 的 E1–E7（展开区高度 / 长摘要 / 连点 / 底部裁切 / 开关行 / thumb 形状）。

---

## 勘误 · x1.2.4 的两份字节

`x1.2.4` 对外公布过一份 sha256：`5B0564B0867E03763BDD6307C19236963D3A3C3DDEA0C092085ABA0C3AA7C135`（1,805,440 B，2026-11-07 09:40 构建）。

2026-11-08 13:34 因设备侧调试通道落地（往主源码加了 `DevBridge` / `DevConfig` / `DevTap` 三个空壳）**用同一个版本号重打了一次 release**，
产生 `6635C92391BD0C2DE8C5D54DA8CA9FE217A7823F0C63E2330F60FC196036983E`（1,809,615 B）。
11-07 那一份已被覆盖，无法回溯。

后果：手里拿着 `5B0564B0…` 的评审记录再做校验会失败。本版起版本号推进到 1.2.5，此问题不再延续；
以后凡是重打包必须同步推进 `verCode`，不能再出现「同名不同字节」。

---

## x1.2.4 — 2026-11-07

最终 APK：`C:\x176\android\out\x176-x1.2.4.apk`
字节数：**1,805,440 B** ｜ 构建时间：2026-11-07 09:40:26 ｜ verCode 1124 ｜ versionName 1.2.4
sha256：`5B0564B0867E03763BDD6307C19236963D3A3C3DDEA0C092085ABA0C3AA7C135`

**本版内容**
1. 「保存报告」不再在下载里堆 `(1)(2)(3)`：同名文件走 `openOutputStream("wt")` 覆盖，提示改为「已覆盖」。
2. 崩溃副本 `x176_crash.txt` 同一条路，多次崩溃只留一份。
3. 其余同 x1.2.3（调参面板搜索/复位/计数、P0-a/P0-b、崩溃记录单一来源）。

**验收**（本机）
- `build_m2.ps1` exit 0；`x176_verify.py` 102 PASS / 0 FAIL / 0 WARN；native hash `0x2F709164665F6B4E`
- `versionCode='1124' versionName='1.2.4'`；`apksigner verify` → Verifies（v2）；`zipalign -c 4` OK
- dex 含 `已覆盖 下载/`、`已保存到 下载/`

**真机待验**：连点三次保存报告 → 只有一份且为最新内容。

---

## x1.2.3 — 2026-10-30

最终 APK：`C:\x176\android\out\x176-x1.2.3.apk`
字节数：**1,801,344 B** ｜ 构建时间：2026-10-30 17:33:53 ｜ verCode 1123 ｜ versionName 1.2.3
sha256：`D0051523A1E351088A95A9F2FBEB76BE4F93B0C5AC05841C97EA93974D98F713`

**本版内容**
1. 调参面板可用性：参数搜索（名称/注释）、单参复位「↺」、顶部「已修改 N 项 · 全部复位」。
2. 调参链路（上一轮 P0-a/P0-b 一并进包）：松手即应用 + 250 ms 防抖 + 后台写回 + 重挂载回调，失败可见。
3. 崩溃记录单一来源：`lastCrash()` 优先读 `files/last_crash.txt`，与外置 `crash.txt` 统一。
4. `App.java` 注释乱码修正。

**验收**（本机）
- `build_m2.ps1` exit 0；`libx176core.so : 409 KB`；APK 1759 KB
- `x176_verify.py` 102 PASS / 0 FAIL / 0 WARN；native fast+safe `hash=0x2F709164665F6B4E fault=0`
- `zipalign -c -v 4` OK；`apksigner verify` → Verifies（v2）
- dex 内含新串：`搜索参数` / `已修改 ` / `复位为脚本原值`

**真机待验**：搜索过滤手感、单参复位后的听感、69 参面板滚动流畅度。

---

## 历史：x1.1.16 发布说明

最终 APK：`C:\x176\android\out\x176-x1.1.16.apk`
字节数：**1,653,732 B** ｜ 构建时间：2026-10-27 19:34:26
sha256：`F8E361AD1867122D2F0F1AD6C7CFCC93C04791FA1C880A7C90AC27DCDBE87C64`

> 说明：本包**已包含**「关于 X176」面板。收尾轮曾因 `strings.xml` 被写成错误编码（GBK 双编码 + 结束标签损坏）与 `Diag.java` 带 BOM/中文串未闭合导致两次构建失败，已由设计端重写这几处源码后重新构建；以下数据取自最终成功构建。

## 20 轮一览（x1.0.0 → x1.1.16）

| 版本 | 一句话特性 |
|---|---|
| x1.0.0 | 设计令牌收敛、Hero 按压光晕、EQ 平滑曲线、全局动效与触感、无障碍底线 |
| x1.0.1 | Hero 圆角裁剪、长按增益微调、双击复位、`check_ui` 上线 |
| x1.0.2 | 玻璃卡图层、elevation 三级、脚本卡可展开、峰值保持、onDraw 零分配证据 |
| x1.1.0 | 场景预设 chips、耳机拔出自动暂停、电平卡手势、dB 负号 bug 修复 |
| x1.1.1 | chips 渐隐与气泡、首启引导、空态与错误码、触感分级 |
| x1.1.2 | 尊重系统动画开关、WCAG 对比度审计、页面转场、主题淡入 |
| x1.1.3 | Hero 2s 滚动波形、设置页三组信息架构、诊断卡折叠、第三套主题「晨雾」 |
| x1.1.4 | 自适应图标 + 单色层、桌面快捷方式、字体缩放约束、关于行 |
| x1.1.5 | 链路电流光点、帧率叠加层、启动耗时读数 |
| x1.1.6 | 顶部毛玻璃、动作区 2×2 图标矩阵、4dp 网格脚本 |
| x1.1.7 | 触感词汇表 `Haptics`（其余功能未完成） |
| x1.1.8 | 电平自适应刻度（MeterScale + AxisView） |
| x1.1.9 | 会话报告导出（Markdown + FileProvider） |
| x1.1.10 | 主按钮蓄力环、报告 EMA 与 FPS 真实值 |
| x1.1.11 | EMA 按真实 dt、禅模式 |
| x1.1.12 | 动态色相光晕、波形快照导出 |
| x1.1.13 | 可保存自定义预设（PresetStore + 动态 chips + 管理面板） |
| x1.1.14 | 清静态预设死代码、配置导入导出、动态快捷方式 |
| x1.1.15 | perf_check 审计脚本（错误卡未进包） |
| x1.1.16 | 收尾：全量回归 + 发布说明（关于面板未进包） |

## 体积曲线（x1.0.0 起）

| APK | 字节 | 时间 |
|---|---|---|
| x1.0.0 | 1,503,348 | 10-27 17:45 |
| x1.0.1 | 1,507,444 | 10-27 17:51 |
| x1.0.2 | 1,511,695 | 10-27 17:58 |
| x1.1.0 | 1,532,824 | 10-27 18:08 |
| x1.1.1 | 1,541,308 | 10-27 18:14 |
| x1.1.2 | 1,545,480 | 10-27 18:19 |
| x1.1.3 | 1,595,968 | 10-27 18:24 |
| x1.1.4 | 1,604,160 | 10-27 18:30 |
| x1.1.5 | 1,604,160 | 10-27 18:31 |
| x1.1.6 | 1,608,467 | 10-27 18:36 |
| x1.1.7 | 1,612,631 | 10-27 18:44 |
| x1.1.8 | 1,616,727 | 10-27 18:49 |
| x1.1.9 | 1,620,895 | 10-27 18:54 |
| x1.1.10 | 1,624,991 | 10-27 18:58 |
| x1.1.11 | 1,629,156 | 10-27 19:02 |
| x1.1.12 | 1,633,252 | 10-27 19:07 |
| x1.1.13 | 1,641,444 | 10-27 19:12 |
| x1.1.14 | 1,649,636 | 10-27 19:17 |
| x1.1.15 | 1,653,732 | 10-27 19:27 |
| x1.1.16 | 1,653,732 | 10-27 19:29 |

20 轮共增长 **150,384 B（+10.0%）**，单轮最大增幅在 x1.1.3（+50,488 B，波形 + 主题）。

## 已知未验证（合并去重，≤15 条）

1. 全部 20 轮均无真机验收，视觉/手感类结论均来自静态推演。
2. Hero 光晕在极低端机可能因每帧 shader 重建掉帧。
3. 禅模式隐藏系统栏后，手势导航区可能吞掉底部点击。
4. 顶部毛玻璃在 API31+ 快速滚动时未做隔帧节流。
5. 长按蓄力环与指尖抖动可能误触发回弹。
6. chips 长按与横向滚动存在事件竞争。
7. 快照是否包含 AxisView 未目视确认。
8. 长按 600ms 与系统长按震动可能叠加。
9. 色相偏移在 2Hz 电平下只能阶跃变化。
10. EMA 2s 常数为估算，实际听感滞后未测。
11. 报告 chooser 能否正确授予 content URI 权限未测。
12. 动态快捷方式短标签按字符截断，中文可能超宽。
13. 配置「点按导出/长按导入」同格存在竞争。
14. 预设删除后主页 chips 依赖 `recreate` 刷新。
15. 内置预设的 `b=1` 标记存于 prefs，手改可绕过删除保护。
