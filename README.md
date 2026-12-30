# OnDevice AI Kit

面向多 App 复用的跨平台端侧 AI SDK（Android API 26+ / iOS 15+）。

项目提供**零 Swift 胶水的 Kotlin Multiplatform（KMP）统一门面 SDK（`io.ondeviceai:kmp-*`）**，业务方只需在 `commonMain` 引入 Maven 依赖即可同时接入双端能力，无需拷贝 `.swift` 胶水代码或额外接入 SwiftPM；同时保留底层 Android / Apple 原生模块以兼容纯原生工程。

## 核心特性

- **零 Swift 胶水 KMP 接入**：iOS 原生实现与 Metal 着色器通过静态 CBridge 直接内嵌进 `.klib`，业务工程零 Swift 桥接代码。
- **统一显式后端路由**：所有能力共用 `CapabilityBackendProvider` / `CapabilityClient` / `CapabilityExecutor` 协议与 `BackendPreference`（`Auto` / `ByKind(SYSTEM|MODEL|SHADER|VENDOR)` / `Explicit(id)` / `Priority(order)`），默认严格模式（`FallbackPolicy.STRICT`），绝不静默降级或切换后端。
- **按需裁剪、解耦重型运行时**：核心契约与可选重型后端（LiteRT、ML Kit、CuNNy、Sherpa ONNX、OpenCV、MLX VLM 等）分模块独立分发。
- **严格生命周期与资源所有权**：支持协程取消与关闭排空（`close()` 等待底层任务结束）；文件产出采用 `OutputLease` 租约模式，交付后独立于客户端生命周期，由调用方显式调用 `release()` 清理。
- **纯离线可控**：模型资产校验/安装与系统权限（相机、麦克风、语音识别等）由宿主管理，SDK 不隐式弹窗或下载可执行代码。

## KMP SDK 模块一览

> 默认版本由 [gradle/kmp-publish.gradle.kts](gradle/kmp-publish.gradle.kts) 控制（`0.5.0-SNAPSHOT`），可通过 `-PodaiSdkVersion=<ver>` 统一指定；表中坐标为内网默认 `io.ondeviceai`，公开发布通过 `ODAI_GROUP_ID=io.github.amatsuzero` 切换为 `io.github.amatsuzero`（仅改 publication 坐标，不改 `project.group`）；详见 [kmp/README.md](kmp/README.md)。

| Gradle 模块 | Maven 坐标 | 能力说明 | Android 后端 | iOS 后端（内嵌静态库） |
| --- | --- | --- | --- | --- |
| `:kmp:kmp-core` | `io.ondeviceai:kmp-core` | 上下文、后端偏好/解析器、错误模型与逐帧 `FrameBuffer` 契约 | `OnDeviceAIContext(Context)` | `libODAIKitCoreCBridge.a` |
| `:kmp:kmp-video` | `io.ondeviceai:kmp-video` | 离线视频超分 `VideoSuperResolutionClient` 与逐帧 `FrameSRClient` | `android:video` 契约 | `libODAIKitVideoCBridge.a`（VideoToolbox 4×，iOS 26+） |
| `:kmp:kmp-video-cunny` | `io.ondeviceai:kmp-video-cunny` | 离线视频 CuNNy 2× 超分（零模型） | GLES 3.1 + EGL + MediaCodec | `libODAIKitVideoCuNNyCBridge.a`（Metal，iOS 15+） |
| `:kmp:kmp-video-litert` | `io.ondeviceai:kmp-video-litert` | 可选端侧模型超分插件 | LiteRT ESRGAN 4× | 空实现（返回 `null`） |
| `:kmp:kmp-realtime-sr` | `io.ondeviceai:kmp-realtime-sr` | 播放时实时超分控制器 `RealtimeSuperResolutionController` 与能力探测 | GLES 3.1 `GlesCuNNyShaderEngine` + `.comp` | `libODAIKitRealtimeSRCBridge.a`（内嵌 Metal 着色器） |
| `:kmp:kmp-face` | `io.ondeviceai:kmp-face` | 人脸检测 `FaceDetectionClient` | `android:face` 契约 | `libODAIKitFaceCBridge.a`（Apple Vision） |
| `:kmp:kmp-face-mlkit` | `io.ondeviceai:kmp-face-mlkit` | 可选人脸检测插件 | Bundled ML Kit | 空实现（返回 `null`） |
| `:kmp:kmp-speech` | `io.ondeviceai:kmp-speech` | 语音 TTS 与文件/麦克风 ASR `SpeechClient` | `android:speech` 契约 | `libODAIKitSpeechCBridge.a`（AVSpeech / SFSpeech） |
| `:kmp:kmp-speech-system` | `io.ondeviceai:kmp-speech-system` | 可选系统语音插件 | Android 系统 TTS / ASR | 空实现（返回 `null`） |
| `:kmp:kmp-voice-effects` | `io.ondeviceai:kmp-voice-effects` | 离线变声 `VoiceEffectsClient` | `android.windowed-pitch`（DSP） | `libODAIKitVoiceEffectsCBridge.a`（`apple.time-pitch`） |
| `:kmp:kmp-multimodal` | `io.ondeviceai:kmp-multimodal` | 图文/视频多模态问答 `MultimodalClient`（流式 `Flow`） | 纯契约门面（零重型依赖） | 纯契约门面（零重型依赖） |
| `:kmp:kmp-identity` | `io.ondeviceai:kmp-identity` | 人脸身份与活体 `IdentityClient`（默认 `UNVERIFIED` 安全边界） | 纯契约门面 | `libODAIKitIdentityCBridge.a`（默认 `UNVERIFIED`） |

