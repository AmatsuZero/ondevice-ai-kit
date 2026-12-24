plugins {alias(libs.plugins.android.application)}
android {
 namespace="io.ondeviceai.nativeconsumer";compileSdk=36
 defaultConfig {applicationId="io.ondeviceai.nativeconsumer";minSdk=26;targetSdk=36;versionCode=1;versionName="0.1.0"}
 compileOptions {sourceCompatibility=JavaVersion.VERSION_17;targetCompatibility=JavaVersion.VERSION_17}
}
val sdkVersion = providers.gradleProperty("odaiSdkVersion").get()

dependencies {
    implementation("io.ondeviceai:backend-mlkit:$sdkVersion")
 implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
