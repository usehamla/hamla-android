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

rootProject.name = "hamla-android"

// hamla-core is plain Kotlin (no Android), so its tests run on any JVM.
include(":hamla-core")

// The Android library needs the Android SDK. Leave it out where there is none
// (a CI box testing only the core): `-PcoreOnly=true`.
if (!providers.gradleProperty("coreOnly").isPresent) {
    include(":hamla")
}
