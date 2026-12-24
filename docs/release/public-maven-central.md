# GitHub 公开 Maven 发布指南

本仓库采用两条互不依赖的发布线：

- 内网 GitLab 继续使用 Nexus，地址和凭据由 GitLab 项目变量或本机未跟踪配置注入。
- GitHub 从公开 Git tag 对应的同一源码构建独立发布候选，目标为 Maven Central；不依赖内网仓库。

当前工作流 `public-release-candidate.yml` 只负责构建、校验并上传临时 CI Artifact，**不会自动上传 Maven Central，也不代表某个版本已经公开可用**。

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
implementation("io.ondeviceai:kmp-core:$odaiVersion")
```

`io.ondeviceai` namespace 必须先完成 Central 验证；未验证前不能假定该公共 groupId 可用。

## 发布前必须完成

1. 确认公开授权范围，尤其核对 CuNNy 相关模块的项目许可、LGPL 通知和历史内部使用表述是否一致。
2. 在 Sonatype Central Portal 验证 `io.ondeviceai` namespace，或明确采用另一个公共 groupId 并同步修改全部模块和示例。
3. 配置发布用的 GPG 私钥与口令，以及 Central Portal 凭据；全部保存在 GitHub Actions Secrets，不写入 Git。
4. 确认每个需上传的 JAR 都具有 Central 要求的 sources/javadoc，非 JAR 的 KMP 产物按 Central 规则处理；当前 POM 检查不替代这一项验收。
5. 确认发布版本为非 SNAPSHOT，并且同一版本未在 Central 存在。

## 生成公开候选

在 GitHub Actions 手动运行 **public-release-candidate**，输入正式版本号。工作流使用 macOS 和 JDK 21，执行：

```sh
ODAI_SDK_VERSION=0.4.0 \
ODAI_STAGING_DIR="$PWD/build/public-maven-staging" \
  bash scripts/publish-kmp-nexus.sh --version 0.4.0 --dry-run

python3 tools/central_pom_check.py build/public-maven-staging/0.4.0
```

现有 Dry-Run 会构建 Apple CBridge、运行 SDK 测试、生成全部基线 Maven 坐标、检查项目内依赖闭合与外部公共依赖，并用独立消费者验证 staging。POM 检查另外覆盖 Central 必需的项目 URL、许可证、开发者和 SCM 元数据。

## 实际上传前验收

Central 上传步骤尚未启用。启用前必须在候选目录中确认：

- 所有必需文件具有有效 `.asc` 签名；
- sources/javadoc 与校验和满足 Central 规则；
- namespace、版本和 groupId 与已验证的 Central 配置一致；
- 上传后在全新消费者工程中只使用 `google()`、`mavenCentral()` 和必要凭据以外的公共配置，验证 Android 与双 iOS 架构；
- Central 已同步可下载后，才能把 README 中的 `<public-release-version>` 替换为实际版本并宣布公开发布完成。

GitHub Packages 可作为需要 Token 的过渡渠道，JitPack 不作为这套 macOS/Xcode + KMP 多坐标发布流程的默认发布方式。
