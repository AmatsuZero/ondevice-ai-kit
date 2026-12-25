import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.jvm.tasks.Jar
import org.gradle.api.tasks.bundling.Zip
import org.gradle.plugins.signing.SigningExtension

// 同一份源码服务两套发布目标：
// - 内网默认坐标 io.ondeviceai，发布到内网 Nexus；
// - 公开侧用 ODAI_GROUP_ID 覆盖为已在 Maven Central 验证过的 namespace（如 io.github.amatsuzero）。
// 仓库地址、凭据、签名密钥全部来自环境，缺省时不配置对应能力，公开构建不会去寻找内网地址。
val publishGroupId = providers.gradleProperty("odaiGroupId")
    .orElse(providers.environmentVariable("ODAI_GROUP_ID"))
    .orElse("io.ondeviceai")

val unifiedVersion = providers.gradleProperty("odaiSdkVersion")
    .orElse(providers.environmentVariable("ODAI_SDK_VERSION"))
    .orNull

afterEvaluate {
    // 不修改 project.group：Kotlin/Native commonizer 会把 group 编进任务输出路径，
    // 在 KGP 配置后再改会导致声明路径与实际生成目录不一致。公开坐标只设在 publication 上。
    if (!unifiedVersion.isNullOrBlank()) {
        version = unifiedVersion
    }

    val resolvedVersion = version.toString()
    val isSnapshot = resolvedVersion.endsWith("-SNAPSHOT")

    val releaseUrl = providers.gradleProperty("odaiPublishRepoUrl")
        .orElse(providers.environmentVariable("ODAI_PUBLISH_REPO_URL"))
        .orElse(providers.gradleProperty("odaiNexusReleaseUrl"))
        .orElse(providers.environmentVariable("ODAI_NEXUS_RELEASE_URL"))
        .orNull

    val snapshotUrl = providers.gradleProperty("odaiPublishSnapshotRepoUrl")
        .orElse(providers.environmentVariable("ODAI_PUBLISH_SNAPSHOT_REPO_URL"))
        .orElse(providers.gradleProperty("odaiNexusSnapshotUrl"))
        .orElse(providers.environmentVariable("ODAI_NEXUS_SNAPSHOT_URL"))
        .orNull

    val targetUrl = if (isSnapshot) snapshotUrl else releaseUrl
    require(targetUrl == null || !targetUrl.lowercase().contains("-group")) {
        "Refusing to configure Nexus publish target against a read-only group repository: $targetUrl"
    }

    val nexusUser = providers.gradleProperty("odaiNexusUser")
        .orElse(providers.environmentVariable("ODAI_NEXUS_USER"))
        .orElse(providers.environmentVariable("NEXUS_USERNAME"))
        .orElse(providers.environmentVariable("NEXUS_PUBLISHER_USER"))
        .orElse(providers.gradleProperty("odaiPublishRepoUser"))
        .orElse(providers.environmentVariable("ODAI_PUBLISH_REPO_USER"))
        .orNull

    val nexusPassword = providers.gradleProperty("odaiNexusPassword")
        .orElse(providers.environmentVariable("ODAI_NEXUS_PASSWORD"))
        .orElse(providers.environmentVariable("NEXUS_PASSWORD"))
        .orElse(providers.environmentVariable("NEXUS_PUBLISHER_PASSWORD"))
        .orElse(providers.gradleProperty("odaiPublishRepoPassword"))
        .orElse(providers.environmentVariable("ODAI_PUBLISH_REPO_PASSWORD"))
        .orNull

    val stagingDir = providers.gradleProperty("odaiStagingDir")
        .orElse(providers.environmentVariable("ODAI_STAGING_DIR"))
        .orElse(providers.gradleProperty("odaiNexusStagingDir"))
        .orElse(providers.environmentVariable("ODAI_NEXUS_STAGING_DIR"))
        .orNull

    // Maven Central 要求每个非 pom 坐标都带 javadoc jar；KMP 模块用 Dokka 产物填充，
    // 其余模块用占位 README（Central 明确允许占位 jar）。
    val hasDokka = plugins.hasPlugin("org.jetbrains.dokka")

    extensions.configure<PublishingExtension>("publishing") {
        publications.withType(MavenPublication::class.java).configureEach {
            groupId = publishGroupId.get()
            if (!unifiedVersion.isNullOrBlank()) {
                this.version = unifiedVersion
            }
            // 每个 publication 独立输出目录与文件名，避免多个 sign 任务写同一 .asc 文件，
            // 触发 Gradle 9 的任务隐式依赖校验失败。
            val publicationName = name
            val noticesTaskName = "odaiNoticesArchive${publicationName.replaceFirstChar { it.uppercaseChar() }}"
            val noticesZip = tasks.findByName(noticesTaskName) ?: tasks.register(noticesTaskName, Zip::class.java) {
                group = "publishing"
                description = "Assembles the license and third-party notice bundle for $publicationName."
                archiveBaseName.set("${project.name}-$publicationName")
                archiveClassifier.set("notices")
                archiveExtension.set("zip")
                destinationDirectory.set(layout.buildDirectory.dir("odai-notices/$publicationName"))
                isReproducibleFileOrder = true
                isPreserveFileTimestamps = false
                from(rootProject.file("LICENSE"))
                from(rootProject.file("THIRD_PARTY_NOTICES.md"))
                from(rootProject.file("native/apple-cbridge/realtime-sr/notices")) {
                    into("apple-cbridge/realtime-sr/notices")
                }
                from(rootProject.file("kmp/realtime-sr/src/androidMain/assets/odai-sr")) {
                    into("android-odai-sr")
                }
            }
            artifact(noticesZip)
            val javadocTaskName = "odaiJavadocJar${publicationName.replaceFirstChar { it.uppercaseChar() }}"
            val javadocJar = tasks.findByName(javadocTaskName) ?: tasks.register(javadocTaskName, Jar::class.java) {
                group = "publishing"
                description = "Assembles the javadoc jar required by Maven Central for $publicationName."
                archiveBaseName.set("${project.name}-$publicationName")
                archiveClassifier.set("javadoc")
                destinationDirectory.set(layout.buildDirectory.dir("odai-javadoc/$publicationName"))
                if (hasDokka) {
                    dependsOn("dokkaGeneratePublicationHtml")
                    from(layout.buildDirectory.dir("dokka/html"))
                } else {
                    from(rootProject.file("gradle/javadoc-placeholder"))
                }
            }
            artifact(javadocJar)
            pom {
                properties = mapOf(
                    "odai.notices.classifier" to "notices",
                    "odai.notices.extension" to "zip",
                )
                if (!name.isPresent) name.set(project.name)
                if (!description.isPresent) {
                    description.set("OnDevice AI Kit SDK module (${project.name})")
                }
                url.set("https://github.com/AmatsuZero/ondevice-ai-kit")
                developers {
                    developer {
                        name.set("OnDevice AI Kit contributors")
                        url.set("https://github.com/AmatsuZero/ondevice-ai-kit")
                    }
                }
                scm {
                    connection.set("scm:git:git://github.com/AmatsuZero/ondevice-ai-kit.git")
                    developerConnection.set("scm:git:ssh://git@github.com/AmatsuZero/ondevice-ai-kit.git")
                    url.set("https://github.com/AmatsuZero/ondevice-ai-kit")
                }
                licenses {
                    license {
                        name.set("The Apache License, Version 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                    }
                    if (project.name in setOf("kmp-realtime-sr", "kmp-video-cunny")) {
                        license {
                            name.set("GNU Lesser General Public License v3.0 or later (CuNNy shaders)")
                            url.set("https://www.gnu.org/licenses/lgpl-3.0.txt")
                            comments.set("Applies to embedded/consumed CuNNy 1x8 BOX shaders (Copyright 2024 funnyplanter); see THIRD_PARTY_NOTICES.md.")
                        }
                    }
                }
            }
        }

        repositories {
            if (!targetUrl.isNullOrBlank() && findByName("ugreenNexus") == null) {
                maven {
                    name = "ugreenNexus"
                    url = uri(targetUrl)
                    if (!nexusUser.isNullOrBlank() && !nexusPassword.isNullOrBlank()) {
                        credentials {
                            username = nexusUser
                            password = nexusPassword
                        }
                    }
                }
            }

            if (!stagingDir.isNullOrBlank() && findByName("odaiStaging") == null) {
                maven {
                    name = "odaiStaging"
                    url = uri(file(stagingDir))
                }
            }
        }
    }

    // GPG 签名只在提供内存密钥时启用；内网构建或普通本地构建不要求密钥。
    val signingKey = providers.gradleProperty("odaiSigningKey")
        .orElse(providers.environmentVariable("ODAI_SIGNING_KEY"))
        .orNull
    val signingKeyId = providers.gradleProperty("odaiSigningKeyId")
        .orElse(providers.environmentVariable("ODAI_SIGNING_KEY_ID"))
        .orNull
    val signingPassword = providers.gradleProperty("odaiSigningPassword")
        .orElse(providers.environmentVariable("ODAI_SIGNING_PASSWORD"))
        .orNull

    if (!signingKey.isNullOrBlank()) {
        apply(plugin = "signing")
        extensions.configure<SigningExtension>("signing") {
            if (!signingKeyId.isNullOrBlank()) {
                useInMemoryPgpKeys(signingKeyId, signingKey, signingPassword)
            } else {
                useInMemoryPgpKeys(signingKey, signingPassword)
            }
            sign(extensions.getByType<PublishingExtension>().publications)
        }
    }
}
