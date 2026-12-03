# 同一 Wi-Fi 对讲机验证

2026 年 12 月 3 日，普通 CMP Demo 的入口是「探索 → 离线变声 → 对讲机」。两台设备各自进入该页，一端点对方旁边的「连接」，另一端点「接受」。每台各自选择实时音效（大叔、少女、播音员）或 AI 实时音色（A、B、C）。第一次发话同意麦克风权限后重新按住。接收方可以先听，松开后等尾音播完再回话。

设备发现使用 Bonjour / Android NSD，媒体通过同一条双向 TCP 连接发送。音色转换在发送端完成，DSP 输出沿用设备采样率，OpenVoice 流式推理使用 ONNX Runtime CPU 并输出 22,050 Hz 单声道 PCM16。对讲无需账号或服务端。测试包沿用默认 iOS scheme 和 Android CMP 宿主，以 `io.ondeviceai.demo.walkiepreview` 独立安装。

## 双机实测

设备为 iPhone 16 Pro Max（iOS 27.2.1）和 Pixel 9 Pro XL（Android 16）。iPhone 发起邀请，Pixel 接受。下表使用两部手机的真实麦克风、收发与播放路径。接收端界面在收到 PCM 后进入「正在收听对端」，并在音频播放排空后交回话权。自动化观察了这两个事件。可辨词、分段音质及首字到外放的时间需要另做同钟录音和听审。

| 发送端 | 模式与音色 | 按住时长 | 接收端实际观察 |
| --- | --- | --- | --- |
| Pixel | DSP 播音员 | 9 秒 | iPhone 在松手前收到音频，尾音播完后可回话 |
| iPhone | AI 音色 B | 7 秒 | Pixel 在松手前显示收听音色 B，下一轮可发话 |
| Pixel | AI 音色 C | 9 秒 | iPhone 在松手前收到音频，等待本地播放器排空后可发话 |
| iPhone | DSP 少女 | 7 秒 | Pixel 在松手前显示收听少女，双方结束该轮 |

四轮在一次连接内依次完成。首次 iPhone 发话弹出麦克风授权，接受后再次按住成功。原始记录为 `pair-4.log` 和 `pixel-pair4.log`。

### 30 秒按住讲话

iPhone 发邀请，Pixel 接受后依次完成以下四轮。每轮发送端按住 30 秒，接收端在松手前两次检查同一个音色的「正在收听对端」，两次检查间隔至少 18.5 秒。每轮都在尾音排空后恢复「按住讲话」。

| 顺序 | 发送端 → 接收端 | 发送音色 |
| --- | --- | --- |
| 1 | Pixel → iPhone | 实时音效 · 大叔 |
| 2 | iPhone → Pixel | AI 实时音色 · A |
| 3 | Pixel → iPhone | AI 实时音色 · A |
| 4 | iPhone → Pixel | 实时音效 · 播音员 |

首轮完整长测（`3d85e7b`）的 iPhone XCTest 用时 185.974 秒，Pixel 协调脚本记录了四轮结束。该轮 Pixel 的媒体音量为 0，AudioFlinger 记录了播放帧前进，扬声器处于静音。见 `pair-7.log`、`pixel-pair7.log`、`pixel-pair7-track-history.log` 和 `pixel-volume-before.log`。此前一次长测因另一个测试将 Pixel 切到后台而中断，iPhone 收到 EOF，记录在 `pair-6.log` 和 `pixel-background.log`。

再次长测时，iPhone 接收 Pixel 的 DSP 小包，在首轮中报 `Playback queue overload`。Pixel 每包发 480 帧、48 kHz。原 iOS 接收端最多容纳 64 个待播放回调的包，等价于约 640 毫秒 DSP，回调还要等主线程执行。修复 `cd416ec` 按每轮未播时长计量，上限 2 秒，并保留 512 个极小包的数量上限。播放器回调在本轮直接归还额度，最后一块的硬件完成回调和 END 均到达后才交回话权。见 `pair-8.log`、`rx-ledger-check.log`。

**最终双机复测（`cd416ec`）。** 使用表中相同四轮，Pixel 扬声器媒体音量调至 8/25 并单独回读确认。iPhone 真机 XCTest 在 186.856 秒内通过，Pixel 同样记录 `paired run complete`。四轮均在松手前观察到接收，18.5 秒后的检查均通过，最后一轮也收到了排空确认。见 `pair-9.log`、`pair-9-summary.json`、`pixel-pair9.log`、`pixel-volume-ready.log`。

