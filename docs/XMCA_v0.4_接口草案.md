# XMCA v0.4 · 接口草案与工程附章

> 状态：**设计稿**（不含实现）。用于在 v0.3 总纲之下把「A 方案」落成可评审的协议与结构。
> 已确认的决策来源：用户 2026-11-22 反向审查回复（CapabilityBus = A，权限框架 = 独立框架 A，
> Registry 去中心化优先，信任基线 = 默认不信任 + 逐能力授权，跨版本四态，不设永久上限）。
> 本文件不改变 v0.3 的任何原始目标；凡是本文提出但未获确认的选择，均标 **[待确认]**。
> 凡是尚未设计的部分，标 **[未设计]**，不写成「不支持」。

---

## 0. 三层范围（先分清楚，避免把生态复杂性当第一阶段的验收条件）

| 层 | 含义 | 本阶段要求 |
|---|---|---|
| L1 跨模块复用 | 同一 App 内多个模块共享能力（Bus 在进程内） | **必须支持** |
| L2 跨 App 复用 | 不同 App 按统一契约互相发现/提供/调用 | **必须支持** |
| L3 开放式生态 | 任意合协议 App 自主注册、发布、组合、远程目录 | 保留扩展位，不作为首阶段交付硬条件 |

约束：**能成为 Provider ≠ 默认能调用其他 Provider**。发现与授权是两条独立链路（见 §3、§4）。

---

## 1. 术语定稿

| 名词 | 归属层 | 定义 |
|---|---|---|
| Framework | **构建期** | 一组源码 + 契约 + 清单构成的交付单元；不进运行时 API |
| Capability | 运行期 | 消费者声明「要什么」，用唯一标识 + 契约版本表达 |
| Provider | 运行期 | 提供某项能力的实现，可跨进程/跨 App |
| Lease | 运行期 | 一次成功获取的受约束使用权，带身份、范围、状态、终止语义 |
| Patch | 交付期 | 覆盖式补丁（源码级或可安装 Provider 形式），不进 Bus 核心 |
| Channel | 权限框架内部 | 「怎么拿到」系统能力（MediaProjection / Shizuku / Root / AppOps / ROM） |
| Resource | 权限框架内部 | 「拿到了什么」类型化句柄（带独立生命周期） |

运行时只保留三个名词：**Spec / Provider / Lease**。`Framework` 与 `Patch` 出现在构建与交付流程中。

---

## 2. Capability 清单与描述 Schema

### 2.1 标识规范

- 形式：`domain.object.qualifier`，全小写，`.` 分隔，2–4 段，段内 `[a-z0-9_]+`。
- 例：`audio.capture.internal`、`machinecode.generate`、`runtime.mode`、`permission.inspect`。
- 稳定性：标识一旦发布不得改义；语义变化必须升**契约主版本**。

### 2.2 字段表（`capabilities.json`，Schema 版本 1）

| 字段 | 必填 | 说明 |
|---|---|---|
| `schema` | 是 | 清单格式版本，当前 `1` |
| `provider` | 是 | `{package, label, protocol}`；`protocol` 为整数协议版本 |
| `capabilities[]` | 是 | 每项见下 |
| `capabilities[].id` | 是 | 能力标识 |
| `capabilities[].contract` | 是 | 契约语义版本 `MAJOR.MINOR.PATCH` |
| `capabilities[].implements` | 是 | 实现版本（与契约独立演进） |
| `capabilities[].multiplicity` | 是 | `single` / `multiple`（能否同时持有多个 Lease） |
| `capabilities[].lifetime` | 是 | `session` / `one-shot` / `persistent` |
| `capabilities[].migration` | 是 | `restartable` / `checkpointable` / `non-migratable` |
| `capabilities[].dataPlane` | 否 | `{kind, profile}`；无数据面则省略 |
| `capabilities[].requires` | 是 | Provider 侧需要的 Android 权限/系统条件（如实列出，不代表消费者拥有） |
| `capabilities[].grant` | 是 | 逐能力授权声明：`{scopes[], maxTtlMs, userConsent}` |
| `capabilities[].validators[]` | 否 | 质量校验器标识（见 §8） |
| `capabilities[].verifiedRange[]` | 是 | `{app, androidSdk, rom, note}` 真实验证覆盖 |
| `capabilities[].state` | 是 | `{impl, verification}`，取值见 §6.3 |

### 2.3 示例

