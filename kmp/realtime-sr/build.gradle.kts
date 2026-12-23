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
        namespace = "io.ondeviceai.kmp.realtimesr"
        compileSdk = 36
        minSdk = 26
        androidResources {
            enable = true
        }
        withHostTest {}
    }

    if (providers.gradleProperty("odaiDocsAndroidOnly").orNull?.toBoolean() != true) {
        iosArm64 {
            compilations.getByName("main") {
                cinterops.create("odaiRealtimeSRCBridge") {
                    definitionFile.set(file("src/nativeInterop/cinterop/odai_realtime_sr_cbridge.def"))
                    includeDirs(rootProject.file("native/apple-cbridge/realtime-sr/include"))
                    val archiveDir = rootProject.file("native/apple-cbridge/build/iphoneos")
                    extraOpts("-libraryPath", archiveDir.absolutePath)
                    tasks.named(interopProcessingTaskName) {
                        inputs.file(archiveDir.resolve("libODAIKitRealtimeSRCBridge.a"))
                    }
                }
            }
        }

        iosSimulatorArm64 {
            compilations.getByName("main") {
                cinterops.create("odaiRealtimeSRCBridge") {
                    definitionFile.set(file("src/nativeInterop/cinterop/odai_realtime_sr_cbridge.def"))
                    includeDirs(rootProject.file("native/apple-cbridge/realtime-sr/include"))
                    val archiveDir = rootProject.file("native/apple-cbridge/build/iphonesimulator")
                    extraOpts("-libraryPath", archiveDir.absolutePath)
                    tasks.named(interopProcessingTaskName) {
                        inputs.file(archiveDir.resolve("libODAIKitRealtimeSRCBridge.a"))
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
    }
}

val vulkanSrOutDir = layout.buildDirectory.dir("generated/vulkan-sr")
val vulkanSrAssetsDir = layout.buildDirectory.dir("generated/vulkan-sr/assets")
val vulkanSrJniLibsDir = layout.buildDirectory.dir("generated/vulkan-sr/jniLibs")
val buildVulkanSrNative = tasks.register<Exec>("buildVulkanSrNative") {
    group = "build"
    description = "Compiles spatial_vulkan.comp and odai_vulkan_sr.cpp from source into build/generated/vulkan-sr."
    inputs.files(
        file("native/vulkan-sr/build.sh"),
        file("native/vulkan-sr/spatial_vulkan.comp"),
        file("native/vulkan-sr/odai_vulkan_sr.cpp"),
    )
    outputs.dir(vulkanSrOutDir)
    commandLine(
        "bash",
        file("native/vulkan-sr/build.sh").absolutePath,
        vulkanSrOutDir.get().asFile.absolutePath,
    )
}

extensions.configure<com.android.build.api.variant.KotlinMultiplatformAndroidComponentsExtension> {
    onVariants { variant ->
        variant.sources.assets?.addStaticSourceDirectory(vulkanSrAssetsDir.get().asFile.absolutePath)
        variant.sources.jniLibs?.addStaticSourceDirectory(vulkanSrJniLibsDir.get().asFile.absolutePath)
    }
}
tasks.matching {
    it.name.contains("Assets") || it.name.contains("JniLib")
}.configureEach {
    if (name != "buildVulkanSrNative") {
        dependsOn(buildVulkanSrNative)
    }
}