Pixel 接收 iPhone 时，按预览进程 PID 采样 AudioFlinger。两轮各取得 15 次活动音轨快照，覆盖约 28.5 秒。AI 轨的服务端播放位置从 7,795 帧增至 635,743 帧，DSP 轨从 58,560 帧增至 1,411,200 帧，均逐次前进，扬声器增益为 −39 dB。两轨的 `Underruns` 计数在采样期间都曾增加。流式播放及换向已有实证，分段处是否可闻卡顿、尾字可辨度和端到端声学延迟尚待听审与同钟测量。见 `pixel-pair9-audio-track.log`。

**Pixel 主动邀请。** 两台手机都能发现对方。该 Pixel 同时运行 VPN，强制绑定 Wi-Fi socket 时系统拒绝，使用系统默认出站路径后，实际源地址与 Wi-Fi 地址不同，连接在 5 秒后超时。预览包会提示由对方发起邀请，由 Pixel 接受后双向通信正常。测试期间保留了手机 VPN 设置。强制关闭 WAN 的独立热点与无 VPN 的 Pixel 主动邀请仍待实测。

### iPhone 小包突发与真实发送节奏

为复现 iOS 的小包边界，验证时用 Mac 在同一 Wi-Fi 充当可计时的测试对端。Mac 按原速发送 30 秒内置变声样例，将起始 800 毫秒的 DSP 音频分成 80 个包连续发出，再按时钟送完剩余部分。修复后的 iPhone 在第一轮收齐 1,440,000 帧并返回排空应答，第三轮也完成 661,500 帧的 AI 输入。iPhone 的两轮发送均使用本机麦克风。Mac 校验了所有 PCM 包的连续序号，统计到达时间和帧数，随即丢弃音频。

| iPhone 发送音色 | 接收采样率 | PCM 包数 | 收到的音频帧 | 累计收到 15 秒音频的时刻¹ | 首包至尾包 |
| --- | ---: | ---: | ---: | ---: | ---: |
| AI 音色 A | 22,050 Hz | 211 | 648,270（29.4 秒） | 15.375 秒 | 28.956 秒 |
| DSP 播音员 | 48,000 Hz | 594 | 1,425,600（29.7 秒） | 14.960 秒 | 29.624 秒 |

¹ 以 Mac 收到首个 PCM 包为零点。每轮手势持续 30 秒，表中时长来自实际交付的采样帧。该实验的 iPhone XCTest 四轮通过，用时 165.580 秒。原始证据为 `fixture-burst.log`、`fixture-burst-peer.log`、`fixture-receipt.log` 和 `peer.py`。

## Pixel 持续推理

将内置 16 kHz 单声道普通话示例循环输入 30 秒，每 100 ms 按单调时钟送入一块。以下为音色 A，两轮共用一次创建的流式引擎。首块测量从开始送入到首个非零输出。第 30 秒落后量为最后一个输入块处理结束相对预定输入时刻的差值，收尾耗时单列。每轮期望并实际输出 661,500 帧。

| Android 库 | 轮次 | 首个非零输出（ms） | 第 30 秒落后量（ms） | 全程最大落后量（ms） | 收尾（ms） |
| --- | --- | ---: | ---: | ---: | ---: |
| 初版 2 线程，重叠 12 / 新增 36 跳 | 冷 | 1018.58 | 6883.44 | 7081.58 | 425.35 |
| 初版 | 热 | 1068.04 | 6196.86 | 6395.07 | 361.72 |
| 最终 APK，3 线程，重叠 5 / 新增 60 跳 | 冷 | 1008.73 | 343.72 | 692.73 | 256.06 |
| 最终 APK | 热 | 1005.78 | 357.45 | 707.94 | 252.47 |

最终 APK 中提取的 arm64 库创建引擎耗时 1110.56 ms。两次松手前均已输出 653,824 帧。另测音色 B、C 各 2 秒，分别在 992.94、944.21 ms 出现非零输出，各输出 44,100 帧，输出摘要互异。3 线程保留了比 4 线程实验更长的窗口重叠，已消除这台设备上观测到的持续积压。未经同钟外放测量，这些数字只能描述推理和输入调度。两组实验和 APK 逐次原始数据分别为 `pixel-native-tunedA.log`、`pixel-native-tunedB.log` 和 `pixel-product.log`。

## 回归与证据

