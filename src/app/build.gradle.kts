plugins {
    id("com.android.application")
}

/**
 * M-02: a `-PapiBaseUrl`/`-PmapTileUrl` value must survive as a *single* Java string literal.
 * Backslashes, quotes and newlines used to break the generated BuildConfig (or silently change
 * the literal), so every value is escaped before it is wrapped in quotes.
 */
fun String.asBuildConfigLiteral(): String {
    val escaped = replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\r", "\\r")
        .replace("\n", "\\n")
        .replace("\t", "\\t")
    return "\"$escaped\""
}

val apiBaseUrl: String = (project.findProperty("apiBaseUrl") as String?)
    ?: System.getenv("API_BASE_URL") ?: ""
val apiProvider: String = (project.findProperty("apiProvider") as String?)
    ?: System.getenv("API_PROVIDER") ?: "local"
val mapTileUrl: String = (project.findProperty("mapTileUrl") as String?)
    ?: System.getenv("MAP_TILE_URL") ?: ""

// SEC-02: optional release signing. Credentials are supplied only through the environment and
// are never committed; when any variable is absent the release APK is built unsigned.
val releaseStoreFile: String = System.getenv("PAIRSPACE_STORE_FILE").orEmpty()
val releaseStorePassword: String = System.getenv("PAIRSPACE_STORE_PASSWORD").orEmpty()
val releaseKeyAlias: String = System.getenv("PAIRSPACE_KEY_ALIAS").orEmpty()
val releaseKeyPassword: String = System.getenv("PAIRSPACE_KEY_PASSWORD").orEmpty()
val hasReleaseSigning = listOf(
    releaseStoreFile,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
).all { it.isNotBlank() }
if (hasReleaseSigning && !file(releaseStoreFile).exists()) {
    throw GradleException(
        "PAIRSPACE_STORE_FILE is set but does not exist: $releaseStoreFile"
    )
}

android {
    namespace = "com.pairspace.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.pairspace.app"
        minSdk = 29
        targetSdk = 34
        versionCode = 2
        versionName = "1.0.1-beta"

        buildConfigField("String", "DEFAULT_API_BASE_URL", apiBaseUrl.asBuildConfigLiteral())
        buildConfigField("String", "DEFAULT_API_PROVIDER", apiProvider.asBuildConfigLiteral())
        buildConfigField("String", "DEFAULT_MAP_TILE_URL", mapTileUrl.asBuildConfigLiteral())
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStoreFile)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        getByName("debug") {
            isMinifyEnabled = false
        }
        getByName("release") {
            // SEC-02: hardened release — R8 shrinking + resource shrinking + explicit rules.
            // `debuggable` is deliberately never set, so the merged release manifest has no
            // android:debuggable attribute (verified with `aapt2 dump xmltree`).
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures {
        buildConfig = true
        viewBinding = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        // SEC-13 / H-04: lint gates the build. `checkReleaseBuilds = false` keeps an unsigned
        // release from being linted separately; `lintDebug` is part of build.ps1.
        abortOnError = true
        warningsAsErrors = false
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}