```json
{
  "schema": 1,
  "provider": { "package": "com.example.capture", "label": "Capture Provider", "protocol": 1 },
  "capabilities": [
    {
      "id": "audio.capture.internal",
      "contract": "2.1.0",
      "implements": "1.4.2",
      "multiplicity": "single",
      "lifetime": "session",
      "migration": "restartable",
      "dataPlane": { "kind": "shared_memory", "profile": { "sampleRate": 48000, "channels": 2, "format": "s16le" } },
      "requires": ["android.permission.RECORD_AUDIO", "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION"],
      "grant": { "scopes": ["playback_capture"], "maxTtlMs": 86400000, "userConsent": true },
      "validators": ["audio.continuity", "audio.format", "audio.tone"],
      "verifiedRange": [
        { "app": "1.0.00r119", "androidSdk": 31, "rom": "ColorOS 12.1", "note": "真机" },
        { "app": "1.0.00", "androidSdk": 35, "rom": "AOSP emu", "note": "仅 PC 侧" }
      ],
      "state": { "impl": "Implemented", "verification": "Partial" }
    }
  ]
}
```

### 2.4 格式选择：JSON / XML 对比 **[待确认]**

| 维度 | JSON（assets + meta-data 指向） | XML（res/xml + meta-data 引用） |
|---|---|---|
| 解析依赖 | `org.json`（Android 自带，零新增依赖） | `XmlPullParser`（同样自带） |
| 打包 | assets 原样打入，可跨版本比对 | 被 aapt2 编译成二进制，比对需先解包 |
| 版本演进 | 未知字段天然忽略，易加 `x-` 扩展 | 未知属性需容错，容易报错 |
| 校验 | 需自写 Schema 校验器 | 可用 aapt2 编译期兜住结构错误 |
| 与现有资产一致性 | 与 `assets/tune/index.html`、`assets/x176.eel` 同一目录 | 独立目录 |

**倾向**：JSON in `assets/capabilities.json`，Manifest 用
`<meta-data android:name="com.x176.capability.manifest" android:value="capabilities.json"/>`。
理由：未知字段容忍、可做跨版本 diff、避免 aapt2 参与协议演进。**但仍是待确认项**，因为一旦定为对外的注册协议，改动成本高。

### 2.5 Schema 演进规则

1. `schema` 主版本变化 = 不兼容；消费方必须拒绝未知主版本。
2. 次版本只允许**新增可选字段**；未知字段必须忽略并记录到 trace。
3. 扩展字段统一 `x-` 前缀。
4. 校验器随应用发布，不允许运行时下载 Schema。

---

## 3. 跨 App 发现 / 注册 / 身份验证

### 3.1 注册（去中心化）

Provider App 侧：

```xml
<service android:name=".CapabilityService" android:exported="true"
         android:permission="com.x176.capability.BIND">
  <intent-filter>
    <action android:name="com.x176.capability.BIND"/>
    <category android:name="android.intent.category.DEFAULT"/>
  </intent-filter>
  <meta-data android:name="com.x176.capability.manifest" android:value="capabilities.json"/>
</service>
```

- 注册 = 安装 + Manifest 声明。**不依赖中心进程**。
- 校验：`capabilities.json` 必须与 `describe()` 返回值一致，否则拒绝（防止清单与实现不一致）。

### 3.2 发现

消费方：

```xml
<queries>
  <intent>
    <action android:name="com.x176.capability.BIND"/>
  </intent>
</queries>
```

- `PackageManager.queryIntentServices(action, GET_META_DATA)` → 逐包读清单。
- **缓存键** = `package + versionCode + 签名摘要`；TTL 默认 10 min，安装/卸载广播时失效。
- 发现结果只是候选集，真正可用性由握手 + 授权决定。

### 3.3 身份

| 项 | 获取方式 | 用途 |
|---|---|---|
| UID / package | `Binder.getCallingUid()` + `getPackagesForUid` | 调用边界、租约归属 |
| 签名摘要 | API 28+ `GET_SIGNING_CERTIFICATES`；26–27 回落 `GET_SIGNATURES` | 身份稳定标识、白名单策略 |
| 安装来源 | `getInstallSourceInfo`（可空） | 审计记录，不作信任依据 |

签名摘要作为**身份**，不作为**授权**。白名单只影响「是否免弹窗」，不影响「能否调用」（见 §4）。

### 3.4 握手

```aidl
interface ICapabilityProvider {
    int     getProtocolVersion();
    String  describe();                 // 返回 capabilities.json（权威副本）
    IBinder acquire(in String capabilityId, in String grantId, in String profileJson);
    void    release(in String leaseId);
}
```

