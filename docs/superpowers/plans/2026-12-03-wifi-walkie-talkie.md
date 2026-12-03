# 双机变声对讲 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在现有 CMP Demo 的「离线变声」中增加「对讲机」。两部手机连同一 Wi-Fi，一人按住讲话时，另一人就能听到对方选的 DSP 或 AI 音色。

**Architecture:** 共享 Kotlin 管理发现后的邀请、话权、轮次、协议和界面。平台宿主管理局域网发现、TCP 字节流和音频硬件。发送端先转换，再传 PCM；接收端只播放。OpenVoice 单独验证分块推理，随后两种引擎接入同一条已验证的双机通路。

**Tech Stack:** Compose Multiplatform、Swift / Network.framework / AVFAudio、Android NSD / sockets / AudioRecord / AudioTrack、现有 C++ DSP 和 OpenVoice ONNX Runtime。

**Spec:** [已确认的设计](../specs/2026-12-03-wifi-walkie-talkie-design.md) · [可离线打开的双机草图](../prototypes/2026-12-03-wifi-walkie-talkie/index.html)

## Global Constraints

- 前台、两人、同一可互访 Wi-Fi，断开外网能演示。一端邀请，另一端接受。第一次开麦需授权并重新按住，收听不要求麦克风权限。
- 用户各自选择「大叔、少女、播音员」或「音色 A、B、C」。一次发话固定一种音色；原声、音色特征和通话录音不落盘，网络只传转换后的声音。
- 一次一人讲话，正常松手保住尾音再交还话权，退出和中断立即取消。保留现有文件和本机实时入口。
- 验收走普通 iOS / Android CMP 构建图。测试安装使用独立预览标识，保护设备上的普通 App 和模型。实时 AI 的设备范围和时延承诺由测量决定。

## Review Focus

- 同名设备、同时邀请或同时按住只建立一个明确对端、一轮有效发话。见任务 1、3。
- 授权、话权或首批推理在松手后到达时，不得重新开麦或把旧轮发给对端。见任务 1、5。
- TCP 半包、断流与接收端尚未播完的尾音，必须分别得到重组、中止和正常排空。见任务 2、4。
- 极短发话、句中停顿、过载或缺模型，不能触发原声直通、无限积压或旧音色复用。见任务 4、5。
- 收听时拒绝麦克风权限、切到文件页、拔掉输出设备或切 Wi-Fi，两端均能释放资源，再次正常发话。见任务 4、6、7。

## 文件与验证入口

下文的 `common/`、`commonTest/`、`android/`、`androidTest/`、`instrument/` 分别指 `demo/shared/src/commonMain/kotlin/io/ondeviceai/demo/`、`demo/shared/src/commonTest/kotlin/io/ondeviceai/demo/`、`demo/androidApp/src/main/kotlin/io/ondeviceai/demo/`、`demo/androidApp/src/test/kotlin/io/ondeviceai/demo/`、`demo/androidApp/src/androidTest/kotlin/io/ondeviceai/demo/`。`ios/` 指 `demo/iosApp/`。新类型均限于 Demo。以下命令从当前工作树根目录运行。

| 名称 | 命令及通过条件 |
| --- | --- |
| 共享测试 | `rtk proxy python3 scripts/gradle-local.py :demo:shared:iosSimulatorArm64Test --console=plain`。在测试报告中核对新增用例实际执行、零失败。 |
| Android 构建 | `rtk proxy python3 scripts/gradle-local.py :demo:androidApp:testDebugUnitTest :demo:androidApp:lintDebug :demo:androidApp:assembleDebug :demo:androidApp:assembleDebugAndroidTest --console=plain`。检查新用例和实际 APK。 |
| iOS 默认入口 | 先运行 `rtk proxy python3 scripts/gradle-local.py :demo:shared:linkDebugFrameworkIosSimulatorArm64 --console=plain`。将 `WALKIE_SIM_ID` 设为已选模拟器的 UDID，再运行 `rtk proxy xcodebuild -workspace OnDeviceAIKit.xcworkspace -scheme OnDeviceAIDemo -destination "platform=iOS Simulator,id=$WALKIE_SIM_ID" -derivedDataPath .omx/artifacts/walkie-sim -only-testing:OnDeviceAIDemoUITests/VoiceEffectsDemoUITests test`，核对所选用例数和零失败。真机改用 `:demo:shared:linkDebugFrameworkIosArm64` 和独立设备构建目录。 |

