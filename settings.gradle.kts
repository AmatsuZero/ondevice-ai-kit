pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }

val skikoRepo = providers.gradleProperty("odaiSkikoMavenRepo")
    .orElse(providers.environmentVariable("ODAI_SKIKO_MAVEN_REPO"))
    .orNull
val skikoPatchedVersion = providers.gradleProperty("odaiSkikoPatchedVersion")
    .orElse(providers.environmentVariable("ODAI_SKIKO_PATCHED_VERSION"))
    .orElse("0.144.6-ondevice-f02.6")
    .get()

dependencyResolutionManagement { repositories {
    if (!skikoRepo.isNullOrBlank()) {
        exclusiveContent {
            forRepository {
                maven { url = uri(skikoRepo) }
            }
            filter {
                includeVersion("org.jetbrains.skiko", "skiko", skikoPatchedVersion)
                includeVersion("org.jetbrains.skiko", "skiko-iosarm64", skikoPatchedVersion)
                includeVersion("org.jetbrains.skiko", "skiko-iossimulatorarm64", skikoPatchedVersion)
            }
        }
    }
    providers.gradleProperty("sherpaMavenRepo").orNull?.let { localRepo ->
        maven { url = uri(localRepo); content { includeGroup("com.k2fsa.sherpa.onnx") } }
    }
    if (providers.gradleProperty("usePublishedSdk").orNull == "true") mavenLocal {
        content {
            includeGroup("io.ondeviceai")
            providers.gradleProperty("odaiGroupId").orElse(providers.environmentVariable("ODAI_GROUP_ID")).orNull?.let { includeGroup(it) }
        }
    }
    providers.gradleProperty("litertlmMavenRepo").orNull?.let { localRepo ->
        maven { url = uri(localRepo); content { includeGroup("com.google.ai.edge.litertlm") } }
    }
    providers.gradleProperty("opencvMavenRepo").orNull?.let { localRepo ->
        maven { url = uri(localRepo); content { includeGroup("org.opencv") } }
    }
    google(); mavenCentral()
} }
rootProject.name = "ondevice-ai-kit"
include(
    ":kmp:kmp-core",
    ":kmp:kmp-video",
    ":kmp:kmp-video-litert",
    ":kmp:kmp-video-cunny",
    ":kmp:kmp-realtime-sr",
    ":kmp:kmp-face",
    ":kmp:kmp-face-mlkit",
    ":kmp:kmp-speech",
    ":kmp:kmp-speech-system",
    ":kmp:kmp-voice-effects",
    ":kmp:kmp-multimodal",
    ":kmp:kmp-identity",
)
project(":kmp:kmp-core").projectDir = file("kmp/core")
project(":kmp:kmp-video").projectDir = file("kmp/video")
project(":kmp:kmp-video-litert").projectDir = file("kmp/video-litert")
project(":kmp:kmp-video-cunny").projectDir = file("kmp/video-cunny")
project(":kmp:kmp-realtime-sr").projectDir = file("kmp/realtime-sr")
project(":kmp:kmp-face").projectDir = file("kmp/face")
project(":kmp:kmp-face-mlkit").projectDir = file("kmp/face-mlkit")
project(":kmp:kmp-speech").projectDir = file("kmp/speech")
project(":kmp:kmp-speech-system").projectDir = file("kmp/speech-system")
project(":kmp:kmp-voice-effects").projectDir = file("kmp/voice-effects")
project(":kmp:kmp-multimodal").projectDir = file("kmp/multimodal")
project(":kmp:kmp-identity").projectDir = file("kmp/identity")
include(":android:sdk-core", ":android:identity")
include(":android:video", ":android:multimodal")
include(":android:voice-effects")
include(":android:model-store", ":android:face", ":android:backend-mlkit", ":android:speech", ":android:backend-system-tts", ":android:backend-system-asr")
include(":android:backend-litertlm")
include(":android:backend-litert-sr")
include(":android:backend-sherpa-asr")
include(":android:backend-opencv-identity")
project(":android").projectDir = file("native/android")
listOf(
    "sdk-core",
    "identity",
    "video",
    "multimodal",
    "voice-effects",
    "model-store",
    "face",
    "backend-mlkit",
    "speech",
    "backend-system-tts",
    "backend-system-asr",
    "backend-litertlm",
    "backend-litert-sr",
    "backend-sherpa-asr",
    "backend-opencv-identity",
).forEach { name ->
    project(":android:$name").projectDir = file("native/android/$name")
}

include(":demo:shared", ":demo:androidApp")
include(":probes:android-litertlm")
project(":probes").projectDir = file("research/probes")
project(":probes:android-litertlm").projectDir = file("research/probes/android-litertlm")

if (providers.gradleProperty("enableSrQualityProbe").orNull == "true") {
    include(":probes:android-sr-quality")
    project(":probes:android-sr-quality").projectDir = file("research/probes/android-sr-quality")
}

// Optional heavy native backend KMP plugins (opt-in so default 24-module baseline stays lean).
if (providers.gradleProperty("enableSherpaPlugin").orNull == "true" ||
    providers.gradleProperty("sherpaMavenRepo").orNull != null
) {
    include(":kmp:kmp-speech-sherpa")
    project(":kmp:kmp-speech-sherpa").projectDir = file("kmp/speech-sherpa")
}
if (providers.gradleProperty("enableLiteRtLmPlugin").orNull == "true" ||
    providers.gradleProperty("litertlmMavenRepo").orNull != null
) {
    include(":kmp:kmp-multimodal-litertlm")
    project(":kmp:kmp-multimodal-litertlm").projectDir = file("kmp/multimodal-litertlm")
}
if (providers.gradleProperty("enableAndroidSmolVlm2Plugin").orNull == "true") {
    include(":kmp:kmp-multimodal-smolvlm2")
    project(":kmp:kmp-multimodal-smolvlm2").projectDir = file("kmp/multimodal-smolvlm2")
}
if (providers.gradleProperty("enableMlxPlugin").orNull == "true") {
    include(":kmp:kmp-multimodal-mlx")
    project(":kmp:kmp-multimodal-mlx").projectDir = file("kmp/multimodal-mlx")
}
if (providers.gradleProperty("enableOpenCvIdentity").orNull == "true" ||
    providers.gradleProperty("enableOpenCvIdentityPlugin").orNull == "true" ||
    providers.gradleProperty("opencvMavenRepo").orNull != null
) {
    include(":kmp:kmp-identity-opencv")
    project(":kmp:kmp-identity-opencv").projectDir = file("kmp/identity-opencv")
}
