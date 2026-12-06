import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.library)
    id("maven-publish")
}

abstract class GenerateVideoBridgeKotlin : DefaultTask() {
    @get:InputFiles
    abstract val sourceFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val fileSystemOperations: FileSystemOperations

    @TaskAction
    fun generate() {
        fileSystemOperations.sync {
            from(sourceFiles)
            into(outputDir)
        }
    }
}

android {
    namespace = "io.ondeviceai.videobridge"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

androidComponents {
    onVariants { variant ->
        val generateVideoBridgeKotlin = tasks.register<GenerateVideoBridgeKotlin>(
            "generate${variant.name.replaceFirstChar { it.uppercase() }}VideoBridgeKotlin"
        ) {
            sourceFiles.from(
                rootProject.layout.projectDirectory.file("kmp-binding/src/commonMain/kotlin/io/ondeviceai/binding/BridgeTypes.kt"),
                rootProject.layout.projectDirectory.file("kmp-binding/src/commonMain/kotlin/io/ondeviceai/binding/VideoBridge.kt"),
                rootProject.layout.projectDirectory.file("kmp-binding/src/androidMain/kotlin/io/ondeviceai/binding/AndroidVideoBridge.kt"),
            )
            outputDir.set(layout.buildDirectory.dir("generated/videoBridge/${variant.name}/kotlin"))
        }
        variant.sources.kotlin!!.addGeneratedSourceDirectory(
            generateVideoBridgeKotlin,
            GenerateVideoBridgeKotlin::outputDir
        )
    }
}

dependencies {
    api(project(":android:video"))
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}

group = "io.ondeviceai"
version = providers.gradleProperty("videoSdkVersion").get()

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])
                artifactId = project.name
            }
        }
    }
}
