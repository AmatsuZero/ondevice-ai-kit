plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
}

val skikoUpstreamVersion = "0.144.6"
val skikoPatchedVersion = providers.gradleProperty("odaiSkikoPatchedVersion")
    .orElse(providers.environmentVariable("ODAI_SKIKO_PATCHED_VERSION"))
    .orElse("0.144.6-ondevice-f02.6")
    .get()
val skikoRepo = providers.gradleProperty("odaiSkikoMavenRepo")
    .orElse(providers.environmentVariable("ODAI_SKIKO_MAVEN_REPO"))
    .orNull
val skikoModules = listOf("skiko", "skiko-iosarm64", "skiko-iossimulatorarm64")

if (!skikoRepo.isNullOrBlank()) {
    configurations.configureEach {
        if (name.startsWith("iosArm64") || name.startsWith("iosSimulatorArm64")) {
            resolutionStrategy.dependencySubstitution {
                skikoModules.forEach { moduleName ->
                    substitute(module("org.jetbrains.skiko:$moduleName:$skikoUpstreamVersion"))
                        .using(module("org.jetbrains.skiko:$moduleName:$skikoPatchedVersion"))
                }
            }
        }
    }
}

val mlxPlugin = rootProject.findProject(":kmp:kmp-multimodal-mlx")

kotlin {
    androidLibrary {
        namespace = "io.ondeviceai.demo.shared"
        compileSdk = 36
        minSdk = 26
        withHostTest {}
    }
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "ODAIKitDemo"
            isStatic = true
            export(project(":kmp:kmp-core"))
            export(project(":kmp:kmp-video"))
            export(project(":kmp:kmp-video-cunny"))
            export(project(":kmp:kmp-realtime-sr"))
            export(project(":kmp:kmp-face"))
            export(project(":kmp:kmp-speech"))
            export(project(":kmp:kmp-voice-effects"))
            export(project(":kmp:kmp-multimodal"))
            mlxPlugin?.let { export(it) }
            export(project(":kmp:kmp-identity"))
        }
    }
    sourceSets {
        mlxPlugin?.let { dependency -> iosMain.dependencies { api(dependency) } }
        commonMain.dependencies {
            api(project(":kmp:kmp-core"))
            api(project(":kmp:kmp-video"))
            api(project(":kmp:kmp-video-cunny"))
            api(project(":kmp:kmp-video-litert"))
            api(project(":kmp:kmp-realtime-sr"))
            api(project(":kmp:kmp-face"))
            api(project(":kmp:kmp-face-mlkit"))
            api(project(":kmp:kmp-speech"))
            api(project(":kmp:kmp-speech-system"))
            api(project(":kmp:kmp-voice-effects"))
            api(project(":kmp:kmp-multimodal"))
            api(project(":kmp:kmp-identity"))
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
        }
    }
}