任务 1 → 2 → 3 建立双机通路。任务 4 在这条通路上先跑 DSP；任务 5 的原生实验可与任务 1–4 独立开始。任务 6 合并两个引擎和 UI，任务 7 用两部真机验收。每个任务只暂存本任务文件并提交一次，保留失败与修正后的实际结果。

### 任务 1 · 锁定配对和话权行为

**文件**　新建 `common/WalkieSession.kt`、`commonTest/WalkieSessionTest.kt`。参考已有 `common/RealtimeVoiceSession.kt` 的过期回调处理。

**接口**　`WalkieSession.dispatch(event: WalkieEvent): List<WalkieEffect>` 和只读 `state: WalkieState`。事件区分用户手势、对端控制、音频进度和平台中断。会话标识与发话轮次贯穿事件和副作用。

- [ ] 写双端状态测试。断言 `simultaneousInvites() → onePendingInvitation`、`simultaneousPresses() → oneGrant`、`releaseBeforeGrant() → noAudioSent`、`endSentBeforePlaybackDrains() → nextPressDenied`、`lateCallbackAfterRejoin() → noChange`。运行共享测试，先看到缺少对应行为。
- [ ] 实现等待接受、待机、请求话权、发话、收听、收尾和清理。交叉邀请时保留页面随机 ID 字典序较小者发出的邀请，接受方是本连接唯一话权仲裁者，自己按键也走同一队列。首次授权回调仅更新可用性。正常结束等待接收端排空应答；断连使旧轮次失效。
- [ ] 运行共享测试；用互换 A/B 的脚本覆盖两种方向。提交 `feat(demo): model walkie pairing and half-duplex turns`。

### 任务 2 · 把控制与音频还原成同一条有界字节流

**文件**　新建 `common/WalkieWire.kt`、`commonTest/WalkieWireTest.kt`。

**接口**　`WalkieWire.encode(frame: WalkieFrame): ByteArray` 和增量 `WalkieDecoder.feed(bytes: ByteArray): List<WalkieFrame>`。两平台共用编解码；网络适配器只交付字节和断连事件。

- [ ] 写 `splitAtEveryByte`、`twoFramesInOneRead`、`rejectLengthBeforeAllocation` 和 `rejectAudioBeforeGrant`。前两项断言恢复相同帧序列，后两项断言终止当前输入且零播放。运行共享测试见红。
- [ ] 固定 v1 帧格式并在测试中保存一组手写字节样例：四字节大端帧长，版本与类型各一字节。逐类定义邀请、接受/取消、申请/授权/拒绝、音频、收尾、已播完和中止；绑定当前连接/会话，轮次消息携带轮次标识。开始时声明引擎、音色、采样率；音频帧携带序号及单声道小端 PCM16。工程初值为帧长上限 64 KiB，先检查长度再分配；半帧遇 EOF、未知版本、奇数字节 PCM 或轮次错乱均不可播放。
- [ ] 运行共享测试，核对被逐字节拆分的控制和音频均可重组，两个连续轮次互不串音。提交 `feat(demo): frame walkie control and PCM over TCP`。

### 任务 3 · 同一 Wi-Fi 发现、邀请和断线恢复

**文件**　新建 `common/WalkieLink.kt`、`ios/WalkieLink.swift`、`android/WalkieLink.kt` 和 `commonTest/WalkieLinkTest.kt`；修改 `ios/Info.plist`、`demo/androidApp/src/main/AndroidManifest.xml`、`scripts/generate-xcode-projects.rb` 和默认 `ios/OnDeviceAIDemo.xcodeproj/project.pbxproj`。

**接口**　`WalkieLink.start()`、`connect(peerId: String)`、`send(bytes: ByteArray)`、`close()`；共享层分别接收设备列表、指定连接的入站字节、终态及原因。TCP 已连接和用户已接受是两个事件。

- [ ] 用两个独立传输替身验证 `twoEqualNames_keepTwoIds`、`cancelThenLateAccept_staysIdle`、`wifiChanged_invalidatesOldConnection` 和 `silentPeer_timesOut`；首次运行共享测试应失败。
- [ ] 两端发布并浏览同一服务类型 `_odai-walkie._tcp`。以页面随机 ID 去掉自己，重名时附短标识，连接使用系统解析的地址和端口。发现与连接使用 Wi-Fi 接口，离开该网络即结束会话。iOS 注册 Bonjour 服务并提供局域网用途说明；Android 按实际 SDK/target 的要求声明 socket、网络观察和发现所需权限，并检查合并后的 manifest。把取消、拒绝权限、无对端、网络切换和读写错误映射为可恢复状态；串行写入，队列溢出时终止轮次并报告。
- [ ] 运行共享测试及双平台构建。用共享传输替身回放“连接 → 交换带序号的帧 → 断开 → 重新配对”，检查旧连接的末帧被忽略。系统发现、真实 socket 连接和网络隔离提示在任务 6 接入普通 App 后，随任务 7 逐端验证。提交 `feat(demo): connect walkie peers on the local network`。