- Apple M5 Pro，ONNX Runtime 1.23.2 CPU。宿主按实际时间供给输入，两轮首个非零输出为 0.646 和 0.651 秒，各输出 661,500 帧。三个固定音色、极短句、残余尾帧、停顿恢复、中断后重用和缺模型均有独立检查。`mac-product.log` 和 `reference.log` 保留原始输出。
- 共享测试通过 159/159，其中对讲音频 7、连接 8、会话 10、协议 7，共 32 项。接受方发话时误报「等待开始超时」的用例在修复前单独失败，修复后通过。两端同时按、迟到的授权、失去 Wi-Fi、旧连接回调、未排空禁止换向均有共享回归。见 `grant-red.log`、`release-check.log` 和四份 `TEST-*Walkie*.xml`。
- Android 单测通过 78/78，lint 为 0 错误、13 条警告。iOS 模拟器和真机 framework 均链接成功，默认 scheme 真机构建成功。独立 Android APK 的 SHA-256 为 `52f20b8431316d90fc6ddf5e1b6dde0cc601e1b96d50acfeef07a72033abfc45`。见 `release-check.log` 和 `ios-phone-delivery.log`。
- iOS 默认 scheme 的模拟器 UI 回归通过 3 项，覆盖文件输出、参考音色、本机实时入口和新增对讲 Tab。iOS 播放修复后重跑仍为 3/3，真机构建和预览包安装均成功。Android 真机 instrumentation 通过 5 个步骤，包括进入对讲时未请求麦克风、分别记住每种模式的音色，以及返回相同的文件输出。原生 DSP CTest 通过 1/1。见 `ios-sim-rx-fix.log`、`ios-phone-rx-fix.log`、`ios-rx-install.log`、`android-ui-r3.log` 和 `dsp-final.log`。
- 本地证据归档在工作树 `.omx/artifacts/wifi-walkie-talkie/`，按 `INDEX.md` 查找，`SHA256SUMS` 可核验逐文件内容。通话期间未导出麦克风录音。
- 切后台使连接结束及随后重新配对已在真机观察到。双机同时按、拒绝麦克风后仅收听、途中切换 Wi-Fi 和音频输出路由，尚未逐项完成真机操作。六种音色均有跨机收发记录，人工听感与上述声学指标仍待验证。

## 复现这组双机长测

1. 两部手机连接同一可互访 Wi-Fi，进入「探索 → 离线变声 → 对讲机」，调好媒体音量。手动体验时，由 iPhone 点「连接」，Pixel 点「接受」，按表中顺序各说 30 秒。接收方无需按键。
2. 要重跑自动化，使用默认 iOS scheme、独立包名和真机目标执行 `build-for-testing`。复制生成的 `.xctestrun` 到同一目录，命名为 `ReverseLong.xctestrun`。在 `OnDeviceAIDemoUITests.EnvironmentVariables` 下将 `WALKIE_PHYSICAL_PAIR`、`WALKIE_INVITE_PIXEL`、`WALKIE_LONG` 均设为字符串 `1`，将 `WALKIE_PIXEL_NAME` 设为 Pixel 发现列表显示的设备名（不含短标识）。本次为 `Pixel 9 Pro XL`。
3. 下面两个命令在工作树根目录的两个终端运行。各自设置 `RUN` 为同一个新建空目录的绝对路径，`XCTESTRUN` 为上一步的文件路径，`IPHONE_UDID` 为这台真机的 UDID。Pixel 先停在对讲页，允许这次独占前台。协调脚本与同目录的 `pixel-ui.py` 使用本次 Pixel 的 ADB 序列号，换设备时需更新脚本副本。

```sh
rtk proxy python3 .omx/artifacts/wifi-walkie-talkie/coordinate-reverse-long.py "$RUN/iphone.log" > "$RUN/pixel.log" 2>&1
```

```sh
rtk proxy xcodebuild test-without-building -xctestrun "$XCTESTRUN" \
  -destination "platform=iOS,id=$IPHONE_UDID" -parallel-testing-enabled NO \
  -only-testing:OnDeviceAIDemoUITests/VoiceEffectsDemoUITests/testPhysicalWalkiePair \
  -resultBundlePath "$RUN/pair.xcresult" > "$RUN/iphone.log" 2>&1
```

两端日志应分别出现 `TEST EXECUTE SUCCEEDED` 和 `paired run complete`。两个接收方向各核对两轮 18.5 秒观察记录。
