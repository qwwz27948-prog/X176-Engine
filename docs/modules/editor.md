# 脚本编辑器（文本模型 + 虚拟化渲染）

**一句话职责**：在设备上编辑任意规模的 EEL2 脚本（实测 30 万字符 / 9 千行），打开与输入都不阻塞 UI。

**能力状态**（实现 / 验证双标注，AGENTS.md §5）
- 虚拟化渲染、增量行表：Implemented / Verified（`editor.bench` + `buf.*`）
- 撤销/重做（操作日志 + 打字合并 + 组词整段一步）：Implemented / Verified-PC（`buf.undo.*` 10 项）· Unverified-真机（IME 组词提交路径需真机复认）
- 剪贴板与选择（复制/剪切/粘贴/全选/删除、双击选词、三击选行、常驻选区操作条）：Implemented / Verified-PC（`buf.word.*` 7 项）· Unverified-真机（剪贴板与多击手势需真机复认）
- 查找与替换（搜索栏、可视行高亮、回绕导航、替换/全部替换一步可撤）：Implemented / Verified-PC（`buf.find.*` 9 项）· Unverified-真机（高亮观感与输入法搜索键需真机复认）
- 选区拖拽手柄、细滚动条指示、脏状态退出确认 + 草稿保护、无改动保存门控：Implemented / Unverified-真机（纯交互，无新增 PC 判据）
- EEL2 语法高亮（行级分词 + 块注释状态机 + `ed_hl` 开关持久化）：Implemented / Verified-PC（`lex.*` 12 项）· Unverified-真机（取色观感与滚动帧率需真机复认）
- 效率：colAtX 逐字累计宽度缓存（拖选每帧零重复测量）：Implemented / Unverified-真机
- 硬键盘（Ctrl+Z/Y/C/X/V/A、Shift 扩选、词移动、Home/End/PgUp/PgDn、Tab 缩进）：Implemented / Unverified（无 BT 键盘挂机）

**入口**
- `android/app/src/com/x176/engine/TextBuffer.java` —— 文本模型（可变 char 缓冲 + 增量行索引 + 词边界/查找纯函数）
- `android/app/src/com/x176/engine/EelLex.java` —— EEL2 行级分词器（语法高亮，纯 Java 可 PC 测）
- `android/app/src/com/x176/engine/CodeView.java` —— 渲染 / 触摸 / 输入法 / 剪贴板 / 搜索 / 高亮
- `android/app/src/com/x176/engine/MainActivity.java`（`showEditor` / `promptJumpToLine`）—— 接线与保存

**对外契约**
- 输入：`.eel` 文件内容（String）→ `new TextBuffer(s)` → `CodeView.setText(buf)`
- 输出：`CodeView.getText()` 必须与实际编辑内容**逐字节一致**（保存路径直接写回）
- 状态：`Listener.onCursor(line, col, lines, chars)` 供状态栏显示；`Listener.onSelection(chars, lines)` 供选区操作条显隐与统计；`Listener.onSearch(idx, count)` 供搜索栏「第几处/共几处」；`spatialMode` 无关

**失败模式**（都真实发生过）
1. **静默变慢**：`Paint.measureText(char[], index, count)` 第三个参数是**字符数**不是结束下标。
   传错不会编译报错，只会要求塑形 (end-start) 个字符 —— 20 万字符的文件单次调用秒级，UI 线程钉死。
   → 任何 `xxx(char[], int, int)` 的 API 都要核第三参语义（`drawText` 同款）。
2. **无界遍历**：按行做测量/塑形必须先设预算。当前 `widthOf()` 单次上限 512 字符，
   `replaceContent()` 全局预算 40 万字符，`firstVisibleInLine()` 超 8192 字符改为按平均字宽估。
3. **等宽假设**：`Typeface.MONOSPACE` 只保证 ASCII 等宽，中文注释走 CJK 回退字体。
   任何"字符数 × 固定宽"的定位都会在中英混排处漂移。
4. **输入法递归**：`InputConnection.sendKeyEvent` 里调 `super` 会绕回 `View.onKeyDown`。
   编辑动作必须走共用 `handleKey()`，两边都不调 super。
5. **组词**：`setComposingText` 必须先撤掉上一次的组词区间，否则中文越打越多。
6. **点击跟随滚动**：点按后不需要 `scrollIntoView()`（点击点本来就在可视区），
   否则画面会莫名跳一下。只有程序性移动（方向键 / 提交 / 跳行）才滚。
7. **撤销回放方向**（R1 实测踩坑）：Op 记录的是「原编辑把 [start, start+removed) 换成 inserted」，
   撤销必须用 `applyRaw(start, start+inserted.length, removed)` —— removed/inserted 的**长度与内容**
   成对交换，只换内容不换长度会把删除变成再插入。`buf.undo.basic` 就是这条的哨兵。
