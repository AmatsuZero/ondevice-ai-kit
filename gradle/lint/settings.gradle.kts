pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    versionCatalogs {
        create("libs") {
            from(files("../libs.versions.toml"))
        }
    }
}

rootProject.name = "ondevice-ai-kit-lint"
include(":kotlin-checks")
project(":kotlin-checks").apply {
    // Spotless only accepts source files inside its Gradle project directory.
    projectDir = file("../..")
    buildFileName = "gradle/lint/kotlin.gradle.kts"
}
