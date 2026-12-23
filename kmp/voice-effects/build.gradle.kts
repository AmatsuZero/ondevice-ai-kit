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
        namespace = "io.ondeviceai.kmp.voiceeffects"
        compileSdk = 36
        minSdk = 26
        withHostTest {}
    }

    if (providers.gradleProperty("odaiDocsAndroidOnly").orNull?.toBoolean() != true) {
        iosArm64 {
            compilations.getByName("main") {
                cinterops.create("odaiVoiceEffectsCBridge") {
                    definitionFile.set(file("src/nativeInterop/cinterop/odai_voice_effects_cbridge.def"))
                    includeDirs(rootProject.file("native/apple-cbridge/voice-effects/include"))
                    val archiveDir = rootProject.file("native/apple-cbridge/build/iphoneos")
                    extraOpts("-libraryPath", archiveDir.absolutePath)
                    tasks.named(interopProcessingTaskName) {
                        inputs.file(archiveDir.resolve("libODAIKitVoiceEffectsCBridge.a"))
                    }
                }
            }
        }

        iosSimulatorArm64 {
            compilations.getByName("main") {
                cinterops.create("odaiVoiceEffectsCBridge") {
                    definitionFile.set(file("src/nativeInterop/cinterop/odai_voice_effects_cbridge.def"))
                    includeDirs(rootProject.file("native/apple-cbridge/voice-effects/include"))
                    val archiveDir = rootProject.file("native/apple-cbridge/build/iphonesimulator")
                    extraOpts("-libraryPath", archiveDir.absolutePath)
                    tasks.named(interopProcessingTaskName) {
                        inputs.file(archiveDir.resolve("libODAIKitVoiceEffectsCBridge.a"))
                    }
                }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":kmp:kmp-core"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
        }
        androidMain.dependencies {
            api(project(":android:voice-effects"))
        }
    }
}