### 任务 4 · 先让 DSP 音频从一台手机播到另一台

**文件**　新建 `common/WalkieAudio.kt`、`ios/WalkieAudio.swift`、`android/WalkieAudio.kt`、`commonTest/WalkieAudioTest.kt`。在 `ios/RealtimeVoiceBridge.h` 引入 `demo/realtimevoice/RealtimeVoice.h` 并登记新增 Swift 源。Android 直接复用 `android/RealtimeVoiceAudio.kt` 中的 `LiveVoiceNative.render(..., guard = false)`；此输出专供远端播放。

**接口**　`WalkieAudio` 的宿主调用为 `startTx(turn: Long, voice: WalkieVoice)`、`finishTx(turn: Long)`、`play(turn: Long, rateHz: Int, pcm: ByteArray)`、`drain(turn: Long)`、`abort(turn: Long)`，均返回 Unit。回报区分转换器吐完尾音与硬件播完尾音。任务 1 在 `WalkieSession.kt` 定义 `WalkieVoice` 六个枚举值，作为本轮唯一音色来源。

- [ ] 用可控播放时钟断言 `enqueueLastBlock() → noDrainAck`、`advancePastLastSample() → oneDrainAck`。覆盖拒绝话权后不开声、路线中断立即清空、反向说话听不到上一轮；运行共享测试见红。
- [ ] 将现有 `rv_process` 的输出交给网络，本机发话时关闭自己的监听。沿用现有平台路由和音频焦点处理；前台收听可独立申请播放。采集、转换和 socket 写入分队列，音频实时回调中不阻塞。正常松手仍输出有效句尾，主动中止立即废弃旧轮缓冲。
- [ ] 运行共享测试和 Android/iOS 构建。用 `rtk proxy cmake -S demo/realtimevoice -B .omx/artifacts/walkie-dsp`、`rtk proxy cmake --build .omx/artifacts/walkie-dsp`、`rtk proxy ctest --test-dir .omx/artifacts/walkie-dsp --output-on-failure` 核对现有三个角色处理器。用共享替身核对输出帧顺序、采样率和尾帧；两台手机的真实 DSP 出声在任务 6 接线后先验，随后与 AI 一并进入任务 7。提交 `feat(demo): stream DSP walkie audio between phones`。

### 任务 5 · 单独验证 OpenVoice 持续转换，再接入音频通路

**文件**　扩展 `demo/openvoice/OpenVoice.h`、`demo/openvoice/OpenVoice.cpp`、`demo/openvoice/AndroidOpenVoice.cpp`。新增 `demo/openvoice/tests/stream_render.py`；沿用 `demo/openvoice/tests/reference_render.py` 和既有模型准备流程。平台适配集中在任务 4 的两个 WalkieAudio 文件。

**接口**　输出为 22,050 Hz 单声道 PCM16，回调数据只在同步调用期间有效，返回码 0 表示成功。模型可预热和复用，源音色与残余窗口每轮重置。C ABI 如下。

```c
typedef struct OVStream OVStream;
typedef void (*OVEmit)(void *ctx, const int16_t *pcm, size_t frames);
int openvoice_stream_create(const char *assets, OVStream **out);
int openvoice_stream_begin(OVStream *s, const char *voice, int input_rate_hz);
int openvoice_stream_push(OVStream *s, const int16_t *pcm, size_t frames, OVEmit emit, void *ctx);
int openvoice_stream_finish(OVStream *s, OVEmit emit, void *ctx);
void openvoice_stream_abort(OVStream *s);
void openvoice_stream_destroy(OVStream *s);
```

