# 彻底删除 `kmp-binding/` 与重构迁移至 `io.ondeviceai:kmp-*` 设计文档

- 日期：2026-12-22
- 状态：Draft（已整合 Builder Check 结论，待用户最终审批）
- 所属路线：三阶段整理中的 **A 阶段**（A. 彻底删除 `kmp-binding/` → B. 整理顶层目录结构 → C. 将重型可选原生后端统一为 `kmp-*` 插件模块）

---

## 1. 背景与意图

当前仓库同时存在两套跨平台接口层：
1. 新版推荐入口：`kmp/*`（12 个 `io.ondeviceai:kmp-*` 模块，通过 `apple-cbridge/` 静态库实现 iOS 零 Swift 胶水，采用协程 + `BackendPreference`）。
2. 旧版过渡层：`kmp-binding/`（回调式 `io.ondeviceai.binding.*` 接口、Android/Apple 桥接适配、`io.ondeviceai.realtimesr.*` 旧播放状态机，以及 `player-apple/`）。

用户明确确认：
- 目前外部**没有**生产工程（含 `UHPlayerSDK`）直接依赖 `kmp-binding`、`ODAIPlaybackControl` 或 `kmp-binding.aar`。
- 当前只有业务侧 `shared` 模块正在接入新 `io.ondeviceai:kmp-*` SDK。
- 播放器侧接入仅为测试性质，本次可忽略。
- **按最彻底的重构方式推进**：不保留过渡桥接壳，不把兼容补丁拖到将来。
- 调整完成后再打新 snapshot（默认版本对齐至 `0.3.0-SNAPSHOT`）。

---

## 2. 目标、非目标与反目标

### 目标
1. 彻底移除 `kmp-binding/` 目录及其 Gradle 模块 `:kmp-binding`，全仓零 `io.ondeviceai.binding.*` / `io.ondeviceai.realtimesr.*`（旧状态机）残留。
2. **`demo/shared` 与 `demo/iosApp`、`demo/androidApp` 彻底迁移**：删除 `Kmp*Bridge` 旧壳与 `IosKmpDemoFactories`，以简洁的 Demo 自有 Swift/Kotlin 契约直接驱动 `kmp-*` 客户端；重写受影响的 8 个 `demo/iosApp` Swift Host。
3. **补齐 `kmp/speech` Android 端真实缺口**：修复 `AndroidSpeechAsrBackendAdapter` 忽略 `request.audioPath` 与未覆写 `finishMicrophone()` 的问题，让 `kmp-speech` / `kmp-speech-system` 双端契约真正一致，并提供完整的单元测试。
4. **`examples/android-realtime-sr` 与 `demo/androidApp` 的 `PlaybackEnhancementHost`** 迁移到 `kmp/realtime-sr` 的 `RealtimeSuperResolutionController` + `RealtimeSRRendererHost`。
5. **彻底清理死代码、旧探针、旧生成脚本与旧单测**，包括未编入 `OnDeviceAIDemo.xcodeproj` 的旧 iOS `#if ODAI_*` 可选分支及对应 Swift 文件。
6. **对齐 snapshot 版本号与按需引入文档**：统一为 `0.3.0-SNAPSHOT`，并在接入文档中给出“只用超分”等 subspec 式最小依赖清单。

### 非目标
- **不做** B 阶段的顶层目录搬迁（`kmp/`、`apple/`、`android/`、`apple-cbridge/` 等路径本次保持不变）。
- **不做** C 阶段的新可选后端插件化（`apple-mlx/`、`apple-opencv/`、`android/backend-litertlm`、`android/backend-opencv-identity`、`android/backend-sherpa-asr` 本次原样保留）。
- **不向** Nexus 实际执行上传（`--upload` 需凭据与单独触发）。
- **不改造** 外部业务仓（如 `ugreenhome-shared`）。
- **不删除** `demo/openvoice/`、`demo/realtimevoice/` 原始资产目录本身。

### 反目标（即使技术上跑通也算失败）
- 为了省事在 `demo/shared` 里保留 `io.ondeviceai.binding.*` 或改个名字的回调式兼容壳（如 `Demo*Bridge` 镜像整套旧协议）。
- 把旧 `IdentityBridge` / `MultimodalBridge` / `PresentationPolicy` 大而全回调接口塞回 `kmp/*` 污染新 SDK 公开 API。
- 误删留待 C 阶段插件化的底层原生可选后端（`android/backend-opencv-identity`、`android/backend-litertlm`、`android/backend-sherpa-asr`、`apple-mlx/`、`apple-opencv/`）。
- 破坏 `io.ondeviceai:kmp-*` 零 Swift 胶水契约或引入 SwiftPM `ODAIKit*` 包进 `demo/iosApp` / `examples/kmp-consumer`。
- 破坏 `UnifiedDemoModel` 中 `IDENTITY_LIVENESS` 与默认 `VIDEO_UNDERSTANDING` 的“研发暂停”安全边界。

