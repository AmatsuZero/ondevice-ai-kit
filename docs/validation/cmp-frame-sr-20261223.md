# CMP 播放时增强真机记录（2026-12-23）

范围：SDK 与现有 CMP Demo，代码 `f282d6b2`，独立验收包 `io.ondeviceai.demo.framesracceptance`。不包含 Shared sample、制品发布或主工程集成。

片源：两端在系统文件选择器中选择 `odai-frame-sr-540-bt709-20261223.mp4`（960 × 540、30 fps、BT.709、60 秒）。Android 文件与本机源文件同为 19,103,964 字节；未完成设备端哈希核对。

| 设备 | 暂停时可选 | 播放时读到的实际呈现 |
| --- | --- | --- |
| iPhone 16 Pro Max，iOS 27.3 | 原画、Spatial (Metal)、CuNNy、VideoToolbox | 四种选择各采到同名的呈现回执 |
| TECNO KM9，Android 15 | 原画、Spatial (OpenGL ES)、CuNNy；Vulkan 可见且禁用 | 原画与 Spatial 各采到同名回执。选 CuNNy 后两次采样均为原画，页面提示已回退 |

两端无片源和播放中均显示四个禁用按钮；暂停后再选模式。检查对象是按钮节点本身。Android 暂无 Vulkan 逐帧实现。iOS 的 CuNNy 和 VideoToolbox 由 Demo 以 Swift 后端注册到 `FrameSRClient`，不代表 KMP 制品内已含这两个逐帧实现。

- Android：`RealtimePlaybackSession.rendererEvent` 只接受正显示时间，匹配 EGL 帧 ID、源帧及当前代次，再更新呈现状态。`SrRenderer` 未取得可用增强纹理时绘制该帧的 `slot.source`。
- iOS：`PlaybackEnhancementMetalRenderer` 用 `addPresentedHandler` 检查当前代次和单调递增的 `presentedTime`。系统原画路径无回执时不能推定已确认原画。
- 这些结果是界面离散采样，不能推算持续帧率、掉帧率、回退率或画质。Android CuNNy 的回退原因尚未定位，也不能仅凭可用性探测判为增强成功。逐帧回退对应关系、不支持片源诊断和离页资源释放仍需真机补证。

标准构建：Gradle 的 `kmp-realtime-sr` Android 宿主测试 7 项，Demo shared Android 宿主测试 75 项、iOS 模拟器测试 78 项均通过。Android APK、两个 arm64 framework、Dokka HTML 和 iPhone 签名包构建通过。Dokka 有跨平台类引用解析警告。Xcode 模拟器 `PlaybackEnhancementUITests` 4 项通过；模拟器结果只用于交互回归。