- `describe()` 用 JSON 字符串而不是 Parcelable，避免 AIDL 结构随版本演进而无法兼容。
- 握手顺序：`getProtocolVersion` → 主版本不符即止 → `describe` → 与本地缓存比对 → 授权 → `acquire`。

---

## 4. 细粒度授权模型

### 4.1 两条独立链路

1. **系统层**：Android 权限由 **Provider** 持有（MediaProjection、RECORD_AUDIO 等）。消费者不因调用而获得系统权限。
2. **框架层**：Provider 签发 `grant`，逐能力生效。**grant 不是系统权限，不能替代系统授权。**

### 4.2 Grant 结构

```
grantId, capabilityId, holder{uid, certDigest},
scopes[], issuedAt, expiresAt,
issuedBy(user|policy:<id>),
token = HMAC(providerKey, canonical(grantId|capability|holder|scopes|expires))
```

- 每次 `acquire`/`invoke` 携带 `grantId`，Provider 侧校验：调用者 uid+cert 与 grant 一致 → 未过期 → scope 覆盖本次请求。
- 撤销：用户撤销 → Provider 标记 grant revoked → 该 grant 下所有 Lease 进入 `REVOKED`。
- 有效期上限由能力的 `grant.maxTtlMs` 约束；`persistent` 资源可续期，但不自动续。

### 4.3 用户授权粒度

- 授权 UI 必须按**能力**呈现，不是按 Provider 一键全权。示例：
  「Capture Provider：`audio.capture` 允许 / `system.privileged.exec` 不允许」。
- 签名白名单可作为 `policy` 自动批准某些 grant；日志必须记录 `issuedBy=policy:signature_whitelist`。

### 4.4 调用边界

- 单次调用必须携带 `{grantId, leaseId, epoch}`。
- Provider 拒绝情形必须回明确原因码：`NO_GRANT` / `GRANT_EXPIRED` / `SCOPE_MISMATCH` / `HOLDER_MISMATCH` / `LEASE_STALE`。

---

## 5. Lease 状态机

### 5.1 身份

```
leaseId      UUID，Provider 生成，全局唯一（与 refcount 无关）
epoch        单调递增整数，每次新建/迁移 +1，用于拒绝陈旧写入
provider     {package, certDigest}
holder       {uid, certDigest, pid}
capability   能力标识 + 契约版本
profile      数据面配置（若有）
createdAt / expiresAt
```

### 5.2 状态与转移（合法表）

| 当前状态 | 事件 | 下一状态 | 说明 |
|---|---|---|---|
| CREATED | `activate` | ACTIVE | 握手成功、授权通过 |
| CREATED | `abort` | FAILED | 协商失败/授权拒绝 |
| ACTIVE | `suspend` | SUSPENDED | Provider 暂时不可用（如投屏被系统暂停） |
| SUSPENDED | `resume` | ACTIVE | 同一 epoch 内恢复 |
| ACTIVE/SUSPENDED | `revoke` | REVOKED | 授权撤销 / 系统回收 |
| ACTIVE/SUSPENDED | `expire` | EXPIRED | 超过 expiresAt |
| ACTIVE/SUSPENDED | `release` | RELEASED | 持有者主动释放 |
| ACTIVE/SUSPENDED | `providerDied` | REVOKED | 原因码 `PROVIDER_DIED` |
| ACTIVE/SUSPENDED | `holderDied` | RELEASED | Provider 侧回收，原因码 `HOLDER_DIED` |

### 5.3 非法转移（必须拒绝并记录）

| 非法转移 | 处理 |
|---|---|
| `REVOKED → ACTIVE` | 拒绝；恢复必须新建 Lease（新 leaseId + 新 epoch） |
| `RELEASED/EXPIRED/FAILED → 任意非终态` | 拒绝 |
| 同 epoch 内重复 `resume` | 幂等返回当前状态，不重复通知 |
| `release` 两次 | 幂等成功（第二次返回首次结果） |
| `revoke` 后再 `release` | 幂等，返回 `REVOKED` 而非报错 |
| 携带旧 epoch 的写入/调用 | 拒绝，原因码 `LEASE_STALE` |

### 5.4 终止原因码（统一枚举）

`USER_REVOKED` / `GRANT_EXPIRED` / `PROVIDER_DIED` / `HOLDER_DIED` / `SYSTEM_RECLAIMED` / `NEGOTIATION_FAILED` / `TTL_EXPIRED` / `MIGRATED`（迁移后旧租约终止，不算失败）。

