# Google 视频超分：同帧读图探针

这两个独立的调试应用用于回答：请求 Google 增强后，能否在采样结束前读到与原画同一源帧的画面？`poc/quality-app` 用 MediaCodec 播放内置片段，记录实际路线、回调和纹理读图；`poc/google-module-install` 独立检查 Play services 增强模块是否就绪。它们没有接入 SDK 或 CMP Demo。历史测量、截图、视频见项目 Wiki 的「视频超分辨率 → Android 系统与厂商视频超分」。

### 构建与核对

在本目录执行。需要 JDK 17、Android SDK 36、平台工具和项目的 Gradle 9.4.1 wrapper；两个工程都固定使用 AGP 9.1.0 和 Google 增强依赖 16.0.0-beta09。已有依赖缓存时可加 `--offline`。

```sh
../../gradlew -p poc/quality-app -Pandroid.useAndroidX=true assembleDebug
../../gradlew -p poc/google-module-install -Pandroid.useAndroidX=true assembleDebug
cp poc/quality-app/build/outputs/apk/debug/InstallProbe-debug.apk poc/quality-app/quality-beta09-session-timing-debug.apk
cp poc/google-module-install/build/outputs/apk/debug/InstallProbe-debug.apk poc/google-module-install/module-probe-beta09-debug.apk
shasum -a 256 poc/quality-app/quality-beta09-session-timing-debug.apk poc/google-module-install/module-probe-beta09-debug.apk
```

新画面探针核对 [session-timing-build.json](poc/quality-app/session-timing-build.json)。历史采集仍使用各目录原有的 `build-receipt.json`；历史画面和模块 APK 摘要分别为 `da4f547fa9432aaef35eca5215ce821b5c1242fe640c2fcb2e7948df75c4ec9b` 和 `b5b40f839119d77af38271804db753f6ceab2b78bfaf89311294a4d67682e914`。不同 debug 签名可能生成不同的摘要，不要覆盖历史 APK 或收据。

### 单独诊断 Google 会话创建

在已连接、已核对型号的研究设备上，只运行一次增强请求。若需先确认或安装研究模块，加 `--provision-module`。此命令不会预约设备。

```sh
python3 scripts/run-natural-quality.py --session-timing --serial "$SERIAL" \
  --expect-model 'Pixel 9 Pro XL' --modes upscale --clip motion --target-ms 1000 --out runs/session-01
```

本场 JSON 的 `session_creation_observation.events` 在同一单调时钟上记录 Task 完成监听器、创建/失败/断开/销毁回调、两段等待及选路。用事件时间减去 `submitted_ns` 得到相对时间；这是探针观察到信号的时间。选路沿用原来的 Task 最多 10 秒、创建回调再等最多 2 秒。只有 Task 等待超时且没有选到会话时，才在原画回退后继续观察至提交后至少 25 秒（Activity 销毁或线程中断可提前结束）；实际边界见 `decision_cutoff_ns` 与 `observation_end_ns`。晚到信号只用于诊断，不改变已选路线。观察窗内无信号不能证明设备不支持。原画或就绪检查未通过时记录 `not_attempted`，不虚构超时。

能否评价画质仍由顶层 `actual_route`、增强帧回调和同帧画面对照决定。即使收到了创建信号，也不能据此给增强画质打分。

### 采集原画、增强、重复原画

主机需要 Python 3 和 Pillow；以普通模式运行 Python，勿传 `-O` 或设置 `PYTHONOPTIMIZE`。在 macOS 上，采集器从 `~/Library/Android/sdk/platform-tools/adb` 取 ADB。它只接受已连接的 Pixel 9a（tegu/API 35，Studio 的 localhost 端口），或名为 `VsrBaselineNoGms` 的 API 36 ARM64 对照模拟器（从 `adb devices` 读取实际的 `emulator-<端口>`，脚本还会核对型号、AVD 名、API 版本和 GMS 包）。它不会预约、续租或归还设备。云机只在 Studio 确认免费余额充足时采集；本地 240 秒上限不代表云端已停止计时，结束或报错后立即在 Studio 归还。

```sh
# 在本目录执行；SERIAL 来自 adb devices，输出目录必须还不存在。
python3 scripts/capture.py pixel "$SERIAL" "$PWD" "$PWD/runs/pixel-01"
# 或在已启动的指定无 GMS 模拟器上验证停止路径：
python3 scripts/capture.py control "$SERIAL" "$PWD" "$PWD/runs/control-01"
```

