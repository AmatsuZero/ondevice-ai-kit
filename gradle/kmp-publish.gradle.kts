import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication

apply(plugin = "maven-publish")

group = "io.ondeviceai"
version = providers.gradleProperty("odaiKmpVersion").orElse("0.2.0-SNAPSHOT").get()

extensions.configure<PublishingExtension>("publishing") {
    publications.withType(MavenPublication::class.java).configureEach {
        pom {
            name.set(project.name)
            description.set("OnDevice AI Kit Kotlin Multiplatform SDK module (${project.name})")
            licenses {
                license {
                    name.set("Internal Use License")
                    url.set("https://github.com/AmatsuZero/ondevice-ai-kit/blob/main/LICENSE")
                }
            }
        }
    }

    val repoUrl = providers.gradleProperty("odaiPublishRepoUrl")
        .orElse(providers.environmentVariable("ODAI_PUBLISH_REPO_URL"))
        .orNull
    if (!repoUrl.isNullOrBlank()) {
        repositories {
            maven {
                name = "odaiRemote"
                url = uri(repoUrl)
                val repoUser = providers.gradleProperty("odaiPublishRepoUser")
                    .orElse(providers.environmentVariable("ODAI_PUBLISH_REPO_USER"))
                    .orNull
                val repoPassword = providers.gradleProperty("odaiPublishRepoPassword")
                    .orElse(providers.environmentVariable("ODAI_PUBLISH_REPO_PASSWORD"))
                    .orNull
                if (!repoUser.isNullOrBlank() && !repoPassword.isNullOrBlank()) {
                    credentials {
                        username = repoUser
                        password = repoPassword
                    }
                }
            }
        }
    }
}