---

## 3. 约束条件

- `kmp-binding/` 删除后，全仓 Gradle、Kotlin、Swift、CI、活跃脚本中不得再出现 `:kmp-binding`、`ODAIKitBinding` 或 `io.ondeviceai.binding`。
- `demo/androidApp/build.gradle.kts` 通过 `srcDir("../../examples/android-realtime-sr/src/main/kotlin")` 复用实时超分播放器源码，二者必须同步迁移。
- 必须继续通过：
  - `make test-offline`
  - `make check-copyright` 和 `./gradlew spotlessCheck`
  - `make test-kotlin`
  - `kmp/*` 单元测试（含新增 `kmp/speech` Android 文件 ASR / `finishMicrophone()` 测试）
  - `:demo:shared`、`:demo:androidApp`、`:examples:android-realtime-sr` 编译与测试
  - `:demo:shared:linkDebugFrameworkIosSimulatorArm64` 与 `demo/iosApp` 构建（在具备 Xcode 环境时）
- 历史归档记录（`docs/HANDOFF-*`、`docs/reports/*`、`docs/validation/*`、`docs/superpowers/*`、`docs/agent-tasks/*`、`probes/sherpa-runtime-materials/*`）作为历史证据保留原样，不做回溯修改。

---

## 4. 方案选择（Approaches）

| 方案 | 做法 | 权衡 | 结论 |
| --- | --- | --- | --- |
| **方案 1（彻底版）：按新 `kmp-*` 现有能力收口 + 补齐 `kmp/speech` 真实缺口 + 重写 iOS/Android Demo Host，彻底删除 `kmp-binding/` 与死代码** | 不保留任何回调桥接壳；重写 8 个 `demo/iosApp` Swift Host 对接精简 Demo 契约；补齐 `kmp/speech` Android 文件 ASR 与 `finishMicrophone()`；删除旧 `#if ODAI_*` 死分支、旧示例、旧探针和旧桥接单测。 | 最干净、无技术债，同时修掉真实 SDK 缺口；代价是改动面涵盖 Kotlin/Swift/脚本/测试，需要分步骤严格验证。 | **已选定**（用户确认“都按最彻底的方式来”） |
| 方案 1（妥协版）：保留 Demo 内部桥接壳 + 绕过 `kmp/speech` 缺口 | 搬移旧接口进 `demo/shared` 给 Swift 用，暂不修 `kmp/speech`。 | 短期改动小，但留下两套概念与将来必然要还的债。 | 未采用 |
| 方案 2：把 `kmp-binding` 缺失的旧大契约（完整 Identity 管理等）全量重写进 `kmp/*` | 先把旧回调协议全部协程化补进 `kmp/*` 再迁移。 | 提前冻结尚未真机验收的大契约，偏离当前收口目标。 | 未采用 |

---

## 5. 具体设计

### 5.1 彻底删除范围

1. **删除 `kmp-binding/` 目录**（含 `src/`、`apple/`、`player-apple/`、`ODAIPlaybackControl.podspec`、`REALTIME-SR.md`、`build.gradle.kts`）。
2. **从 `settings.gradle.kts` 移除 `include(":kmp-binding")`**。
3. **删除 `examples/android-sr-aar-consumer/`**（仅演示本地 `kmp-binding.aar` + `reference-player.aar`）。
4. **移除 `android/` 中专测旧 `Android*Bridge` 的 5 个测试文件及 `testImplementation(project(":kmp-binding"))`**：
   - `android/identity/build.gradle.kts` + `AndroidIdentityBridgeTest.kt`
   - `android/multimodal/build.gradle.kts` + `AndroidMultimodalBridgeTest.kt` + `AndroidMultimodalVideoBridgeTest.kt`
   - `android/speech/build.gradle.kts` + `AndroidSpeechBridgeIntegrationTest.kt`
   - `android/video/build.gradle.kts` + `AndroidVideoBridgeTest.kt`
   - 保留 `android/{identity,multimodal,speech,video}` 自身源码及其他测试。
