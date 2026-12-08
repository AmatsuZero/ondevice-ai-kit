pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenLocal {
            content {
                includeGroup("io.ondeviceai")
            }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "kmp-consumer"
