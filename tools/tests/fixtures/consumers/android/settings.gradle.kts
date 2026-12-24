pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        val odaiStagingDir = providers.gradleProperty("odaiStagingDir").orNull
            ?: error("Missing -PodaiStagingDir=<path> for isolated Android consumer verification")

        exclusiveContent {
            forRepository {
                maven { url = uri(file(odaiStagingDir)) }
            }
            filter {
                includeGroup("io.ondeviceai")
            }
        }

        providers.gradleProperty("sherpaMavenRepo").orNull?.let { localRepo ->
            maven {
                url = uri(localRepo)
                content { includeGroup("com.k2fsa.sherpa.onnx") }
            }
        }
        providers.gradleProperty("litertlmMavenRepo").orNull?.let { localRepo ->
            maven {
                url = uri(localRepo)
                content { includeGroup("com.google.ai.edge.litertlm") }
            }
        }

        google()
        mavenCentral()
    }
}

rootProject.name = "ondevice-ai-android-consumer-verification"

include(":android-native", ":android-identity-native", ":android-multimodal-native", ":android-speech")
if (providers.gradleProperty("verifyLiteRtLmConsumer").orNull == "true") {
    include(":android-litertlm-native")
}
