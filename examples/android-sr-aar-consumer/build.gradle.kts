plugins {
    id("com.android.application") version "9.1.0"
    id("org.jetbrains.kotlin.multiplatform") version "2.4.0" apply false
}

val kmpBindingAar = file("libs/kmp-binding.aar")
require(kmpBindingAar.isFile) {
    "Required AAR is missing: ${kmpBindingAar.path}"
}

val referencePlayerAar = file("libs/reference-player.aar")
require(referencePlayerAar.isFile) {
    "Required AAR is missing: ${referencePlayerAar.path}"
}

android {
    namespace = "io.ondeviceai.srconsumer"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.ondeviceai.srconsumer"
        minSdk = 26
        targetSdk = 36
        testInstrumentationRunner = "io.ondeviceai.srconsumer.BinaryPlaybackProbe"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(files(kmpBindingAar))
    implementation(files(referencePlayerAar))
}
