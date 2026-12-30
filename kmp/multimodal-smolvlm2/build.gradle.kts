/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

plugins {
    id("com.android.library")
}

val llamaSourceDir: String? = providers.gradleProperty("odaiSmolVlm2LlamaSourceDir").orNull
val vulkanEnabled: Boolean = providers.gradleProperty("odaiSmolVlm2Vulkan").orNull?.toBoolean() == true
val vulkanIncludeDir: String? = providers.gradleProperty("odaiSmolVlm2VulkanIncludeDir").orNull
val shadercSourceDir: String? = providers.gradleProperty("odaiSmolVlm2ShadercSourceDir").orNull

android {
    namespace = "io.ondeviceai.kmp.multimodal.smolvlm2"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    testBuildType = "release"
    if (vulkanEnabled) {
        sourceSets.getByName("main").assets.srcDir("src/vulkan/assets")
    }

    defaultConfig {
        minSdk = 28
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")

        ndk {
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                targets += "odai_smolvlm2"
                arguments += "-DANDROID_STL=c++_static"
                arguments += "-DODAI_SMOLVLM2_VULKAN=${if (vulkanEnabled) "ON" else "OFF"}"
                if (llamaSourceDir != null) {
                    arguments += "-DODAI_LLAMA_SOURCE_DIR=$llamaSourceDir"
                }
                if (vulkanIncludeDir != null) {
                    arguments += "-DVulkan_INCLUDE_DIR=$vulkanIncludeDir"
                }
                if (shadercSourceDir != null) {
                    arguments += "-DGGML_VULKAN_SHADERC_SOURCE_DIR=$shadercSourceDir"
                    arguments += "-DCMAKE_CXX_FLAGS=-isystem$shadercSourceDir/third_party/spirv-headers/include"
                }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    api(project(":kmp:kmp-multimodal"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.4.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.4.0")
}
