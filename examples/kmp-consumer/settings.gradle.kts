pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    val odaiGroupId = providers.gradleProperty("odaiGroupId")
        .orElse(providers.environmentVariable("ODAI_GROUP_ID"))
        .orElse("io.ondeviceai")
        .get()
    repositories {
        val stagedRepoDir = providers.gradleProperty("odaiMavenRepoDir").orNull
        if (!stagedRepoDir.isNullOrBlank()) {
            maven {
                url = uri(file(stagedRepoDir))
                content {
                    includeGroup(odaiGroupId)
                }
            }
        } else {
            val consumerUrl = providers.gradleProperty("odaiMavenRepoUrl")
                .orElse(providers.environmentVariable("ODAI_MAVEN_CONSUMER_URL"))
                .orNull
            if (!consumerUrl.isNullOrBlank()) {
                maven {
                    url = uri(consumerUrl)
                    content {
                        includeGroup(odaiGroupId)
                    }
                    val repoUser = providers.environmentVariable("ODAI_MAVEN_CONSUMER_USER").orNull
                    val repoPassword = providers.environmentVariable("ODAI_MAVEN_CONSUMER_PASSWORD").orNull
                    if (!repoUser.isNullOrBlank() && !repoPassword.isNullOrBlank()) {
                        credentials {
                            username = repoUser
                            password = repoPassword
                        }
                    }
                }
            } else {
                mavenLocal {
                    content {
                        includeGroup(odaiGroupId)
                    }
                }
            }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "kmp-consumer"
