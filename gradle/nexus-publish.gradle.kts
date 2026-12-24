import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication

val unifiedVersion = providers.gradleProperty("odaiSdkVersion")
    .orElse(providers.environmentVariable("ODAI_SDK_VERSION"))
    .orNull

afterEvaluate {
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

    extensions.configure<PublishingExtension>("publishing") {
        publications.withType(MavenPublication::class.java).configureEach {
            if (!unifiedVersion.isNullOrBlank()) {
                this.version = unifiedVersion
            }
            pom {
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
}
