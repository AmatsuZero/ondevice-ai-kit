plugins {
    alias(libs.plugins.spotless)
}

repositories {
    mavenCentral()
}

layout.buildDirectory.set(layout.projectDirectory.dir("gradle/lint/build"))
val full = providers.gradleProperty("odaiLintFull").map(String::toBooleanStrict).getOrElse(false)
val ktlintVersion = "1.7.1"
val scopeExcludes = listOf("**/build/**", "**/generated/**", "**/.gradle/**")

// Keep the rollout's enforced rule set small until the existing style debt is addressed.
val rolloutRules =
    if (full) {
        emptyMap()
    } else {
        mapOf(
            "ktlint_standard" to "disabled",
            "ktlint_standard_no-trailing-spaces" to "enabled",
            "ktlint_standard_no-empty-file" to "enabled",
            "ktlint_standard_package-name" to "enabled",
        )
    }

spotless {
    kotlin {
        target(
            fileTree(projectDir) {
                include(
                    "kmp/*/src/**/*.kt",
                    "native/android/*/src/**/*.kt",
                    "demo/androidApp/src/**/*.kt",
                    "demo/shared/src/**/*.kt",
                )
                exclude(scopeExcludes)
            },
        )
        ktlint(ktlintVersion).editorConfigOverride(rolloutRules)
    }

    kotlinGradle {
        target(
            fileTree(projectDir) {
                include(
                    "*.gradle.kts",
                    "gradle/**/*.gradle.kts",
                    "kmp/*/*.gradle.kts",
                    "native/android/*/*.gradle.kts",
                    "demo/*/*.gradle.kts",
                )
                exclude(scopeExcludes)
            },
        )
        ktlint(ktlintVersion).editorConfigOverride(rolloutRules)
    }
}