## 快速开始（KMP 业务工程）

### 1. 配置公共 Maven 仓库

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
```

正式公开版本以 `io.github.amatsuzero` 坐标从 Maven Central 消费，可用版本以 Central 实际发布结果为准；内网发布仍保持 `io.ondeviceai`。发布流程见 [公开发布指南](docs/release/public-maven-central.md)。

### 2. 按需添加依赖（`commonMain`）

```kotlin
val odaiVersion = "<public-release-version>" // 替换为 Maven Central 已发布版本

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.amatsuzero:kmp-core:$odaiVersion")
            implementation("io.github.amatsuzero:kmp-video:$odaiVersion")
            implementation("io.github.amatsuzero:kmp-video-cunny:$odaiVersion")  // 双端 CuNNy 2×（零模型）
            implementation("io.github.amatsuzero:kmp-video-litert:$odaiVersion") // 可选：Android LiteRT ESRGAN 4×
        }
    }
}
```

> 若业务 iOS 工程已通过 KMP SDK 引入 `io.github.amatsuzero:kmp-*`（或内网的 `io.ondeviceai:kmp-*`），请勿同时链接同名 `native/apple/` SwiftPM 包，以避免静态库符号冲突。

### 3. 初始化与调用示例

```kotlin
// 平台入口创建一次上下文
// androidMain: val aiContext = OnDeviceAIContext(applicationContext)
// iosMain:     val aiContext = OnDeviceAIContext()

val videoClient = VideoSuperResolutionClient.create(
    context = aiContext,
    extraBackends = listOfNotNull(
        createCuNNyVideoBackend(aiContext),
        createLiteRtEsrganVideoBackend(modelPath, outputDir),
    ),
)

