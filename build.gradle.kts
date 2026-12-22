plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.dokka)
    alias(libs.plugins.spotless)
}

val kmpSdkProjects = listOf(
    ":kmp:kmp-core",
    ":kmp:kmp-video",
    ":kmp:kmp-video-cunny",
    ":kmp:kmp-video-litert",
    ":kmp:kmp-realtime-sr",
    ":kmp:kmp-face",
    ":kmp:kmp-face-mlkit",
    ":kmp:kmp-speech",
    ":kmp:kmp-speech-system",
    ":kmp:kmp-voice-effects",
    ":kmp:kmp-multimodal",
    ":kmp:kmp-identity",
)

subprojects {
    plugins.withId("maven-publish") {
        apply(from = rootProject.file("gradle/nexus-publish.gradle.kts"))
    }
    if (path in kmpSdkProjects) {
        apply(plugin = "org.jetbrains.dokka")
    }
}

dependencies {
    kmpSdkProjects.forEach { dokka(project(it)) }
}

dokka {
    moduleName.set("OnDevice AI Kit KMP SDK")
}

spotless {
    kotlin {
        target(
            "kmp/*/src/**/*.kt",
            "android/*/src/**/*.kt",
        )
        targetExclude("**/build/**")
        licenseHeaderFile(rootProject.file("config/copyright/kotlin.header"), "(package |@file:)")
    }
}
