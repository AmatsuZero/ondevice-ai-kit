# Module OnDevice AI Kit KMP SDK

面向多 App 复用的跨平台端侧 AI SDK（Android API 26+ / iOS 15+），提供零 Swift 胶水的统一 Kotlin Multiplatform（KMP）门面接口（`io.ondeviceai:kmp-*`）。

- **统一后端选择**：所有能力共用 `BackendPreference` 与 `BackendResolver`，默认严格模式（`FallbackPolicy.STRICT`），绝不静默切换后端。
- **按需裁剪**：核心契约与可选重型后端（LiteRT / ML Kit / CuNNy）分模块独立发布。
- **生命周期与租约**：文件产出采用 `OutputLease` 租约，交付后独立于客户端生命周期，由调用方显式调用 `release()` 清理。

> 更多文档：[项目 README](https://github.com/AmatsuZero/ondevice-ai-kit#readme) · [架构设计](https://github.com/AmatsuZero/ondevice-ai-kit/blob/main/docs/sdk/architecture.md) · [接入指南](https://github.com/AmatsuZero/ondevice-ai-kit/blob/main/docs/sdk/usage-guide.md)
