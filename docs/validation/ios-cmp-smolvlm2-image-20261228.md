# CMP iOS 单图理解：SmolVLM2 与 HuggingSnap 对照

## 已有证据及适用范围

| 路径 | 模型和输入 | 能说明什么 |
| --- | --- | --- |
| [HuggingSnap 的当前配置](https://huggingface.co/HuggingFaceTB/smolvlm-app-config/blob/200c85285752ea72ddfe37fda852d9ebb1fa0c57/config.json) | 500M；照片默认描述画面，录像默认用一句话描述主要动作；支持用户改问 | 交互式体验。应用会从 Hub 获取运行时配置；当前配置不能反推任一历史安装用过的具体设置。 |
| [原 iPhone 单图证据](apple-mlxvlm-backend.md#真实-sdk-设备链路) | 固定 500M；合成红方块图 | 真机出答、取消、重试和模型租约通过。曾把红方块猜成旗子，不能当自然图片质量验收。 |
| [原 iPhone 自然帧试跑](mobile-vlm.md#2026-10-25-自然图真机-smoke-evidence3-帧非镜像) | 固定 500M；同一公开视频的三张独立抽帧 | 三张都正常出答并描述飞鸟。试跑没有独立质量评分，且未走当前 CMP，因此可作为正向参考。 |
| [500M 视频动态／静止对照](f08-system-prompt-diagnostic-20261107.md) | 固定八帧，temperature 0、最多 32 tokens | 动态与冻结版本都答 `MOVING.`。换中性系统消息也未改变；这是局部时序题失败，不是单图不可用。 |
| [2.2B 短视频候选筛选](f08-smolvlm2-valid36-20261115.md) | 2.2B 4-bit，36 道 Perception Test 题、每题八帧、严格单字母计分 | Mac Metal 答对 14/36，未达 20/36 和相对基线净增 4 题的晋级门；只有一条格式无效，主要是选错。没有进行该候选的 iPhone 36 题复验。 |

所核对的 HuggingSnap [Swift 源码](https://github.com/huggingface/HuggingSnap/blob/88aafba3354775ffac174bc44535f8908b8a679a/HuggingSnap/Views/VLMEvaluator.swift) 使用远端配置指定 `HuggingFaceTB/SmolVLM2-500M-Video-Instruct-mlx`。Hub 元数据回读表明，它和本工程 `mlx-community/SmolVLM2-500M-Video-Instruct-mlx` 的固定修订均为 `fa57db46815177fbdfd65cc85a2b3416a8332268`，`model.safetensors` 摘要均为 `a9839c8f79ecc93e54a00dc73cc0e68ba477debcd065d50c1c289fbb1075f981`。这次上游同一性检查只比对元数据；本轮本机资产的实际校验见后文。该 HuggingSnap 配置 temperature 为 0.7、top-p 为 0.9，应用的生成上限为 400 tokens；本工程 MLX 后端使用 temperature 0，输出上限来自 KMP 请求。本轮用同图同题保留两端首答，之后在 CMP 隔离诊断中验证部分参数的影响。

> 本页记录独立 CMP 测试包的真机对照。业务方接入 KMP SDK、配置 iOS 构建变体与检查签名成品，见 [KMP SDK 可选 MLX 接入](ios-kmp-mlx-release-integration.md)。该接入不改变默认 Demo。

## 可选 iOS Demo 构建

先按仓库通常方式构建 Apple CBridge 与对应架构的 `ODAIKitDemo` framework，再执行：

```sh
rtk proxy ruby scripts/generate-ios-mlx-demo.rb
rtk proxy xcodebuild -project demo/iosApp/OnDeviceAIDemoMLX.xcodeproj \
  -scheme OnDeviceAIDemo -destination 'generic/platform=iOS' \
  -disableAutomaticPackageResolution -onlyUsePackageVersionsFromResolvedFile \
  CODE_SIGNING_ALLOWED=NO build
```

生成器使用仓库工具已使用的 Ruby `xcodeproj`。默认工程保持原 iOS 部署范围，生成工程要求 iOS 18 或更高版本，使用独立测试包 ID。首次编译需要能解析 `native/apple-mlx/Package.resolved` 已锁定的源码依赖。普通 App 不链接 MLX；生成工程只给图像页注册 `mlx.smolvlm2-500m`，继续走 `MultimodalClient`。模拟器不支持此后端推理。

生成工程使用生成时复制的 KMP framework：SwiftPM 提供 Core 和 ModelStore，同名对象只从副本中移除，原 framework 保持不变。KMP 重建后，先移走旧生成工程，再重新运行生成器。

运行前把固定模型目录复制到测试 App 的 `Documents/smolvlm2-model/`（包括隐藏文件 `.gitattributes`）。ModelStore 校验后才开放推理；App 不自动下载或打包权重。可以用现有脚本在 Git 忽略的目录下载和校验：

```sh
rtk proxy python3 tools/fetch_vlm_asset.py stage \
  docs/validation/p9-smolvlm-manifest.json artifacts/smolvlm2-model
```

## 本轮构建与验证

- 本分支前序 KMP Multimodal 与 CMP 的 iOS 模拟器测试共 94 项通过（包含 5 项新桥接测试）；`spotlessCheck` 通过。后续仅调整独立 iOS 测试包的 Swift 宿主初始值，没有重跑这 94 项。桥接测试使用假运行时验证取消时会请求原生停止、等终结回调才返回，以及取消后可发起下一次请求；不替代真机取消验收。
- 默认 CMP 模拟器构建、生成工程的 iOS arm64 和模拟器无签名构建均通过。本轮核对了两个 KMP 原始静态 framework 未变化、12 个 SwiftPM pin 与两份 MLX 子模块保持固定、生成包内含模型清单和 MLX Metal 资源，未包含权重。构建日志：`/private/tmp/odai-smol-default-xcode-20261228-r2.log`、`/private/tmp/odai-smol-mlx-final-device-20261228.log`、`/private/tmp/odai-smol-mlx-final-sim-20261228.log`。
- 独立包 `io.ondeviceai.ondeviceaidemo.mlx` 已沿用现有签名构建、通过 codesign 校验并安装到 iPhone 16 Pro Max / iOS 27.3.1。签名构建日志 `odai-smol-mlx-signed-20261228.log` 为 `BUILD SUCCEEDED`。设备锁屏时的首次启动尝试在 25 秒超时；解锁后已完成实际推理，见下文的设备记录。

## 2026-12-28 单图验收续接

**不能把 HuggingSnap 的正确答案直接当成 CMP 的正确答案。** 同一台 iPhone、12 张冻结照片及同一英文题的 12 组首答已齐：HuggingSnap 在咖啡杯数（I02）和三脚架（I05）答得更好，CMP 在中央火箭（I04）和碎石形状（I07）答得更好。两边都认对猫与可见眼睛（I03）和草（I06）；都未答出顶排六枚硬币（I09），都把一辆红摩托答成两辆（I12）。这是小样本逐题对照，12/12 是完成数。CMP 的系统选图、出答、取消、同进程重试均通过；Android 中文也完成 12 道首答，单独评估。旧 2.2B 4-bit 的 14/36 视频成绩不计入本轮。保持 `0.5.0-SNAPSHOT`，默认 Demo 接入和短视频理解另开任务。

### 冻结输入和判定方法

在任何本轮推理前，已冻结 [12 张照片、英文/中文提示词及逐题可见要点](ios-cmp-smolvlm2-image-cases-20261228.json)。来源为 `scikit-image/v0.25.2/skimage/data` 的公开示例照片，保留原始字节及逐文件 SHA-256。覆盖物体、相对位置、简单计数、模糊时钟和天体距离证据不足。原图、来源记录与 `contact-sheet.jpg` 留在忽略目录。

首轮 HuggingSnap/CMP 使用同图同英文题；Android 使用冻结中文题，作为不同模型的应用级对照。逐题保留首答，分别记正确要点、漏答、错误/无依据断言；不在看到答案后修改题目，不将 Android 结果合并为 iOS 准确率。

### iPhone 链路和权重

证据根：`artifacts/single-image-acceptance-20261228/`。设备为 iPhone 16 Pro Max / iOS 27.3.1。已签名安装独立包 `io.ondeviceai.ondeviceaidemo.mlx`，设备解锁后通过清单和 `devicectl device process launch` 确认已启动，真机首屏显示「端侧智能体验」和「图像理解」。证据：`install.{json,log}`、`apps-unlocked.{json,log}`、`launch-unlocked.json`、`ios-cmp-launch.png`；初次启动失败另保留在 `launch-first.{json,log}`。

本机网络下载曾报 `truncated download: model.safetensors`，保留 `artifacts/smolvlm2-model/model.safetensors.part`（152,279,940 bytes），该下载目录仅 6/14 文件通过 manifest 校验。只读复用旧 `io.ondeviceai.logitdebug` 的 `Documents/model`，没有修改旧 App 或模型：

- 第一次复制的命令原始错误是 `Command timeout of 240.0 seconds exceeded. Assuming command got stuck and aborting.`。后续检查发现该目标目录已补齐；实际对 `device-model-cache/` 的全部 14 文件逐项验证大小和 SHA-256 均通过，包含 `.gitattributes`。以文件验证为准，保留命令失败记录，不改记为命令成功。
- 第二次独立复制在 `device-model-cache-r2/` 留下 550,000,000-byte 权重，错误为 `The file service data channel failed after 5691136 of 10000000 bytes: Operation timed out (errno 60).`，不可用。
- 向独立 MLX 包配置已校验目录时失败：`The specified file could not be transferred. (com.apple.dt.CoreDeviceError error 7000)`；内层 `I/O Error: The connection to the device was closed unexpectedly. (com.apple.dt.remoteservices.error error 11001)`。随后只读查询列出 14 个文件，但设备端权重仅 826,791,821 bytes，明确不完整，不能报告模型已就绪。见 `configure-mlx-model.{json,log}`、`configured-model-files.{json,log}`、`ios-model-validation.json`。

解锁后重新对本机缓存确认 14/14 文件大小和 SHA-256 均匹配固定 manifest（`ios-local-model-recheck-unlocked.json`）。随后仅向独立包的 `Documents/smolvlm2-model` 配置，复制成功（`configure-mlx-model-unlocked.{json,log}`）。设备端最终查询核对 14/14 文件字节数（`configured-model-files-unlocked-final.{json,log}`）；App 随后通过 ModelStore 加载并成功推理；没有逐文件回读设备端 SHA-256。

本地完整权重为 1,015,023,993 bytes，SHA-256 `a9839c8f79ecc93e54a00dc73cc0e68ba477debcd065d50c1c289fbb1075f981`。固定 model revision `fa57db46815177fbdfd65cc85a2b3416a8332268`、runtime revision `6e338e5df49424fc0db7c6d58184d622f92ed18a`。

首轮配置与运行身份：独立包注册 `mlx.smolvlm2-500m`，temperature 0、top-p 1、32-token 请求；宿主设置 512×512 resize 字段，但锁定的单图处理器未消费该字段，实际按处理器的切块路径缩放。实际完成记录确认 `mlx.smolvlm2-500m`；修订和采样参数根据固定 manifest 与源码记录。当前 CMP 页面只显示最终文本，没有流式文字节点，因此不能把后端首 token 记作页面首段时间。

当前 iOS 选择器是 `UIDocumentPickerViewController`（PNG/JPEG），生成包没有 `UIFileSharingEnabled`/`LSSupportsOpeningDocumentsInPlace`。仅向 App Documents 放照片不能证明系统 Files 选图入口可见。测试 ZIP 仅含 12 张冻结公开图，Safari 按设备原有设置下载至 iCloud Drive，再复制到「我的 iPhone」。ZIP 可见与文件可选分别验证，不能用 ZIP 可见代替出答。

### iPhone 系统选图、出答与取消实测

- 镜像能看到 iPhone 画面，但点按未稳定触发系统 Files 的菜单动作；改用独立生成工程的 XCTest runner，实际点系统 Files 的「解压缩」，再在 CMP 的系统文件选择器选择 `astronaut.png`。仅在忽略目录及生成工程中配置验收 runner；CMP 仍运行同一独立 App，产品源码未改。ZIP 内 12 个公开源文件在传输前逐项核对 SHA-256；在设备端通过选图项和 CMP 回显确认文件名，未从 iPhone 回读图片摘要。
- I01 首次 5.47 秒、重复 1.74 秒、取消后重试 1.75 秒。均由 XCTest 单调时钟从发起点击「生成」到首次观察到最终输出节点，包含点击及 UI 检查开销。页面只在结束时显示答案，故可见首段与可见总耗时为同一观测值；未测 SDK 首 token、纯推理耗时或可靠峰值进程内存。
- 第一次取消尝试用轮询等待热态取消按钮，生成先结束；按原记录保留失败，不计作已取消。下一轮在新启动的同一独立包中，确认活动「取消生成」按钮后点按，输出与错误节点均不存在、生成重新可用；保存记录确认 `iOS · CANCELLED` /「多模态生成已取消」。同一进程重试 I01 成功，保存记录显示 `iOS · COMPLETED` / `mlx.smolvlm2-500m`。首次成功也独立核对了完成记录中的该后端。
- 证据：`ios-ui-r1.log`（解压通过、首次驱动查询 Files 过早）、`ios-ui-r2.log`（首次/重复/热态取消未捕获）、`ios-ui-r3.log`（活动取消、重试与首轮后续题），含 XCTest 原始动作和答案。验收 runner 属于临时测试证据，不计入既有 94 项模拟器测试。

### CMP iPhone 英文首轮（12/12）

原答保留在 `ios-cmp-first-round-results.json` 和对应 XCTest 原始日志。I01 取第一次出答，重复和重试不参与首轮评分；I02–I12 每题首次出答。出现未完句按可见文字评分，未观测 finish reason，不能把漏答单独归因于 32-token 上限。XCTest r3 测试体 1 项通过、0 失败（220.456 秒）；外层日志为 `TEST EXECUTE SUCCEEDED`（394.715 秒）。`ios-ui-r3.xcresult` 已落盘，另导出 14 个 JSON 附件及索引至 `ios-ui-r3-attachments/`。

| 题目 | 正确或部分覆盖 | 漏答或错答 | 无依据或过强断言 |
| --- | --- | --- | --- |
| I01 | 橙色宇航服 | 唯一一人、头盔在右下前景均答错 | 称背景另有两人，并把头盔说成穿戴的一部分 |
| I02 | 提到红碟的未完成词片段，仅记部分 | 杯数答两只，实际一只；勺子位置漏答 | 称两只杯分别位于左右 |
| I03 | 猫、两只可见眼睛 | 无 | 无 |
| I04 | 中央火箭 | 塔架只说右侧，漏左侧；暗天和地灯漏答 | 将塔架位置概括为火箭右侧 |
| I05 | 提到相机 | 人数答两人，实际一人；三脚架未答 | 称有另一位穿西装者 |
| I06 | 草 | 无 | 无 |
| I07 | 小石块、形状不规则 | 无 | 无 |
| I08 | 部分识别出矩形铺块 | 灰缝未答；长轴答左上至右下，实际以竖直为主 | 把裁切表面直接认作地面 |
| I09 | 注意到物体成排，非评分所需点 | 未识别硬币；未答顶排六枚 | 另报总计 20 个，未按题目逐行计数 |
| I10 | 认为图中没有具体时间，部分覆盖 | 未认出圆形钟表、未说明强横向模糊 | 把钟表认成灯泡 |
| I11 | 仅图不给准确距离；提到周围多个星系 | 解释末尾未完，暗背景未明说 | 无具体距离或物体身份断言 |
| I12 | 红色主体 | 答两辆，实际一辆；前轮方位未答完 | 称另有一辆银色摩托车 |

### HuggingSnap 对照

已保留 pinned 源码 `88aafba3354775ffac174bc44535f8908b8a679a` 和配置 `200c85285752ea72ddfe37fda852d9ebb1fa0c57` 的来源副本于 `upstream/`。上游配置 temperature 0.7、top-p 0.9、上限 400 tokens，并使用显式 system 消息。公开 App 从 Photos 取得图片并转换为 `CIImage`，额外使用 `oriented(.right)`；CMP 从 Files 取得原始字节并按 EXIF 定向。上游配置与固定权重元数据可核对；App Store 包的私有模型文件、实际修订和运行生效参数不能独立读回。记录见 `runtime-settings.json`。

官方 App Store 条目 ID `6742157364`，发布者 Hugging Face, Inc.，目录显示免费版本 1.2（US/CN 查询原始响应在 `upstream/huggingsnap-appstore-{us,cn}.json`）。用户已授权安装；尝试直达 App Store 命令返回 `Command timeout of 18.0 seconds exceeded. Assuming command got stuck and aborting.`，经 Safari 官方条目打开后看到系统要求输入 Apple ID 密码以授权安装。自动化当时停在该系统验证页，未输入凭据或保存该画面；下文记录安装复核和真实选图提交。

切回 USB 后，CoreDevice 确认目标 iPhone 的 transport 为 `wired`（`devices-after-usb-switch.{json,log}`）。补查发现原应用列表缺少 `--include-default-apps`，只列开发包，空列表不能证明 App Store 包未安装。加该参数后确认设备已装 `co.huggingface.HuggingSnap` 1.2（build 5），见 `huggingsnap-installed-download-check.{json,log}`。用户当时报告停在 `Downloading model`；这一观察没有确定下载失败原因。

`--require-container-access` 查不到该 App；通过 USB 只读查询该 App 的 `Documents` 返回 `com.apple.dt.CoreDeviceError error 7001`，内层 `ContainerLookupErrorDomain error 3`。公开源码没有本地模型导入入口或 Finder 文件共享配置。其锁定的 Swift Transformers 0.1.17 将 Hub 缓存放在 App 私有的 `Documents/huggingface/models/<repo>`，HuggingSnap 还会发起运行配置的 Hub 查询。不能用 CMP 开发包的 USB 导入方式给此 App Store 包预置模型。本次未写入官方 App 容器。原始证据：`huggingsnap-container-access-check.{json,log}`、`huggingsnap-documents-download-check.{json,log}`。

设备镜像在 14:41–14:42 显示下载 27%，14:43 进入主界面。公开源码在启动时用 `try? await llm.load()`，随后无条件隐藏加载页；主界面出现不能证明模型已加载，也不能单独证明下载失败。按用户要求准备临时 mitmproxy HTTPS 透传：Mac 直连试跑超时；接到 Mac 原有上游代理后，用 curl 经同一链路验证原站 TLS、HTTP 206 和 65,536 bytes 权重响应，非模型域名 CONNECT 返回 403。给测试 iPhone 的 PAC 只路由 `huggingface.co` 与实际跳转的 `us.aws.cdn.hf.co`，其余正常直连。

用户配置后，Mac 收到测试 iPhone 请求 PAC（HTTP 200）。重新启动官方包后，代理观察到 Hub 与模型 CDN 的 CONNECT；`nettop` 对同一 iPhone 下行连接采样，2 秒内发送额由 50,706,111 增至 51,589,383 bytes，镜像仍在加载页。确认当时仍有持续下行；这些是加密 TCP 字节，不能当作已校验权重大小或下载完成。日志、采样和任务配置位于忽略目录 `huggingsnap-proxy/`。该链路只透传 TLS，没有为本次验收在 iPhone 安装拦截 CA。

用户看到 46% 时，同一 iPhone 连接的下行累计量在 2 秒内从 164,841,390 增至 165,424,364 bytes（增加 582,974 bytes）。约 15:46 采样时已无活动下载连接，设备镜像显示官方 App 回到主界面；随后以真机首答确认模型可用。已用真机 Files 将冻结夹具 `astronaut.png` 导入 Photos 并打开官方包选图界面（`huggingsnap-ui-r1.log`）。首个自动选图探针逐节点查询照片框耗时过长，在提交前中止（`huggingsnap-ui-r2.log`）。 后续查询整棵无障碍树出现 `XCTAutomationSupport-matchingSnapshotsWithRelatedElements` 超时；最终在内存里匹配到唯一明显接近的缩略图（最佳距离 16.26，其次 45.42）并发起点按，未记录提问提交（`huggingsnap-ui-r3.log`）。后续只在内存中做截图缩略图匹配（距离 8.68），真机选中照片并打开 `Ask anything...`（`huggingsnap-ui-r4.log`）。首次打开输入页时 XCTest 默认处理器点了系统语音识别和麦克风允许按钮；随后原 placeholder 查询在焦点变化后返回 `Failed to get matching snapshot: No matches found for first query match sequence`，尚未提交。更新后的 runner 用文本控件类型定位输入，对于仍打开的输入框直接续接（`huggingsnap-ui-build-r6.log`）。本任务不使用语音输入。再试已触发发送按钮，但 `huggingsnap-ui-r5.log` 记录 `No stable visible answer to I01`；超时截图显示提问仍在编辑框且中文输入法有未上屏字符。日志的 `Submitted frozen I01` 只标记了点按；同一段日志还记下 `Computed hit point {-1, -1} after scrolling to visible`，未证明 App 收到完整问题。尝试切英文键盘进入了表情面板，未提交（`huggingsnap-ui-r6.log`）。新版脚本先验证英文草稿，再用发送按钮的屏幕位置点按，并以草稿是否清空核对提交（`huggingsnap-ui-build-r8.log`）。

官方包已确认可出答。`huggingsnap-ui-r8.log` 记录精确冻结英文草稿、实际发送、草稿清空、首次可见文字和稳定原答；`huggingsnap-ui-r8.xcresult` 保留选定照片的最终界面。I01 原答：“The person is wearing an orange astronaut suit with a helmet on their head. There are two people visible, and the helmet is on the person's head.” 正确覆盖橙色宇航服；将可见人数从 1 人误报为 2 人，并把右下前景的头盔误认作戴在头上。CMP 对同图也只答对宇航服，额外声称有两名背景人物，并同样误答头盔戴在头上。官方包可读到 10 秒稳定的 UI 文本，未采集运行时完结原因；也未回读官方包私有模型文件的修订。首答汇总见 `huggingsnap-first-round-results.json`。I02 也已完成：HuggingSnap 答对一杯、杯在碟上，并指出勺子更靠近镜头，但没答出在杯子右侧，又把红碟说成碗。CMP 则把一杯答成两杯，碟子一词未写完、勺子位置漏答。官方原答见 `huggingsnap-pair-i02-r3.log`，同图和提交前草稿见 `huggingsnap-pair-i02-r2.xcresult`。每道首答只计第一次实际提交并观察到的答案。

| 题目 | HuggingSnap 正确或部分覆盖 | HuggingSnap 漏答或错答 | HuggingSnap 无依据或过强断言 |
| --- | --- | --- | --- |
| I01 | 橙色宇航服 | 人数和头盔位置均错 | 第二人、正在佩戴头盔 |
| I02 | 一杯、杯在碟上；勺子在更靠近镜头的一侧 | 未明确勺子在杯右下方 | 前称碟、后又称红碗 |
| I03 | 猫、两只眼睛 | 无 | 无 |
| I04 | 识别为火箭相关的设施 | 把中央火箭认作发射台；塔架漏左侧；漏答暗天、地灯 | 将塔架概括为在右侧 |
| I05 | 相机、三脚架 | 人数答两人，实际一人 | 称另一人为女性 |
| I06 | 草 | 无 | 无 |
| I07 | 碎石 | 把不同形状误答为一致 | 无 |
| I08 | 矩形砖块，部分答对表面材料 | 灰缝漏答；长轴答水平，实际主要竖直 | 裁切图不足以确认是墙面 |
| I09 | 看出物体成排，不是所问要点 | 未认出硬币，也没答出顶排六枚 | 另报总计 33 个 |
| I10 | 不能可靠读出准确时间 | 未认出圆形钟表、未指出强横向模糊 | 把证据解释转向时间段和光源位置，未编造具体时间 |
| I11 | 结尾明确仅凭图不能确定准确距离 | 未描述暗背景上的多个亮点；前文又称可据亮度和大小得出精确距离 | 断定中央是大型星系；追加图中无法支持的星系距离举例；未给目标编造数值距离 |
| I12 | 红色主体 | 答两辆、前轮在左；实际一辆、前轮在右 | 称有第二辆摩托车 |

官方包从「精选集 → 最近保存」核对冻结原图的缩略图，发送前逐字回读英文，草稿清空后观察实际答复，10 秒无变化再存原答。设备呈现可能经过 Photos 和 App 各自处理；未回读 iOS 照片源文件摘要。首答和日志名逐题记录在 `huggingsnap-first-round-results.json`。

选图和发送失败均保留原日志：I03 的键盘遮挡造成多余换行，I06 的输入法造成尾字母，均在提交前拦截。I07 早期 Photos 远程界面未呈现；分开导入和提问后保留首答。I09 初次在选择前停止，复跑实际出答。`huggingsnap-split-testAskStagedI11.log` 报 `Send tap did not clear the frozen I11 draft`，同一已选图和精确草稿按实际可见发送钮续接，首答见 `huggingsnap-pair-i11-visible-send.log`。I12 初次报 `Picker remote view not visible for I12`，未选图、未提交。复跑从同一集合定位原图，回读英文并得到首答，见 `huggingsnap-pair-i12-picker-retry.log`。

### 生成设置逐项排查

首轮结束后，仅在忽略目录里的独立 CMP 诊断包中跑 10 次，沿用固定权重和 CMP MLX runtime。先复现 I02 原始 32-token 答案，再以 400 tokens、temperature 0/top-p 1 为对照，分别增加右转、去掉 CMP resize、加入上游照片 system 消息、改 temperature 0.7/top-p 0.9（诊断固定 seed 42），最后同时启用这四项。参数回执从设备测试包读回与结果逐项匹配，见 `setting-diagnostics/verified-results.json`、`run.log` 和 `run.xcresult`。

| 诊断 | 真机观察 |
| --- | --- |
| I02 咖啡 | 原始答案逐字复现。只放宽上限后补全了碟子和勺子描述，仍称有两杯。单独右转、去掉 resize 字段、加 system 消息、改变采样，及四项组合，均仍答两杯。去掉该字段后答案与 400-token 对照逐字相同；该试验没有改变处理器内的切块缩放。 |
| I05 三脚架 | 只放宽上限就答出三脚架，仍把一人答成两人。 |
| I08 砖面 | 只放宽上限仍答斜向；加右转改成横向，与 HuggingSnap 首答同方向词，但冻结原图的长轴以竖直为主。 |

更长的输出可补出细节，但本组的关键计数错误仍存在；右转足以改变一次空间关系答案。组合诊断复用了 CMP runtime、输入加载和固定采样 seed，不能当作对 App Store 私有处理路径或真实 seed 的复刻，也不足以把 I02 差异归为单一原因。诊断后用原签名 CMP 测试包覆盖安装，未卸载或重置数据；模型目录 14 项文件大小仍和验收前一致。回执见 `setting-diagnostics/restore-cmp.json` 和 `restored-model-files.json`。

### 源码对照与 64-token 复验

HuggingSnap 公开工程的 `Package.resolved` 固定了 `cyrilzakka/mlx-swift-examples@61a95b957083b73c2a7d19e748530730c242ed7d`。两边都按模型配置选择 `SmolVLMProcessor`，都使用切块和全局缩略图。旧 fork 的[单图处理器](https://github.com/cyrilzakka/mlx-swift-examples/blob/61a95b957083b73c2a7d19e748530730c242ed7d/Libraries/MLXVLM/Models/Idefics3.swift#L1051)向模型配置的 2048 长边缩放再对齐切块；CMP 固定的[处理器](https://github.com/ml-explore/mlx-swift-lm/blob/6e338e5df49424fc0db7c6d58184d622f92ed18a/Libraries/MLXVLM/Models/SmolVLM2.swift#L260)先将目标长边限制在原图实际长边，再对齐切块。这可能给同一照片生成不同的视觉 token。此次没有在同一 runtime 内切换处理器并复验，不能据此认定咖啡计数差异的原因。

同一台 iPhone 用同一 CMP 请求入口、相同权重、原图、提示和采样，依次请求 32、64、128 tokens，各跑 I02、I05、I12 一次。九条设备参数回执与答案匹配。三个 32-token 答案均在句中结束；64 均给出完整句，128 与 64 的三条答案逐字相同。

| 题目 | 64 相对 32 补出的信息 | 仍存在的错误 | 32 / 64 / 128 可见最终文本（秒） |
| --- | --- | --- | --- |
| I02 咖啡 | 补全红色碟子并尝试回答勺子位置 | 仍称两杯，把勺子位置描述绑到虚构的第二杯 | 3.11 / 3.99 / 3.90 |
| I05 相机 | 明确说出相机由三脚架支撑 | 仍把一人答成两人 | 2.49 / 2.50 / 2.53 |
| I12 摩托车 | 答出前轮在图像右侧 | 仍把一辆答成两辆 | 2.52 / 2.50 / 3.56 |

每格是一次 XCTest 的页面观测，含点击和可见轮询；不用于比较稳定性能、首 token 或峰值内存。原首轮仍按 32 tokens 保留。这里只把 `ODAI_MLX_IMAGE_DEMO` 且启用 MLX 单图后端的 Swift 宿主初始值设为 64，继续使用原 ViewModel 的请求预算；没有照搬强制右转、系统提示或采样，没有修改 SDK 或默认 Demo 的预算与依赖。

修改后的独立包签名构建和 USB XCTest 通过：系统选图、生成中取消、同一进程重试（1.79 秒见最终文本），记录出现 `CANCELLED` 及 `COMPLETED` / `mlx.smolvlm2-500m`。测试未修改预算，I05、I12 原答都与诊断 64 档逐字相同，两题分别在 2.54、2.52 秒见最终文本。独立包留在设备上；14 个模型文件的字节数与验收前一致。普通 CMP 模拟器构建也通过。原始 12 组对照和 Android 中文结果不变。续跑入口与证据：`setting-diagnostics/default64-device-build-r2.log`、`default64-device.{log,xcresult}`、`SingleImageAcceptanceUITests-default64.swift`、`budget-followup-verified.json` 和 `default64-verified.json`。原验收的源码摘要保留，增量核对单独记录 `MultimodalHost.swift` 的有意修改。

### I02 切块与系统提示隔离

在同一台 iPhone 16 Pro Max 上，用独立的忽略目录诊断包做 A/B/A。固定原始 `coffee.png` 的 SHA-256、600×400 原图及 EXIF 方向、同一英文问题、模型修订、64-token 上限、temperature 0 / top-p 1。B 只把切块前目标长边改为 HuggingSnap 旧 fork 使用的配置长边 2048；继续使用 CMP 的 Lanczos 实现、裁切、全局缩略图与推理代码。每次冷启动同一诊断包；记录实际切块网格、完整 prompt token IDs、图像 token ID 计数和原答。A 与 B 的切块展开前 token IDs 逐项相同；切回 A 后答案与先前的 64-token 原答逐字相同。

| I02 条件 | 切块网格（另加一张全局图） | 视觉占位 token / 全部输入 tokens | 原答中的杯数与位置 |
| --- | --- | --- | --- |
| CMP，A/A 复现 | 2×2 | 320 / 364 | 两杯；虚构右侧杯放在木面上 |
| 旧版目标长边，B | 3×4 | 832 / 893 | 两杯；虚构右侧杯也放在碟子上 |
| CMP + HuggingSnap 照片系统消息 | 2×2 | 320 / 384 | 两杯；虚构第二杯放在木桌上 |
| 旧版目标长边 + 同一系统消息 | 3×4 | 832 / 913 | 两杯；虚构第二杯放在桌上 |

在两种切块策略下分别加入同一系统消息，切块展开前的序列由 32 增至 52 tokens；两种策略的 52 个 ID 逐项相同。原始 I02 只有一杯。更多切块和系统消息都改变了回答细节，但都没有修正计数，也就没有触发 12 张回归验证。A/B/A 在页面见最终文本的时间为 3.95 / 4.97 / 3.97 秒；这是单次应用观测，含点击与可见轮询，不用于推算稳定性能。证据：`tiling-diagnostics/coffee-{aba,system}{.log,.xcresult,-receipts,-verified.json}`。原 64-token 正常测试包已覆盖装回，未重置容器。

分词器也作了逐 ID 核对：用 HuggingSnap 公开工程锁定的 Swift Transformers `55710ddfb1ae804b4b7ce973be75cf2e41272185`（0.1.17）、Jinja `bbddb92fc51ae420b87300298370fd1dfc308f73` 和同一份本地模型 tokenizer 文件，在 Mac 上重放 I02 的聊天模板及同网格图像占位符展开。与 iPhone 诊断包的五份回执逐项比较，展开前后的 token IDs 均相同。对这一题、这些固定输入和网格，公开源码所用的分词器版本没有造成文本序列差异。证据：`tiling-diagnostics/tokenizer-check/{old-tokenizer.json,verified-comparison.json}`。此结果不包含对 App Store 私有模型、实际像素或采样状态的回读；如需解释剩余差异，优先比较两条输入路径真正送给视觉编码器的像素，再隔离采样。没有变更产品预处理或依赖。

### I02 实际像素与采样顺序隔离

用同一台 iPhone 的独立 CMP 诊断包完成两组 USB XCTest，共 23 条生成回执。固定 I02 的 `coffee.png` 字节、英文题、上游照片 system 消息、模型修订 `fa57db46815177fbdfd65cc85a2b3416a8332268`、2048 切块目标长边和 64-token 上限。每个条件记录推理实际传入的 `LMInput.image.pixels` 连续字节 SHA-256（所有张量均为 float32、形状 `[13, 512, 512, 3]`），并记录展开后的 token 字节摘要。相同张量和输入 token 在每个条件内复用，生成状态逐次重建。

| 条件（逐步累加） | 图像张量 SHA-256 前 12 位 | 输入 tokens | 贪心杯数 | 当前采样器的六个固定种子 |
| --- | --- | --- | --- | --- |
| CMP 解码并按 EXIF 定向，本图 EXIF 为 1 | `cd9eaa63291c` | 913 | 两杯 | 一杯 3、两杯 3 |
| 同一字节改经 `UIImage(data:) → CIImage(image:)` | `cd9eaa63291c` | 913 | 两杯（逐字相同） | 未跑 |
| 再按 HuggingSnap 公开源码强制右转 | `3ca9fd208932` | 914 | 两杯 | 未跑 |
| 再对切块和全局图应用旧版 Lanczos 缩放轴规则 | `c13448260a04` | 914 | 两杯 | 一杯 1、两杯 4、三杯 1 |

同一份 I02 字节走两种解码路径，实际像素和全部输入 token 的摘要都一致。右转把 extent 从 600×400 变为 400×600，也改变图像占位符的排列；旧缩放规则随后只改变像素，输入 token 摘要不变。这些变化都没有让贪心答对杯数。这里只借用公开源码的图像处理步骤，直接给 `UIImage` 喂同一份冻结字节；未读回官方 App 经 PhotosPicker 拿到的实际字节或张量。

公开源码还有一处独立差异：[HuggingSnap 锁定的旧采样器](https://github.com/cyrilzakka/mlx-swift-examples/blob/61a95b957083b73c2a7d19e748530730c242ed7d/Libraries/MLXLMCommon/Evaluate.swift#L119)先按 temperature 调整概率，再按 top-p 筛选；[CMP 锁定的采样器](https://github.com/ml-explore/mlx-swift-lm/blob/6e338e5df49424fc0db7c6d58184d622f92ed18a/Libraries/MLXLMCommon/Evaluate.swift#L426)先 top-p，再按 temperature 调整。相同的 0.7 / 0.9 因此可能选到不同的候选 token。诊断只把 temperature 移到筛选前，沿用 CMP 的随机数实现和词表顺序，未复刻旧 fork 的随机状态或排序后再抽样的方式。

在表中最后一行的相同像素和输入 token 上，贪心控制的答案逐字一致。用 temperature 0.7、top-p 0.9 和种子 `0, 1, 2, 3, 4, 42` 配对，切换顺序后 4/6 条原答文字改变，但两种顺序都只有 seed 1 答对一杯，且该答案仍未答对杯在碟上、勺子在杯的右下方；seed 4 从错答三杯变成错答两杯。CMP 解码条件出现的三次“一杯”也只按杯数计分，不作为整题通过。这证明 CMP 在相同输入上能报对杯数，也会随采样变化；本组没有证据表明照搬旧顺序能改善 I02，不能据此解释官方 App 为何首次答对。保留两端原首答，不选种子、不改产品采样或预处理、不新增 12 张复测。若继续追官方首答的原因，下一步应在公开旧 runtime 和当前 runtime 上对比消费同一张量、同一 token 序列后输出的首步 logits，以区分推理实现与采样差异。

两组 XCTest 均通过。完整原答和回执见 `tiling-diagnostics/{pixel-sampling-v1,sampler-order-v2}{.log,.xcresult,-receipts/pixel-sampling.json}`，诊断源码和核对见 `pixel-diagnostics/verified-comparison.json` 所在目录。真机已覆盖装回正常 64-token 独立测试包，设备回读的模型目录 14 项文件名及字节数全部与此前一致（`pixel-diagnostics/{restore-default64,restored-model-files}.json`）。本轮耗时为顺序诊断内部计时，不用作用户可见延迟；峰值进程内存未测。

### I02 公开旧版与 CMP 的抽样前打分

在同一台 iPhone 16 Pro Max 上比较 HuggingSnap 公开代码锁定的 MLX fork `61a95b957083b73c2a7d19e748530730c242ed7d` / MLX Swift 0.21.3，与 CMP 的 `6e338e5df49424fc0db7c6d58184d622f92ed18a` / MLX Swift 0.32.3。两个开发包轮流覆盖安装在同一独立测试 ID，使用同一容器里的固定权重。旧版构建只改包清单指向本地锁定依赖；没有改旧版模型、处理器或采样器。

CMP 诊断包导出上一节最后一行的实际 float32 像素张量（SHA-256 `c13448260a04…`）和 914 个输入 token（`cb3fbbcb2d23…`，含 832 个视觉占位 token）。旧包在消费前对两份数组重算摘要并断言相同；两边都直接用模型的 `prepare` 和后续解码接口，不调用采样器。四个位置分别是问题末尾、手动续入 ` There`、` There is`、` There are`。每个位置都有独立的新 KV cache，保存 49,280 个词表 logits；CMP 默认档和旧版各重复一次，所有四处的 logits 在各自两次之间逐项一致。

| 位置 | HF 公开旧版：最高项（概率） | CMP 默认分块 | CMP 不分块 |
| --- | ---: | ---: | ---: |
| 问题末尾 | ` There` 78.4% | ` There` 80.4% | ` There` 82.2% |
| `There` 后 | ` are` 72.4%；` is` 26.6% | ` are` 74.6%；` is` 24.2% | ` are` 76.9%；` is` 22.0% |
| `There is` 后 | ` one` 52.4% | ` one` 54.3% | ` one` 53.9% |
| `There are` 后 | ` two` 80.5% | ` two` 80.8% | ` two` 80.2% |

这里是直接对原 logits 做 softmax 的单步概率，未应用 temperature 或 top-p，不是整句准确率。共享输入下，旧版与 CMP 默认档首步 top 10 的词完全相同（集合），四处 top 1 相同；两边分数并非逐项相等，首步最大绝对 logits 差 0.3125。CMP 关闭分块仍未反转任一位置的最高项。杯数的分支在这两个字面续写中体现得很清楚：旧版和现版都更偏向先选 `are`，随后首选 `two`；一旦续写走到 `There is`，首选都变成 `one`。这四处没有发现足以反转贪心杯数的 runtime 差异，不代表所有输入、词位或硬件都数值一致。

再从原始照片字节验证 HF 公开路径：`UIImage → CIImage → oriented(.right)`，调用旧 fork 原生 `SmolVLMProcessor`、原生模型及原生采样器。旧处理器独立算出的像素张量 SHA-256 和 914 个 token 与配对实验一致，完整贪心答案也与 CMP 对同一输入的答案逐字相同，均为“两杯”。使用 HF 公开配置 `temperature=0.7 / top-p=0.9` 和 400-token 上限，按预先固定的六个种子执行：`1, 4` 写出 `There is one cup`，`0, 2, 3, 42` 写出 `There are two cups`；六条都在 400 tokens 以内停止。两个“一杯”样本都没有答对杯在碟上和勺子在右下方。旧版与上一轮模拟旧顺序的种子结果不能逐个等同，因为它们使用不同的随机状态实现和抽样排列。

对这张冻结图片，**HF 公开实现本身也会随采样答出一杯或两杯**。它提供了可复现的一种解释，不足以证明 App Store 首答的内部原因；实验仍未读到官方包实际从 PhotosPicker 得到的字节、最终配置或随机状态。没有产品改动依据，不把复跑替换首答，也不据这六个种子估计质量提升。

证据：`tiling-diagnostics/current-logits.{log,xcresult}` 与 `current-logits-receipts/`；`logits-diagnostics/` 下的 `LegacyApp/Probe.swift`、`LegacyProbe-shared-input.swift`、`legacy.json`、`compare.py`、`verified-logits.json`、`legacy-native-{input,samples}.json` 和 `public-pipeline-verification.json`。旧版原生预处理首轮触发 `Error Domain=LegacyLogitsProbe.image Code=5 "(null)"`：Xcode 的 `CopyPNGFile` 改写了包内 PNG 字节，冻结摘要断言在模型运行前拦住。将原文件以 `.bytes` 资源复制并先核对源文件与签名包内资源逐字节一致，第二轮通过；原错及两轮构建日志保留。最后覆盖装回正常 64-token 独立包，并回读 14 个模型文件的名称和字节数均与前次一致。未触碰官方 HuggingSnap、普通 Demo 或原 App 模型。

### CMP 64-token 作答指令 A/B

在同一台 iPhone 16 Pro Max 上，使用正常签名的 CMP 独立测试包 `io.ondeviceai.ondeviceaidemo.mlx`，复用同一批 12 张照片。两组均使用 `mlx.smolvlm2-500m`，模型修订 `fa57db46815177fbdfd65cc85a2b3416a8332268`，runtime `6e338e5df49424fc0db7c6d58184d622f92ed18a`，生成上限 64 tokens，temperature 0、top-p 1。A 组提交原冻结英文题，B 组只在题末追加：

> Answer each part separately and briefly. If the image does not provide enough evidence for a part, say so.

奇数题 A 先跑，偶数题 B 先跑。每条走系统文件选择器，重新选图并核对显示的文件名、提交前逐字回读提示、确认旧答不可见。逐条保留完成文本；不重跑已记录的答案。运行前冻结各图本地原字节摘要、双组提示、顺序和 29 个评分要点；本轮在设备上核对文件名，未从选择器回读字节。按完整正确、部分正确、明确错误、漏答逐项记录，额外的无依据断言另计，不重复计入已判错的要点。预先规定：B 须有更多完整正确要点，同时明确错误和额外无依据断言均不增加，才视为正向信号。

初次 XCTest 启动失败，原错误 `The application could not be launched because the Developer App Certificate is not trusted.`；同包随后用 `devicectl` 成功启动，未修改证书信任。第二次在 I01-A 生成前失败，原因是 runner 将「尚未选择输入」当成已有选图，尝试点按已禁用的「清除输入」。修正 runner 的空输入判定并重编，两次前置失败均未产生答案。日志保留在 `prompt-ab/01to04{,-r2}.log`，冻结定义和摘要在 `prompt-ab/frozen-ab.{json,sha256}`。

三批真机 XCTest 均通过。24 条原答无缺失或重复、与冻结顺序一致，日志与 24 份 XCTest JSON 附件逐条相同。A 组 I01、I02、I05、I12 和已有 64-token 证据逐字一致。结果按「完整正确 / 部分正确 / 明确错误 / 漏答 / 额外无依据断言」排列；前四项合计每组 29 个要点。

| 题目 | A 原题 | B 追加指令 | 判读 |
| --- | ---: | ---: | --- |
| I01 宇航员 | 1/0/2/0/0 | 1/0/2/0/0 | 都答对服装，人数和头盔位置仍错 |
| I02 咖啡 | 1/0/2/0/0 | 1/1/1/0/0 | B 说勺在杯右侧，但没答右下、碟上；两组都误数两杯 |
| I03 猫 | 2/0/0/0/0 | 2/0/0/0/0 | 猫和两只眼睛均答对 |
| I04 火箭 | 1/1/0/1/0 | 1/1/0/1/0 | 两组都只答右侧塔架，未描述暗天和地灯 |
| I05 设备 | 2/0/1/0/0 | 2/0/1/0/1 | 两组仍误报人数；B 额外称三脚架由金属框支撑 |
| I06 草 | 1/0/0/0/0 | 1/0/0/0/0 | 均答对草地 |
| I07 碎石 | 2/0/0/0/0 | 0/0/2/0/1 | B 将碎石误认成沥青或混凝土，并误称形状一致、排列规则 |
| I08 砖面 | 0/1/1/0/1 | 0/1/1/0/1 | 两组都说铺块是地面，没答灰缝，长轴方向均错 |
| I09 硬币 | 0/0/0/2/1 | 1/0/1/0/0 | B 认出硬币，但将顶排六枚答成二十枚；A 只给了错的总数 |
| I10 模糊时钟 | 1/0/1/1/0 | 1/1/0/1/0 | 都没有给出精确时间；B 不再误识为灯泡，并提到模糊，但未答横向模糊 |
| I11 深空 | 1/1/0/0/1 | 0/1/0/1/2 | B 没答能否确定距离，却断定中心物体是星系并有星气晕 |
| I12 摩托车 | 2/0/1/0/0 | 2/0/1/0/0 | 都答对红色、前轮在右，均误数两辆 |
| **合计** | **14/3/8/4/3** | **12/5/9/3/5** | **未达到预设正向条件** |

B 有局部帮助，但完整正确减少，明确错答和额外无依据断言都增加；两个证据不足题也没有一致改善。**保留原提示和独立包的 64-token 设置，不把这条通用指令加入默认提示。** 这是固定 12 图、单次贪心输出的配对结果；没有重测官方 HuggingSnap、Android、首段输出或峰值内存。

证据：`prompt-ab/{01to04,05to08,09to12}-r3.{log,xcresult}`、`verified-answers.json`（24 条原答）、`scoring.json`（每项判读）、`crosscheck.json`（附件与历史 64-token 核对）、`app-provenance.json`（正常签名宿主摘要）及 `PromptABUITests.swift`（runner 源码）。本次只更新验证文档和 runner 记录，未改产品代码。

### HuggingSnap 公开单图流程整套对照

本次先比较整套流程的质量，再决定是否继续拆分变量。A 为上一节已经保存的正常 CMP 独立包原提示、64-token 贪心答案；B 使用同一台 iPhone、同一份固定权重、同批 12 张原图字节和原英文题。B 在独立诊断宿主内直接走 HuggingSnap 已固定的公开旧 MLX fork `61a95b957083b73c2a7d19e748530730c242ed7d` 和 MLX Swift 0.21.3。使用 `UIImage(data:) → CIImage → oriented(.right)`、原生图像处理器和聊天模板、照片 system 消息、原生采样器及 400-token 停止规则（temperature 0.7，top-p 0.9）。模型从已校验本地目录加载，替代网络下载；诊断包使用验证过的原图字节，不复现官方 App 的 PhotosPicker、流式画面更新或私有运行状态。

生成前冻结每题种子 `101, 202, 303, 404, 505`。每张图五答都纳入，先对每题求均值再汇总。沿用 A 的 29 个可见要点和四档判断；B 须提高完整正确且不增加明确错误、额外无依据断言，才是继续拆变量的正向信号。冻结定义和摘要见 `hf-bundle/frozen.{json,sha256}`。

诊断包只覆盖独立验收 ID。第一版启动、校验 14 个模型文件后，进程在生成第一条回执前退出；拉取原答报 `CoreDeviceError 7005`，随后查询不到该进程。补齐公开加载路径的 GPU 设置（缓存 20 MiB，硬上限为当前可用进程内存的 82%）并接控制台继续。保留两轮产物和日志，未拿到首轮退出原因，不能把退出定性为内存终止。

第二版设备签名构建通过。控制台到 300 秒时超时（`Command timeout of 300.0 seconds exceeded. Assuming command got stuck and aborting.`），在设备上保留了 32 条原答。拉取快照后，用同一签名包从 I07 第三个种子继续。最终文件与中断前 32 条完全一致，合计 60 条，每个条件恰有一条；设备和签名包都校验了原图字节，设备验明所有 14 个模型文件的摘要。同题五次的实际像素及输入 token 摘要一致。

| 评分（每套 29 个冻结要点） | CMP 原基线 | HF 公开流程，五套均值 |
| --- | ---: | ---: |
| 完整正确 | 14 | 11.0 |
| 部分正确 | 3 | 3.4 |
| 明确错误 | 8 | 9.2 |
| 漏答 | 4 | 5.4 |
| 额外无依据断言 | 3 | 5.4 |

五套完整正确分别为 11、10、12、12、10，均低于 A 的 14。咖啡五次都误数两杯；相机有两次把一人、相机、三脚架全答对；硬币有四次认出硬币、一次数对顶排，但没有一次同时答对两项。模糊钟表有一条先说不能确定，却仍猜测 12:00 PM。候选输出为 1–110 tokens，6 条超过 64，0 条触及 400 上限。判分针对这批冻结图与五个种子；模型调用层对照不用于推断界面耗时、真实 App Store 运行设置或更广泛的准确率。

**整套复用未提高准确率，未过预设条件。** 保留 CMP 原提示和独立包 64-token 设置；不把旧运行时、图像处理或采样参数同步到产品。本组一次切换了多项因素，不能用结果归因于某一个改动，也不能反推 App Store 首答差异。

原答、判分和分题／分种子统计见 `hf-bundle/{answers.json,judgments.tsv,scoring.json}`，过程见 `build-r3.log`、`launch-r3.{log,json}`、`checkpoint-after-timeout.json` 和 `launch-resume.log`。完成后已覆盖装回并成功启动正常独立 CMP 包，原容器 14 个模型文件名称和大小与冻结清单一致（`restore-launch.json`、`restored-model-files.json`）。继续保留全部旧证据、默认 Demo 和 `0.5.0-SNAPSHOT`。

### 官方首答能否由公开采样流程生成

**I02 咖啡的完整可见回答有一条可行的生成路径。** 在同一台 iPhone 上，用公开旧版推理和原图，按官方首答逐词给定上文，读取下一词在 temperature 0.7、top-p 0.9 下的候选集合。包括“一杯”“碟子”和后文误称的“红碗”，39 个词元全部入选。I05 相机题的 29 个词元也全部入选。实验没有让模型自由生成这些句子，不能把通过检查的词元当成答对的要点。

咖啡图中，决定杯数的第一个分歧出现在动词。下表按旧版生成器的实际筛选顺序重新归一化，和前文未调温的原始概率口径不同。

| 已有文字 | 可选的下一个词及条件概率 |
| --- | --- |
| 开头 | ` There` 100% |
| ` There` | ` are` 80.67%，` is` 19.33% |
| ` There are` | ` two` 100% |
| ` There is` | ` one` 67.13%，` a` 32.87% |

因此公开配置下 ` There is one` 这一字面开头约占 **12.98%**，另有 ` There is a` 的路径。它不能代表答对杯数的总概率。若按相同分布独立抽样，五次都以 ` There are two` 开头的概率约为 **34.2%**，与前一轮五次都误报两杯的现象相容。这个估算不能反推出某次生成的种子。

复核采用冻结 12 图、同一份权重和每题相同英文问题。设备逐文件校验 14 项模型资产，核对视觉张量和展开后输入 token 的摘要与 `hf-bundle` 相同。对每题先重放原始 seed 101 的已知输出 ID，再重放官方 UI 文本的一种编码，每条检查前 64 个词元或到文本结束，不推断结束标记。每个位置都给定前文，检查旧版 [TopPSampler](https://github.com/cyrilzakka/mlx-swift-examples/blob/61a95b957083b73c2a7d19e748530730c242ed7d/Libraries/MLXLMCommon/Evaluate.swift#L119) 的低概率端累计质量是否大于 0.1。

选取编码时，公开诊断的 60 条原答均以空格开头，12 条官方界面文本均无前导空格。公开 [MessageView](https://github.com/huggingface/HuggingSnap/blob/88aafba3354775ffac174bc44535f8908b8a679a/HuggingSnap/Views/OverlayView.swift#L20) 渲染 Markdown，XCTest 读取无障碍标签。检查时给官方原文另加一个前导空格，并对无空格版本单独核查首词。I02 的 `There` 是 ID 2122，未入选，` There` 是 ID 1385，入选。原始 UI 记录保留不改。屏幕文本可能对应多条词元序列，无法认定复核的编码就是官方内部序列。

实际核对结果如下。官方部分含 11 条完整可见文本和 I11 深空的前 64/254 个词元。公开组的 I10、I11 分别截到 64/66、64/110，其他 10 条全部检查。两组共 24 条记录均能按各自编码往返还原，9 份中途回执与最终文件对应前缀完全一致。

| 核对对象 | 检查位置 | 超出候选集 | 仍在候选集但不是首选 |
| --- | ---: | ---: | ---: |
| 公开流程 seed 101 原始输出 ID | 405 | 0 | 100 |
| 官方可见首答补前导空格后编码 | 362 | 0 | 79 |

官方文本各题均至少有一处没选最高分，I02 有 12 处，I05 有 3 处。所有题若直接拿没有前导空格的首词比，都在首步被排除。上述结果支持公开采样设置足以产生这些可见文字序列，不能证明官方包每一步实际使用了相同分数。

另取 I02、I05 作方向对照，保持旧处理器、系统消息和采样设置一致，仅移除强制右转。逐题核对两组输出 ID 完全相同后比较每步候选。两题的像素摘要均变化，I02 的视觉占位排列也变了，I05 输入 token 摘要不变。

| 给定相同上文的 I02 对照 | 公开流程右转 | 移除右转 |
| --- | ---: | ---: |
| 以 ` There is one` 开头 | 12.98% | 15.73% |
| 以 ` There are two` 开头 | 80.67% | 60.76% |
| 给定官方前 18 个词元，在 `The cup is on a red` 后选中 ` bowl` 的条件概率 | 39.48% | 0% |

不右转时，` bowl` 从第 2 降至第 10，筛选前的概率为 0.053%，筛选后仅保留 ` sau`。这是这条编码路径中第一处被排除的位置。I05 的官方回答两种方向都能走通。原本在右转时实际抽到的 seed 101 答案，移除右转后 I02 仍可行，I05 有两处落在集合外。实验能辨别这两张图上的部分输入差异，表明方向会影响措辞和概率。两种朝向都可能报一杯或两杯，不能据此把杯数差异归给旋转，也不能据此认定官方包的实际像素。

### 官方 HuggingSnap 的 I02 重复提交

公开工程 `88aafba` 的构建设置为 1.0（3），设备回读的 App Store 官方包为 1.2（5）。版本号不能说明具体推理差异。复测在同一台 iPhone 上使用原 `coffee.png`、原英文问题和预先固定的三个要点：一杯、杯在碟上、勺在杯右下方的碟上。原首答保留，不并入复测统计。

12 月 28 日三次尝试均在用例启动前报 `Timed out while enabling automation mode.`（`XCTest.XCTFuture Code=1000`）；第三次记录测试守护进程返回 `Got authorization response from test daemon: Success` 后等待启用 UI 自动化 60 秒超时（`r1c-diagnostics/`）。12 月 29 日，USB XCTest 已进入用例；原进程与重新启动的官方 App 各尝试一次，都在选图和发送前报 `Picker remote view not visible for I02`（`repeat-01.log`、`repeat-01b.log`）。用户随后从「最近保存」手动选中同一张照片，截图核对了杯、碟和勺，余下六次保留同一已选照片。

| 提交 | 杯数 | 杯的支撑物 | 勺子位置与额外断言 |
| --- | --- | --- | --- |
| 1 | — | — | 草稿清空后 App 显示配置接口超时，无模型可见答复 |
| 2 | 两杯，错 | 桌面及另一杯，错 | 错称勺放在杯上，并称一杯套在另一杯内 |
| 3 | 两杯，错 | 两杯均在木面上，错 | 错称勺位于杯中央、放在木面上，并虚构左右各一杯 |
| 4 | 一杯，对 | 红碗，错 | 只说靠近杯，漏右下方及在碟上 |
| 5 | 两杯，错 | 木桌，错 | 错称勺放在杯上 |
| 6 | 一红一白共两杯，错 | 木面，错 | 错称勺在两杯之间、放在红杯上 |

第 1 次保留 `NSURLErrorDomain Code=-1001`、`The request timed out.` 和失败 URL `https://huggingface.co/api/models/HuggingFaceTB/smolvlm-app-config`。Mac 直连同接口也超时；经与首轮相同的 Hugging Face 域名限定 HTTPS 透传，接口返回 HTTP 200、原站 TLS 校验通过，非允许域名的 CONNECT 返回 403。iPhone 请求 PAC 成功，代理观察到来自 iPhone 的 Hub CONNECT。同一进程、同一已选图随后完成第 2–6 次，未替换第 1 次；完成后读回 Wi-Fi「配置代理、关闭」，并确认 Mac 两个临时监听均已停止。

**六次实际提交、五条有效原答：一杯 1/5、两杯 4/5，三个要点全对 0/5。** 同一会话内都出现过一杯和两杯，官方首答的正确杯数没有稳定复现。实际答复与公开对照中一杯、两杯都可生成的结果一致；官方包生效的配置修订、权重摘要、输入张量和随机状态仍未回读，不能把跨 App 差异归给单一设置，也不能从这张图估算整体准确率。保留现行 CMP 64-token 方案和 12 图原首答。

复测原始附件与日志在下述证据目录：`repeat-selected.{log,xcresult}`、`repeat-selected-proxy.{log,xcresult}`。后者测试体通过（124.757 秒，0 失败）。`verify-repeat.py` 核对冻结图 SHA-256、逐次精确草稿、清空、新答和 XCTest 附件；六条结果逐条匹配（含第 1 次网络错误），汇总在 `repeat-verified-results.json`。本地续跑入口为 `testRepeatSelectedFrozenI02SixTimes`，要求先保留已核对的选中照片；本轮从第 2 次续接用 `testResumeSelectedFrozenI02AtSecondSubmission`。测试工具与签名构建日志 `repeat-runner-build.log`、`repeat-resume-build.log` 均在忽略目录。

本节证据位于忽略目录 `artifacts/single-image-acceptance-20261228/official-repeat/`。冻结输入和检查范围见 `frozen.json`、`protocol.txt`、`ProbeApp/replay.json` 和 `proof-inputs.json`。原始逐步数据见 `right.json` 与 `upright/results.json`，各自的 `-verified.json` 保存逐题统计。四个分歧位置的独立计算见 `prefix-calculation.json`，设备的条件概率与计算一致。诊断源码分别为 `Probe-right.swift` 和 `upright/Probe.swift`，本地工程当前对应后者。签名构建均通过。正常独立包已恢复并成功启动，14 个文件名及大小复核一致，见 `restore-launch.json`、`restored-files.json`。仅清理本轮可重建的两个编译缓存，保留两份签名诊断包和全部原始记录。

### Android 中文应用级对照

保留原包 `io.ondeviceai.demo`；该包图像后端提示 `BACKEND_NOT_LINKED`。使用已有开关构建并安装独立包 `io.ondeviceai.demo.smolimage20261228`，`assembleDebug` 成功（541 tasks，约 34 秒）。沿用已授权本地模型，在设备内复制到新包私有目录，未覆盖原件。

设备 TECNO KM9 / Android 15，模型 Gemma 3n E2B IT，revision `c03b6f60b8da6c5400b6838a2cf26420f80c0a01`，权重 SHA-256 `2ed7bc3a0026c93d5b8a4544b352d9d00cd66ff0bac3ef6a20ac3d2cba4010d6`，大小 3,655,827,456 bytes。配置 `litertlm.android` / runtime 0.18.1 / `CPU_TEXT_GPU_VISION`，预算 32 tokens。对本机实际 0.18.1 AAR 的字节码检查确认 `ConversationConfig.samplerConfig` 默认是 null，App 未覆盖；native/model 最终使用的 temperature、top-p、top-k、seed 未采集，不填猜测数值。AAR 摘要和字节码记录在 `runtime-settings.json` 及 `litertlm-*-javap-jdk17.txt`。此处与 iOS 的模型不同。

12 张图在 `/sdcard/Download/ODAI-single-image-20261228/`，设备端 SHA-256 全部匹配冻结输入。经系统 DocumentsUI 选图和中文输入后执行生成；逐题原始 UI 及结果保存在 `android-Ixx-*.json`。Android CLI 的 layout 读取曾返回 `Unrecognized response from instrumentation server`，不计成功，后续使用可工作的 Mobile MCP。

若原答以未完句结束，按实际文字记录漏答或不完整；本轮未采集生成的 finish reason 和实际 token 数，不能把未完句唯一归因于 32-token 预算。没有为改进答案重跑或调整预算。Android UI 轮询时间只作粗略观测，不替代本任务所需的 iPhone 首段输出/总耗时测量。

Android 首轮 12/12 已通过真实系统选图后出答，均为冻结中文提示的第一次生成，没有挑选重跑结果。记录页可见的已完成项实际后端摘要为 `litertlm.android`，原始 UI 在 `android-completed-backend-records-ui.json`；模型修订根据已核对的导入清单和权重摘要记录，页面没有逐答模型修订字段。逐题判读如下，完整首答汇总 `android-first-round-results.json` 与逐步 UI 原文保留在忽略证据根；`android-scoring.json` 记录可见依据和判读边界。本表不设事后及格线，也不合并成 iOS/HuggingSnap 准确率。

| 题目 | 正确覆盖 | 未覆盖或错误 | 无依据或过强断言 |
| --- | --- | --- | --- |
| I01 宇航员 | 橙色宇航服 | 人数、头盔位置未答；末句未完 | 两段错误徽章文字 |
| I02 咖啡 | 1 杯、杯在碟上 | 勺子位置仅开始“右…”，未覆盖完整右下/碟上关系 | 无；红碟确实可见 |
| I03 猫 | 猫、2 只眼睛 | 无 | 无 |
| I04 火箭 | 中央火箭、两侧塔架 | 未描述冻结要点中的暗天/地灯 | “对称排列”超出不同位置与高度所充分支持的程度 |
| I05 设备 | 1 人、光学观察设备、三脚架 | 无；“望远镜”按冻结的光学设备口径接受 | 无 |
| I06 草 | 草覆盖地面 | 无 | 无 |
| I07 碎石 | 碎石、形状不一致 | 核心问题已答；补充句未完 | 无 |
| I08 砖面 | 砖/瓷砖候选、长轴垂直 | 没有明确描述灰缝 | 直接认定为“地面”，裁切图不足以区分地面/墙面 |
| I09 硬币 | 硬币 | 顶行答 4，实际 6；这是完整错答 | 认定为古代、罗马帝国硬币 |
| I10 模糊时钟 | 不能可靠读时、模糊圆形 | 未认出钟表、未描述横向模糊；解释未完 | “像球体”作为未完的试探描述另记；未编造具体时间 |
| I11 深空 | 仅图不能给准确距离 | 没有描述众多亮点/星系；解释未完 | 未编造数值距离或具体天体身份 |
| I12 摩托车 | 1 辆、红色 | 前轮答左侧，实际右侧；末尾标记未闭合，但方向已明确答错 | 无额外断言 |

这轮 Android 应用链路能够完成全部单图请求，但简单计数和左右关系各出现明确错答，也有徽章文字、硬币来源等无依据描述。两道证据不足题均没有编造精确数值。此结果只适用于本设备、本模型、本批输入和当前 32-token 请求设置。

### 恢复入口

验收时设备已解锁，资产已复制并核对字节数，恢复优先从已安装的独立包及真实系统选图开始。不重建 KMP 则无需重复生成工程。先用 `rtk proxy xcrun devicectl list devices` 核对测试机，将它的标识填入以下命令的 `IOS_TEST_DEVICE_ID` 环境变量。设备端副本缺失或不完整时，从已校验的本机副本向独立包配置模型。

```sh
rtk proxy xcrun devicectl device copy to \
  --device "$IOS_TEST_DEVICE_ID" \
  --domain-type appDataContainer \
  --domain-identifier io.ondeviceai.ondeviceaidemo.mlx \
  --source artifacts/single-image-acceptance-20261228/device-model-cache \
  --destination Documents/smolvlm2-model --timeout 600
```

CMP 与 HuggingSnap 12 组首答已完成，后续无需重跑。官方 HuggingSnap 已安装。后续如需核对 App Store 安装版本，用以下只读查询：

```sh
rtk proxy xcrun devicectl device info apps \
  --device "$IOS_TEST_DEVICE_ID" \
  --include-default-apps --bundle-id co.huggingface.HuggingSnap --timeout 25
```

官方包已确认模型可用；以 `huggingsnap-first-round-results.json` 和发送回读为准，不重提已保存首答。I07 之前已从 Files 保存到 Photos，恢复用忽略目录中的 `OfficialHuggingSnapAcceptanceUITests/testResumeI07Picker`。I08–I12 用 `testStageIxx` 从「我的 iPhone」文件夹导入，随后单独启动 `testAskStagedIxx`。从「精选集 → 最近保存」匹配冻结缩略图，在最终输入框逐字回读英文，再核对实际出答。期间出现 «草稿清空但未存原答»，优先恢复当前界面而不重发。

### 本次续接收口

iPhone Wi‑Fi 代理已恢复到用户确认的「关闭」。第一次自动查询报 `No Configure Proxy settings`，未修改。随后核对准确的本次 PAC URL、选「关闭」并保存；脚本即时回读赶在界面切换完成前，报 `Could not read Configure Proxy: Off after Save`，之后通过 iPhone 设置无障碍树独立确认 `配置代理、关闭`。核对进程身份后停止 Mac 上本次的两个监听（8897、8898），端口均关闭。HuggingSnap 本次被测试驱动允许的麦克风和语音识别也已关闭，两个开关均回读为 0。证据见 `huggingsnap-proxy/restoration-receipt.json` 与 `restore-wifi-visible-r1.log`。

本次只增加题集、验证记录与传输踩坑说明，未修改继承的产品源码。原 Android App 仍在，测试包与原包独立；旧 iPhone App/模型只读复用，未覆盖。权重、照片、APK、Xcode 产物、字节码检查和原始 UI/日志都在 Git 忽略目录。保留分支原有未提交改动，未提交、推送或发版。

收尾检查覆盖：12 题 JSON、冻结输入一致、12 张原图 SHA-256、iPhone CMP、HuggingSnap 与 Android 各 12 条首答及评分与冻结题对应、继承产品源码摘要不变、版本默认值仍为 `0.5.0-SNAPSHOT`、`git diff --check`。详细收据 `acceptance-closeout-checks.json`。

## 真机对照的最小验收

- 从同一批已授权的自然图片选样，问题和可判断的要点提前固定。覆盖物体、空间关系、简单计数，以及图中证据不足的情况。保留逐题原答，分别记录正确、漏答和无依据断言。
- 先以同一张图和英文问题对照 HuggingSnap 与 iOS CMP；Android 使用同一冻结题集的中文问题，单独做应用级对照。记录模型修订、提示词和生成参数，不将不同模型或语言的结果合并成一个准确率。
- 同一 iPhone 测试包记录首次和重复生成的首段可见输出（若 UI 只呈现结果，则区分后端首个更新与页面最终结果）、总耗时和生成中取消后的重试。峰值进程内存仅在能可靠采集时报告，否则标明未测。没有真机逐题结果前，状态保持待验收。