// 显式选择后端类型（默认 STRICT 模式，不可用时报错而非静默回退）
val result = videoClient.process(
    request = VideoSuperResolutionRequest(inputPath = inputPath, scaleFactor = 2),
    preference = BackendPreference.Explicit("cunny"),
)
try {
    // 使用 result.output.outputPath
} finally {
    result.output.release()
}
```

在 [CMP Demo](demo/) 体验各项能力，或查看 [Demo 的超分调用](demo/shared/src/commonMain/kotlin/io/ondeviceai/demo/VideoViewModel.kt)和 [SDK 接入与使用指南](docs/sdk/usage-guide.md)。CMP 的图像理解、视频理解和身份能力页始终通过对应 KMP 客户端创建；默认构建未注册可选重型后端时，`isAvailable()` 返回 `false`，页面保留并显示真实的不可用原因。

### 可用性检查约定

- 调用能力或显式选择后端前，先调用 `isAvailable(preference)` 或 `availableBackends()` 确认目标可用；`availableBackends()` 仅返回 `CapabilityStatus.AVAILABLE` 的后端。
- `listBackends()` 返回全部已注册后端（含不可用项），用于诊断与展示 `unavailableReason`；离线视频描述符查询使用 `VideoSuperResolutionClient.listBackendDescriptors()`，实时超分控制器使用同步 `listBackends()` / `availableBackends()`。
- 默认 `FallbackPolicy.STRICT` 下，调用不可用后端会抛出 `OnDeviceAIError.BackendUnavailable`，不会静默降级。
- 依赖高系统版本的 API（如 iOS 26+ `VideoToolbox` 超分）在运行时于 iOS < 26 真机上报 `UNAVAILABLE` / `REQUIRES_OS_VERSION`、在模拟器上上报 `UNAVAILABLE` / `UNSUPPORTED_DEVICE`，并自动从 `availableBackends()` 中过滤。已在 iPhone 16 Pro Max（iOS 27.3.1）确认 960×540 实时 2× 与默认 Demo 上屏，见[真机验收记录](docs/validation/ios-videotoolbox-realtime-sr-20261223.md)。

## 原生接入与可选扩展

- **Apple 原生（Swift Package）**：路径 `native/apple/`，提供 `ODAIKitCore`、`ODAIKitModelStore`、`ODAIKitFace`、`ODAIKitAppleVision`、`ODAIKitSpeech`、`ODAIKitAppleSpeech`、`ODAIKitIdentity`、`ODAIKitVideo`、`ODAIKitAppleVideo`、`ODAIKitMultimodal`、`ODAIKitVoiceEffects` 等 products。
- **Android 原生模块**：`native/android/{sdk-core,model-store,face,backend-mlkit,speech,backend-system-tts,backend-system-asr,identity,video,voice-effects,multimodal}`。
- **独立增强/可选插件包**（按需启用，不随默认 KMP 24 模块基线发布）：
  - `kmp/speech-sherpa`（`:kmp:kmp-speech-sherpa`，需 `-PsherpaMavenRepo` 或 `-PenableSherpaPlugin=true`）— 封装 `native/android/backend-sherpa-asr`，见 [prepare_sherpa_asr.py](tools/prepare_sherpa_asr.py)
  - `kmp/multimodal-litertlm`（`:kmp:kmp-multimodal-litertlm`，需 `-PlitertlmMavenRepo` 或 `-PenableLiteRtLmPlugin=true`）— 封装 `native/android/backend-litertlm`
  - `kmp/identity-opencv`（`:kmp:kmp-identity-opencv`，CMP 使用 `-PenableOpenCvIdentity=true`，也可用 `-PopencvMavenRepo` 或 `-PenableOpenCvIdentityPlugin=true`）— 封装 `native/android/backend-opencv-identity`（强制 `UNVERIFIED` 安全边界）
  - `native/apple-mlx/`（`ODAIKitAppleMLXVLM`，arm64 iOS 18+ SwiftPM 可选扩展，不静态内嵌至 iOS 15+ `.klib`）— 见 [MLXVLM 验证](docs/validation/apple-mlxvlm-backend.md)
  - iOS KMP 单图可选 MLX：基础构建保留 iOS 15.1 且不含 MLX，独立启用版以 iOS 18.0 构建。见 [接入与签名成品预检](docs/validation/ios-kmp-mlx-release-integration.md)；最低版本真机与 Apple Validate App 待验。
  - `native/apple-opencv/`（`ODAIKitOpenCVIdentity`，依赖预置 `Vendor/opencv2.xcframework` 的独立 SwiftPM 扩展）
  - 历史 WeMM 视频理解实验与验收记录 — 见 [时序覆盖说明](docs/validation/w6-video-temporal-coverage-20261127.md) 与 [夹具说明](demo/iosApp/UITests/Fixtures/WeMM/README.md)。现行 CMP 视频理解入口统一使用 `MultimodalClient`，默认未注册后端。

## 目录结构

```text
ondevice-ai-kit/
├── kmp/                 # 12 个默认 KMP SDK 模块 + 3 个 opt-in 重型后端插件模块
├── native/              # 供原生应用直接接入，也由 KMP 复用
│   ├── android/         # Android 原生 SDK 模块与可选后端
│   ├── apple/           # Apple 原生 SwiftPM SDK 模块与单测
│   ├── apple-cbridge/   # iOS C ABI 静态桥接层（8 个静态库源码 + Metal 着色器与声明）
│   ├── apple-mlx/       # 可选 Apple SwiftPM 扩展（MLX VLM，iOS 18+）
│   └── apple-opencv/    # 可选 Apple SwiftPM 扩展（OpenCV 身份诊断，需预置 xcframework）
├── demo/                # 唯一可运行的 Compose Multiplatform Demo（Android / iOS）
├── fixtures/            # 契约与人脸测试夹具
├── research/            # 历史实验探针与基准（非 SDK 源码）
│   ├── probes/          # 实验/报告探针
│   └── benchmark/       # 基准 schema 与 p11 数据
├── config/copyright/    # Copyright 模板（Spotless 与 IntelliJ/Android Studio 配置）
├── docs/                # 架构文档、接入指南、API 手册、路线图与验收记录
├── scripts/             # 构建、验证、发布、生成 Xcode 工程与版权配置脚本
└── tools/               # 离线测试、benchmark 报告与 CI 辅助工具
```

## 文档导航

| 文档 | 内容 |
| --- | --- |
| [SDK 架构设计](docs/sdk/architecture.md) | 四层架构、12 模块拓扑、静态 CBridge 原理、后端路由与 Lease 生命周期 |
| [KMP SDK 接入与使用指南](docs/sdk/usage-guide.md) | Nexus 配置、按需裁剪依赖、各能力完整示例与发布流程 |
| [KMP SDK API 参考手册](docs/sdk/api-reference.md) | 全部模块公开 API 签名、错误模型与内置后端速查表 |
| [CMP 统一 SDK 与 0.5.0 快照记录](docs/validation/cmp-sdk-snapshot-0.5.0-20261224.md) | CMP 多模态/身份接入、双端验证与内部 Nexus `0.5.0-SNAPSHOT` 发布证据 |
| [KMP SDK 0.5.0 候选发布清单（正式发布暂停）](docs/release/2026-12-kmp-sdk-0.5.0-release-checklist.md) | 24 模块 / 60 坐标、候选收据与正式发布暂停状态 |
| [KMP 模块速览](kmp/README.md) | KMP 子模块坐标表与 Nexus 发布说明 |
| [公开发布指南](docs/release/public-maven-central.md) | Maven Central 双坐标、签名变量、手动前置配置与 bundle 上传状态 |
| [路线图](docs/ROADMAP.md) | 阶段状态、后续规划与等待真机验收的 TODO |
| [第三方声明](THIRD_PARTY_NOTICES.md) | 依赖清单、CuNNy LGPL-3.0-or-later 等嵌入式着色器合规说明 |
| [Benchmark 协议](docs/validation/benchmark.md) | 性能测量方法、报告工具与[设备矩阵](docs/validation/device-matrix.md) |

## 构建、测试与 API 文档

### 环境要求

- **JDK 17+**、**Android SDK platform 36**（设置 `JAVA_HOME`、`ANDROID_HOME` 或 `local.properties`）
- **Xcode**（iOS / CBridge 构建与测试）
- **Python 3.12+**（离线纯 Python 守门测试）
- 已固定版本：Gradle 9.4.1、Kotlin 2.4.0、AGP 9.1.0、Compose Multiplatform 1.11.1、Dokka 2.3.1、Spotless 8.1.0

### 常用命令

```sh
# 1. 生成 KMP SDK 的 Dokka HTML API 文档（输出至 build/dokka/html/index.html）
./gradlew :dokkaGenerate

