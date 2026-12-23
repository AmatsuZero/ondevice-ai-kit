# 双端播放器逐帧超分：SDK 与示例设计

日期：2026-12-18
状态：可定稿。五段设计已逐段确认，独立 agent 两轮 + codex 四轮评审的 P0/P1 全部修正
关联：KMP SDK `isAvailable` 设计（`2026-12-14-kmp-isavailable-design.md`）、`RealtimeVideoSR` 桥接（`kmp-binding/REALTIME-SR.md`）

范围更新（2026-12-23）：先统一 SDK 与它自带的 CMP Demo，再在 `ugreenhome-shared/sample` 演示注入和帧处理。Android、iOS 主工程均不接入。播放器组件只接受注入的帧处理能力；示例可依赖播放器组件，adapter 与播放器组件互不依赖。

## 背景与现状

两端主工程的回放页由 KMP 共享工程 `ugreenhome-shared` 的 `feature-playback` + `core-player` 承载，原生播放器分别是 iOS 的 UHPlayerSDK、Android 的 ugreen-media。两端主工程目前都没有依赖 ondeviceai SDK。

播放器侧现已具备逐帧超分能力，但**能力在播放器里实现**：

- iOS（UHPlayerSDK `feat/realtime-sr-1080p` 分支，属早期实验，未接入主工程）：`UHPlayerMetalView.render(pixelBuffer: CVPixelBuffer, presentationTime: CMTime)` 每帧收 NV12/BT.709/540p·1080p/≤30fps 帧，播放器自己用 Metal Compute 跑 CuNNy/Spatial，iOS 26+ 还有 System SR；`startFrame(pb, deadline, completion)` 返回 2× 纹理，忙/超时回退原画。
- Android（ugreen-media；SDK 示例 `examples/android-realtime-sr` 有等价链路）：每帧 `beforeFrame(ptsUs, targetNs)` → `SrRenderer.offer(id, ptsUs, targetNs, enhance, spatial)`，实际像素增强在 GLES 渲染器里。

SDK 侧现有：`VideoSuperResolutionClient`（离线文件超分，文件路径进、lease 出）、`RealtimeSuperResolutionController`（只做后端发现、选择、状态跟踪，**不碰像素**）、统一 `BackendPreference` / `CapabilityBackendInfo` / `BackendResolver`，以及 `isAvailable` / `listBackends`（语义见 2026-12-14 设计）。**缺的是数据面：一个平台无关的"帧 buffer 进 → 增强帧 buffer 出"通用接口。**

注意 SDK 现有两套 `RealtimeSRStatus`，字段名不同、不可混用：
- `io.ondeviceai.kmp.realtimesr.RealtimeSRStatus`：`enabled` / `activePreference` / `preferredBackendId` / `preferredEngineFamily` / `preferredKind` / `presentedBackendId` / `fellBackToOriginal` / `generation`。
- `io.ondeviceai.binding.RealtimeSRStatus`：`enabled` / `preferredBackend` / `presentedBackend` / `fellBackToOriginal`，无 generation。

本设计新增的是独立的 `FrameSRStatus`，字段沿用第一套（带 generation 与 ID），不与 binding 那套互相赋值。

## 已确认的决策

1. UHPlayerSDK 的实验 SR 分支不作为能力来源；**超分能力全部收归 SDK**。
2. 在 `ugreenhome-shared` 新增 KMP 子模块作为 adapter，抹平两端播放器的帧类型差异。示例的组合层将 adapter 接到播放器提供的帧处理入口。
3. adapter 承担"控制面 + 逐帧提交"：查后端 / `isAvailable` / 选后端 / 提交帧 / 回报上屏；**真正的像素增强由 SDK 后端执行**，播放器不再自行算 SR。
4. adapter **不写死后端白名单**，透明透传 `BackendPreference`；用哪种后端由业务/播放器决定，可用性由 SDK 的 `isAvailable` 判断。
5. 帧表示采用"原生句柄 + 字节视图"：iOS 可把 `CVPixelBuffer` 作为平台原生句柄，避免在 SDK 边界序列化/复制到 CPU `ByteArray`；Android 仅在真实播放器提供可共享、可 fence 保护的纹理 lease 时走原生路径，否则使用字节视图或在 spike 后更新设计。Android 若需把 `SurfaceTexture` 的 OES 帧稳定到可复用纹理槽，允许一次 GPU 内部 capture。这里不承诺从解码器到最终纹理的整条平台链路绝无 GPU 内部复制。
6. 逐帧接口用**异步提交 + 回调**，播放器线程不阻塞。
7. 首版范围不限定具体后端；SDK 注册了哪些后端、哪些可用即暴露哪些，CuNNy/Spatial、System SR、未来 MODEL/VENDOR 走同一 SPI。
8. Sample 放在 `ugreenhome-shared` 中 adapter 旁的独立 sample，不放两端播放器仓库。

