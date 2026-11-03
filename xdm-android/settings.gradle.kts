pluginManagement {
    repositories {
        google()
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

rootProject.name = "xdm-android"

// Shared JVM modules compile the Maven modules' sources in place (no publishing step); see
// private-docs/docs/android-app.md §2.2.
include(":core")
include(":capture")
include(":manager")
include(":adblock")
include(":app")
