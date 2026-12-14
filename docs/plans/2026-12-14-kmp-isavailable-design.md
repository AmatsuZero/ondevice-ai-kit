# KMP SDK isAvailable 能力可用性检查设计

日期：2026-12-14
状态：brainstorming 全部设计决策已确认，待实现计划与评审

## 1. 背景与目标

KMP SDK 面向 Android + iOS 双端，每个能力的 Client 已有 `suspend fun listBackends(): List<CapabilityBackendInfo>`，其中包含 `status` / `unavailableReason` / `minimumOS` / `offline` 等明细，但缺少一个**能力级快捷判断**：调用方无法用一行代码回答"Android/iOS 这台设备上，这个能力（按某种后端偏好）现在可不可用"。

同时，Android 端存在**品牌方专属 API**（以超分为例，接入且符合条件的品牌如小米会走厂商自己的 API），计划分期接入；未来可能扩展到其他能力与其他厂商。可用性模型必须能容纳这类后端，且不把品牌 API 当成已实现能力。

目标：

1. 提供统一的 `isAvailable` 能力级快捷判断，双端一致、语义与真实调用完全一致。
2. 判定跟随 `BackendPreference`，复用 `BackendResolver`，默认不静默降级。
3. 保留 `listBackends()` 作为明细层，两层互补；公共 API 保持通用，由调用方自行决定用途。
4. 以 `VENDOR` 类别容纳 Android 品牌私有 API；iOS 不产生 VENDOR 后端。

## 2. 非目标

- 不实现任何具体品牌插件（小米超分等按分期另行立项）。
- 不内置"品牌优先"黑盒策略；优先级由宿主通过 `defaultBackendId` 或 `Priority(...)` 显式配置。
- 不新增独立 Maven 模块；判断逻辑复用 `kmp-core` 的 `BackendResolver`。
- 不在 `kmp-core` 做全局能力注册表——核心模块不感知可选插件模块。
- 不改动 `kmp-binding` 旧桥接层（过渡期兼容保留），本次只面向 `io.ondeviceai:kmp-*` 新门面。
- 不引入新枚举以外的公共类型（如 `AvailabilityResult`），避免与 `CapabilityBackendInfo` 重叠。

## 3. 已确认的设计决策

| 维度 | 决策 |
| --- | --- |
| 颗粒度 | 能力级快捷判断 + 保留 `listBackends()` 明细，两层互补 |
| 判定语义 | 复用 `BackendResolver.resolve`，跟随 `BackendPreference`（Auto/Explicit/ByKind/Priority）；仅 `Selected` 视为可用，`FallbackOriginal` 不算 |
| 返回值 | `Boolean`；原因/后端 ID/最低系统版本仍用 `listBackends()` |
| 调用方式 | `suspend`，与 `listBackends()` 的 IO 能力一致 |
| 实现路径 | `kmp-core` 加共享判断，各能力 Client 一行委托 |
| Speech | 按 TTS/ASR 两套注册表分别判定，签名带 `capability` 参数 |
| RealtimeSR | 后端信息由 host 同步预探测，用同步 `fun isAvailable` |
| 品牌类别 | `CapabilityProviderKind` 新增 `VENDOR`；iOS 不产生 VENDOR 后端 |
| 品牌优先级 | 宿主显式配置，SDK 不内置 |

## 4. API 形态与判定语义

`kmp-core` 的 `BackendResolver` 新增（无新类型）：

```kotlin
fun isAvailable(
    backends: List<CapabilityBackendInfo>,
    preference: BackendPreference = BackendPreference.Auto,
    defaultBackendId: String? = null,
): Boolean = resolve(backends, preference, defaultBackendId) is BackendResolution.Selected
```

各能力 Client 统一新增（`suspend`）：

```kotlin
suspend fun isAvailable(
    preference: BackendPreference = BackendPreference.Auto,
): Boolean = BackendResolver.isAvailable(listBackends(), preference, defaultBackendId)
```

- **Video 例外**：`VideoSuperResolutionClient.listBackends()` 返回 `List<VideoBackendDescriptor>`（`VideoContracts.kt:22`，含 `info` 与选项范围），需 `.map { it.info }` 适配——`BackendResolver.isAvailable(listBackends().map { it.info }, preference, defaultBackendId)`。`.info` 取自同一份快照，`ensureOpen()` 仍生效。
- **语义一致性**：因为直接复用 `resolve()`，`Auto` / `Explicit("cunny.x2")` / `ByKind(SHADER)` / `Priority(...)` 的命中规则与真实调用逐字一致。写 `isAvailable(Explicit("litert.esrgan.x4"))` 得到的答案，等于真正 `process(..., Explicit(...))` 会不会选中该后端。
- **两层数据源统一**：`isAvailable` 与 `listBackends()` 共用同一份后端快照，不会漂移。
- **保证边界**：`isAvailable == true` 只保证"按 preference 能选中某个 `AVAILABLE` 后端"，不保证真实调用一定成功——选中后仍可能触发能力特有的校验，如 Identity 的已校准检查（`IdentityClient.kt:118`）、Video 的 `scaleFactor`/`audioPolicy`（`VideoSuperResolutionClient.kt:89`）、Multimodal 的 `supportsVideo`（`MultimodalClient.kt:176`）。这些属于入参/业务状态校验，不是后端可用性问题，不应由 `isAvailable` 承担。
- **Speech**：`suspend fun isAvailable(capability: SpeechCapability, preference: BackendPreference = Auto)`，内部映射到 `defaultTtsBackendId` / `defaultAsrBackendId`。
- **RealtimeSR**：`fun isAvailable(preference: BackendPreference = Auto): Boolean = BackendResolver.isAvailable(availableBackends(), preference, defaultBackendId)`，同步、无 IO。

