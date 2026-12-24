# GitHub 公开 Maven 发布指南

本仓库采用同一份源码、两条互不依赖的发布线：

- 内网 GitLab 继续使用 Nexus，坐标保持 `io.ondeviceai`，地址和凭据由 GitLab 项目变量或本机未跟踪配置注入。
- GitHub 公开侧通过 `ODAI_GROUP_ID=io.github.amatsuzero` 切换 publication 坐标，目标为 Maven Central；不依赖内网仓库，也不做分支分叉。

`project.group` 固定为 `io.ondeviceai`，以保证 Kotlin/Native commonizer 任务缓存路径稳定；公开坐标只设在 Maven publication 的 `groupId` 上。

工作流 `public-release-candidate.yml` 默认只负责构建、签名、校验并上传临时 CI Artifact；勾选 `upload_to_central` 时会进一步把已校验的 bundle 上传到 Central Portal（默认 `USER_MANAGED`，仍需人工在 Portal 点 Publish），不代表某个版本已经公开可用。

## 公开消费方式

版本正式发布后，消费者只需公共仓库：

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
```

```kotlin
val odaiVersion = "<public-release-version>"
implementation("io.github.amatsuzero:kmp-core:$odaiVersion")
```

`io.github.amatsuzero` namespace 验证完成前，不能假定该公共 groupId 可用。

## 发布前必须完成（人工步骤）

1. 在 Sonatype Central Portal 注册并验证 `io.github.amatsuzero` namespace：Portal 会给出 Verification Key，需在 GitHub 上创建以该 key 命名的临时公开仓库，点 Verify 通过后删除该仓库。
2. 在 Central Portal 的 User Token 页面生成一对 username/password。
3. 上传 GPG 公钥到公钥服务器（`keyserver.ubuntu.com` / `keys.openpgp.org`）：`gpg --keyserver hkps://keyserver.ubuntu.com --send-keys <KEY_ID>`，或在 [keys.openpgp.org/upload](https://keys.openpgp.org/upload) 提交公钥文件并完成邮件验证。Central Portal 在部署校验时从公钥服务器拉取公钥，没有独立的公钥上传页面；私钥与口令只留在 GitHub Actions Secrets。
4. 将上述凭据写入 GitHub 仓库 Secrets（密钥全文与口令绝不写入 Git）：
   - `ODAI_GROUP_ID` = `io.github.amatsuzero`（工作流已默认注入，也可作为 Secret 覆盖）
   - `ODAI_SIGNING_KEY` = ASCII-armored GPG 私钥全文
   - `ODAI_SIGNING_PASSWORD` = 私钥口令
   - `ODAI_SIGNING_KEY_ID` = 可选，密钥 Key ID
   - `ODAI_CENTRAL_USERNAME` / `ODAI_CENTRAL_PASSWORD` = Central Portal User Token（bundle 上传用）
5. 确认公开授权范围，尤其核对 CuNNy 相关模块的项目许可、LGPL 通知和历史内部使用表述是否一致。
6. 确认发布版本为非 SNAPSHOT，并且同一版本未在 Central 存在。

## 生成公开候选

在 GitHub Actions 手动运行 **public-release-candidate**，输入正式版本号。工作流使用 macOS 和 JDK 21，`ODAI_GROUP_ID=io.github.amatsuzero`，并设置签名所需的 Secrets 环境变量，执行：

```sh
ODAI_GROUP_ID=io.github.amatsuzero \
ODAI_SDK_VERSION=0.5.0 \
ODAI_STAGING_DIR="$PWD/build/public-maven-staging" \
ODAI_SIGNING_KEY=... \
ODAI_SIGNING_PASSWORD=... \
  bash scripts/publish-kmp-nexus.sh --version 0.5.0 --dry-run

python3 tools/central_pom_check.py build/public-maven-staging/0.5.0
python3 tools/central_artifact_check.py build/public-maven-staging/0.5.0 --require-signature
```

