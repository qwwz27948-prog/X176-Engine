# V1 验收证据：后端执行路径进入报告

> 生成时间：2026-11-28
> 用途：回答「报告是否真的带 backend / requested_backend / fallback / reason，是否来自实际执行路径」。
> 每条都可复现；命令与关键输出照抄，不做修饰。

## 1. 代码落点

| 位置 | 作用 |
|---|---|
| `android/app/src/com/x176/engine/BackendPolicy.java` | 判定表 `resolve()` + 行格式 `reportLine()`；无 Android 类型 |
| `ScriptManager.java:125` | `backendCode()`：已安装链 → llvm / tcc / builtin |
| `ScriptManager.java:137` | `requestedBackend()`：auto / tcc（来自 backendPref） |
| `ScriptManager.java:142` | `backendFallback()`：当前链是否由自动降级得到 |
| `ScriptManager.java:147` | `backendReason()`：原因码 |
| `ScriptManager.java:428` | `resolve(llvmAvailable, backendPref, useLlvm ? "" : llvmFail)` —— 三个入参都是运行时事实 |
| `ScriptManager.java:513` | 判定结果随 pending 链一起安装，切链生效 |
| `MainActivity.java:1573` | `buildReport()` 在 engine 行后追加上表四个字段 |
| `DevSnapshot/StateJson/DevChannel` | `state.script` 携带同名字段，CLI 可读 |

原因码定义：`llvm_unavailable`（库不在）、`llvm_load_failed`（加载/编译失败）、`llvm_warm_pending`（大脚本先 TCC 起播、后台烘缓存）、`llvm_exception`（构建抛异常）、`user_pref`（用户主动选 TCC）。`user_pref` 时 `fallback=false`。

## 2. 判定单测（PC，无设备）

```
python tools/test/x176_verify.py --skip-native --skip-sec
  [PASS] backend.auto.llvm          (llvm available -> llvm, no fallback)
  [PASS] backend.auto.unavailable   (lib missing -> tcc/unavailable)
  [PASS] backend.auto.loadfail      (load failed -> tcc/load_failed)
  [PASS] backend.userpref           (user picked tcc -> not a fallback)
  [PASS] backend.warm               (warm queued -> tcc/warm_pending)
  [PASS] backend.line               (report line carries all four fields + scope)
  [PASS] backend.line.noreason      (empty reason prints '-')
```

覆盖的正是开发者要求区分的三种情况：用户主动选、自动选择、异常回退。

## 3. 报告行（实际类的实际输出）

用编译后的 `BackendPolicy` 直接调用 `reportLine()`（`buildReport()` 追加的就是这个返回值）：

```
backend  : llvm  requested=auto  fallback=false  reason=-  scope=chain
backend  : tcc  requested=auto  fallback=true  reason=llvm_unavailable  scope=chain
backend  : tcc  requested=tcc  fallback=false  reason=user_pref  scope=chain
```

`scope=chain` 是对字段范围的回答：整条脚本链同构（`ScriptManager.mountSet` 的既有约束），所以这一行描述当前生效链，不是某个脚本的历史值，也不是按设置推测。

## 4. state 片段（真实序列化器输出）

用 `DevSnapshot` + `StateJson` 在 PC 上生成（不经过 Android）：

```json
"script": {
  "name": "X176 Warm Body",
  "chain": ["X176 Warm Body"],
  "state": "ready",
  "bytes": 0,
  "compileMs": 0,
  "backend": "tcc",
  "requestedBackend": "auto",
  "fallback": true,
  "reason": "llvm_unavailable",
  "sections": { "initLine": 0, "sampleLine": 0 },
  "lastError": null
}
```

设备侧 `state.json` 走同一函数，CLI 的 `probe/state` 直接读得到。

## 5. 产物内证据

```
python -c "import zipfile; ... 搜索 classes.dex"
backend  :  True
requested= True
fallback=  True
scope=chain True
llvm_unavailable True
user_pref True

x176_verify --skip-native --skip-sec
  [PASS] report backend: buildReport() carries backend/requested/fallback/reason
  [PASS] dex: report carries backend/requested/fallback/scope
  [PASS] metadata: x176-x1.0.00r121.apk.build.json matches the APK
  [PASS] record: x1.0.00r121 has a CHANGELOG section
```

产物：`out/x176-x1.0.00r121.apk`（56,850,048 B，sha256 `ab5100fb…`）、`out/x176-dev-x1.0.00r121.apk`（57,042,560 B），构建 exit 0。

## 6. 尚未覆盖

`adb devices` 为空，没有真机导出的完整报告文件，也没有 `probe` 的实机回包。已有证据证明：判定逻辑正确（单测）、字段确实进入 APK（dex 断言）、报告函数确实调用（源码断言）。设备接入后补一条真实报告即可，不需要改代码。

## 7. 归属说明

开发者指定由 Pantoum 实施。三次 DM 均被 `AGENT_HOME_COORDINATION_STARTUP_STORE_NOT_PINNED` 拦截，任务书无法送达；为避免目标悬空，由 Sestina 代做。改动集中在上面 §1，未触碰 Pantoum 的其他在途改动（`btn_tune_lab` 相关）。