5. **删除仅服务于 `kmp-binding` / `ODAIKitBinding` / SwiftPM 旧 Demo 的探针、脚本与非 CI 测试**：
   - `examples/bridge-probe/`、`scripts/check-swift-bridge.sh`
   - `probes/ios-{identity,multimodal,speech,video}-bridge/`
   - `scripts/generate-{identity,multimodal,speech,video}-bridge-tests.rb`
   - `scripts/generate-speech-demo.rb`、`scripts/generate-opencv-identity-app.rb`、`tools/generate_multimodal_device.py`
   - `tools/tests/test_{multimodal,speech,video}_bridge_project.py`、`tools/tests/test_speech_demo_project.py`、`tools/tests/test_generate_multimodal_device.py`
   - 注：均不在 `tools/ci-pure-tests.txt` 中。执行前需检查 `scripts/generate-pad-raw-score-app.rb` 等其他脚本是否无依赖影响。
6. **删除未编入 `demo/iosApp/OnDeviceAIDemo.xcodeproj` 的旧 Swift 死文件及 `OnDeviceAIDemoApp.swift` 中对应 `#if ODAI_*` 分支**：
   - `IdentityOpenCvHost.swift`、`MultimodalHost.swift`、`MultimodalModelHostFactory.swift`、`WeMMVideoDemoHost.swift`（以及仅被这些死文件引用的专属辅助文件，执行时逐个核对无主工程引用后删除）。
   - `OnDeviceAIDemoApp.swift` 中的 `#if ODAI_OPENCV_IDENTITY_DEMO`、`#if ODAI_MULTIMODAL_DEMO`、`#if ODAI_WEMM_VIDEO_DEMO`、`#if ODAI_MULTIMODAL_MLX_DEMO` 分支。

### 5.2 修复 `kmp/speech` Android 端真实缺口

- 审查 `kmp/speech/src/androidMain/.../AndroidSpeechAdapters.kt` 与 `kmp/speech-system/.../SystemSpeechBackends.android.kt` 及底层 `android/speech` / `android/backend-system-asr`：
  1. 若 `request.audioPath != null`：正确调用底层文件 ASR 能力（先核对 `android/speech` 已有接口是否支持文件识别；若底层系统后端本身不支持文件识别，则明确返回结构化 `OnDeviceAIError` / 不可用错误，绝不静默丢弃 `audioPath` 改为打开麦克风！）。
  2. 覆写 `finishMicrophone()`：将结束录音请求正确委托到底层 `SpeechRecognizer` / `SpeechAsrBackend` 会话，保证协程/状态机正确收尾。
  3. 增加 JVM 单元测试覆盖：`audioPath` 非空时的路由/显式错误、`audioPath` 为空时的麦克风路径、以及 `finishMicrophone()` 委托调用。
  4. `demo/androidApp/src/sherpaasr/.../DemoOfflineAsrFactory.kt` 改写为实现 `kmp-speech` 的 `SpeechAsrBackendProvider`（复用现有 `speechFilePcm` 与 `SherpaAsrBackend.transcribeFile`）。

### 5.3 `demo/shared` 彻底重构

1. **Gradle 依赖**（`demo/shared/build.gradle.kts`）：
   - 移除 `api(project(":kmp-binding"))` 和 `export(project(":kmp-binding"))`。
   - 不强制向 `ODAIKitDemo.framework` 导出未在 iOS Demo 中使用的 `kmp-identity` / `kmp-multimodal`（保留 `kmp-core`、`kmp-video`、`kmp-video-cunny`、`kmp-video-litert`、`kmp-realtime-sr`、`kmp-face`、`kmp-face-mlkit`、`kmp-speech`、`kmp-speech-system`、`kmp-voice-effects`）。
2. **删除 `Kmp*Bridge` 与 `IosKmpDemoFactories` 旧壳**：
   - 删除 `demo/shared/src/commonMain/kotlin/io/ondeviceai/demo/kmp/Kmp{Face,Speech,Video,VoiceEffects}Bridge.kt`、`demo/shared/src/iosMain/kotlin/io/ondeviceai/demo/IosKmpDemoFactories.kt` 与旧 `KmpVideoBridgeAndPreferenceTest.kt`。
