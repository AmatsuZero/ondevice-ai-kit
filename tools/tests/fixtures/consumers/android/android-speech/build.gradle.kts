plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "io.ondeviceai.speechconsumer"
    compileSdk = 36

    defaultConfig { minSdk = 26 }

    flavorDimensions += "backend"
    productFlavors {
        create("contract") { dimension = "backend" }
        create("systemTts") { dimension = "backend" }
        create("systemAsr") { dimension = "backend" }
        if (providers.gradleProperty("enableSherpaAsr").orNull == "true") {
            create("sherpaAsr") { dimension = "backend" }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val sdkVersion = providers.gradleProperty("odaiSdkVersion").get()

dependencies {
    add("contractImplementation", "io.ondeviceai:speech:$sdkVersion")
    add("systemTtsImplementation", "io.ondeviceai:speech:$sdkVersion")
    add("systemTtsImplementation", "io.ondeviceai:backend-system-tts:$sdkVersion")
    add("systemTtsImplementation", "org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    add("systemAsrImplementation", "io.ondeviceai:speech:$sdkVersion")
    add("systemAsrImplementation", "io.ondeviceai:backend-system-asr:$sdkVersion")
    add("systemAsrImplementation", "org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    if (providers.gradleProperty("enableSherpaAsr").orNull == "true") {
        add("sherpaAsrImplementation", "io.ondeviceai:backend-sherpa-asr:$sdkVersion")
        add("sherpaAsrImplementation", "org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    }
}