顺序是原画 A → 检查模块并尝试增强 B → 重复原画 A′。若 B 的模块检查失败，A 的收据和截图保留，后两场不再播放。读 `terminal.json`、各场的 `selection.json` 和 `driver/module-terminal.json` 分清未播放、回退和实际增强；缺失模块终态不能当成已证实不支持。若只需单场应用纹理回读，运行 `python3 scripts/run-natural-quality.py --help`；这个底层驱动不会另行采集系统截图。

### 核对画面

设备最多录 90 张系统截图、滚动保留最近 24 张。设备看到本场应用的终态 JSON 后停止截图，这样即使主机读 PNG 较慢，也能保住采样窗口内的候选图。采集器按时间选系统截图，不按画面相似度挑选。原画需要本场已观察到有效纹理时间，增强则需要目标源帧的回调；两者都要求截图的保守结束时间严格早于采样结束。`post.png` 仅供对照。按同一场的 `geometry.txt` 裁出 1920×1080 视频区域，不缩放；无法确定边界就不能给出画质结论。随后对整段 72 张参考帧匹配，检查 JSON 中的 `accepted`，错帧也可能正常退出。 对这段不透明电影，评分只使用有效画面区域（1920×800，不含上下黑边）。该区域有任一像素的 alpha 小于 255 时，报告 `reason=non_opaque_video_roi` 和 `min_alpha`，不输出分数。不要预先转成 RGB 或覆盖在背景色上，否则会丢失可见性证据。