## 1. 模块拓扑与依赖方向

三层，严格单向依赖：

1. **SDK 层（ondevice-ai-kit）**：新增"逐帧超分"数据面，复用 `BackendPreference` / `CapabilityBackendInfo` / `BackendResolver`。后端实现作为插件注册进 SDK，可用性由 SDK 判断。SPI 放 `kmp-core`，门面 `FrameSRClient` 放 `kmp-video`（首版如此，后续可按依赖裁剪需要再拆），对外仍是 `io.ondeviceai:kmp-*` + 私有 Nexus。
2. **适配层（ugreenhome-shared 新增 `:ondevice-sr-adapter`）**：`commonMain` 定义与播放器无关的接口；`iosMain` / `androidMain` 做帧表示包装与平台友好入口。只依赖 SDK 的 `kmp-core` + `kmp-video`，**不反向依赖** `feature-playback` 或任何播放器模块。
3. **示例层**：`ugreenhome-shared/sample` 是唯一的装配点，依赖 adapter 与所用的播放器组件。播放器只提交帧、渲染结果、回报上屏。iOS 使用 Sample 的 framework，Android 使用 Sample 的 Gradle 依赖。

**仓库配置（必须）**：`ugreenhome-shared/settings.gradle.kts` 当前仓库被 `exclusiveContent` / `content` 限定为 `ugaiot.foundation`、`com.ugreen.*`、`com.airtc.*`，解析不到 `io.ondeviceai`。实现时必须加入 UGreen Nexus（`maven-ugreenhome-snapshot` 与/或 release）并 `content { includeGroup("io.ondeviceai") }`；本地联调可按需加 `mavenLocal()` 同 group 限定。SDK 发布坐标与版本需在实现计划中固定。

## 2. SDK 通用逐帧契约

```kotlin
// commonMain —— 平台无关帧容器：元数据 + 不透明原生句柄 + 字节视图
interface FrameBuffer {
    val width: Int
    val height: Int
    val pixelFormat: FramePixelFormat
    val timestampNs: Long
    val nativeHandle: Any?   // 不透明句柄；由平台后端在自己 sourceSet 内转型，common 不依赖平台类型
    val bytes: ByteArray?    // 外部业务 / 无原生句柄时的字节视图
    fun acquire(): FrameBuffer // 取得同一底层帧的独立引用（独立 lease）；平台实现做 retain/CVPixelBufferRetain 等
    fun release()            // 幂等释放自己这份 lease；底层资源在所有 lease 都释放后才释放
}

// 逐帧拒绝原因可查询：不能只给 Boolean，listBackends() 也不接收帧
sealed interface FrameSupport {
    data object Supported : FrameSupport
    /** detail 必填且非空，给出具体尺寸/格式/链上原因（UnavailableReason 没有逐帧细粒度枚举）。 */
    data class Unsupported(val reason: UnavailableReason, val detail: String) : FrameSupport
}

data class ByteArrayFrameBuffer(
    override val width: Int, override val height: Int,
    override val pixelFormat: FramePixelFormat, override val timestampNs: Long,
    override val bytes: ByteArray,
) : FrameBuffer {
    override val nativeHandle: Any? = null
    override fun acquire(): FrameBuffer = copy()  // 共享同一 ByteArray，各自作为独立 lease
    override fun release() {}  // 纯字节视图，无平台资源，空实现
}

// 平台 sourceSet 中的工厂（不放在 common，避免 expect 构造签名冲突 / KClass Swift 互操作问题）
// iosMain:    fun CVPixelBuffer.toFrameBuffer(...): FrameBuffer  // nativeHandle = this / 对应纹理
// androidMain:fun Image.toFrameBuffer(...): FrameBuffer          // nativeHandle = this / 对应 ByteBuffer

interface FrameSRBackend {
    val backendId: String
    val kind: CapabilityProviderKind
    suspend fun availability(): CapabilityBackendInfo
    fun support(frame: FrameBuffer): FrameSupport
    fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean
    suspend fun close()
}

class FrameSRClient(
    backends: List<FrameSRBackend>,
    private val defaultBackendId: String? = null,
) {
    suspend fun listBackends(): List<CapabilityBackendInfo>
    fun diagnose(frame: FrameBuffer, preference: BackendPreference = BackendPreference.Auto): FrameSupport
    suspend fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean =
        BackendResolver.isAvailable(listBackends(), preference, defaultBackendId)
    fun submit(
        frame: FrameBuffer,
        preference: BackendPreference = BackendPreference.Auto,
        timeoutMs: Long,
        generation: Long,
        callback: (FrameSRResult) -> Unit,
    ): Boolean
    suspend fun close()
}

data class FrameSRResult(
    val output: FrameBuffer?,
    val actualBackendId: String?,
    val fellBack: Boolean,
)

// 独立于两套 RealtimeSRStatus；字段语义沿用 kmp/realtime-sr 那一套
data class FrameSRStatus(
    val enabled: Boolean,
    val preferredBackendId: String?,
    val preferredKind: CapabilityProviderKind?,
    val presentedBackendId: String?,
    val fellBackToOriginal: Boolean,
    val generation: Long,
)
```

