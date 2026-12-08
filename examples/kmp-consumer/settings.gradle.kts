pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        val stagedRepoDir = providers.gradleProperty("odaiMavenRepoDir").orNull
        if (!stagedRepoDir.isNullOrBlank()) {
            maven {
                url = uri(file(stagedRepoDir))
                content {
                    includeGroup("io.ondeviceai")
                }
            }
        } else if (providers.gradleProperty("useNexusRepo").orNull == "true") {
            val customConsumerUrl = providers.gradleProperty("odaiNexusConsumerUrl").orNull
            if (!customConsumerUrl.isNullOrBlank()) {
                maven {
                    url = uri(customConsumerUrl)
                    content {
                        includeGroup("io.ondeviceai")
                    }
                }
            } else {
                maven {
                    url = uri("https://nexus.ugaiot.com/repository/maven-ugreenhome-release/")
                    content {
                        includeGroup("io.ondeviceai")
                    }
                }
                maven {
                    url = uri("https://nexus.ugaiot.com/repository/maven-ugreenhome-snapshot/")
                    content {
                        includeGroup("io.ondeviceai")
                    }
                }
                maven {
                    url = uri("https://nexus.ugaiot.com/repository/UgreenHome-Maven-group/")
                    content {
                        includeGroup("io.ondeviceai")
                    }
                }
            }
        } else {
            mavenLocal {
                content {
                    includeGroup("io.ondeviceai")
                }
            }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "kmp-consumer"
