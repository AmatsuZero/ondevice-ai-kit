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
        namespace = "io.ondeviceai.kmp.identity"
        compileSdk = 36
        minSdk = 26
        withHostTest {}
    }

    if (providers.gradleProperty("odaiDocsAndroidOnly").orNull?.toBoolean() != true) {
        iosArm64 {
            compilations.getByName("main") {
                cinterops.create("odaiIdentityCBridge") {
                    definitionFile.set(file("src/nativeInterop/cinterop/odai_identity_cbridge.def"))
                    includeDirs(rootProject.file("native/apple-cbridge/identity/include"))
                    val archiveDir = rootProject.file("native/apple-cbridge/build/iphoneos")
                    extraOpts("-libraryPath", archiveDir.absolutePath)
                    tasks.named(interopProcessingTaskName) {
                        inputs.file(archiveDir.resolve("libODAIKitIdentityCBridge.a"))
                    }
                }
            }
        }

        iosSimulatorArm64 {
            compilations.getByName("main") {
                cinterops.create("odaiIdentityCBridge") {
                    definitionFile.set(file("src/nativeInterop/cinterop/odai_identity_cbridge.def"))
                    includeDirs(rootProject.file("native/apple-cbridge/identity/include"))
                    val archiveDir = rootProject.file("native/apple-cbridge/build/iphonesimulator")
                    extraOpts("-libraryPath", archiveDir.absolutePath)
                    tasks.named(interopProcessingTaskName) {
                        inputs.file(archiveDir.resolve("libODAIKitIdentityCBridge.a"))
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
            api(project(":android:identity"))
        }
    }
}
