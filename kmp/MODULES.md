# Module OnDevice AI Kit KMP SDK

面向多 App 复用的跨平台端侧 AI SDK（Android API 26+ / iOS 15+），提供零 Swift 胶水的统一 Kotlin Multiplatform（KMP）门面接口（`io.ondeviceai:kmp-*`）。

- **统一后端选择**：所有能力共用 `BackendPreference` 与 `BackendResolver`，默认严格模式（`FallbackPolicy.STRICT`），绝不静默切换后端。
- **统一能力协议**：所有公开门面实现 `CapabilityClient`，后端实现 `CapabilityBackendProvider`，执行结果携带 `CapabilityExecutionMetadata`，共享 `CapabilityExecutor` 的生命周期、取消和严格解析语义。空 provider 列表时 `isAvailable()` 为 `false`，调用方应保留能力入口并展示真实不可用原因。
- **按需裁剪**：核心契约与可选重型后端（LiteRT / ML Kit / CuNNy）分模块独立发布。
- **多模态与身份安全边界**：`MultimodalClient` 默认不绑定重型运行时；`IdentityClient` 默认保持 `UNVERIFIED`，`isAvailable()` 仅表示后端可用，不会绕过校准门禁输出身份结论。
- **生命周期与租约**：文件产出采用 `OutputLease` 租约，交付后独立于客户端生命周期，由调用方显式调用 `release()` 清理。

> 更多文档：[项目 README](https://github.com/AmatsuZero/ondevice-ai-kit#readme) · [架构设计](https://github.com/AmatsuZero/ondevice-ai-kit/blob/main/docs/sdk/architecture.md) · [接入指南](https://github.com/AmatsuZero/ondevice-ai-kit/blob/main/docs/sdk/usage-guide.md)
