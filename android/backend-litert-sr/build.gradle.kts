plugins { alias(libs.plugins.android.library); id("maven-publish") }
android {
    publishing { singleVariant("release") { withSourcesJar() } }
    namespace = "io.ondeviceai.litertsr"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies {
    api(project(":android:video"))
    implementation("com.google.ai.edge.litert:litert:1.4.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.4.0")
}

group = "io.ondeviceai"
version = providers.gradleProperty("videoSdkVersion").orElse("0.1.0-SNAPSHOT").get()
afterEvaluate {
    publishing { publications { create<MavenPublication>("release") { from(components["release"]); artifactId = project.name } } }
}