- [ ] 先写真实模型测试：以实时速率分块喂内置普通话，`firstOutputAt < finishCalledAt`；同一句换 A/B/C 后有不同的非静音输出；覆盖短于首窗、非整窗末尾、长停顿、缺模型和中止重开。首次执行应因缺少流式 ABI 失败。
- [ ] 在独立推理线程里保留重采样相位、首段 PCM、源音色估计、跨窗上下文和重叠样本。用同一段 30 秒语音比较候选窗口，记录首个可播块时间、各窗口耗时、积压音频时长和最大队列深度，依据真机数据选工作参数。短句可在松手时补齐供模型计算，同时裁掉填充；有声开头不能因估计声纹被吃掉。过载或推理出错中止本轮并报告。
- [ ] 在可加载已固定版本 ONNX Runtime 的宿主编译本次原生库，设置 `WALKIE_NATIVE_LIB` 和 `WALKIE_MODEL_DIR` 指向该库和含两个 ONNX 及固定音色的目录。运行 `rtk proxy python3 demo/openvoice/tests/stream_render.py "$WALKIE_NATIVE_LIB" "$WALKIE_MODEL_DIR" demo/openvoice/assets/original.wav`；再运行 `rtk proxy python3 demo/openvoice/tests/reference_render.py "$WALKIE_NATIVE_LIB" "$WALKIE_MODEL_DIR" demo/openvoice/assets/original.wav demo/openvoice/assets/original.wav demo/openvoice/assets/reference-content.wav`。前者在 finish 前产出，后者既有断言通过。
- [ ] 在两种手机上通过平台适配层以采集节奏送入同一内置样例，分别保存冷、热结果并试听接缝。先完成独立原生实验，待任务 4 的接口落定再接入两个 WalkieAudio 文件。如某端跟不上，保留 AI 入口并显示失败原因，继续验证其他可用路径；双端 AI 结果单列待达标。提交 `feat(demo): stream fixed OpenVoice timbres on device`。

### 任务 6 · 接入普通 CMP Demo 的第三个 Tab

**文件**　修改 `common/VoiceEffectsScreen.kt`、`ios/VoiceEffectsHost.swift`、`android/VoiceEffectsHost.kt`；新建 `common/WalkieScreen.kt`。扩展 `ios/UITests/VoiceEffectsDemoUITests.swift`，新增 `instrument/WalkieInstrumentation.kt`。保持统一首页现有导航入口。

**接口**　`WalkieOwner.walkieSession: WalkieSession` 由两个普通宿主提供；`WalkieScreen(session: WalkieSession)` 只渲染本机的状态与动作。宿主把任务 1 的副作用接到任务 3、4、5 并将结果交回当前轮次。

- [ ] 新增 `testWalkieTabDoesNotOpenMicAndPreservesFileResult` 及 Android 等效步骤；覆盖两种方式独立记忆音色、准备中、收尾、不可用原因和退出。先在当前双 Tab 版本看到入口定位失败。
- [ ] 把 `liveMode` 从布尔值改为文件／实时／对讲三态。按草图接发现列表、邀请与接受、讲话键、自己的选择及对方当前引擎/音色。收到可播放的首块才显示「正在收听」。权限回调、松手、手势取消、系统中断、切 Tab 与销毁均送往同一会话。切换前确保文件录音/播放和本机实时监听与对讲互斥。
- [ ] 运行表中三组验证。Android 用现有自定义 runner 方式，以 `-PodaiTestRunner=io.ondeviceai.demo.WalkieInstrumentation` 生成测试包并运行新用例；核对 instrumentation 内部断言。iOS 用默认 scheme 一并执行文件/参考音色与本机实时回归。在双端检查缺模型只影响 AI 选择、DSP 仍可手动使用。提交 `feat(demo): add walkie-talkie to the CMP voice tabs`。

### 任务 7 · 一部 iPhone 和一部 Android 交换角色验收

**文件**　新增 `docs/validation/wifi-walkie-talkie.md`。逐次测量、设备日志及测试音频放在本机证据目录 `.omx/artifacts/wifi-walkie-talkie/`，报告索引每项结果和测量边界。

- [ ] 预装同源独立预览包和固定模型，记录提交、设备、系统、构建标识。保持同一可互访 Wi-Fi、断开外网，完成发现、接受、双向回话。让两个平台都分别作 DSP 和 AI 发送端，六个音色各有一次对端听音记录。
- [ ] 每方向、每引擎分别说短句和 30 秒连续语音，区分冷态和预热态。用同一外部时间轴记录输入和接收端外放，以及可对齐的松手事件。用两个声道或声学隔离区分源声与对端扬声器，先用静音接收端做串音对照。逐次给出首字延迟、首段与末段延迟差、松手到最后可辨音节的时间、样本数；附实际后端、积压走势和对接缝、断字、末字的听评。界面时间和设备内计时只用来定位阶段。
- [ ] 验证同时按、拒绝权限后仅听、断网重连、退后台、离开 Tab、切音频路由。回到待机后再说一句，断言双方均未听到上一轮音频。报告按平台、方向、引擎列出通过、失败和未测；只有对端在松手前实际听到变声且持续讲话无延迟累积，才记该方向的实时验收通过。提交 `docs(demo): record two-phone walkie acceptance`。
