# 在 CMP Android Demo 复现华为依赖合包对照

测量宿主是主干提交 `a18d1366e95565382ca5dc56b493cae5df4a89a1` 的 `:demo:androidApp`。正式配置是 minSdk 26、targetSdk 36。实验只用外部 Gradle 初始化脚本添加依赖和导出依赖图；仅对显式选择 `cmpMinSdk=28` 的构建调整最低版本。没有启用华为播放逻辑，没有覆盖厂商 manifest 的最低版本，也不需要手机。

### 准备

从含本目录的研究分支根目录执行。需要 JDK 17、Android SDK / build-tools 36、项目指定的 NDK 27.0.12077973 和 CMake 3.22.1；设置 `JAVA_HOME`、`ANDROID_HOME`。测量使用 Gradle 9.4.1 / AGP 9.1.0，通过宿主原有缓存离线构建。新机器先准备宿主常规 Gradle 依赖和 OpenVoice 演示素材；宿主的素材准备脚本会校验固定版本。构建没有关闭默认开启的 LiteRT SR。

```sh
set -eu
CONFIG="$PWD/probes/android-huawei-avpipeline/cmp-package"
LAB=$(mktemp -d)
HOST="$LAB/host"
git worktree add --detach "$HOST" a18d1366e95565382ca5dc56b493cae5df4a89a1
mkdir -p "$LAB/maven" "$LAB/results"
while read -r digest file; do
  case "$file" in
    com/huawei/hms/*) base=https://developer.huawei.com/repo ;;
    androidx/activity/*) base=https://dl.google.com/dl/android/maven2 ;;
    *) exit 2 ;;
  esac
  mkdir -p "$LAB/maven/$(dirname "$file")"
  curl -fsSL "$base/$file" -o "$LAB/maven/$file"
done < "$CONFIG/maven-inputs.sha256"
(cd "$LAB/maven" && shasum -a 256 -c "$CONFIG/maven-inputs.sha256")
```

本地 Maven 目录保留华为的官方 POM，用于实际解析传递依赖。AndroidX Activity 的三个文件仅用于稳定离线解析；最初缺离线解析记录时，客户端在 compile classpath 阶段停止，不能据此判定华为不兼容。补入 Google Maven 的同版文件后，API 26 不带华为的原包与补入前的 APK 字节完全一致。

### 构建矩阵

每场使用空的应用模块输出目录、相同的 arm64 参数和签名。以下函数会把上一场的应用构建目录移到实验目录中保留，不改宿主源码。请在同一个 shell 中执行。

```sh
run_cmp() {
  min=$1; arm=$2; stem="$LAB/results/$min-$arm"
  test ! -e "$stem.log" || return 2
  if test -d "$HOST/demo/androidApp/build"; then
    mv "$HOST/demo/androidApp/build" "$stem.previous-build" || return 2
  fi
  "$HOST/gradlew" -p "$HOST" --offline --no-build-cache --no-configuration-cache --console=plain \
    -I "$CONFIG/measure.init.gradle" -Pandroid.injected.build.abi=arm64-v8a \
    "-PcmpVariant=$arm" "-PcmpMinSdk=$min" "-PcmpMaven=$LAB/maven" "-PcmpReport=$stem.json" \
    :demo:androidApp:writeHuaweiMeasurementGraph :demo:androidApp:assembleDebug >"$stem.log" 2>&1 || return 1
  cp "$HOST/demo/androidApp/build/intermediates/apk/debug/androidApp-debug.apk" "$stem.apk"
}
run_cmp 26 A1
for arm in B D; do
  if run_cmp 26 "$arm"; then echo '预期的最低版本冲突没有发生'; exit 2; fi
  grep -F 'uses-sdk:minSdkVersion 26 cannot be smaller than version 28' "$LAB/results/26-$arm.log"
done
for arm in A1 B C D A2; do run_cmp 28 "$arm"; done
cmp "$LAB/results/28-A1.apk" "$LAB/results/28-A2.apk"
```

A1 / A2 是未添加依赖的宿主。B 加 `avpipelinesdk` 和 `avpipeline-aidl`；C 在 B 上加 `avpipeline-fallback-base`；D 在 C 上再加 `avpipeline-fallback-cvfoundry`。未添加声音检测模块。`dynamic-api`、`dynamic-loader-fallback` 由官方 POM 按需传递引入。运行时与编译时的选择分别写入 `*.json` 和 `*.json.compile.json`。

用 `wc -c` 和 `shasum -a 256` 核对签名 APK。签名或本地工具环境不同，整包摘要可能变化；优先比较同批次同最低版本的 A1 / D / A2。用 SDK 的 `apkanalyzer manifest print` 查看最低版本、包查询和权限；用 `unzip -lv` 分辨 DEX 压缩方式，再打开 `assets/dynamic_modules/` 下的四个模块 APK 检查内部 ABI。这里测的是宿主 debug APK 的合包结果，不是 release、商店下载量或真机增强效果。