Dry-Run 会构建 Apple CBridge、运行 SDK 测试、生成全部基线 Maven 坐标、检查 POM/module 依赖闭合与外部公共依赖，并用独立消费者验证 staging。随后工作流还会校验每个非 pom 坐标的主产物、`-sources.jar`、`-javadoc.jar`、`.md5`/`.sha1` 与 `.asc`，并用导入的 GPG 公钥逐个 `gpg --verify`。

本地单边验证示例（不替代全量 macOS 候选）：

```sh
export JAVA_HOME=<JDK 21>
export ODAI_GROUP_ID=io.github.amatsuzero
export ODAI_SDK_VERSION=0.5.0-central-preview
export ODAI_STAGING_DIR="$PWD/build/central-preview"
export ODAI_SIGNING_KEY="$(cat /path/to/signing-key.asc)"
export ODAI_SIGNING_PASSWORD="$(cat /path/to/passphrase.txt)"
python3 scripts/gradle-local.py :android:sdk-core:publishAllPublicationsToOdaiStagingRepository --no-daemon --console=plain
python3 scripts/gradle-local.py :kmp:kmp-core:publishAllPublicationsToOdaiStagingRepository --no-daemon --console=plain
make check-central-artifacts CENTRAL_STAGING_DIR="$ODAI_STAGING_DIR"
```

## 实际上传

`scripts/publish-central-bundle.py` 实现 Central Publisher API 的 bundle 上传链路：先复用 `tools/central_artifact_check.py --require-signature` 与 `tools/central_pom_check.py` 校验 staging，并守门 POM `groupId` 为 `io.github.amatsuzero`、版本与 staging 目录一致且非 SNAPSHOT；随后打包 zip（排除 `maven-metadata*` / `staging-manifest.json` / `.asc` 校验和等无关文件），用 `ODAI_CENTRAL_USERNAME` / `ODAI_CENTRAL_PASSWORD` 组成 Bearer token 调用 `POST /api/v1/publisher/upload`，再轮询 `POST /api/v1/publisher/status` 直到 `VALIDATED`（`USER_MANAGED`）或 `PUBLISHED`（`AUTOMATIC`）。deploymentId 会落盘到 `build/central-bundle/<version>-deployment.json`（不含凭据），网络中断后可用 `--deployment-id <uuid>` 只轮询、不重复上传。

```sh
python3 scripts/publish-central-bundle.py build/public-maven-staging/0.5.0 --dry-run
ODAI_CENTRAL_USERNAME=... ODAI_CENTRAL_PASSWORD=... \
  python3 scripts/publish-central-bundle.py build/public-maven-staging/0.5.0 --publishing-type USER_MANAGED
```

在 GitHub Actions 手动运行 **public-release-candidate** 时勾选 `upload_to_central`，会在 CI Artifact 保存后执行上述上传（默认 `USER_MANAGED`）。也可在 GitHub 仓库 Settings → Environments 为正式发布配置审批环境，避免仅凭写权限即可触发真实上传。

**截至 2026-12-24，尚未对真实 Central 执行过上传**；Central 已发布版本不可删除或修改，执行前必须确认版本号未被占用。

启用上传前必须在候选目录中确认：

- namespace、版本和 groupId 与已验证的 Central 配置一致；
- 所有必需文件具有有效 `.asc` 签名；
- sources/javadoc 与校验和满足 Central 规则；
- 上传后在全新消费者工程中只使用 `google()`、`mavenCentral()` 和已验证的公共依赖，验证 Android 与双 iOS 架构；
- Central 已同步可下载后，才能把 README 中的 `<public-release-version>` 替换为实际版本并宣布公开发布完成。

本机受 Xcode `swift-plugin-server` 沙箱限制，无法完成全量 24 模块 / 60 坐标的本地 Dry-Run；完整候选必须由公开 macOS 工作流验证。GitHub Packages 可作为需要 Token 的过渡渠道，JitPack 不作为这套 macOS/Xcode + KMP 多坐标发布流程的默认发布方式。