3. **Demo ViewModel 直接面向 `kmp-*` 契约**：
   - `FaceViewModel` 直接使用 `FaceDetectionClient`（含简洁的 Demo 侧 `FacePlatformActions` / 权限回调接口，供 Android/iOS 调用）。
   - `VideoViewModel` 直接使用 `VideoSuperResolutionClient`、`BackendPreference` 与 `OutputLease`。
   - `SpeechViewModel` 直接使用 `SpeechClient`（TTS + 文件/麦克风 ASR + `finishMicrophone()`）。
   - `VoiceEffectsViewModel` 直接使用 `VoiceEffectsClient`（`VoiceEffectsPreset`：`ORIGINAL` / `HIGH` / `LOW`；**设计决策见第 6 节：Demo 暂不混入独立 OpenVoice V2 回调体系，保留 `demo/openvoice/` 资产目录不动**）。
   - `PlaybackDemoState` 直接复用 `io.ondeviceai.kmp.realtimesr` 的 `RealtimeSRBackends` / `RealtimeSRStatus`（或极简 UI 枚举，不含 `io.ondeviceai.binding`）。
   - `IdentityViewModel` / `MultimodalViewModel`：清理旧 `IdentityBridge` / `MultimodalBridge` 及 `IdentityGalleryPublication.kt` 与对应测试；在 `UnifiedDemoScreen` 中保留 `IDENTITY_LIVENESS` 与未启用 `VIDEO_UNDERSTANDING` 的 `FROZEN_PREVIEW` 卡片预览（如 `IMAGE_UNDERSTANDING` 未接后端则明确显示 `MISSING_BACKEND` / `MISSING_HOST`）。
4. **`MainViewController.kt`**：
   - 移除 `io.ondeviceai.binding.DemoActions` 与无调用的旧 `mainViewController` / `speechMainViewController` / `videoMainViewController` / `multimodal*MainViewController` 导出函数，仅保留主入口 `unifiedDemoViewController` 与实际需要的 Demo 自身契约。

### 5.4 `demo/iosApp` Swift Host 重写

受影响的 8 个主工程 Swift 文件（全部仅链接 `ODAIKitDemo.framework`，**零 SwiftPM `ODAIKit*` 依赖**）：
- `IOSFaceBridge.swift` / `DemoController.swift`
- `SpeechHost.swift`
- `VideoHost.swift`
- `VoiceEffectsHost.swift`
- `PlaybackEnhancementHost.swift` / `PlaybackEnhancementMetalRenderer.swift`
- `OnDeviceAIDemoApp.swift`

重构策略：
- 在 `demo/shared`（`commonMain` + `iosMain`）暴露极简、面向 Swift 友好的 `Demo*Host` / 权限/输入回调接口（**不复用旧 `Bridge*` 命名和回调状态机**，核心能力执行/取消/后端选择/租约管理全部由 `kmp-*` Client 完成，Swift Host 仅负责 UIKit/AVFoundation/Metal/权限弹窗/文件选择等原生平台职责）。
- `PlaybackEnhancementHost.swift` 与 `PlaybackEnhancementMetalRenderer.swift` 对接 `io.ondeviceai.kmp.realtimesr.RealtimeSuperResolutionController` + `RealtimeSRRendererHost`。
- 完成后重新运行/验证 `scripts/generate-xcode-projects.rb`（如需要）与 `xcodebuild` 编译检查。

### 5.5 `demo/androidApp` 迁移

1. 移除 `implementation(project(":kmp-binding"))`。
2. `MainActivity.kt`、`Face`、`SpeechHost.kt`、`VideoHost.kt`、`VoiceEffectsHost.kt`、`PlaybackEnhancementHost.kt`、`VideoInputStore.kt`、`MultimodalHost.kt`、`MultimodalInputStore.kt`、`DemoMultimodalRuntime.kt`、`DemoIdentityRuntime.kt`、`OpenVoiceAudio.kt` 全部脱离 `io.ondeviceai.binding.*`：
   - Face / Video / Speech / VoiceEffects 直接构造并使用 `kmp-*` Client。
   - `sherpaasr` flavor 改为提供 `SpeechAsrBackendProvider`。
   - `litertlm` flavor 改为通过 `kmp-multimodal` 的 `AndroidMultimodalBackendAdapter` 接入（或最小 Demo 适配）。
   - `opencvidentity` flavor 移除旧 `AndroidIdentityBridge` 包装（底层 `:android:backend-opencv-identity` 模块原样保留待 C 阶段插件化）。
   - `OpenVoiceAudio.kt`：随 `VoiceEffectsViewModel` 收口至 `VoiceEffectsClient` 而解耦（保留 `demo/openvoice/` 资产目录与构建准备逻辑仅在确认需要时清理，或从默认 `demo/androidApp` 移除未用引用）。
