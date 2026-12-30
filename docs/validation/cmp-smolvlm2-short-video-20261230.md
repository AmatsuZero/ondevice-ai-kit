# CMP Demo：SmolVLM2 短视频选装

短视频页复用现有 SDK 的 `generateVideoAsFlow`。入口为「探索 → 视频 → 视频理解」。通过系统文件选择器选择受支持的本地短片，填入提示词并生成。页面显示累计文本和完成时的实际后端；取消会清空未完成的文本，等后端排空后可用同一输入重试。两端的图像页和视频页分别持有客户端，共用同一份模型文件。SDK 保持 `0.5.0-SNAPSHOT`。

## Android

```sh
rtk proxy python3 scripts/gradle-local.py \
  -PenableAndroidSmolVlm2Plugin=true :demo:androidApp:assembleRelease
```

Vulkan 版另加 `-PodaiSmolVlm2Vulkan=true`，原生构建要求与缓存覆盖参数见 [Android provider](android-smolvlm2-provider-20261230.md#复跑)。视频页默认显式选择 CPU，可以改选 Vulkan；不支持时显示不可用原因。用「模型」页的图像或视频理解条目导入同一个 [SmolVLM2 模型 ZIP](android-cmp-smolvlm2-image-20261230.md)。测试安装可用 `-PwalkiePreviewApplicationId=io.ondeviceai.demo.smolvlm2cmpvideo` 隔离 App 和模型。默认包不带 SmolVLM2，选装开关与 LiteRT-LM 互斥。

## iOS

按 [iOS SDK MLX 接入说明](ios-kmp-mlx-release-integration.md#资源步骤)生成带视频入口的运行时包，或使用既有的同版本运行时包。按默认 Demo 流程备好 Apple CBridge 产物，再执行：

```sh
rtk proxy python3 scripts/gradle-local.py -PenableMlxPlugin=true \
  :demo:shared:linkDebugFrameworkIosArm64 \
  :demo:shared:linkDebugFrameworkIosSimulatorArm64
rtk proxy ruby scripts/generate-ios-mlx-demo.rb --kmp-runtime-package /path/to/Runtime
```

打开独立生成的 `demo/iosApp/OnDeviceAIDemoMLX.xcodeproj`，构建 `OnDeviceAIDemo` scheme。目标最低 iOS 18，包 ID 是 `io.ondeviceai.ondeviceaidemo.mlxvideo`。按 [单图包的模型准备步骤](ios-cmp-smolvlm2-image-20261228.md)校验 14 个文件，再把目录复制到这个独立 App 的 `Documents/smolvlm2-model`。运行时与其四个资源 bundle 随包安装；模型权重另放。模拟器仅用于构建和界面测试。重建 KMP 后需移走旧生成工程并重新生成。默认工程保持 iOS 15.1；不传生成器参数仍走原来的单图测试包。

## 本地验证（2026-12-30）

- Android：默认 Debug 和 SmolVLM2 CPU／Vulkan 选装 Release 构建通过；选装包含 arm64 JNI，默认包不含，两包均未打入 SmolVLM2 权重。
- iOS：默认模拟器、选装设备和模拟器构建通过；选装真机包通过开发签名校验并装到 iPhone 16 Pro Max。真机产物的 MLX runtime 与宿主最低版本都是 18.0，宿主没有 MLX 启动链接，四个资源 bundle 与运行时收据匹配。通用发布预检会拒绝 Demo 原有的 `OpenVoice/converter.onnx`；MLX 布局核查在仅排除既有 OpenVoice 目录的产物副本上通过，实际签名包单独验签。未做 App Store 校验。
- 共享 Demo 的 Android host 与 iOS simulator 测试、`spotlessCheck` 通过。视频回归覆盖累计文本、取消排空、保留输入、重试和实际后端 ID。

### Pixel 9 Pro XL

在隔离包中，从视频理解模型页通过系统文件选择器导入已准备的模型 ZIP，再从视频理解页选择公开 N01 猫吃东西片段（4 秒，H.264/BT.709，512×288，SHA-256 `d2f7cafc883b0a582f5cd24e8ba57efe02c9f88c80fb404d650965eb64436427`）。使用页面默认提示词 `Describe this video.`。CPU 首次点击生成后从页面取消，未保留答案，输入仍在，生成按钮恢复可用。该次未捕获原生取消检查点。随后在同一进程重试，页面报告 `smolvlm2.android.cpu`，回答识别到黑白猫在吃东西，原生日志确认 `vision ready: CPU, cpuThreads=8`。此次是页面链路冒烟，不作为质量或耗时基准。

同一进程切换到 Vulkan 后用原输入再生成，页面在生成过程中显示了部分文本，最终报告 `smolvlm2.android.vulkan`；原生日志确认 `vision ready: Vulkan0, cpuThreads=8`。两次完整运行的可见答复一致，均识别到黑白猫在吃东西，且结尾都停在半句。原答、可见输出轮询和设备日志见 `pixel-video-result.json`、`pixel-video-native.log`、`pixel-video-vulkan-native.log`；未复测 HuggingSnap 对照。

### iPhone 16 Pro Max

首次复制模型报 `Command timeout of 120.0 seconds exceeded. Assuming command got stuck and aborting.`，系统小片复制和容器查询也超时；首次 XCTest 报 `Timed out while enabling automation mode.`。随后确认 CoreDevice 路径为 `localNetwork` / TCP，容器回读已找到 N01 和 14/14 个模型文件，文件名和字节数匹配固定 manifest。设备端未逐文件回读 SHA-256。本机来源已全部校验，不需重传。保留首轮回执 `ios-{model-transfer,fixture-transfer-r2,documents-r2,ui,launch}.log`。

继续通过 Wi-Fi 运行 XCTest：只为独立测试包通过临时 plist 开启文件共享，使系统「文件 → 我的 iPhone → ODAI CMP Video」可选 N01。用与 Pixel 相同的 `Describe this video.` 启动生成，点「取消生成」，确认没有残留答案、短片仍在、生成按钮恢复可用；同进程直接重试。页面报告实际后端 `mlx.smolvlm2-500m`，答复描述黑白猫正在从碗里吃东西。一次 XCTest 通过，原答 `ios-video-answer.txt`，过程 `ios-ui-wifi-r2.log` 和 `ios-ui-wifi-r2.xcresult`。此轮未记录 iOS 首段时延、原生取消检查点或峰值内存；是页面冒烟，未做新的 HuggingSnap 质量对照。未更改普通 App 或原有模型。

本地日志在 `artifacts/cmp-video/`。此前 [iOS SDK 视频真机](ios-kmp-mlx-video-20261230.md)和 [Android provider 真机](android-smolvlm2-provider-20261230.md)记录独立于本次 CMP 页面验收。
