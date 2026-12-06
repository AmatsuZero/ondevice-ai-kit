plugins { alias(libs.plugins.android.library); id("maven-publish") }
android {
    publishing { singleVariant("release") { withSourcesJar() } }
    namespace = "io.ondeviceai.video"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies {
    api(project(":android:sdk-core"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.4.0")
    testImplementation(project(":kmp-binding"))
}
group = "io.ondeviceai"
version = providers.gradleProperty("videoSdkVersion").orElse("0.1.0-SNAPSHOT").get()
afterEvaluate {
    publishing { publications { create<MavenPublication>("release") { from(components["release"]); artifactId = project.name } } }
}
