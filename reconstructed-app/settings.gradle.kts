pluginManagement {
    repositories {
        // Vendored, file-based Maven repo generated offline from Gradle's module cache
        // by tools/vendor-local-m2.ps1. No network access is used by this build.
        maven { url = uri(rootDir.resolve("local-m2")) }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    resolutionStrategy {
        eachPlugin {
            when (requested.id.id) {
                "com.android.application" ->
                    useModule("com.android.tools.build:gradle:${requested.version}")
            }
        }
    }
}
// NOTE: Android Studio auto-injected `org.gradle.toolchains.foojay-resolver-convention`
// here. It cannot resolve without network access, and this build pins JDK 17 already,
// so it is intentionally omitted to keep the project buildable fully offline.

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        maven { url = uri(rootDir.resolve("local-m2")) }
        google()
        mavenCentral()
    }
}

rootProject.name = "PairSpace"
include(":app")