3. 更新 `demo/androidApp/src/test/` 与 `androidTest/` 中受影响测试，移除对旧 `io.ondeviceai.binding.*` 的依赖。

### 5.6 `examples/android-realtime-sr` 迁移

1. `examples/android-realtime-sr/build.gradle.kts`：`implementation(project(":kmp-binding"))` → `implementation(project(":kmp:kmp-realtime-sr"))`。
2. `RealtimePlaybackSession`、`PlayerActivity`、`PlaybackEnhancementHost`（`demo/androidApp`）等全面切到 `RealtimeSuperResolutionController` + `RealtimeSRRendererHost` + `RealtimeSRBackends` + `BackendPreference`。
3. 改写 `PresentationPolicyTest`、`RealtimeSRSelectionTest` 验证新控制器的代次守卫、乱序帧丢弃、模式可用性拒绝与原画回退语义。
4. 保留 `examples/android-realtime-sr/src/main/assets/` 等着色器与解码/EGL 逻辑不变。

### 5.7 CI、脚本、版本与文档

1. `tools/probe/ios-native-probe.sh` 与 `.gitlab-ci.yml`：移除 `:kmp-binding:iosSimulatorArm64Test`，改跑 `:kmp:*`（含核心、video、realtime-sr、face、speech、voice-effects）与 `:demo:shared:iosSimulatorArm64Test`。
2. `scripts/verify-apple.sh`：移除 `:kmp-binding:*` 任务与 `sh scripts/check-swift-bridge.sh`。
3. 版本号对齐：将 `gradle/kmp-publish.gradle.kts` 默认值、`README.md`、`docs/sdk/architecture.md`、`docs/sdk/usage-guide.md` 与 `kmp/README.md` 统一为 `0.3.0-SNAPSHOT`。
4. 文档更新：
   - `README.md` 目录树移除 `kmp-binding/`。
   - `docs/sdk/architecture.md` 第 6 节更新为 `kmp-binding/` 已退役。
   - `docs/sdk/usage-guide.md` 增加“按需引入（类比 CocoaPods subspec）”依赖速查表，明确“只要超分”时只需 `kmp-realtime-sr` 或 `kmp-video` / `kmp-video-cunny`，零模型、零重依赖。

---

## 6. 明确的默认决策（请审批时核对）

1. **OpenVoice V2 在 Demo 中的处理（方案 B）**：由于 `kmp-voice-effects` 目前只有 `ORIGINAL` / `HIGH` / `LOW` 三个预设，而本次要求彻底去掉旧 `VoiceEffectsBridge` 兼容体系，Demo 的变声页面统一只演示 `kmp-voice-effects` 客户端能力；`demo/openvoice/` 原始资产目录保留不动，未来如要纳入 SDK 可按 `VoiceEffectsBackend` 在 C 阶段接入。
2. **Identity / Multimodal 在 Demo 中的处理**：由于 `UnifiedDemoModel` 原本就已将 `IDENTITY_LIVENESS` 与默认 `VIDEO_UNDERSTANDING` 标记为 `FROZEN_PREVIEW`（研发暂停），彻底删除旧 `IdentityBridge` / `MultimodalBridge` 及 `IdentityGalleryPublication`；`ODAIKitDemo.framework` 不再强行导出未使用的 `kmp-identity` / `kmp-multimodal`。
3. **版本对齐**：`gradle/kmp-publish.gradle.kts` 默认值从 `0.2.0-SNAPSHOT` 统一对齐为 `0.3.0-SNAPSHOT`（与 `kmp/README.md` 保持一致）。
4. **旧示例与探针清理**：一并删除 `examples/android-sr-aar-consumer`、`examples/bridge-probe`、`probes/ios-*-bridge` 以及旧版 `generate-*-bridge-tests.rb`、`generate-speech-demo.rb`、`generate-opencv-identity-app.rb`、`tools/generate_multimodal_device.py` 和对应非 CI Python 测试。
5. **留给执行者（Builder）的小决策**：`demo/shared` 内部新 Demo 契约类型与 `demo/androidApp` 内部宿主的精确命名与文件拆分；`android/backend-opencv-identity` 等非默认 flavor 在 `demo/androidApp/src/opencvidentity*` 下的最小调整方式；`kmp/speech` 中底层 `android/speech` 若无文件识别实现时的精确 `OnDeviceAIError` 错误码选择（原则：显式失败、绝不静默降级到麦克风）。
