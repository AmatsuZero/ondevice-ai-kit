# Frame SR 零拷贝前置 Spike

日期：2026-12-20

范围：SDK worktree 内的平台绑定与 Android realtime-SR sample；iOS 参考实现只读本地 ref。没有检查两端主工程，也没有做设备级性能测量。

## 结论

**SDK 的平台无关原生句柄契约可继续实现，但本 spike 不证明整条链路严格零拷贝。** iOS 的 `CVPixelBufferRef` 可作为 Kotlin/Native 原生句柄交给后端，并通过 `CVMetalTextureCache` 映射为 Metal plane texture。SDK Android sample 展示了一个候选路径：`SurfaceTexture` OES 帧先 capture 到稳定的 RGBA8 2D texture，再由共享 EGL worker 消费并用 fence 管理生命周期。这个 sample 不是两端主工程播放器帧源的证据。

SDK Task 1–3 的 common SPI/client 可按 `nativeHandle` 与字节视图的通用契约继续。Android adapter 的帧入口仍未验证：必须先确认实际播放器能提供可共享、可 fence 保护的纹理资源；若不能，应采用字节视图并测量端到端代价，或更新设计。此 spike 不证明两端主工程已提供对应帧入口、设备性能达标或真实播放器已接入。

## iOS：`CVPixelBuffer` 到 Metal

Kotlin/Native 2.4.0 的 iOS platform definitions 声明 `Metal` 与 `CoreVideo` 模块，绑定本身可用。更关键的是，本次在 `kmp:video` 的 iOS Simulator target 做了短期编译探针：把 `CVPixelBufferRef` 放入 `Any`，再转回原生类型并调用 `CVBufferRetain` / `CVBufferRelease`，编译通过。编译器报告一次从 `Any` 到 `CPointer<__CVBuffer>` 的 unchecked cast；实现时应把该转换限制在 iOS typed wrapper/backend 边界，不要求额外的 `void*` bridge。

只读参考实现 `comp-uhplayersdk` 本地 `refs/remotes/origin/feat/realtime-sr-1080p` 仅用来核验既有帧映射和生命周期模式；它不是 SDK 能力来源，也不会作为本实现的依赖。其中：

- `UHPlayerMetalView.swift` 通过 `CVMetalTextureCacheCreateTextureFromImage` 分别把 pixel buffer 的 Y、UV plane 映射成纹理，然后交给 render command buffer。代码没有先把像素读回 CPU，也没有在这一步构造 `ByteArray`。
- `UHPlayerSuperResolution.swift` 在 worker closure 中持有 `CVPixelBuffer`；Metal compute command buffer 完成前保留 pixel buffer 与 `CVMetalTexture`，完成后才继续交付输出纹理。因此可将输入 lease 的 GPU 完成边界放在 command buffer completion；超时或过期 generation 不能提前释放 SDK 自己持有的 lease。
- SDK `FrameBuffer.acquire()` 的候选实现是对同一 `CVPixelBufferRef` 调用 `CVBufferRetain`，返回独立 lease；该 lease 的幂等 `release()` 对应一次 `CVBufferRelease`。输入方保留自己的 lease；输出 MTL texture 由输出 lease 强引用，消费者完成渲染后释放。`close()` 排空 SDK 在途 command buffer，但不回收已经交付给消费者的输出 lease。

这里的“零拷贝”是 CoreVideo/Metal 原生纹理映射路径不做应用层 CPU 字节复制；是否存在驱动内部搬运不由源码证明。本次没有在真机验证硬件行为或时延。

Kotlin/Native 探针的恢复过程也记录在此：第一次编译因 worktree 缺少 `apple-cbridge/build/iphonesimulator/libODAIKitCoreCBridge.a`，在 Kotlin 源码编译前失败；随后只运行仓库提供的 `scripts/build-kmp-apple-cbridge.sh --simulator-only`，生成 SDK 忽略的 simulator 静态库，再运行 `./gradlew :kmp:kmp-video:compileKotlinIosSimulatorArm64 --console=plain`，结果 `BUILD SUCCESSFUL`。探针源码已删除，不作为 SDK 实现提交。

## Android：OES、共享 EGL 与稳定帧 lease

SDK sample 的 `SrRenderer` 把解码 `Surface` 接到 `SurfaceTexture`。`updateTexImage()` 更新外部 OES 纹理后，`SrDraw.capture()` 把它绘制到池内的 RGBA8 `GL_TEXTURE_2D`/FBO；这一步是 **GPU 内部一次读采样 + 写目标纹理**，不是 CPU 字节复制，也不是 OES 解码纹理原样交给 worker。`SrEgl` 创建与 render context 共享资源的 worker EGL context。

