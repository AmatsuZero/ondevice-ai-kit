plugins { alias(libs.plugins.android.application) }
android {
    namespace = "io.ondeviceai.example.multimodal"
    compileSdk = 36
    defaultConfig { applicationId = "io.ondeviceai.example.multimodal"; minSdk = 26; targetSdk = 36; versionCode = 1; versionName = "0.1.0" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
val sdkVersion = providers.gradleProperty("odaiSdkVersion").get()

dependencies {
    implementation("io.ondeviceai:sdk-core:$sdkVersion")
    implementation("io.ondeviceai:multimodal:$sdkVersion")
}
