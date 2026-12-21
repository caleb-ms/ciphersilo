pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "CipherSilo"

include(":app")

include(":core:model")
include(":core:crypto")
include(":core:storage")
include(":core:database")
include(":core:sync")

include(":feature:onboarding")
include(":feature:dashboard")
include(":feature:vault")
include(":feature:rules")
