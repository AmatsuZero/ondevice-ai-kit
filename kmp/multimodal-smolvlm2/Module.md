# Android SmolVLM2 provider

在 Android 宿主中显式选装的图文和短视频问答后端。它实现现有 KMP `MultimodalBackendProvider`，不需要更换 `MultimodalClient`。通过 `-PenableAndroidSmolVlm2Plugin=true` 将本模块加入 Gradle 项目；依赖 `project(":kmp:kmp-multimodal-smolvlm2")` 只加到宿主的 Android source set。当前模块要求 Android 9（API 28）和 arm64-v8a；默认 SDK 和 CMP Demo 不依赖它。

CPU 是此可选模块的基础构建。要同时提供 Vulkan，再传 `-PodaiSmolVlm2Vulkan=true`。Vulkan 优先执行视觉投影，GGML 可把个别算子调度到 CPU；文本生成始终在 CPU。运行时发现 Vulkan 设备不意味着运行该模型更快，也不保证一次完整推理成功。调用方先查询 `isAvailable` 或 `listBackends`，再按自己的设备策略选择 ID。已明确指定的后端不可用时，调用失败并报告原因；调用方可以自行改选 CPU。

Vulkan 本机构建使用匹配的 Vulkan-Headers 及固定 Shaderc 依赖。离线复用已有源码时，用 `odaiSmolVlm2LlamaSourceDir`、`odaiSmolVlm2VulkanIncludeDir`、`odaiSmolVlm2ShadercSourceDir` 指定已校验目录。复跑命令和本次依赖版本见[验证记录](../../docs/validation/android-smolvlm2-provider-20261230.md)。随包的第三方许可对应这些固定源码；升级或替换源码时一起核对许可。

```kotlin
val cpu = AndroidSmolVlm2Acceleration.CPU
val vulkan = AndroidSmolVlm2Acceleration.VULKAN
val client = MultimodalClient(
    backends = listOf(cpu, vulkan).map { createAndroidSmolVlm2Backend(modelDir, it) },
    defaultBackendId = cpu.backendId,
)
val selected = BackendPreference.Explicit(id = userSelectedBackendId)
try {
    if (client.isAvailable(selected)) {
        client.generateVideoAsFlow(MultimodalVideoRequest(videoPath, question), selected)
            .collect { event -> /* 显示累计输出或完成结果 */ }
    }
} finally {
    client.close()
}
```

宿主可用 `createAndroidSmolVlm2Backend(modelDir, cpu, cpuThreads = 8)` 显式设置推理的 CPU 线程数。范围为 `1..8`，非法值在创建 provider 时抛出 `IllegalArgumentException`；原有两参数写法仍使用 4 线程。参数控制文本、批处理和视觉后端使用的 CPU 线程数，对选用的后端 ID 和回退规则没有影响。建议在宿主验证过的设备上设置；目前仅 TECNO KM9 有 4/8 线程对照。

`smolvlm2.android.cpu` 和 `smolvlm2.android.vulkan` 共享同一套模型。将固定修订 `ccd7aae53bcb1997355c2f094959e72b3642ce17` 的 `SmolVLM2-500M-Video-Instruct-Q8_0.gguf` 与 `mmproj-SmolVLM2-500M-Video-Instruct-Q8_0.gguf` 放入应用私有目录。文件由宿主导入，使用期间保持不变；provider 校验长度与 SHA-256，不随 AAR 打包权重，不发起网络请求。

宿主要做导入时，可用 `androidSmolVlm2ModelFiles()` 取得两个文件的固定名称和字节数，再用挂起函数 `validateAndroidSmolVlm2ModelDirectory(stagingDir)` 验证解包后的临时目录。安装通过校验的完整目录后再刷新 `isAvailable`。模型启用期间不要原地改写权重。

Android CMP Demo 使用同一开关 `-PenableAndroidSmolVlm2Plugin=true` 接入单图页，选装包要求 API 28，推理要求 arm64；默认包仍是 API 26。Demo 的 LiteRT-LM 与 SmolVLM2 两种接入方式不能同时启用。可加 `-PodaiSmolVlm2Vulkan=true` 编入 Vulkan，或用 `-PodaiDemoSmolVlm2CpuThreads=8` 显式调节 CPU 线程数。安装后到「模型 → 图像理解 → 准备模型」，选择 ZIP：把上述两个 GGUF 放在 ZIP 根目录，保持原名，无需打包其他文件。然后在「图像理解」页选择 CPU/Vulkan 和图片。选项不可用会显示 SDK 原因，生成会显示实际后端。

当前短视频路径接受本地短片（至多 10 秒），按时间顺序取 8 帧，沿用每帧全图加切片的模型路径。请求取消后，正在进行的原生编码调用返回时才释放该请求资源；不要把取消请求返回速度当作 GPU 内核抢占保证。客户端可在任务排空后继续请求。
