plugins {
    // Keep standalone AGP's built-in Kotlin compiler aligned with SDK metadata.
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
}