### 5.5 双侧死亡处理

- 消费者死：Provider 通过 `linkToDeath(holderToken)` 感知 → 立即回收资源 → 状态置 RELEASED（无通知对象）。
- Provider 死：消费者同样通过 `linkToDeath(providerBinder)` 感知 → 本地把 Lease 置 REVOKED（`PROVIDER_DIED`），**不自动重连**，由工作流决定是否重新 acquire。

---

## 6. 版本协商与装配锁定

### 6.1 三层版本

| 层 | 载体 | 作用 |
|---|---|---|
| 协议版本 `protocol` | `getProtocolVersion()` | AIDL 接口形状；主版本不符直接拒绝 |
| 契约版本 `contract` | capabilities.json | 能力语义；主版本不符拒绝，次版本高则接受并标 `unknownFeatures` |
| 实现版本 `implements` | capabilities.json | 仅用于诊断与回滚，不参与匹配 |

### 6.2 判定顺序（硬约束 → 软偏好）

1. 协议主版本一致
2. 契约主版本一致
3. `grant` 可获取（用户授权 / 策略允许）
4. 能力状态不是 `Planned`
5. `verifiedRange` 是否覆盖当前宿主 → 生成验证标签
6. 软偏好（性能、历史成功率、用户偏好）

前 4 条任一不满足即排除，不得被软分抵消。

### 6.3 验证状态与实现状态分开

```
impl:         Planned | Experimental | Implemented | Verified | Stable | Deprecated | Replaced
verification: Verified | Partial | Unverified | Unsupported
```

- `Unverified` **允许装配**，但必须在 trace 与 UI 诊断中标出；不得对外宣称稳定。
- `Unsupported` 才拒绝，且必须写明依据（平台缺失 / 契约不兼容）。

### 6.4 装配锁定（`assembly.lock.json`）

```json
{
  "application": "X176",
  "version": "1.0.00r119",
  "modules": [
    {"name": "eel-core", "version": "3.2.0", "source": "source", "hash": "sha256:..."},
    {"name": "permission", "version": "1.1.0", "source": "source", "hash": "sha256:..."}
  ],
  "patches": [],
  "policy": "strict",
  "verified": {"host": ["1.0.00r118", "1.0.00r119"], "androidSdk": [31, 35]}
}
```

构建期校验：模块 hash 与锁文件一致；`policy=strict` 时任一模块 `Unverified` 仅告警不阻断（保持「未验证 ≠ 不支持」），但产物会打标。

---

## 7. 控制面 / 数据面

### 7.1 控制面（AIDL）允许的操作

`describe`、`acquire`、`release`、`suspend/resume`、`renew`、`invoke`（仅限低吞吐命令）、`subscribe`（状态事件）。
单次事务上限按 64 KB 设计（Binder 硬上限 1 MB，留余量）。

### 7.2 数据面描述

```
DataChannelDescriptor {
  kind: shared_memory | pfd_pipe
  profile: {sampleRate, channels, format, frameBytes}
  capacityFrames, epoch
  endpoints: {fd | name}
}
```

- API ≥ 27：`SharedMemory` 环形缓冲；API 26：`ParcelFileDescriptor.createPipe()` 双缓冲回落（本项目 minSdk 26）。
- 帧头：`{seq, epoch, tMonoNs, flags}`；消费者拒绝 `epoch != lease.epoch` 的帧（fencing）。
- 背压：生产者**不允许无限阻塞**；队列满时丢最旧并累加 `droppedFrames`，消费者可从计数器判定。
- 生产者更换：`epoch` 变化 + 帧头单调性中断 → 必须重新握手，不做无缝假设。

### 7.3 边界规则（可检查）

- Bus 包不得被音频线程类引用（架构测试，见 §12.1）。
- Bus 不持有任何帧缓冲引用，只返回描述符。

---

## 8. Provider 真实性验证

### 8.1 三个层次

| 层 | 判定 | 手段 |
|---|---|---|
| 存活性 | Binder 存活、心跳 | `linkToDeath` + 周期 `ping` |
| 传输正确性 | 序号连续、格式匹配、时间戳单调 | 帧头校验、格式比对 |
| 业务质量 | 能力特定 | `Validator` 插件 |

### 8.2 「全零 ≠ 故障」

静音是合法输入。判定必须组合：

