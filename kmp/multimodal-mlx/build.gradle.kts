plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

apply(from = rootProject.file("gradle/kmp-publish.gradle.kts"))

kotlin {
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            api(project(":kmp:kmp-multimodal"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}