# 2. SDK 全量验证 / 分发演练
./scripts/verify-kmp-sdk.sh
./scripts/publish-kmp-nexus.sh --version 0.5.0-SNAPSHOT --dry-run

# 3. 平台与离线测试
make test-offline           # 离线纯 Python 测试（tools/ci-pure-tests.txt）
make test-kotlin            # Android JVM 单测（backend-sherpa-asr 需传 SHERPA_REPO）
make check-central-artifacts CENTRAL_STAGING_DIR=build/central-preview  # 校验 staged 产物与 .asc 签名
./scripts/verify-apple.sh
./scripts/verify-android.sh

# 4. Copyright 校验与一键补齐
./gradlew spotlessCheck             # 校验 kmp/ 与 native/android/ 的 Kotlin 版权头
./gradlew spotlessApply             # 自动补齐 Kotlin 版权头
python3 scripts/copyright_headers.py           # 校验全部 SDK 源码（含 Swift / C / H）
python3 scripts/copyright_headers.py --apply   # 自动补齐全部 SDK 源码

# 5. Demo 构建
./gradlew :demo:androidApp:assembleDebug
./gradlew :demo:shared:linkDebugFrameworkIosSimulatorArm64  # 真机改为 IosArm64
```

> **关于 iOS Demo 工程**：`demo/iosApp/OnDeviceAIDemo.xcodeproj` 已迁移至零 SwiftPM 方案，仅链接单一 `ODAIKitDemo.framework`；如需重新生成可执行 `ruby scripts/generate-xcode-projects.rb`。

SmolVLM2 短视频理解可在双端 CMP Demo 中选装。见[构建、模型准备与验证记录](docs/validation/cmp-smolvlm2-short-video-20261230.md)。

## 公开发布与签名密钥管理

同一份源码服务两套坐标：内网默认 `io.ondeviceai`，公开侧由 `ODAI_GROUP_ID=io.github.amatsuzero` 注入。`project.group` 固定为 `io.ondeviceai`，以保证 Kotlin/Native commonizer 输出路径稳定，只把 Maven publication 的 `groupId` 切为公开 namespace；无需分叉分支。

### 发布前的账号与密钥配置（仓库所有者人工操作）

1. 登录 [Sonatype Central Portal](https://central.sonatype.com/)，确认 `io.github.amatsuzero` namespace 为 `Verified`（未自动验证时按页面提示创建以 Verification Key 命名的临时公开仓库，验证通过后删除）。
2. 在 Portal 的 **View User Tokens** 生成一对 username / password（不是登录密码）。
3. 将 GPG 公钥上传到公钥服务器（`keyserver.ubuntu.com` / `keys.openpgp.org`）：`gpg --keyserver hkps://keyserver.ubuntu.com --send-keys <KEY_ID>`，或在 [keys.openpgp.org/upload](https://keys.openpgp.org/upload) 提交公钥文件并完成邮件验证。Central Portal 在部署校验时从公钥服务器拉取公钥，没有独立的公钥上传页面。
4. 在 GitHub 仓库 **Settings → Secrets and variables → Actions** 写入以下 Secrets（私钥、口令与 Token 绝不写入 Git、CI 日志或对话）：

   | Secret | 用途 |
   | --- | --- |
   | `ODAI_SIGNING_KEY` | ASCII-armored GPG 私钥全文，CI 以内存密钥签名 |
   | `ODAI_SIGNING_PASSWORD` | 该私钥口令 |
   | `ODAI_SIGNING_KEY_ID` | 可选，密钥 Key ID |
   | `ODAI_CENTRAL_USERNAME` / `ODAI_CENTRAL_PASSWORD` | Central Portal User Token（bundle 上传用） |