以下用 [Blender Foundation 的原版 1080p MOV](https://download.blender.org/demo/movies/ToS/tears_of_steel_1080p.mov.zip) 生成 motion 的高清参考。不要用 APK 内的 540p 输入作为高清参考。输出目录中只放连续的 `000.png` 至 `071.png`。

```sh
mkdir -p runs/refs-motion
ffmpeg -xerror -ss 51 -i tears_of_steel_1080p.mov -map 0:v:0 -an -frames:v 72 \
  -vf 'pad=1920:1080:0:140:color=black,setsar=1' -pix_fmt yuv420p -c:v ffv1 -level 3 \
  -color_primaries bt709 -color_trc bt709 -colorspace bt709 -color_range tv runs/motion-reference.mkv
ffmpeg -xerror -i runs/motion-reference.mkv -map 0:v:0 -fps_mode passthrough -pix_fmt rgb24 \
  -start_number 0 runs/refs-motion/%03d.png
python3 scripts/natural-frame-match.py runs/refs-motion "$CROPPED_PRE_PNG" 24 runs/match.json
```

1 秒对应从 0 开始的第 24 帧。只有 A/B/A′ 内容匹配、A 与 A′ 可比且 B 实走增强时，才有同帧画质对照；这些回调和截图均不测物理呈现率。三段无声测试片的来源、许可与改动见 [CREDITS.txt](poc/quality-app/src/main/assets/CREDITS.txt)。

### Android 系统画质与播放实验

以下五个项目可独立构建。命令从本 README 所在目录执行。JDK 17 和 Gradle wrapper 与上文相同。两个 Media3 项目另外需要 Android SDK 37.0，使用 AndroidX Media3 1.12.0-rc01 和 Google beta08 适配器。

| 项目 | 观测内容 | 输入与运行入口 |
| --- | --- | --- |
| [framework-media-quality](poc/framework-media-quality) | 普通应用能否取得 Android 16 画质服务、读取全局开关并查询参数能力 | 无视频输入，Activity 为 `research.vsr.mq/.FrameworkProbe` |
| [android-app](poc/android-app) | MediaCodec 原画、增强或回退时，同一提交时间戳对应的 TextureView 像素 | 普通测试片，Activity 为 `research.vsr.surface/.SurfaceProbe`，支持 `original` 和 `upscale` |
| [cadence-app](poc/cadence-app) | 30 秒内的源帧提交、增强回调和与窗口关联的 SurfaceFlinger 呈现时间 | 编号测试片，主机以 `scripts/run-cadence.py` 采集 |
| [media3-preview](poc/media3-preview) | CompositionPlayer 在原画或请求增强时的首帧、错误和播放终态 | 普通测试片，Activity 为 `research.vsr.media3/.PreviewProbe`，支持 `original` 和 `upscale` |
| [media3-recovery](poc/media3-recovery) | 播放中切换增强失败后，能否回到保存的位置并继续播放 | 编号测试片，主机以 `poc/media3-recovery/collect.py` 采集 `control` 或 `attempt` |

**生成 30 秒测试输入。** 在新 checkout 中用 FFmpeg、ffprobe 和 Python/Pillow 生成测试图。视频是 960×540、30 fps 的 900 帧 BT.709 图案，音轨取 29.9 秒，确保写入最后一帧时仍能保留全部 AAC 包。`framecode.py` 会核对视频时间戳和 AAC 包，并写出输入、输出摘要。下面生成的视频用于新实验。重放历史实验时，使用各项目 `build-receipt.json` 中记录的素材 SHA-256 核对原始输入。

```sh
mkdir -p runs/fixtures
ffmpeg -nostdin -v error -n -f lavfi -i testsrc2=size=960x540:rate=30:duration=30 \
  -f lavfi -i sine=frequency=440:sample_rate=48000:duration=29.9 \
  -map 0:v -map 1:a -t 30 -vf setparams=color_primaries=bt709:color_trc=bt709:colorspace=bt709 \
  -c:v libx264 -pix_fmt yuv420p -x264-params colorprim=bt709:transfer=bt709:colormatrix=bt709 \
  -c:a aac -movflags +faststart+write_colr runs/fixtures/pattern.mp4
python3 scripts/framecode.py generate --input runs/fixtures/pattern.mp4 --out runs/fixtures/numbered.mp4
mkdir -p poc/android-app/src/main/assets poc/cadence-app/src/main/assets \
  poc/media3-preview/src/main/res/raw poc/media3-recovery/src/main/res/raw
cp runs/fixtures/pattern.mp4 poc/android-app/src/main/assets/fixture540.mp4
cp runs/fixtures/pattern.mp4 poc/media3-preview/src/main/res/raw/fixture.mp4
cp runs/fixtures/numbered.mp4 poc/cadence-app/src/main/assets/fixture-coded.mp4
cp runs/fixtures/numbered.mp4 poc/media3-recovery/src/main/res/raw/fixture.mp4
```

**构建与采集。** 下方的 `PROBE` 可取表中的任一项目名。APK 位于对应的 `build/outputs/apk/debug/`。框架探针可直接构建，其余四个项目先放好视频。将 `SERIAL` 设为研究设备的 ADB 序列号。以下用 Media3 自动恢复举例，每次采集用新输出目录。

```sh
PROBE=media3-recovery
../../gradlew -p "poc/$PROBE" -Pandroid.useAndroidX=true assembleDebug
adb -s "$SERIAL" install -r -t "poc/$PROBE"/build/outputs/apk/debug/*.apk
MODEL=$(adb -s "$SERIAL" shell getprop ro.product.model | tr -d '\r')
python3 poc/media3-recovery/collect.py --serial "$SERIAL" --model "$MODEL" --mode attempt --out runs/recovery-attempt
python3 poc/media3-recovery/verify_run.py runs/recovery-attempt --reader scripts/framecode.py
```

读取 `terminal.json` 的实际终态和位置，以及 `visual-acceptance.json` 中每项判定。恢复探针的 `ended` 要求播放器到达 `STATE_ENDED` 且位置恰为 30000 ms。播放节奏使用 `python3 scripts/run-cadence.py --help` 查看参数，以 `scripts/analyze-frame-timeline.py RUN --tp TRACE_PROCESSOR` 解析 Perfetto 记录。窗口呈现频率和录屏中识别到的帧号分别报告。

对于表中的三个直接启动的 Activity，每场生成新的 32 位小写十六进制 `runId`（如 `python3 -c 'import uuid; print(uuid.uuid4().hex)'`）。启动参数是 `adb -s "$SERIAL" shell am start -n "$ACTIVITY" --es runId "$RUN_ID"`，两个播放器另加 `--es mode original` 或 `--es mode upscale`。等待终态后，`run-natural-quality.py` 会先在设备侧把 `run-as` 可见的应用文件暂存到本次唯一的 `/data/local/tmp/vsr-readback-*`，再用 `adb pull` 读取，并比对远端 `stat` 字节数与本地文件大小；大 PNG 不再通过 `adb exec-out` 直接传 stdout。PNG 传输超时、部分输出或大小不一致都会写入 `<runId>.readback.json`，状态为 `INCONCLUSIVE`，不能进入画质评分或继续伪造 A/B/A′；终态 JSON 的同类异常也会以 `INCONCLUSIVE` 停止本场。Media3 预览的后缀为 `.terminal.json`。历史原生 Surface 配对驱动 `scripts/run-surface-observation.py` 还会核验历史 APK 摘要，并从 `poc/android-app/surface-probe-beta09-debug.apk` 安装应用。使用新生成的素材时，按上面的 Activity 入口运行并保留本次构建的摘要。
