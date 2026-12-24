plugins {
    id("org.jetbrains.kotlin.multiplatform") version "2.4.0"
    id("com.android.kotlin.multiplatform.library") version "9.1.0"
}

val odaiGroup = providers.gradleProperty("odaiGroupId")
    .orElse(providers.environmentVariable("ODAI_GROUP_ID"))
    .orElse("io.ondeviceai")
    .get()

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
            implementation("$odaiGroup:kmp-core:$odaiKmpVersion")
            implementation("$odaiGroup:kmp-video:$odaiKmpVersion")
            implementation("$odaiGroup:kmp-video-litert:$odaiKmpVersion")
            implementation("$odaiGroup:kmp-video-cunny:$odaiKmpVersion")
            implementation("$odaiGroup:kmp-realtime-sr:$odaiKmpVersion")
            implementation("$odaiGroup:kmp-face:$odaiKmpVersion")
            implementation("$odaiGroup:kmp-face-mlkit:$odaiKmpVersion")
            implementation("$odaiGroup:kmp-speech:$odaiKmpVersion")
            implementation("$odaiGroup:kmp-speech-system:$odaiKmpVersion")
            implementation("$odaiGroup:kmp-voice-effects:$odaiKmpVersion")
            implementation("$odaiGroup:kmp-multimodal:$odaiKmpVersion")
            implementation("$odaiGroup:kmp-identity:$odaiKmpVersion")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
        }
    }
}
