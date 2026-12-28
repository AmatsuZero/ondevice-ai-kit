# CMP 播放时增强真机记录（2026-12-23）

范围：SDK 与现有 CMP Demo，代码 `f282d6b2`，独立验收包 `io.ondeviceai.demo.framesracceptance`。不包含 Shared sample、制品发布或主工程集成。

片源：两端在系统文件选择器中选择 `odai-frame-sr-540-bt709-20261223.mp4`（960 × 540、30 fps、BT.709、60 秒）。Android 文件与本机源文件同为 19,103,964 字节；未完成设备端哈希核对。

| 设备 | 暂停时可选 | 播放时读到的实际呈现 |
| --- | --- | --- |
| iPhone 16 Pro Max，iOS 27.3 | 原画、Spatial (Metal)、CuNNy、VideoToolbox | 四种选择各采到同名的呈现回执 |
| TECNO KM9，Android 15 | 原画、Spatial (OpenGL ES)、CuNNy；Vulkan 可见且禁用 | 原画与 Spatial 各采到同名回执。选 CuNNy 后两次采样均为原画，页面提示已回退 |

这张表对应较早的 `f282d6b2` 构建。两端无片源和播放中均显示禁用按钮，暂停后可按设备能力选择。该构建的 Android Vulkan 尚未接入，iOS CuNNy 和 VideoToolbox 仍由 Demo 的 Swift 后端提供。后续 `12b1af30` 与 `eba36480` 已分别把这些后端接入 KMP SDK。见下方 Android Vulkan 真机记录及 [iOS SDK 真机记录](ios-videotoolbox-realtime-sr-20261223.md)。

- Android：`RealtimePlaybackSession.rendererEvent` 只接受正显示时间，匹配 EGL 帧 ID、源帧及当前代次，再更新呈现状态。`SrRenderer` 未取得可用增强纹理时绘制该帧的 `slot.source`。
- iOS：`PlaybackEnhancementMetalRenderer` 用 `addPresentedHandler` 检查当前代次和单调递增的 `presentedTime`。系统原画路径无回执时不能推定已确认原画。
- 这些结果是界面离散采样，不能推算持续帧率、掉帧率、回退率或画质。

## KM9 CuNNy 回退定位与换片源 P1 修复（2026-12-23 下午）

在独立验收调试包内临时接入 `onSrEvent` 与 `onFrameFailure`（Tag `FrameSRAccept`；排查完毕后已还原 `PlaybackEnhancementHost.kt`）：

- 设备端文件哈希：`/sdcard/Download/odai-frame-sr-540-bt709-20261223.mp4` 为 `cf680b09e84d497986302acda49315486984f4be51a610b33f332ebd5b36a0a3`，`/sdcard/Download/odai-frame-sr-540-60fps-20261223.mp4` 为 `633abdb6a202209b4d60713f088ef436e908fb1a741a11b125f2931ed166d992`，均与本机源文件一致。
- **CuNNy 回退根因（`gen=5`，标准 30 fps 片源）**：`examples/android-realtime-sr/src/main/assets/sr/cunny{0,1,2}.comp` 与 `kmp/realtime-sr/src/androidMain/assets/odai-sr/cunny{0,1,2}.comp` 逐字节一致，APK 内 7 个 `assets/odai-sr/` 文件齐全。真机采样期间 `backendFailure=0`、`diagnose unsupported=0`（无编译/链接/GL/EGL 错误）；但 254 次 swap 全部为 `ORIGINAL`（`CUNNY=0`），137 次已接纳 `submit` 全部在 `12..27 ms` 帧截止时间内超时（`enhancement_not_ready=135`、`enhancement_failed=2`），且 `inFlightJob` 占用期间产生 `sdk_rejected=233`。相邻 accept 间隔显示 KM9 上 CuNNy 三阶段 GPU 计算耗时约 `40..73 ms`/帧，超过 30 fps 实时预算；超时/忙时均按契约回退同一帧原画。
- **Spatial 对照（`gen=6`，同机同片源）**：`swap=630`（`SPATIAL=344`、`ORIGINAL=286`）、`display=618`、`results=600`（`ok=482`、`fellBack=118`）、`reason_enhanced=344`、`reason_not_ready=254`、`reason_failed=2`、`reason_rejected=29`、`backendFailure=0`、`diagnose unsupported=0`。Spatial 单帧耗时约 `11..22 ms`，部分帧因完成略晚于 `present()` 截止时间回退原画。
- **额外修复的 P1 Bug（`RealtimePlaybackSession.kt`）**：从 Spatial 播放中（`sourceOrdinal` 已增至数百）直接切换至 60 fps 不支持片源后，`selectSource` 将 `sourceOrdinal` 归零但未递增 `controller.generation`，新片源前段帧全被 `RealtimeSuperResolutionController.reportPresented()` 的 `frameOrdinal < lastFrameOrdinal` 丢弃，导致界面长期停在 `实际呈现：等待播放器确认上屏`。修复为在同 `controllerGeneration` 内按 session 递增 `controllerOrdinalOffset`（不改公共 API/ABI），并已在 KM9 复验：切换至 60 fps 片源后立即显示 `播放中 · Only known 30 fps is supported; CuNNy disabled`、`实际呈现：原画` 与 `当前已回退到原画播放路径。`；离页重进恢复干净空态，无迟到回调或崩溃。
- **iPhone 16 Pro Max（iOS 27.3）补充验收**：60 fps 不支持片源拷入 `IdentityInput`（`io.ondeviceai.fixture.identityfiles`）后选取播放，状态为 `系统原画播放：帧率、旋转或设备不满足超分条件`，播放中四项禁用、暂停后仅 `原画` 可选且三项增强保持禁用，`actual` 保持 `等待播放器确认上屏`（无伪造回执）；离页重进恢复干净空态，重选 30 fps 标准片恢复 `实际上屏：原画` 与暂停四项可选。
- **独立 P0/P1 审核**：`agy gemini-4-neon-medium` 对 `0809597e..f282d6b2` 只读审核结论为 `NO_P0_P1`（86.86s）。

