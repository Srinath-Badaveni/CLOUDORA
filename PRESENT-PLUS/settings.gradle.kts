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

rootProject.name = "PRESENT-PLUS"

include(":app")

include(":core:common")
include(":core:database")
include(":core:datastore")
include(":core:security")
include(":core:designsystem")
include(":core:notifications")

include(":domain")
include(":data")

include(":feature:home")
include(":feature:explore")
include(":feature:wellbeing")
include(":feature:focus")
include(":feature:planner")
include(":feature:habits")
include(":feature:finance")
include(":feature:health")
include(":feature:reminders")
include(":feature:files")
include(":feature:gallery")
include(":feature:vault")
include(":feature:utilities")
include(":feature:study")
include(":feature:knowledge")
include(":feature:travel")
include(":feature:sharing")
include(":feature:device")
include(":feature:automation")
include(":feature:achievements")
include(":feature:insights")