帧槽在 capture 后写入 `GL_SYNC_GPU_COMMANDS_COMPLETE` fence 并 flush；worker 先 `glWaitSync`，完成处理后写 worker fence。render、consumer fence 和 presentation 状态也纳入槽位回收条件。只有 presentation 已结束、worker 已退役且 capture/worker/render/consumer fences 均清空后，槽位才可复用。这是 `FrameBuffer.acquire()/release()` 在该路径上应对齐的 lease 模型：持有纹理槽 owner 的独立引用；等所有消费 GPU 命令完成后，才回收纹理槽。仅持有裸 texture id 或在 `submit` 返回时释放都不安全。

设计中的 `Image`/`ByteBuffer` 路径与上述 OES 路径不同。本仓库 sample 没有证明从 `Image` plane 直接导入 worker EGL texture，也没有证明目标播放器提供可跨异步处理保留的 `Image`/hardware-buffer lease。因此 Android adapter 不能仅凭 `Image` 类型宣称 GPU 零拷贝；若业务最终只有 YUV planes，应正确处理 row stride/pixel stride，并把 ByteArray 路径的复制计入预算。实际播放器帧入口留待 shared adapter/播放器集成阶段核验。

### 复制成本的数量级估计

以下是格式尺寸计算，不是实测。假设 30 fps、紧密排列 NV12（1.5 byte/pixel），CPU 字节视图单向载荷约为：

| 输入尺寸 | 每帧数据 | 30 fps 单向载荷 |
| --- | ---: | ---: |
| 960×540 | 0.78 MB | 23.3 MB/s |
| 1920×1080 | 3.11 MB | 93.3 MB/s |

真实 `Image` plane 还可能有行对齐、UV pixel stride、分 plane 处理和额外中间复制。OES capture 的 RGBA8 目标纹理每帧写入量约为 2.07 MB（960×540）或 8.29 MB（1920×1080），对应 30 fps 下约 62.2 MB/s 或 248.8 MB/s 的目标写入载荷。若把源采样读取也粗略按 RGBA8 计，读写合计名义流量约为 124.4 MB/s 或 497.7 MB/s；实际源表面布局、缓存、压缩与 DRAM 流量未测。

## 设计回答与后续门禁

1. **iOS 句柄与所有权：** `CVPixelBufferRef` 可以通过 Kotlin/Native `Any` 携带；本次编译确认 `Any` round-trip、`CVBufferRetain/Release` 可用。Metal texture 由 `CVMetalTextureCache` 直接映射；保留输入 pixel buffer/映射对象到 GPU 完成屏障。无需自定义 `void*` 包装。
2. **Android 路径与成本：** 本仓库现有可复用路径是 OES → 自有 RGBA8 纹理的一次 GPU capture、共享 EGL worker 与多阶段 fence。`Image`/ByteBuffer 路径目前只有 CPU 载荷计算，直接硬件导入与 lease 未证实。
3. **lease：** iOS 采用 CoreVideo retain/release 与 Metal command buffer completion；Android 采用带引用状态的共享纹理槽，所有关联 fence 完成并结束呈现后才复用。
4. **最终选择：** 分平台候选路径。iOS 走 `CVPixelBuffer`/Metal 映射；SDK Android sample 走 GPU 内部 capture 后共享纹理；无原生句柄的外部输入走 `ByteArrayFrameBuffer`。Android 主工程最终采用哪种入口，须由后续 adapter 集成对真实播放器帧源取证后决定，不声称两端从解码器开始都严格零拷贝。

Task 0 的架构结论只放行 SDK 通用数据面实现；Android `Image` 或共享纹理的实际生产帧来源与 adapter owner/fence 接口仍是后续适配验收项。设备实测、播放器主工程改动、Nexus 发布和真机验收均不属于本 spike。

## 本次证据路径

- `/Users/daubert/.konan/kotlin-native-prebuilt-macos-aarch64-2.4.0/konan/platformDef/ios_arm64/Metal.def`
- `/Users/daubert/.konan/kotlin-native-prebuilt-macos-aarch64-2.4.0/konan/platformDef/ios_arm64/CoreVideo.def`
- `/Users/daubert/UGreen/comp-uhplayersdk` 的本地 ref `refs/remotes/origin/feat/realtime-sr-1080p`（`7d40dfe94f007c808c30cdb3b8004444f0405cdc`），仅读取计划指定的 `Sources/Render/Metal/UHPlayerSuperResolution.swift` 与 `UHPlayerMetalView.swift`
- `examples/android-realtime-sr/src/main/kotlin/io/ondeviceai/realtimesr/SrRenderer.kt`
- `examples/android-realtime-sr/src/main/kotlin/io/ondeviceai/realtimesr/SrEgl.kt`
- `examples/android-realtime-sr/src/main/kotlin/io/ondeviceai/realtimesr/SrDraw.kt`
- Kotlin/Native compile probe：`./gradlew :kmp:kmp-video:compileKotlinIosSimulatorArm64 --console=plain` → `BUILD SUCCESSFUL`，含 unchecked native pointer cast warning；probe 源码已移除。