- `isAvailable` 语义复用 `BackendResolver`；`Explicit` 先匹配后端 ID，再尝试 engine family。示例用实际注册的 ID 区分同类实现，`defaultBackendId` 沿用现有钉住语义。
- Client 内部按 preference 选后端、用 generation 丢弃过期回调、超时/忙/无可用后端时按 `FallbackPolicy` 回退原画。
- 与离线文件超分、控制面 controller 三者**并存**：本设计替换的是"播放器自己算像素"这部分，控制面 `RealtimeSuperResolutionController` 继续服务不需要数据面的调用方；adapter 同时提供两者给播放器，不强行合并。SPI 是未来 MODEL/VENDOR 的统一扩展点。

## 3. 适配层契约与双端桥接

```kotlin
// commonMain
interface OnDeviceFrameSRAdapter {
    suspend fun availableBackends(): List<CapabilityBackendInfo>
    suspend fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean
    fun submit(
        frame: FrameBuffer,
        preference: BackendPreference,
        generation: Long,
        deadlineMs: Long,
        callback: (FrameSRResult) -> Unit,
    ): Boolean  // false = 本次未接受增强，调用方回退原画（通用语义，不引用具体播放器 API）
    fun diagnose(frame: FrameBuffer, preference: BackendPreference = BackendPreference.Auto): FrameSupport // 透传 SDK
    fun reportPresented(generation: Long, ordinal: Long, backendId: String?, enhancementRequested: Boolean)
    fun status(): FrameSRStatus
    suspend fun close()
}
```

- 业务每个播放器视图持有一个实例，用 `BackendPreference` 指定后端；适配层持有 SDK `FrameSRClient`，负责超时/回退策略与 generation 防过期回调（沿用 `RealtimeSuperResolutionController` 模式）。
- `iosMain`：Swift 友好入口（如 `submit(pixelBuffer: CVPixelBuffer, pts: CMTime, preference: BackendPreference, ...)`），内部用 `toFrameBuffer` 包装，回调还原成可渲染纹理；工厂接收 `MTLDevice`/`MTLLibrary`。KMP framework 暴露 Swift 时处理命名与可见性。
- `androidMain`：Kotlin/Java 友好入口（如 `submit(image: Image, ptsUs: Long, preference: BackendPreference, ...)`），实际帧入口可按播放器提供的 `Image` planes 或共享 EGL texture 选择；`Image`/`ByteBuffer` 不自动代表 GPU 零拷贝，plane stride 和 lease 必须显式处理。工厂接收 `OnDeviceAIContext`。
- 适配层只做帧表示转换 + API 风格适配，不含任何后端选择逻辑。
- **iOS 导出**：Swift 需要的接口只从 Sample framework 暴露；在 Sample 内完成 SDK 后端装配，按 Swift 签名导出所需类型。用生成的新 framework 做 Swift 编译与真机调用验收。
- **Android 依赖**：Sample 直接依赖 `:ondevice-sr-adapter` 并装配后端。主工程无需 composite substitute。

