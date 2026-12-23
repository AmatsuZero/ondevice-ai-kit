# Module kmp-realtime-sr

播放时实时视频超分统一控制器 `RealtimeSuperResolutionController` 与双端能力探测。Android 内置 GLES 3.1 `GlesCuNNyShaderEngine` 与 `.comp` 着色器，iOS 内置 Metal CuNNy / Spatial 着色器源码与探测。

逐帧 Spatial 2×：Android 使用 [AndroidGlesSpatialFrameSRBackend][io.ondeviceai.kmp.realtimesr.AndroidGlesSpatialFrameSRBackend] 处理共享 EGL 上下文中的 RGBA 纹理，iOS 使用 [IosMetalSpatialFrameSRBackend][io.ondeviceai.kmp.realtimesr.IosMetalSpatialFrameSRBackend] 处理带 BT.709 矩阵的 NV12 `CVPixelBuffer`。将后端注册到 `FrameSRClient`，先查询可用性再提交。处理回调交付帧租约；显示端确认呈现后再更新上屏状态。

选用哪个后端由调用方决定。用 `isAvailable(BackendPreference.Explicit(backendId))` 查询指定的已注册实现，再把同一个偏好传给 `submit`。当前 Android 逐帧实现使用 GLES；设备支持 Vulkan 并不意味着已接入 Vulkan 超分后端。后续接入同一算法的其他实现时，应为每个实现注册独立的后端 ID，便于调用方精确选择。
