plugins { alias(libs.plugins.android.application);alias(libs.plugins.kotlin.compose) }
val enableGoogleSr = providers.gradleProperty("enableGoogleSr").orNull == "true"
val enableLiteRtLm = providers.gradleProperty("enableLiteRtLm").orNull == "true"
val enableSmolVlm2 = providers.gradleProperty("enableAndroidSmolVlm2Plugin").orNull == "true"
check(!(enableLiteRtLm && enableSmolVlm2)) {
    "enableLiteRtLm and enableAndroidSmolVlm2Plugin cannot be enabled at the same time"
}
val enableLiteRtSr = providers.gradleProperty("enableLiteRtSr").getOrElse("true") == "true"
val enableOpenCvIdentity = providers.gradleProperty("enableOpenCvIdentity").orNull == "true"
val enableSherpaAsr = providers.gradleProperty("enableSherpaAsr").orNull == "true"
if (enableSherpaAsr) {
 val sherpaOnnxAar = configurations.register("sherpaOnnxAar") {
  isCanBeConsumed = false
  isCanBeResolved = true
  isTransitive = false
 }
 dependencies.add(
  sherpaOnnxAar.name,
  "com.k2fsa.sherpa.onnx:sherpa-onnx:${libs.versions.sherpaOnnx.get()}@aar"
 )
 val prepareSherpaOnnxRuntime = tasks.register<Sync>("prepareSherpaOnnxRuntime") {
  inputs.files(sherpaOnnxAar)
  from({ zipTree(sherpaOnnxAar.get().singleFile) }) {
   include(
    "jni/arm64-v8a/libonnxruntime.so",
    "jni/armeabi-v7a/libonnxruntime.so",
    "jni/x86/libonnxruntime.so",
    "jni/x86_64/libonnxruntime.so",
   )
  }
  into(layout.buildDirectory.dir("generated/sherpa-onnx"))
 }
 tasks.configureEach {
  if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) {
   dependsOn(prepareSherpaOnnxRuntime)
  }
 }
}
val openVoiceDir = rootProject.file("demo/openvoice")
abstract class PrepareOpenVoiceAssets : Exec() {
 @get:OutputDirectory abstract val assetDirectory: DirectoryProperty
}
val prepareOpenVoice by tasks.registering(PrepareOpenVoiceAssets::class) {
 assetDirectory.set(layout.buildDirectory.dir("generated/openvoice/assets"))
 inputs.files(fileTree(openVoiceDir) { include("prepare.py", "assets/**") })
 outputs.dir(openVoiceDir.resolve("build/android"))
 commandLine("python3", openVoiceDir.resolve("prepare.py"), "android", assetDirectory.get().dir("OpenVoice").asFile)
}
androidComponents.onVariants { variant ->
 variant.sources.assets?.addGeneratedSourceDirectory(prepareOpenVoice, PrepareOpenVoiceAssets::assetDirectory)
}
tasks.configureEach {
 if (name == "preBuild" || name.startsWith("configureCMake") || name.startsWith("buildCMake")) dependsOn(prepareOpenVoice)
}
android {
 namespace="io.ondeviceai.demo";compileSdk=36
 ndkVersion = "27.0.12077973"
 externalNativeBuild { cmake {
  path = file("CMakeLists.txt"); version = "3.22.1"
 } }
 defaultConfig {applicationId=providers.gradleProperty("walkiePreviewApplicationId").orNull?.takeIf{it.isNotBlank()}?:"io.ondeviceai.demo";minSdk=if (enableSmolVlm2) 28 else 26;targetSdk=36;versionCode=1;versionName="0.1.0";testInstrumentationRunner=providers.gradleProperty("odaiTestRunner").orNull?:"io.ondeviceai.demo.TtsProbeInstrumentation";buildConfigField("String","ODAI_SDK_COMMIT","\""+(providers.gradleProperty("sdkCommit").orNull?:"working-tree")+"\"")
  if (enableSmolVlm2) {
   val cpuThreads = providers.gradleProperty("odaiDemoSmolVlm2CpuThreads").getOrElse("4").toIntOrNull() ?: error("odaiDemoSmolVlm2CpuThreads must be an integer")
   check(cpuThreads in 1..8) { "odaiDemoSmolVlm2CpuThreads must be in 1..8" }
   buildConfigField("int", "ODAI_DEMO_SMOLVLM2_CPU_THREADS", cpuThreads.toString())
  }
  externalNativeBuild { cmake {
   if (enableSherpaAsr) arguments += "-DSHERPA_ONNX_JNI_DIR=${layout.buildDirectory.dir("generated/sherpa-onnx/jni").get().asFile}"
  } }
 }
 buildFeatures {compose=true;buildConfig=true}
 sourceSets.getByName("main").kotlin.srcDir(if (enableSherpaAsr) "src/sherpaasr/kotlin" else "src/noSherpaasr/kotlin")
 if (enableSherpaAsr) {
  val assetsDirectory = providers.gradleProperty("sherpaAsrAssetsDir").orNull
      ?: error("enableSherpaAsr requires sherpaAsrAssetsDir; run tools/prepare_sherpa_asr.py on the build host")
  sourceSets.getByName("main").assets.srcDir(assetsDirectory)
  sourceSets.getByName("androidTest").kotlin.srcDir("src/sherpaasrAndroidTest/kotlin")
  providers.gradleProperty("sherpaAsrFixtureDir").orNull?.let {
   sourceSets.getByName("androidTest").assets.srcDir(it)
  }
 }
 compileOptions {sourceCompatibility=JavaVersion.VERSION_17;targetCompatibility=JavaVersion.VERSION_17}
 sourceSets.getByName("androidTest").kotlin.srcDir(
  if (enableGoogleSr) "src/googleSrAndroidTest/kotlin" else "src/noGoogleSrAndroidTest/kotlin"
 )
 sourceSets.getByName("test").kotlin.srcDirs("src/googleSrTest/kotlin", "src/googleSrCommon/kotlin")
 if (enableGoogleSr) {
  sourceSets.getByName("debug").manifest.srcFile("src/googleSrDebug/AndroidManifest.xml")
  sourceSets.getByName("androidTest").kotlin.srcDir("src/googleSrCommon/kotlin")
  buildTypes.getByName("debug") {
   applicationIdSuffix = ".google"
  }
 }
 sourceSets.getByName("main").kotlin.srcDir(if (enableOpenCvIdentity) "src/opencvidentity/kotlin" else "src/noOpencvidentity/kotlin")
 if (enableOpenCvIdentity) {
  sourceSets.getByName("main").assets.srcDir("src/opencvidentity/assets")
  sourceSets.getByName("test").kotlin.srcDir("src/opencvidentityTest/kotlin")
  sourceSets.getByName("androidTest").kotlin.srcDir("src/opencvidentityAndroidTest/kotlin")
 }
 sourceSets.getByName("main").kotlin.srcDir(if (enableLiteRtSr) "src/litertsr/kotlin" else "src/noLitertsr/kotlin")
 if (enableLiteRtSr) sourceSets.getByName("androidTest").kotlin.srcDir("src/litertsrAndroidTest/kotlin")
 sourceSets.getByName("main").kotlin.srcDir(
  if (enableSmolVlm2) "src/smolvlm2/kotlin"
  else if (enableLiteRtLm) "src/litertlm/kotlin"
  else "src/noLitertlm/kotlin"
 )
 if (enableLiteRtLm) {
  sourceSets.getByName("test").kotlin.srcDir("src/litertlmTest/kotlin")
  sourceSets.getByName("androidTest").kotlin.srcDir("src/litertlmAndroidTest/kotlin")
 }
}
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    if (name.contains("AndroidTest")) {
        compilerOptions.freeCompilerArgs.addAll(
            "-Xno-param-assertions",
            "-Xno-call-assertions",
            "-Xno-receiver-assertions",
        )
    }
}
dependencies {
 if (enableGoogleSr) androidTestImplementation("com.google.android.gms:play-services-media-effect-enhancement:16.0.0-beta09")
 if (enableSherpaAsr) implementation(project(":android:backend-sherpa-asr"))
 implementation(project(":android:identity"))
 if (enableOpenCvIdentity) implementation(project(":kmp:kmp-identity-opencv"))
 if (enableOpenCvIdentity) androidTestImplementation("org.opencv:opencv:4.12.0")
 implementation(project(":android:video"))
 implementation(project(":android:voice-effects"))
 if (enableLiteRtSr) implementation(project(":android:backend-litert-sr"))
 if (enableLiteRtLm) {
  implementation(project(":android:backend-litertlm"))
  testImplementation("org.json:json:20250517")
 }
 if (enableSmolVlm2) implementation(project(":kmp:kmp-multimodal-smolvlm2"))
 implementation("androidx.compose.foundation:foundation:1.9.3")
 implementation("androidx.compose.material3:material3:1.4.0")
 testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.4.0")
 testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
 implementation("androidx.camera:camera-camera2:1.5.1")
 implementation("androidx.camera:camera-lifecycle:1.5.1")
 implementation("androidx.camera:camera-view:1.5.1")
 implementation(project(":demo:shared"));implementation(project(":android:backend-mlkit"))
 implementation("androidx.activity:activity-compose:1.12.4")
 implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
 implementation(project(":android:speech"))
 implementation(project(":android:backend-system-tts"))
 implementation(project(":android:backend-system-asr"))
    // Kotlin-only androidTest providers run in the test APK process, whose
    // classpath is separate from the target APK. Keep the fixture in Kotlin
    // and package its runtime explicitly so provider startup is deterministic.
    androidTestImplementation("org.jetbrains.kotlin:kotlin-stdlib:2.4.0")
 androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