## 4. 数据流、线程与生命周期

- **逐帧流程**：播放器解帧 → 适配层 `submit`（native 帧类型）→ 包成 `FrameBuffer` 带 generation/deadline → SDK `FrameSRClient` 按 preference 选后端 → 后端在独立工作线程算 → 回调适配层 → 还原成平台可渲染帧 → 上屏；回调校验 generation，过期帧丢弃。
- **线程**：播放器线程只提交与渲染，不阻塞；SDK 后端用独立 Dispatcher/工作队列；适配层把回调切回播放器约定线程（iOS 主线程、Android 由播放器指定）。
- **上屏回报**：渲染完调 `reportPresented`，`status()` 返回 `FrameSRStatus`（`preferredBackendId`、`presentedBackendId`、`fellBackToOriginal`、`generation` 等），不复用 binding 那套字段名。
- **生命周期与帧释放（P0，必须定清）**：每播放器视图一个 adapter/client。帧终态为 `ACCEPTED`（后端已接收）→ `ENHANCED` / `FALLBACK` / `DROPPED`（超时或过期 generation）。核心原则是**输入帧双引用、GPU 完成屏障、已交付资源独立**：
  - 输入帧：`submit` 返回 `true` 时 SDK 通过 `frame.acquire()` 取得**独立 lease**，调用方保留原对象以便随时回退原画；返回 `false` 时输入帧完全归调用方。SDK 与调用方是两份独立 lease，各自 `release()` 独立计数，底层资源在所有 lease 释放后才释放；SDK 绝不能替调用方释放原画帧（参考 `IOSVideoInput.acquire()` 的 lease 取得方式）。
  - GPU 完成屏障：SDK 释放自己引用、中间帧或输出帧前，必须等该帧相关 GPU 工作完成（Metal command buffer 完成 / Android fence signaled）。参考 `LatestFrameQueue` 保留处理中帧直到完成的做法；**超时不能直接释放 GPU 仍在访问的帧**，须把释放推迟到完成回调。
  - 输出增强帧：回调时作为 lease 交付给调用方（语义对齐 `VideoOutputLease`：可存活到 `close()` 之后），调用方渲染完或决定不用时 `release()`；SDK 交付后不再持有。
  - 超时、过期 generation、后端处理失败：SDK 释放自己的输入引用与中间/输出帧（经 GPU 屏障后），调用方的原画帧不受影响、立即用于回退。
  - `close()` 只排空 **SDK 在途任务**：等待或取消所有已接收帧、经 GPU 屏障后释放 SDK 持有的帧资源，再关闭后端；**已交付给调用方的输出资源不在 SDK 管辖内**，close 不等待也不强制其释放，但 close 后不得再有回调交付新帧。
  - `isAvailable` 刷新已注册后端的可用性（后端可在此时准备 GPU 资源）。`true` 只保证按 preference 能选中 AVAILABLE 后端，**不保证真实处理成功**；用 `diagnose` 检查具体输入帧。

## 5. 失败语义与测试

- `isAvailable == false` 或无可用后端 → `submit` 返回 false，播放器播原画，不抛异常、不打断播放。
- 后端忙/超时 → 该帧回退原画（`fellBack=true` 或返回 false）；连续超时可沿用现有 AUTO 冷却策略。
- 能力特有校验失败（尺寸/格式不支持）→ 返回 false 记入 status；**逐帧诊断走 `FrameSRClient.diagnose(frame, preference): FrameSupport`，adapter 有同名 `diagnose` 原样透传**。因 `UnavailableReason` 没有逐帧尺寸/格式枚举，统一映射到 `Unsupported(UnavailableReason.UNSUPPORTED_DEVICE, detail)`，`detail` 必填非空，写清具体帧尺寸/格式与不满足的条件（如 "1920x1080 NV12/BT.709 超出 cunny.x2 支持范围"）；不塞进布尔值，也不依赖仅列后端元数据的 `listBackends()`。
- 后端真实处理失败 → `FrameSRResult.fellBack=true`，播放器用原画，status 反映实际呈现。
- **测试**：SDK 单测覆盖 FrameBuffer 双实现、后端 SPI、`FrameSRClient` 的 isAvailable 复用/preference 路由/generation 过期丢弃/超时回退/close；**特别覆盖双 lease 分别释放、超时后 GPU 迟完成才释放、输出 lease 跨 close 存活**；适配层 commonMain 用假后端与假帧验证契约，iosMain/androidMain 验证 native 帧包装还原；集成验收两端真机都跑回放页，确认逐帧增强、回退、切后端、关闭正常。
- **落地顺序**：SDK 数据面与自带 CMP Demo → 需要时发布经授权的 Nexus snapshot → Shared Sample 装配 → 双端真机验收。