## 5. 品牌 API（VENDOR）融入方式

**契约层（所有能力统一）**：新增 `CapabilityProviderKind.VENDOR`，与 `SYSTEM/MODEL/SHADER` 并列。`BackendResolver.ByKind` 只是对 `List<CapabilityBackendInfo>` 做 `filter`，天然泛化——新增枚举值后任何 Client 的 `isAvailable(ByKind(VENDOR))` 都能工作，无需其他能力的特殊适配；未注册 VENDOR 后端时返回 `false`（`Rejected(BackendNotRegistered)`）。

**实现层（按需）**：小米超分建模为 `backendId = "xiaomi.superres.vendor"`、`engineFamily = "xiaomi"`、`kind = VENDOR` 的 `CapabilityBackendInfo`，由**独立可选插件模块**提供并注册进 `VideoSuperResolutionClient`。机型白名单、系统版本、厂商 SDK 加载、API 返回码等条件全部封装在该插件的 `availability()` 内，`kmp-core` 与各 Client 不感知品牌细节；探测仍遵守现有约束——不得触发权限弹窗、下载、凭据交换或模型加载。后端 provider 接口（如 `VideoBackendProvider.kind`）已持有 `CapabilityProviderKind` 字段，新增枚举不改变接口签名。

**分期接入语义**：没引入插件 → 后端未注册 → `isAvailable(...)` 返回 `false`；要区分"没接入"与"接入但不满足条件"，用 `listBackends()` 的 `reason`（`BACKEND_NOT_LINKED` / `UNSUPPORTED_DEVICE`）。

**iOS 语义**：iOS 系统能力（如 `apple.vision.face`）继续标为 `SYSTEM`，不产生 VENDOR 后端，`ByKind(VENDOR)` 在 iOS 返回 `false`。这样避免 SYSTEM 与 VENDOR 在 iOS 重叠导致 `Priority([VENDOR, SYSTEM])` 重复命中同一后端；公共 API 仍保持跨平台统一可调用。

**品牌优先的归属**：由宿主通过 `defaultBackendId` 或 `Priority([ByKind(VENDOR), ByKind(SHADER)])` 显式配置，SDK 不内置黑盒优先级，符合不静默降级原则。

## 6. 边界语义

- **只有 `Selected` 算可用**，`FallbackOriginal` 不算——`isAvailable` 回答"请求的增强能否真正生效"，而非"调用能否优雅降级"；对实时超分尤其重要。
- **`fellBack` 不解读**：宿主显式配置 `Priority` 时，首候选不可用、次候选可用会返回 `Selected(fellBack=true)`（`BackendResolver.kt:152`），仍算可用。这与 SDK"不静默降级"不冲突——降级来自宿主显式配置，不是 SDK 黑盒切换；`isAvailable` 不读取该字段。
- **空列表与 Auto 无 default**：后端列表为空时返回 `false`（`BackendResolver.kt:70-73`）；`Auto` 无 `defaultBackendId` 时选首个 `available` 后端，没有则返回 `false`。
- **关闭后的 Client**：`listBackends()` 内有 `ensureOpen()`，故 `isAvailable` 在 `close()` 后抛 `OnDeviceAIError.Closed`，与真实调用一致。
- **品牌未接入 vs 不满足条件**：`isAvailable` 都返回 `false`，区分靠 `listBackends()` 的 `reason`。
- **无副作用的探测**：沿用设计文档 `2026-10-16-capability-backends-design.md` 的约束，不改变现有 `availability()` 实现要求。

## 7. 文件级改动清单

