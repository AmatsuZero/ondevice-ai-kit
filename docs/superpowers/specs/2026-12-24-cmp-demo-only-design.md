# CMP Demo 收口与 SDK 消费验证设计

## 交付目标

`demo/` 下的 Compose Multiplatform App 是仓库唯一面向用户的 Demo，Android 和 iOS 共用能力入口。全新检出没有根目录 `examples/`，也没有 `:examples:*` Gradle 模块。接入指南按能力展示最小调用代码，并链接 CMP 中已接入能力的真实源码。纯原生 SDK 的接入方式继续在指南中用 Swift 和 Kotlin 片段说明。

发布与原生接入验证可以生成临时消费者工程。仓库只跟踪这些验证所需的构建模板、调用代码和断言。生成的工程、APK、Xcode 项目及构建输出由验证脚本写到构建输出目录，以独立构建或测试目标执行。README 的体验入口只指向 CMP。

## 现状

设计以 `main` 的 `83fe2ee2` 为基线。`57f8a48d` 将实时超分体验入口接入 CMP。`0809597e` 接入 Android SDK 的 Spatial 后端，`12b1af30` 增加 Vulkan 后端，`6e71cbca` 将 iOS Demo 切到 SDK 的 CuNNy 和 VideoToolbox 后端。Android CMP 的 Kotlin source set、`sr/` assets 和 `srtiming` CMake 目标仍来自 `examples/android-realtime-sr`。因此删除旧目录前需要先迁回播放器宿主依赖。

默认 CMP 使用 Gradle `project(...)` 依赖仓内 SDK 模块。`scripts/publish-kmp-nexus.sh` 则通过 `examples/kmp-consumer` 从 Maven staging 仓验证发布产物。同一种能力在 CMP 里可用和在独立消费者里成功解析、链接，分别由这两条路径验证。

## Android 播放器与设备测试

- 将 `RealtimePlaybackSession`、解码与渲染类、`srtiming` JNI 代码和仍使用的 `sr/` assets 放进 `demo/androidApp` 自身的 Kotlin、CMake 和资源目录。保留现有包名与 JNI 符号、asset 相对路径、着色器版权和来源声明。现有 `PlaybackEnhancementHost` 继续注入 SDK 帧处理器，播放模式、回退、呈现状态及资源释放沿用当前路径。
- 退役独立 `PlayerActivity`、旧应用和 `:examples:android-realtime-sr`。移除默认 CMP manifest 中的旧 Activity 注册。将仍需执行的打开失败恢复、同源重开、暂停预览、切换、EOS 重播、退出清理和帧时序检查放到 CMP 测试入口，复用现有 `PlaybackSessionInstrumentation` 和生产 session。测试夹具和诊断参数从测试端传入，发布变体只包含面向用户的播放入口。
- 更新 `tools/probes` 的运行目标、APK 路径和测试入口。旧设备探针如有 CMP 已覆盖的场景，使用 CMP 结果。Google SR 可用性和时序采集作为显式启用的测试，保留依赖所需的测试构建配置及证据字段。报告分别记录选择的模式、实际呈现和回退。历史 APK、测量记录、包名和历史命令保留在原有证据里。现行复跑文档指向新的测试入口。
- CuNNy 离线测试直接读取 SDK 的 `native/apple-cbridge/realtime-sr/notices/CuNNy.metal.txt`。它与旧 `reference/CuNNy.metal` 的 SHA-256 均为 `d1ec82236af13bf2dbd23f9488ad69d3bdc3a3a1a8c471c4ca3d84ba710d9fda`。同步更新 shader 生成命令，并保留既有合规声明和上游来源。

## SDK 消费验证与旧目录处理

由现有发布及平台验证脚本使用 `tools/tests/fixtures/consumers/` 下的最小夹具，在各自独立的构建输出目录生成测试工程。生成过程保留现行入参和解析策略。使用指定 staging 仓执行 KMP 检查时，`io.ondeviceai` 坐标只从该仓解析，生成工程没有仓内 SDK 项目依赖或 composite build。这样缺失产物会在该次验证中直接失败。远端消费使用明确传入的目标仓与版本。

| 旧目录 | 收口后 |
| --- | --- |
| `android-realtime-sr` | 播放器运行代码归 CMP，必要的诊断归 CMP 测试，移除独立 App 和模块。 |
| `kmp-consumer` | 保留现有零 Swift 用例和 Maven 坐标依赖作为夹具。`verify-kmp-sdk.sh` 与 `publish-kmp-nexus.sh` 生成独立工程，运行 Android 宿主测试、iOS 模拟器测试和 iOS 设备、模拟器两个 arm64 framework 链接。 |
| `android-native`、`android-identity-native`、`android-multimodal-native` | 用户调用示例进接入指南。`verify-android.sh` 用临时原生消费者覆盖现有的接入、构建和 lint 检查，保留需要直接消费 Maven 产物的场景。 |
| `android-speech`、`android-litertlm-native` | 调用说明进指南。已有契约、可用性及可选后端检查由现有 SDK 测试或临时消费者承载。根据原用例断言迁移覆盖，包括系统语音、Sherpa 和 LiteRT-LM 的显式启用条件。 |
| `ios-native`、`ios-identity-native`、`ios-multimodal-native`、`ios-speech-native` | 只保留验证 SwiftPM 源码接入、XCFramework 消费及 speech 契约所需的夹具。已有生成器从夹具生成测试工程，`verify-apple.sh` 继续做原生构建检查。`generate-xcode-projects.rb` 生成用户体验工程时只生成 CMP。 |
| `ios-mlxvlm-native` | 将生成器所需的 Swift 测试代码、基准代码和模板归测试夹具。保留现有 XcodeGen 生成、portable source 布局和 lock 一致性检查。 |

README、SDK 接入文档和当前维护手册更新到 CMP 或相应脚本。历史验收记录可以保留原路径，现行构建、CI、脚本、生成器、测试和可执行的复跑说明使用新路径。提交时删除全部 12 个旧子目录，避免在另一个目录继续维护同样的独立展示 App。

## 验收

1. 从干净检出运行验证。Git 树无根 `examples/`，Gradle 工程列表无 `:examples:*`。构建、CI、测试、生成器与现行文档检查无旧路径依赖。Android 和 iOS 默认各自只有 CMP 的用户体验入口。
2. 构建默认 Android CMP APK、iOS CMP framework 和 Xcode App。通过 Android 播放器测试与 iOS 播放 UI 冒烟。从 Android CMP 入口实际选片并播放，确认显示、模式选择、原画回退、EOS 重播与退出清理。验证 APK 的 `libsrtiming.so`、仍在用的 shader 和 notice。真机只用于核实设备端能力与真实呈现，模拟器结果按模拟器报告。
3. 执行离线测试、Android 与 Apple 原生消费验证、生成器测试。运行 `publish-kmp-nexus.sh --dry-run` 并验证本次 staging 产物实际被零 Swift 工程消费。用缺失指定产物的隔离 staging 验证消费者失败，确认没有其他 Maven 仓掩盖缺失依赖。发布、签名和分发保持在单独授权的流程中。

实现从干净 worktree 开始。主工作区已有涉及 README、Gradle 和发布脚本的未提交发布配置，后续集成按实际 diff 协调，保留这些改动及现有设备 App、模型和验收素材。
