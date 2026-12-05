# 透明桌面 / Transparent Desktop

一个 CodeBuddy Web UI 的 client Mod：把工作区默认外观改成「透明桌面」，并允许用户导入自己的透明壁纸。

## 装载

```bash
codebuddy --serve --plugin-dir ./transparent-desktop
```

`--plugin-dir` 可重复；本包只含 `client`，不需要 host 侧代码。

## 行为

- 装载后自动把工作区切成玻璃化外观：`bg-primary` 透明，卡片 / 输入框 / 侧栏改为半透明表面，文字与强调色继续跟随用户自己的主题。
- 壁纸画在 `body::before`（`z-index:-1`），应用表面透明后透出；蒙层在 `body::after`，用于保证文字可读。
- 输入框上方新增「透明桌面」控制条（`chat.input.dock`），常驻可见：
  - 启用 / 关闭（关闭即 `theme.select(null)`，恢复用户原先选择的外观）
  - 缩略图 + 当前壁纸名
  - 选择图片（PNG / WebP / JPEG / AVIF / GIF / SVG，≤ 32 MB），支持带 alpha 的 PNG / WebP
  - 「微调」展开：大图预览、移除壁纸、壁纸不透明度、可读性蒙层、背景模糊
- 壁纸以 Blob 存在 IndexedDB（`transparent-desktop` / `wallpaper`），刷新后自动恢复；参数存在 localStorage。
- 移除 Mod 或关闭开关时，样式、壁纸层、对象 URL 与主题选择一并撤销。

## 能力边界

- Mod 只能改变**页面内的表面**。浏览器标签页 / 桌面壳窗口本身是否透明由宿主与操作系统决定，Mod 无权修改（契约里没有窗口透明度能力）。
- 所以「透明」的实际效果是：应用表面透明 → 透出本 Mod 的壁纸层 → 壁纸的透明区域再透出浏览器画布。带 alpha 的壁纸会保留透明区域，但透出的不是 Windows 桌面。
- 没有壁纸时使用内置的半透明渐层，避免出现纯白画布。

## 文件

```
.codebuddy-plugin/plugin.json   # manifest（modHost: web + client entry）
client/index.js                 # 全部逻辑：皮肤、壁纸层、设置面板、持久化
```