| 文件 | 改动 |
| --- | --- |
| `kmp/core/.../CapabilityContracts.kt` | `CapabilityProviderKind` 新增 `VENDOR` |
| `kmp/core/.../BackendResolver.kt` | 新增 `isAvailable(...)` 共享判断 |
| `kmp/video/.../VideoSuperResolutionClient.kt` | 加 `suspend fun isAvailable` |
| `kmp/realtime-sr/.../RealtimeSuperResolutionController.kt` | 加同步 `fun isAvailable` |
| `kmp/face/.../FaceDetectionClient.kt` | 加 `suspend fun isAvailable` |
| `kmp/speech/.../SpeechClient.kt` | 加带 `capability` 参数的 `suspend fun isAvailable` |
| `kmp/voice-effects/.../VoiceEffectsClient.kt` | 加 `suspend fun isAvailable` |
| `kmp/multimodal/.../MultimodalClient.kt` | 加 `suspend fun isAvailable` |
| `kmp/identity/.../IdentityClient.kt` | 加 `suspend fun isAvailable` |
| `kmp/core/src/commonTest/.../BackendResolverTest.kt` | 覆盖 `isAvailable` 各 preference、`FallbackOriginal` 不算可用、空列表 |
| 各 Client 的 `commonTest` | 加"同 preference 下选中同一 backendId"的一致性测试 + 能力特有校验负向用例 |
| `kmp/realtime-sr/src/commonTest/.../RealtimeSuperResolutionControllerTest.kt` | 同步版与 `select()` 同 preference 判定一致、无副作用 |
| `kmp/core/.../BackendPreference.kt`、`kmp/video/.../VideoSuperResolutionClient.kt` | 同步写死 "SYSTEM/MODEL/SHADER" 的注释为含 VENDOR |
| `docs/sdk/api-reference.md` / `architecture.md` / `usage-guide.md` | 记录 VENDOR、`isAvailable`、双端语义与 Video 例外；同步 §1.2 / §5 枚举表里写死的 "SYSTEM/MODEL/SHADER"（`api-reference.md:22`、`architecture.md:128`） |
| `demo/shared` + `demo/androidApp` / `demo/iosApp` | CMP Demo 加通用示例 |

## 8. 测试策略

- **核心单测**（`BackendResolverTest`）：Auto（有/无 default)、Explicit（命中/未注册/不可用）、ByKind（含 VENDOR）、Priority，以及 `FallbackOriginal` 不算可用、空列表返回 `false`。
- **一致性测试**：各 Client 验证同一 preference 下 `isAvailable == true` 时真实调用选中**同一个 backendId**；`false` 时真实调用返回 `BackendUnavailable` / `BackendNotRegistered`。
- **能力特有校验负向用例**：Identity 未校准（`IdentityClient.kt:118`）、Video 不支持的 `scaleFactor`/`audioPolicy`（`VideoSuperResolutionClient.kt:89`）、Multimodal `supportsVideo == false`（`MultimodalClient.kt:176`）时，`isAvailable` 仍可为 `true`（后端可选中），真实调用抛对应错误——验证两者边界分离。
- **RealtimeSR 单列**：同步 `isAvailable` 与 `select()` 的判定一致，但**只比较 resolve 层**——两者在同 preference 下应选中同一 backendId；`select()` 在 resolve 命中后仍可能 `host.applyBackend` 失败返回 `Rejected`（`RealtimeSuperResolutionController.kt:41`），这属于渲染宿主的副作用，不由 `isAvailable` 反映。另验证 `isAvailable` 本身不触发 `applyBackend`。
- **双端测试**：iOS 验证 `ByKind(VENDOR)` 返回 `false`；Android 用假 VENDOR 后端验证 `Explicit`/`ByKind(VENDOR)` 命中与 `defaultBackendId` 配置行为。
- **生命周期测试**：`close()` 后调用抛 `Closed`。

## 9. CMP Demo 示例

示例保持通用，不绑定单一用途，由调用方自行决定 UI 置灰、诊断上报或引导授权：

```kotlin
// 默认可用性
val ok = client.isAvailable()

// 指定偏好：Android 上若有品牌插件则反映其可用性，iOS 上恒 false
val vendorOk = client.isAvailable(BackendPreference.ByKind(CapabilityProviderKind.VENDOR))

// 多数 Client：listBackends() 直接返回 List<CapabilityBackendInfo>
val infos = client.listBackends()
val reason = infos.firstOrNull { !it.available }?.unavailableReason

// Video 例外：返回 List<VideoBackendDescriptor>，需先取 .info
val videoInfos = videoClient.listBackends().map { it.info }
val videoReason = videoInfos.firstOrNull { !it.available }?.unavailableReason

// Speech 例外：按 TTS/ASR 分开查
val asrOk = speechClient.isAvailable(SpeechCapability.ASR)
val asrInfos = speechClient.listBackends(SpeechCapability.ASR)
```

Demo 需在 Android 与 iOS 两端分别展示，体现"同一份 commonMain 代码、双端不同结果"。

## 10. 验收标准

- [ ] 6 个 `suspend` Client + `RealtimeSuperResolutionController` 的同步方法均可用，双端编译通过。
- [ ] `isAvailable` 与真实调用在全部 `BackendPreference` 分支上选中同一 backendId；不把能力特有入参校验误判为可用性。
- [ ] `FallbackOriginal` 场景下 `isAvailable == false`；空列表返回 `false`。
- [ ] iOS 侧 `ByKind(VENDOR)` 返回 `false`，Android 侧假 VENDOR 后端可被命中。
- [ ] `close()` 后 `isAvailable` 抛 `Closed`。
- [ ] 文档更新完成，CMP Demo 双端有可运行示例。