## Android Vulkan 2× Spatial 后端补充与 KM9 验收（2026-12-23）

- 新增 `AndroidVulkanSpatialFrameSRBackend`（复用 `RealtimeSRBackends.VULKAN = "realtime.sr.vulkan.x2"`，家族 `FAMILY_VULKAN = "vulkan"`）：
  - `kmp/realtime-sr/native/vulkan-sr/spatial_vulkan.comp` 经 NDK `27.0.12077973` `glslc --target-env=vulkan1.1 -O` 编译为 `assets/odai-sr/spatial.spv`（8.4 KB），与 GLES/Metal `spatial` 相同 BT.709 亮度锐化算法，直接输出 2× RGBA8 RGB。
  - `kmp/realtime-sr/native/vulkan-sr/odai_vulkan_sr.cpp` 使用 `-static-libstdc++` 与 `-Wl,-z,max-page-size=16384` 编译出 `jniLibs/{arm64-v8a,x86_64}/libodai_vulkan_sr.so`（仅依赖系统库 `libandroid`/`libEGL`/`libGLESv2`/`liblog`/`libdl`/`libm`/`libc`），动态加载 `libvulkan.so`，经 `VK_ANDROID_external_memory_android_hardware_buffer` 零拷贝运行计算，并通过 `EGLImage` 与 `SrRenderer` 互操作。
  - 首轮因缺 `libc++_shared.so` 导致 `dlopen` 失败，改为 `-static-libstdc++` 后真机加载正常。
- **KM9 真机实测**（Android 15，Mali-G57 MC2，Vulkan 1.3，30 fps 标准片 `odai-frame-sr-540-bt709-20261223.mp4`）：
  - 暂停后 `Vulkan` 按钮自动启用；选择并播放后确认 `用户选择：Vulkan`、`实际呈现：Vulkan`（播放中四项锁定）。
  - 截图核验（第 1145 帧 / `00:00:38.167`）：色彩准确、方向正确、十字准星与斜向彩条清晰，无撕裂或偏色，`OdaiVulkanSR` 零警告、零崩溃。
  - 暂停切换 `Vulkan` → `Spatial (OpenGL ES)` 恢复播放后确认 `实际呈现：Spatial (OpenGL ES)`；离页返回后进程存活无异常。
  - 独立 P0/P1 审核（`agy gemini-4-neon-medium`）发现并已修复 3 项规范/安全 P1：① `SrRenderer` 为 `vkOutputTex` 补齐 `GL_LINEAR`/`GL_CLAMP_TO_EDGE` 采样参数；② `odai_vulkan_sr.cpp` 将外部写入的输入 `AHardwareBuffer` acquire barrier `oldLayout` 改为 `VK_IMAGE_LAYOUT_GENERAL`；③ `~VulkanEngine()` 析构全部 `api.destroy*`/`freeCommandBuffers` 调用前加空指针保护。修复后已在 KM9 复验 `实际呈现：Vulkan` 与截图清晰准确、`OdaiVulkanSR` 零警告。

标准构建：Gradle 的 `kmp-realtime-sr` Android 宿主测试 7 项，Demo shared Android 宿主测试 75 项、iOS 模拟器测试 78 项均通过。Android APK、两个 arm64 framework、Dokka HTML 和 iPhone 签名包构建通过。Dokka 有跨平台类引用解析警告。Xcode 模拟器 `PlaybackEnhancementUITests` 4 项通过；模拟器结果只用于交互回归。