### 换机器后如何继续签名

CI 签名只使用 GitHub Secrets 中的内存密钥，**不依赖本机是否还保留私钥**。本地换机器时二选一：

- **沿用同一把密钥（推荐）**：把现有 ASCII-armored 私钥与口令通过带外安全方式（加密介质或密码管理器，不走 Git / 聊天 / 邮件）迁到新机器，`gpg --import` 导入即可；公钥已在公钥服务器上，无需重传，历史版本签名验证不受影响。若同时更新 Secrets，私钥全文与口令须与当前公钥匹配。
- **在新机器重新生成**：用 `gpg --full-generate-key`（RSA 4096）生成新密钥，导出私钥与公钥，上传新公钥到公钥服务器，并替换 `ODAI_SIGNING_KEY` / `ODAI_SIGNING_PASSWORD` / `ODAI_SIGNING_KEY_ID`。Central 允许同一 namespace 下有多个有效签名密钥，但不要撤掉旧公钥，否则旧版本会因 `No public key` 失败。

更省心的长期做法是把签名密钥的生成与托管放到 GitHub Actions（生成后直接写入 Secrets 并上传公钥），本机不持有私钥；该方案尚未实现。

### 上传到 Central Portal

`public-release-candidate` 工作流默认只构建、签名、校验并上传候选 Artifact（执行 `tools/central_artifact_check.py <staging> --require-signature` 与逐个 `gpg --verify`），不会上传 Central。手动运行时勾选 `upload_to_central` 才会上传已校验的 bundle：

