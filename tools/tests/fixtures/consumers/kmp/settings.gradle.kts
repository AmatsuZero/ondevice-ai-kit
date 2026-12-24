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
        val consumerUrl = if (stagedRepoDir.isNullOrBlank()) {
            providers.gradleProperty("odaiMavenRepoUrl")
                .orElse(providers.environmentVariable("ODAI_MAVEN_CONSUMER_URL"))
                .orNull
        } else {
            null
        }
        val repoUser = if (stagedRepoDir.isNullOrBlank() && !consumerUrl.isNullOrBlank()) {
            providers.environmentVariable("ODAI_MAVEN_CONSUMER_USER").orNull
        } else {
            null
        }
        val repoPassword = if (stagedRepoDir.isNullOrBlank() && !consumerUrl.isNullOrBlank()) {
            providers.environmentVariable("ODAI_MAVEN_CONSUMER_PASSWORD").orNull
        } else {
            null
        }

        if (!stagedRepoDir.isNullOrBlank() || !consumerUrl.isNullOrBlank()) {
            exclusiveContent {
                forRepository {
                    maven {
                        url = if (!stagedRepoDir.isNullOrBlank()) {
                            val checkout = providers.gradleProperty("odaiConsumerCheckout").orNull
                            uri(if (checkout == null) file(stagedRepoDir) else file(checkout).resolve(stagedRepoDir))
                        } else {
                            uri(consumerUrl!!)
                        }
                        if (!repoUser.isNullOrBlank() && !repoPassword.isNullOrBlank()) {
                            credentials {
                                username = repoUser
                                password = repoPassword
                            }
                        }
                    }
                }
                filter { includeGroup(odaiGroupId) }
            }
        } else {
            mavenLocal { content { includeGroup(odaiGroupId) } }
        }

        google()
        mavenCentral()
    }
}

rootProject.name = "kmp-consumer"
