# KMP SDK：SmolVLM2 短视频接入验收（2026-12-30）

本次把已验证的原生 Swift SmolVLM2 500M 短视频路径接入 KMP SDK 的可选 iOS MLX provider。SDK 保持 `0.5.0-SNAPSHOT`，基础宿主最低 iOS 15.1，启用 MLX 的独立试点宿主及运行时最低 iOS 18.0。默认 CMP Demo 保持原样。

- SDK：`MultimodalClient.generateVideo` 支持回调；`generateVideoAsFlow` 输出累计文本更新和一次成功完成事件。注册 provider 后先查询 `isAvailable`，再读取 `supportsVideo`。不支持的旧运行时继续提供单图，显式视频请求返回 `UnsupportedOption`；缺模型仍返回 `MISSING_ASSETS`。
- 桥接：[C 头](../../native/apple-mlx-kmp/include/ODAIKitMLXRuntime.h)原五个 v1 入口不变，新增可单独解析的 `odai_mlx_video_start_v1`。桥接复用原生视频准入、八帧时序输入、模型与取消逻辑。没有改变模型设置、最低系统或资源包结构。
- 调用：视频路径必须是绝对本地路径，持续有效到本次调用和取消收集完成。输入应满足现有固定 MLX 视频规格；支持 `≤5 s`、`≤32 MiB`、`≤1920 px` 边长、`≤2,073,600` 像素的 H.264/BT.709 单视频轨片段，音频不用于推理。宿主集成见[启用指南](ios-kmp-mlx-release-integration.md)。

## 构建与封包

- KMP 模拟器：共享多模态 10 项、可选 MLX 4 项通过，含旧 v1 保持单图、视频桥接与流式完成、首段取消后排空与重试。Android 共享多模态编译及 `spotlessCheck` 通过（`kmp-final.log`）。
- Swift Release：设备和模拟器 arm64 切片均通过六个 C 导出白名单检查，C 头通过 clang 语法检查（`runtime-final.log`、`Runtime/receipt.json`）。
- 独立消费者：从隔离 Maven 目录解析本地 `0.5.0-SNAPSHOT`，生成 arm64 Release KMP framework。开发签名新包通过结构和签名预检：宿主/运行时 18.0，宿主没有 MLX 启动链接，四个资源 bundle 完整并匹配摘要，没有随包权重（`kmp-consumer.log`、`host-archive.log`、`preflight.log`）。旧运行时对照包使用同一新 KMP framework 和此前保存的五符号 Release 运行时，按原版预检通过（`preflight-legacy.log`）。

## 真机与同题对照

设备为 USB 连接的 iPhone 16 Pro Max / iOS 27.3.1，独立包 ID `io.ondeviceai.kmpconsumeraccept.video`。新包安装后首次查询确认 `available=false / MISSING_ASSETS / LOADED`。四道原题 N01–N04 使用冻结的英文提示词、同一批片段和 64 token 预算；`cases.json` SHA-256 为 `220c45d998797436c813be0c417b3c1d9568f6ea35a0e47e5b5a1a3507bcd1d0`。本地模型 14 个文件均校验大小和 SHA-256，传到独立测试包容器，不修改原有 App 或模型记录。

**四题 KMP SDK 原答和原生 Swift 逐字一致，得分同为 5/8。** 所有完成事件均显式命中 `mlx.smolvlm2-500m`，无回退，模型修订 `fa57db46815177fbdfd65cc85a2b3416a8332268`，运行时修订 `6e338e5df49424fc0db7c6d58184d622f92ed18a`（`normal-events.json`、`normal-comparison.json`）。

| 题 | 得分 | 可见证据 | SDK 首个非空更新 / 完成 |
| --- | ---: | --- | ---: |
| N01 | 2/2 | 动物在吃东西，容器是碟／碗 | 4.369 / 4.561 s |
| N02 | 2/2 | 两只狗，背离镜头移动 | 2.293 / 2.709 s |
| N03 | 1/2 | 答到倒水，错称水位下降 | 1.880 / 2.142 s |
| N04 | 0/2 | 无依据地断言猫一岁 | 1.876 / 2.037 s |

计时从 SDK 请求起，不含导入、可用性探测和 UI 上屏；未测峰值内存。传入图片冒充视频返回 `InvalidInput`；视频从首个非空更新取消，等待排空后没有完成事件。同一个客户端随后以原 N01 提示词重试，首段／完成 1.854 / 2.057 s，答案与 N01 相同；单图同样收到流式更新与唯一完成事件。

旧运行时签名包在同一设备保留已安装模型：`available=true / LOADED / supportsVideo=false`，视频返回 `UnsupportedOption`，单图仍成功（`legacy-events.json`）。

此前同机原生 Swift 首轮与复跑均为 5/8，HuggingSnap 1.2 (5) 为 4/8、3/8。本次不重复运行 HuggingSnap，也没有更改代理。本组只用于验证 SDK 和原生输出是否一致；不能据此认为模型能可靠处理一般视频、先后顺序或精细变化。

## Android

共享 SDK 已有请求、流式接口和 [Android 适配器](../../kmp/multimodal/src/androidMain/kotlin/io/ondeviceai/kmp/multimodal/AndroidMultimodalBackendAdapter.kt)。适配器只向实现 `MultimodalVideoGenerationBackend` 的后端转发；当前没有实现该接口的生产 Android 后端。固定 LiteRT-LM 0.18.1 的 [Demo 后端](../../demo/androidApp/src/litertlm/README.md)使用单图 + 文本；本机解析该版本 AAR 的 `Content` 子类只有图、音频、文本、工具回应，没有 MP4 或视频帧类型（`android-pinned-content-types.txt`）。因此当前 Android App 未启用短视频。

可以接入同一 SDK 契约。最小试点应先选一个经设备验证、可消费有序多帧的 Android 模型与运行时，按固定时间点抽帧，保留顺序与采样时间，并从新 provider 返回真实的模型身份。用相同冻结片段测准确率、拒绝无证据推断、取消和时延，验证通过再将 `supportsVideo` 置为 true。仅逐帧提问再拼答案不能作为时序对照的验收。

## 可续跑入口与边界

原始证据位于本分支忽略目录 `artifacts/kmp-video/`；原生 Swift 与 HuggingSnap 对照保留在 W6 工作树的 `docs/validation/w6-smolvlm2-500m-temporal-20261229.md` 及 `artifacts/temporal-pilot/`。测试模型、媒体、构建与原始输出均不纳入提交。

```sh
rtk proxy make check-ios-mlx-app IOS_APP_ARTIFACT=artifacts/kmp-video/Video.xcarchive \
  IOS_MLX_MODE=with-mlx IOS_MINIMUM_OS=18.0 IOS_MLX_RUNTIME_PACKAGE=artifacts/kmp-video/Runtime
rtk proxy bash artifacts/kmp-video/run-transfer.sh
rtk proxy python3 artifacts/kmp-video/run-device.py normal normal-recheck
```

当前没有最低版本 iOS 18.0 设备实测；这两份是开发签名归档，App Store Connect Validate App 未实测。本轮不发布或集成业务 App。
