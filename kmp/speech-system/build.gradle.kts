plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
}

apply(from = rootProject.file("gradle/kmp-publish.gradle.kts"))

kotlin {
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    android {
        namespace = "io.ondeviceai.kmp.speech.system"
        compileSdk = 36
        minSdk = 26
        withHostTest {}
    }

    if (providers.gradleProperty("odaiDocsAndroidOnly").orNull?.toBoolean() != true) {
        iosArm64()
        iosSimulatorArm64()
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":kmp:kmp-speech"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
        }
        androidMain.dependencies {
            implementation(project(":android:backend-system-tts"))
            implementation(project(":android:backend-system-asr"))
        }
    }
}
