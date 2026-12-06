plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.android.application) apply false
}

if (providers.gradleProperty("videoSdkVersion").isPresent) {
    val kitPaths = setOf(
        ":android:sdk-core",
        ":android:video",
        ":android:backend-litert-sr",
        ":android:video-bridge",
    )
    subprojects {
        if (path in kitPaths) {
            plugins.withId("com.android.library") {
                this@subprojects.tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
                    compilerOptions {
                        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
                        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
                    }
                }
                this@subprojects.dependencies.add("api", "org.jetbrains.kotlin:kotlin-stdlib:2.2.10")
            }
        }
    }
}
