plugins {
    id("org.jetbrains.kotlin.multiplatform") version "2.4.0"
    id("com.android.kotlin.multiplatform.library") version "9.1.0"
}

val odaiKmpVersion = providers.gradleProperty("odaiSdkVersion")
    .orElse(providers.environmentVariable("ODAI_SDK_VERSION"))
    .orElse(providers.gradleProperty("odaiKmpVersion"))
    .orElse("0.4.0-SNAPSHOT")
    .get()

kotlin {
    android {
        namespace = "io.ondeviceai.consumer.kmp"
        compileSdk = 36
        minSdk = 26
        withHostTest {}
    }

    iosArm64 {
        binaries.framework {
            baseName = "ConsumerShared"
            isStatic = true
        }
    }
    iosSimulatorArm64 {
        binaries.framework {
            baseName = "ConsumerShared"
            isStatic = true
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation("io.ondeviceai:kmp-core:$odaiKmpVersion")
            implementation("io.ondeviceai:kmp-video:$odaiKmpVersion")
            implementation("io.ondeviceai:kmp-video-litert:$odaiKmpVersion")
            implementation("io.ondeviceai:kmp-video-cunny:$odaiKmpVersion")
            implementation("io.ondeviceai:kmp-realtime-sr:$odaiKmpVersion")
            implementation("io.ondeviceai:kmp-face:$odaiKmpVersion")
            implementation("io.ondeviceai:kmp-face-mlkit:$odaiKmpVersion")
            implementation("io.ondeviceai:kmp-speech:$odaiKmpVersion")
            implementation("io.ondeviceai:kmp-speech-system:$odaiKmpVersion")
            implementation("io.ondeviceai:kmp-voice-effects:$odaiKmpVersion")
            implementation("io.ondeviceai:kmp-multimodal:$odaiKmpVersion")
            implementation("io.ondeviceai:kmp-identity:$odaiKmpVersion")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
        }
    }
}