## 6. Sample 策略

在 `ugreenhome-shared/sample` 中增加一个独立的逐帧超分示例页面：

- `commonMain` 写完整流程：查后端 / `isAvailable` → 选后端 → 逐帧提交 → 回退 → 关闭；两端各用相机或解码文件做帧源，把 CVPixelBuffer / Image 交给 adapter，覆盖两端平台入口。
- 使用有明确资源所有权的相机或本地解码视频帧，示例负责注入、回报真实上屏和销毁。若使用播放器组件测试版本，依赖只配置在 Sample 中。
- SDK 仓库复用现有 CMP Demo 的「视频 → 播放时增强」页，共享页面保持一致的模式控制语义，并由各平台宿主提供各自有序候选目录（iOS：`原画`、`Spatial (Metal)`、`CuNNy`、`VideoToolbox`；Android：`原画`、`Spatial (OpenGL ES)`、`CuNNy`、`Vulkan`）。每个增强候选项仅在严格通过 `isAvailable(BackendPreference.Explicit(id))` 后启用，否则以禁用态展示而非隐藏（尚无逐帧实现的 `Vulkan` 等保持禁用态显示），再以同一偏好诊断和处理帧。播放期间禁止切换任何模式（含`原画`），仅在已选视频且暂停时允许切换。
- 两个示例分别区分用户请求、尚未确认上屏、已确认原画、实际增强后端。单帧不支持、繁忙、超时或失败时，回退到同一帧原画。只在获得实际呈现回执后记录上屏。

## 前置 Spike 与待实现计划阶段细化

**前置 spike（必须在承诺零 CPU 拷贝前完成）**：
- iOS：Kotlin/Native **已自带** Metal/CoreVideo 平台绑定（验证 `kotlin-native-prebuilt.../platformDef/ios_arm64/{Metal,CoreVideo}.def`），所以 spike 重点不是"有没有绑定"，而是 CVPixelBuffer → MTLTexture → SDK 后端 → 增强纹理的**句柄导出、跨线程所有权与生命周期**（含 `release()` 终态）；不要预设需要 void* 包装，确有必要须实测后再定。
- Android：现有逐帧示例走 **SurfaceTexture/OES 纹理与共享 EGL 上下文**（`examples/android-realtime-sr/.../SrRenderer.kt`），只验证 `Image`/`ByteBuffer` 不够；spike 要覆盖纹理上下文、fence/同步，或量化"转成字节视图"的实际拷贝成本。若为稳定帧而在提交 SDK 前做 GPU capture，应明确记为 GPU 内部复制，不得描述成整条链路的严格零拷贝。
- 若某平台没有可交给 SDK 的原生资源句柄路径，再退回字节视图并实测成本，届时调整设计；不得把已有 GPU 内部 capture 与 CPU 字节复制混为一谈。

其余待细化：
- `FramePixelFormat` 精确取值；`nativeHandle: Any?` 在各平台后端中的转型约定与释放责任。
- deadline 与 generation 的单位/取值、连续超时冷却参数。
- adapter 模块在 `ugreenhome-shared` 的命名、Maven/framework 坐标、Swift 可见性标注。
- 现有 CuNNy/Spatial 引擎从播放器移植到 SDK 后端插件的归属与模型/着色器资源打包方式。
- `FrameSRClient` 后续是否需要从 `kmp-video` 拆独立模块（依赖裁剪粒度）；首版不拆。