1. 数据持续到达（`seq` 连续、无长空洞）；
2. 格式与 `profile` 一致；
3. Provider 侧状态自述（如「采集中」）与帧流同时成立；
4. 可选注入校验：`probe tone` 注入已知信号后，输出应出现对应频率（只在显式 `--inject` 时执行）。

只有 1+2+3 同时失败才判 `DECEPTIVE_SILENCE`；仅 RMS=0 不作为证据。

### 8.3 判定权

`verdict = f(消费者观测, 交叉校验)`；**Provider 自述只作为输入之一**，不得单独产生 PASS。
判定结果写入 `Capability Trace`，并作为后续仲裁的历史依据（本地保存，默认不上传）。

### 8.4 Validator 扩展

```
interface CapabilityValidator {
    String id();                 // e.g. "audio.continuity"
    Result check(LeaseView v, Sample s);
}
```

按能力注册，允许第三方 Provider 自带 validator，但**默认不信任**：只有宿主认可的 validator 参与最终判定。

---

## 9. 失效、撤销、迁移与恢复

| 模式 | 语义 | 消费者义务 |
|---|---|---|
| `restartable` | 可重新获取，状态重置 | 清空本地缓冲，重建链路 |
| `checkpointable` | Provider 提供快照/恢复协议 | 调用 `checkpoint()/restore()`，校验版本 |
| `non-migratable` | 只能停 | 走降级路径，不得假装恢复 |

- `onMigrated` 必须携带完整 `StreamProfile`（采样率、声道、格式、时钟域、延迟估计）。
- 消费者 `ack` 后才算迁移完成；超时（建议 500 ms）未 ack → 按 `onRevoked(MIGRATION_TIMEOUT)` 处理。
- **重连 ≠ 无损恢复**：必须区分「新 Lease」与「同一 Lease 的 resume」。

---

## 10. 权限框架：Channel / Capability / Resource

### 10.1 三层结构

| 层 | 回答 | 示例 |
|---|---|---|
| Channel | 怎么拿到 | `channel.media_projection`、`channel.shizuku`、`channel.root`、`channel.appops`、`channel.vendor_rom` |
| Capability | 拿到什么 | `audio.capture.internal`、`system.settings.write`、`privileged.exec` |
| Resource | 具体句柄 | `ProjectionSession`、`ShizukuBinder`、`RootShell`、`AppOpsHandle` |

同一 Capability 可由多个 Channel 提供；Channel 之间不要求接口相同，只要求状态契约相同。

### 10.2 资源特征

| 特征 | 取值 | 说明 |
|---|---|---|
| multiplicity | single / multiple | MediaProjection 通常 single；Root one-shot 可 multiple |
| lifetime | session / one-shot / persistent | 决定 Lease 与 Resource 的回收策略 |
| exclusivity | exclusive / shared | 是否允许两个消费者同时持有 |

### 10.3 资源状态机（以 MediaProjection 为例）

`IDLE → REQUESTING → GRANTED → ACTIVE → STOPPED | REVOKED | FAILED`

- `GRANTED` 但未 `ACTIVE`：token 已拿到，服务未起（Android 14 必须注册 Callback，否则转 `REVOKED`）。
- `REVOKED` 后必须重新走 `REQUESTING`，不允许复用 token。

### 10.4 跨 App 边界

- MediaProjection token **不可转移**给别的 App（平台边界）。跨 App 采集只能由持有 token 的 Provider 出流，消费者拿 PCM。
- 授权主体因此是 Provider，不是消费者；UI 与隐私说明必须如实呈现。

### 10.5 ROM 适配

- 允许三种实现并存：Java/Kotlin Provider、声明式配方、其他符合契约的实现。
- 声明式配方**不强制**，只作为降低组合爆炸的选项；配方必须带来源、适用版本、证据。

---

## 11. 未设计事项与平台边界

### 11.1 [未设计]

1. 独立索引服务 / 多 Registry 冲突消解
2. 远程能力目录与跨设备发现
3. 跨 App 补丁的晋升与审查流程
4. Schema 演进工具链（自动生成校验器）
5. 声明式配方的 DSL 规范与执行沙箱
6. Provider 质量历史的学习与衰减策略
7. 多消费者并发同一 single-multiplicity 能力的排队策略

### 11.2 [平台边界]（不是设计缺失）

> 证据级别按 `AGENTS.md` §1：E1 = 官方文档/平台规范；E2 = 由代码/系统行为直接推断；
> E4 = 尚未验证。标 E4 的条目在实现前必须补一次实测，不得直接写进对外说明。

