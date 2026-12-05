# V3 依赖审计：dev 包改名带 rN

> 起因：dev 包固定叫 `x176-dev-x1.0.00.apk`，每次构建同名覆盖，无法回溯是第几次构建。
> 决定（2026-11-22）：先审计依赖，审计通过后再改名；同时保留稳定的 latest 引用。
> 本文件记录审计范围、结论与改动。**审计已完成，改动已落地。**

## 1. 审计方法

在仓库内搜索字面量与模式（排除 `android/out/`、`build-*`、`tools/bench/llvm/vendor`、`__pycache__`）：

```
x176-dev-x          # dev 包文件名前缀
x176-dev-           # 更宽的变体前缀
dev-x1.0.00         # 当前字面文件名
"*.apk"             # 按文件名找包的位置
```

## 2. 结论

**没有任何可执行代码按 dev 包的字面文件名找包。** 唯一按模式匹配的位置是 glob，改名后仍然命中。

| 位置 | 依赖形态 | 改名后是否失效 | 处理 |
|---|---|---|---|
| `tools/test/x176_verify.py:1064` | `APK_DIR.glob("x176-dev-x*.apk")` | 否（新名 `x176-dev-x1.0.00r120.apk` 仍匹配） | 无需改 |
| `tools/device/x176_e2e.py:710-713` | 选 release 包时排除 `*-dev.apk`；前缀 `x176-dev-` 天然不匹配 `x176-x*.apk` | 否 | 无需改 |
| `android/build_m2.ps1:55` | 生成文件名的地方 | 是（就是要改的） | 已改为带 rN |
| `tools/test/DEVICE_CHECKLIST.md:7` | 文档里的安装命令字面量 | 是（会指向旧文件） | 已改为 `x176-dev-x<ver>r<N>.apk` + `latest-dev.json` |
| `CHANGELOG.md`（多处） | 历史记录里的旧文件名 | 不应该改 | 保留（历史事实） |
| `CB_STATUS.md`（多处） | 历史汇报里的旧文件名 | 不应该改 | 保留（历史事实） |
| `android/backup/build_m2.ps1.20261121.bak` | 旧脚本备份 | 否（不参与构建） | 保留 |
| `android/build-r2x-dev.log` | 历史构建日志 | 否 | 保留 |
| `android/app/src-debug/DevChannel.java:1018` | 写 `x176-dev-latest.md`（设备侧结果文件，不是 APK） | 否 | 无需改 |

没有安装脚本、自动化测试、CI 或分发脚本引用 dev 包的确切文件名；真机安装是人工 `adb install`，改为从 `latest-dev.json` 取当前文件名。

## 3. 已做的改动

1. `android/build_m2.ps1`
   - dev 产物改为 `x176-dev-x<base>r<rev>.apk`（与 release 同规则，只差前缀）。
   - 每次构建写出 `out/latest-dev.json` / `out/latest-release.json`，字段含 `apk`、`versionName`、`versionCode`、`bytes`、`sha256`、`builtAt`。
   - latest 是**指针不是副本**：不再多占一份 56 MB，也不会让"两个包哪个是真的"产生歧义。
2. `tools/test/DEVICE_CHECKLIST.md`：安装命令改为按 `latest-dev.json` 取文件名。
3. `x176_verify.py`：`check_provenance()` 会增加一条校验——若 `latest-*.json` 存在，其 `apk` 与 `sha256` 必须与实际包一致，防止指针指向旧包。

## 4. 验证（E0）

```
powershell -File android\build_m2.ps1 -CheckOnly -Dev -Rev 120
    version   : 1.0.00r120-dev (code 10120, rev source cli)
    check-only: tag=x1.0.00r120 changelog=False apk=x176-dev-x1.0.00r120.apk
```

release 侧已用真实构建跑通同一段命名/元数据代码：

```
powershell -File android\build_m2.ps1 -Rev 120      # exit 0
    APK -> C:\x176\android\out\x176-x1.0.00r120.apk  (55518 KB)
    sha256: cdff6d49daf8e81c0484b378c019179b2c314274a77b305b53859e69542aa5f1
python tools\test\x176_verify.py --skip-native --skip-sec
    [PASS] metadata: x176-x1.0.00r120.apk.build.json matches the APK (...)
```

dev 分支与 release 分支共用同一段 `$apkFile` / `latest-*.json` 代码，差异只在文件名前缀与源码集合；未额外构建 dev 包，避免覆盖其他工作正在使用的设备产物。

## 5. 残留风险

1. `-KeepApks 20` 的清理按 `x176-*.apk` 计数，dev 包现在也参与计数，release 历史保留数量会比以前少。需要更多历史时显式传 `-KeepApks`。
2. 外部脚本（不在本仓库）如果硬编码了旧文件名，会失效。仓库内已确认没有；仓库外用 `latest-dev.json` 可自愈。
3. 旧的 `x176-dev-x1.0.00.apk` 仍在 `out/`，与新的 rN 包并存。它会在下次清理时按时间被淘汰；不需要手工删。