```sh
python3 scripts/publish-central-bundle.py build/public-maven-staging/<version> --dry-run
python3 scripts/publish-central-bundle.py build/public-maven-staging/<version> --publishing-type USER_MANAGED
```

脚本会把 staging 打包为 zip（排除 `maven-metadata*` / `staging-manifest.json` / `.asc` 校验和等 Central 不接受的文件），用 `ODAI_CENTRAL_USERNAME` / `ODAI_CENTRAL_PASSWORD` 调 Central Publisher API 上传并轮询到 `VALIDATED`，然后把 deploymentId 落盘到 `build/central-bundle/`（不含凭据）。**默认 `USER_MANAGED` 仍需人工在 Portal 点 Publish 才真正同步到 Maven Central；已发布版本不可删除或修改。** 若上传响应丢失，可用 `--deployment-id <uuid>` 只轮询、不重复上传。

截至 2026-12-24，尚未对真实 Central 执行过上传；完整操作步骤见 [公开发布指南](docs/release/public-maven-central.md)。

## Copyright 与新建文件自动头注释

本项目自研 SDK 源码统一使用以下版权头（自动跳过第三方着色器与声明文件，如 CuNNy `.comp` / `.metal` 及 `notices/`）：

- Kotlin（`.kt`）：
  ```kotlin
  /*
   * Copyright (c) 2026 AmatsuZero. All rights reserved.
   * SPDX-License-Identifier: Apache-2.0
   */
  ```
- Swift / C / Header（`.swift` / `.h` / `.c`）：
  ```swift
  //
  // Copyright (c) 2026 AmatsuZero. All rights reserved.
  // SPDX-License-Identifier: Apache-2.0
  //
  ```

由于 `.idea/` 不纳入版本控制，新克隆仓库后可执行以下命令一键启用：

```sh
bash scripts/setup-copyright.sh --with-hook
```

该脚本会完成两件事：
1. 将 [config/copyright/idea/](config/copyright/idea/) 下的版权模板写入本地 `.idea/copyright/`，此后在 IntelliJ IDEA / Android Studio 中**新建 `.kt` / `.swift` 文件将自动插入版权头**（使用动态年份 `$today.year`）。
2. 将 Git `core.hooksPath` 指向 `.githooks/`，在 `git commit` 前自动通过 `scripts/copyright_headers.py` 检查新增/修改的 SDK 源码文件。

## 项目状态与许可

- **里程碑状态**：按原始阶段停止点复核，基础里程碑 **10/12**（P4、P11 未完成），完整记录见 [ROADMAP](docs/ROADMAP.md) 与 [逐阶段证据](docs/validation/roadmap-progress-audit-20261026.md)。构建通过不等同于最低系统（iOS 15 / API 26）真机验收通过。
- **许可说明**：项目自身代码采用 [Apache License 2.0](LICENSE)（`SPDX-License-Identifier: Apache-2.0`）。第三方依赖与嵌入式着色器（含 CuNNy LGPL-3.0-or-later）遵循各自许可，详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
- **代码仓库**：GitHub 主仓 <https://github.com/AmatsuZero/ondevice-ai-kit> · GitLab 内部镜像（地址不公开；同步说明见 [remote-sync.md](docs/validation/remote-sync.md)）。
