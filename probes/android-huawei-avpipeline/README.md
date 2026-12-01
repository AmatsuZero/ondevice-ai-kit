# 华为 AV Pipeline：官方 Java 播放样例的包体对照

此目录仅提供研究用的构建配置。不改变 SDK 或 Demo，也不分发华为 AAR、模块 APK 或模型。播放源码与资源取自 [HMS Core 官方样例的固定提交](https://github.com/HMS-Core/hms-av-pipeline-demo/tree/ae4602ba9f5848bb94970cfa4f1fd9084fe34e2d/java)，[上游样例许可证](UPSTREAM-LICENSE.txt)。样例未在匹配的华为真机运行。

当前 CMP Demo 宿主的最低系统版本、合包和体积另见[真实宿主构建对照](cmp-package/README.md)。

### 构建完整对照包

从仓库根目录执行。环境为 macOS、Android SDK 36、Gradle wrapper 9.4.1、AGP 9.1.0；本次构建用 Studio 的 JBR 25.0.4.1。先设置 `JAVA_HOME` 和 `ANDROID_HOME`，准备可解析 AGP、AndroidX、Material 的 Gradle 缓存。Git 只检出固定提交中的样例源目录，七个 AAR 的摘要来自本次逐一核对的华为 Maven 原件。以下命令只写新建的临时目录。

```sh
set -eu
REPO=$(pwd)
PROBE="$REPO/probes/android-huawei-avpipeline"
WORK=$(mktemp -d)
REV=ae4602ba9f5848bb94970cfa4f1fd9084fe34e2d
git clone -q --no-checkout --filter=blob:none https://github.com/HMS-Core/hms-av-pipeline-demo.git "$WORK/upstream"
git -C "$WORK/upstream" sparse-checkout set --no-cone '/java/app/src/main/'
git -C "$WORK/upstream" checkout -q --detach "$REV"
test "$(git -C "$WORK/upstream" rev-parse HEAD)" = "$REV"
mkdir -p "$WORK/project/app/libs" "$WORK/aars"
cp -R "$WORK/upstream/java/app/src" "$WORK/project/app/"
cp -R "$PROBE/overlay/." "$WORK/project/"
M="$WORK/project/app/src/main/AndroidManifest.xml"
sed -e 's/package="com.huawei.hms.avpipeline.sample">/>/' -e '/android:extractNativeLibs="true"/d' "$M" > "$M.new"
mv "$M.new" "$M"
while read -r digest file; do
  stem=${file%.aar}; ver=${stem##*-}; artifact=${stem%-*}
  curl -fsSL "https://developer.huawei.com/repo/com/huawei/hms/$artifact/$ver/$file" -o "$WORK/aars/$file"
done < "$PROBE/inputs.sha256"
(cd "$WORK/aars" && shasum -a 256 -c "$PROBE/inputs.sha256")
cp "$WORK"/aars/*.aar "$WORK/project/app/libs/"
"$REPO/gradlew" -p "$WORK/project" --offline :app:clean :app:assembleDebug
```

输出是 `$WORK/project/app/build/outputs/apk/debug/app-debug.apk`。上游的 manifest 包名改由 Gradle namespace 声明，native 库提取设置改由 `useLegacyPackaging=true` 表达；源码和其余资源未改。上游 AGP 4.1.1 / compileSdk 30 改成上述构建环境；样例 minSdk/targetSdk 保持 28。不同 debug 证书和工具环境可能改变最终摘要。

### 复现各组

在同一临时工程、同一签名下，每次将 `app/libs` 换成下表各组准确列出的本地 AAR，再运行同一条 clean / assembleDebug。每次先将产物复制到工程之外，以便逐项比较。A 仍然含华为 Java 客户端和 AndroidX UI，不能视为无 SDK 的业务 App。

| 组 | 实际使用的 AAR（版本见 inputs.sha256） |
| --- | --- |
| A 客户端 | avpipelinesdk、avpipeline-aidl、dynamic-api |
| B 基础模块 | A + dynamic-loader-fallback、avpipeline-fallback-base |
| C 视频模块 | B + avpipeline-fallback-cvfoundry |
| D 完整样例 | C + avpipeline-fallback-sounddetect |
| E 仅宿主设 arm64 | 与 C 相同，仅在临时工程 app/build.gradle 末尾追加 `android { defaultConfig { ndk { abiFilters 'arm64-v8a' } } }` |
| C′ 重复 | 恢复原始 app/build.gradle，按 C 再做一次干净构建 |

用 `wc -c` 和 `shasum -a 256` 对比整包。解开宿主 APK 的 `assets/dynamic_modules/`，再列内部 APK 的 `lib/<abi>/*.so`；只查看外层 `lib/` 会遗漏两套架构。每个嵌套模块应与对应 AAR 中同路径文件逐字节相同。这里只量 debug APK 文件字节，不推断从商店下载或安装后的大小、模块实际加载、授权、画质或帧率。
