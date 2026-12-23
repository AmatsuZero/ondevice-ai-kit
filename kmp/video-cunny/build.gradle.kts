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
        namespace = "io.ondeviceai.kmp.video.cunny"
        compileSdk = 36
        minSdk = 26
        withHostTest {}
    }

    if (providers.gradleProperty("odaiDocsAndroidOnly").orNull?.toBoolean() != true) {
        iosArm64 {
            compilations.getByName("main") {
                cinterops.create("odaiVideoCuNNyCBridge") {
                    definitionFile.set(file("src/nativeInterop/cinterop/odai_video_cunny_cbridge.def"))
                    includeDirs(rootProject.file("native/apple-cbridge/video-cunny/include"))
                    val archiveDir = rootProject.file("native/apple-cbridge/build/iphoneos")
                    extraOpts("-libraryPath", archiveDir.absolutePath)
                    tasks.named(interopProcessingTaskName) {
                        inputs.file(archiveDir.resolve("libODAIKitVideoCuNNyCBridge.a"))
                    }
                }
            }
        }

        iosSimulatorArm64 {
            compilations.getByName("main") {
                cinterops.create("odaiVideoCuNNyCBridge") {
                    definitionFile.set(file("src/nativeInterop/cinterop/odai_video_cunny_cbridge.def"))
                    includeDirs(rootProject.file("native/apple-cbridge/video-cunny/include"))
                    val archiveDir = rootProject.file("native/apple-cbridge/build/iphonesimulator")
                    extraOpts("-libraryPath", archiveDir.absolutePath)
                    tasks.named(interopProcessingTaskName) {
                        inputs.file(archiveDir.resolve("libODAIKitVideoCuNNyCBridge.a"))
                    }
                }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":kmp:kmp-video"))
            api(project(":kmp:kmp-realtime-sr"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
        }
    }
}