8. **组词必须整段记一步**：候选刷新走 `replaceNoRecord`，提交（commitText / finishComposingText）
   时由 `recordExternal` 把「组词前原文 → 最终文本」记成一步。若每帧候选都进历史，
   打两个汉字产生七八条撤销记录，Ctrl+Z 一次只回退半截拼音。
9. **合并窗口以回车为边界**：`mergedInto` 任一侧含 `'\n'` 即断开 —— 连续打字合并成一步，
   但换行后的新段永远单独可撤。
10. **多击判定用系统窗口**（R2）：双按窗口必须取 `ViewConfiguration.getDoubleTapTimeout()`，
    写死常量会在部分 ROM 上与系统判定打架；位移超过 2×slop 要重新起算（两下点在不同词上不算连击）。
    三击选行**含行尾换行**，删除即整行消失 —— 不含换行的"选行"在末行与中间行行为不一致。
11. **剪贴板降级**（R2）：粘贴必须走 `coerceToText`（图片/URI 剪贴板降级成文本），
    直接 `getText()` 对非文本 clip 返回 null，表现为"点了粘贴没反应"。
12. **全部替换必须一步进栈**（R3）：逐处 `replace` 会留下 N 条撤销记录，30 万字符脚本上
    Ctrl+Z 要按几百次。`replaceAll` 先离线拼新文本，再一次 `buf.replace(0, len, sb)` —— 一步还原。
13. **搜索高亮必须有界**（R3）：高亮只扫可视行（每行 ≤64 处、长行跳过）；命中总数 `countMatches`
    封顶 5000。全量匹配表既吃内存又要在每次编辑后失效，不如按帧现扫。
14. **手柄三件套**（R4）：触控吸附半径（14dp）必须远大于视觉半径（3.5dp）；ACTION_UP 的点按分支
    必须被 `handleDrag == 0` 守卫 —— 否则轻点手柄会把选区就地清掉；端点滚出视口时 x 贴边钳制，手柄永不消失才可抓。
15. **colAtX 缓存键与失效**（R4）：缓存以 (line, lineStart, lineLen) 三元组为键，等长替换也会改内容，
    所以 `afterEdit`/`setText`/字号变化都必须整体作废（`cwLine = -1`），否则表现为选区/光标 x 漂移。
16. **高亮测量顺序**（R5）：逐 token 绘制时 x 用「上一段实测宽」累加（每字符只测一次），
    绝不能用 `xInLine(行首→token 头)` —— 那是每 token 重测一遍前缀，一行成本变成 O(tokens × 行长)。
17. **块注释状态表回退规则**（R5）：编辑后只把 `hlStateValid` 回退到 `info.firstLine`
    （之前的行状态不变，之后全部重算）；`blockEnd` 必须处理 inBlock=true 入口（闭合行先找 `*/`），
    否则块注释后的每一行都会「永远在注释里」。

**验证**

| 命令 | 判据 |
|---|---|
| `python tools/test/x176_verify.py --skip-native` | JVM 段 0 failed；含 `buf.*` 39 项（编辑对拍 13 + 撤销/重做 10 + 词边界 7 + 查找 9）与 `lex.*` 12 项（铺满无空洞/注释/数字/标识符/控制字/字符串内 // /@段标记/块开合/blockEnd 一致/有界封顶/空行） |
| `python tools/device/x176_ctl.py --wifi <ip:port> --resp-timeout 25 send editor.bench --args '{"chars":300000}'` | `ok=True`，`setTextMs + bufferMs + viewMs` ≤ 300 ms |
| `python tools/device/x176_ctl.py … send editor.bench --args '{"chars":200000,"longline":1}'` | 单行超长：合计 ≤ 100 ms |

实测基线（PFVM10 / Android 12 / 720×1600）：2k→11 ms，200k/6149 行→211 ms，
200k 单行→26 ms，300k/9188 行→271 ms。

**已知坑**
- `View.scrollTo(int,int)` 是 final 语义的公开方法，自定义同名 private 方法会编译失败。
- `VelocityTracker` 用 `getXVelocity()` / `getYVelocity()`。
- `clipRect` 在 `translate` 之前调用才是屏幕坐标；否则横向滚动时文字会滑到行号槽下面。
- 行号槽宽度依赖行数位数，编辑跨位数（999→1000）时要重算。

**不要做的事**
- 不要把转译（`ScriptStore.rebuild`）放回 UI 线程 —— 保存路径已改后台。
- 不要为省事在 `onDraw` 里做 `substring`；取字走 `TextBuffer.raw()` + `drawText(char[], from, count, …)`。
- 不要假设某一行一定短：单行 20 万字符是必须能扛的输入。