| 级别 | 边界 | 影响 | 保目标的替代 |
|---|---|---|---|
| E1 | MediaProjection token 不可跨 App 转移（授权绑定申请方 uid） | 跨 App 采集必须由 Provider 出流 | 数据面通道 + 授权主体转移说明；实现前真机复核一次 |
| E1 | 无法把代码注入到别的 App 进程 | 跨 App 补丁只能以「可安装 Provider」形式 | 补丁晋升为 Provider App |
| E1 | Android 12+ 后台启动前台服务受限 | Provider 必须自持前台服务 | 由 Provider 负责，消费者只订阅状态 |
| E1 | 包可见性（Android 11+） | 不声明 `<queries>` 则发现为空 | Manifest 声明 + 首次发现引导 |
| E1 | `SharedMemory` 需 API 27 | minSdk 26 无法直接用 | PFD 管道回落 |
| E1 | Binder 事务缓冲约 1 MB | 数据面必须独立 | 共享内存/管道 |
| E2 | 撤销只能通知，无法强制 Provider 停止 | Provider 可能不合作 | 消费者侧 fencing + 撤销事件双保险 |
| E4 | 目标设备上跨 App 共享内存的实际吞吐/延迟未知 | 可能达不到 48 kHz 双声道余量 | 真机基准测试后再定数据面默认实现 |

---

## 12. 测试方案（本文件的可验收部分）

### 12.1 PC 侧（无需设备）

| 用例组 | 内容 | 目标条数 |
|---|---|---|
| Bus 状态机 | 全部合法转移 + §5.3 非法转移 + 重复释放幂等 | ≥ 24 |
| 版本协商 | 协议/契约/实现三层组合矩阵 + `unknownFeatures` 标记 | ≥ 12 |
| 授权 | grant 过期、scope 不匹配、holder 不符、白名单不越权 | ≥ 10 |
| 发现与缓存 | 清单缺失、清单与 describe 不一致、缓存失效 | ≥ 8 |
| 数据面 | 序号断裂、epoch 陈旧、背压丢帧计数、生产者更换 | ≥ 10 |
| 真实性验证 | 静音 vs DECEPTIVE_SILENCE、格式错误、时间戳倒退 | ≥ 8 |
| 权限状态机 | MediaProjection 五态 + 非法转移 | ≥ 10 |
| 架构约束 | Bus 包不被音频路径引用；release dex 无调试符号 | 2 |

### 12.2 真机侧（两 App 联调）

- 安装/卸载触发重新发现
- Provider 被杀 → 消费者收到 `PROVIDER_DIED`，不崩、不自动重连
- 撤销 grant → 所有 Lease 进入 `REVOKED`
- 迁移：`restartable` 重启后 `epoch` 递增；`non-migratable` 明确失败
- 跨 App 采集：授权弹窗出现在 Provider、数据从共享内存到达、格式与 profile 一致

### 12.3 门禁

- `contract_check.py` 扩展：校验 `capabilities.json`、`assembly.lock.json`、lease 事件序列。
- `x176_verify.py` 增加：清单 Schema 校验、架构约束、release 无调试残留（已有）。
- **未验证 ≠ 不支持**：门禁只对「宣称 Verified 却无证据」报错。

---

## 13. 与现有工程的衔接

| 现有物 | 与新架构的关系 |
|---|---|
| `eel/` 管线 | Step 1 试点：抽成 `framework/eel-core`，用 golden `0x2F709164665F6B4E` 证明等价 |
| `src-debug/DevChannel` | L1 阶段 Bus 的观察面雏形；协议字段复用 `DATA_CONTRACT.md` |
| `CONTROL_MATRIX.md` | 扩展为能力货架的机读来源（每能力一行，带 verified_range） |
| `Llvm.available() → TCC` | §6.2 两阶段匹配的现成实现，作为仲裁参考样例 |
| `contract_check.py` | 扩展为 Bus 契约校验器 |

---

## 14. [待确认] 四个选择

1. **清单格式**：JSON（倾向）还是 XML？一旦对外发布，改动成本高。
2. **仲裁默认偏好**：同等条件下是否给「同进程 Provider」加权？（倾向：不加权，避免原生实现获得事实上的绝对优先）
3. **grant token 的密钥保管**：Provider 本地密钥（倾向）vs 依赖 Android Keystore？
4. **API 26 数据面**：PFD 管道（倾向，简单可靠）vs 其他回退？

以上四项不阻塞协议骨架，但会决定实现细节。
