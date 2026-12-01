# ============================================================================
# PairSpace - offline build entry point (single supported path).
#
# Why this script exists: the project builds with NO network. Every dependency comes from the
# vendored `local-m2/` file repository, Gradle 9.6.0 must come from a local installation, and
# the daemon JVM must be a local JDK 17. Android Studio used to inject `gradle/gradle-daemon-jvm.properties`
# (JetBrains JDK 25 via the foojay resolver), which made the build fail offline; this script
# quarantines that file and pins the JVM explicitly (audit C-02).
#
# Usage:
#   .\build.ps1                                  # clean build + tests + release + lint
#   .\build.ps1 -GradleHome "D:\gradle-9.6.0"    # explicit Gradle distribution
#   .\build.ps1 -SdkRoot "D:\Android\Sdk"        # explicit Android SDK
#
# The Gradle *wrapper* (`gradlew.bat`) is not the supported offline entry point: its
# distributionUrl points at services.gradle.org and it carries no distributionSha256Sum
# (no local zip remains from which one could be computed), so a wrapper bootstrap requires
# network. build.ps1 resolves a local Gradle installation instead and fails with a clear
# message when none is available. See REA_ANALYSIS/BUILD_REPORT.md.
# ============================================================================
[CmdletBinding()]
param(
    [string]$GradleHome = "",
    [string]$SdkRoot = "",
    [switch]$SkipLint
)

$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$gradleVersion = "9.6.0"

function Fail([string]$message) {
    Write-Host ""
    Write-Host "BUILD FAILED: $message" -ForegroundColor Red
    exit 1
}

function Resolve-GradleBat {
    param([string]$Explicit)

    # 1) -GradleHome (distribution dir or the launcher itself)
    if ($Explicit) {
        if (Test-Path $Explicit -PathType Leaf) { return (Resolve-Path $Explicit).Path }
        $candidate = Join-Path $Explicit "bin\gradle.bat"
        if (Test-Path $candidate) { return (Resolve-Path $candidate).Path }
        Fail "-GradleHome '$Explicit' does not contain bin\gradle.bat."
    }

    # 2) GRADLE_HOME / GRADLE_BAT environment
    if ($env:GRADLE_BAT -and (Test-Path $env:GRADLE_BAT)) { return (Resolve-Path $env:GRADLE_BAT).Path }
    if ($env:GRADLE_HOME) {
        $candidate = Join-Path $env:GRADLE_HOME "bin\gradle.bat"
        if (Test-Path $candidate) { return (Resolve-Path $candidate).Path }
    }

    # 3) A locally installed distribution inside the wrapper cache (no hash path hard-coded).
    $wrapperRoot = Join-Path $env:USERPROFILE ".gradle\wrapper\dists\gradle-$gradleVersion-bin"
    if (Test-Path $wrapperRoot) {
        $found = Get-ChildItem -Path $wrapperRoot -Directory -ErrorAction SilentlyContinue |
            ForEach-Object { Join-Path $_.FullName "gradle-$gradleVersion\bin\gradle.bat" } |
            Where-Object { Test-Path $_ } |
            Select-Object -First 1
        if ($found) { return (Resolve-Path $found).Path }
    }

    # 4) Last resort: the committed wrapper (needs a seeded distribution; may download otherwise).
    $wrapperBat = Join-Path $root "gradlew.bat"
    if (Test-Path $wrapperBat) {
        Write-Warning "Falling back to gradlew.bat; it requires Gradle $gradleVersion under GRADLE_USER_HOME or network."
        return (Resolve-Path $wrapperBat).Path
    }

    Fail "No Gradle $gradleVersion installation found. Pass -GradleHome, set GRADLE_HOME, or install the distribution under $wrapperRoot."
}

function Resolve-SdkRoot {
    param([string]$Explicit)

    # Priority: explicit override, then the machine-local local.properties, then environment
    # defaults. ANDROID_HOME on this machine still points at a partial SDK, so it must not
    # silently win over a validated local.properties entry.
    $candidates = @()
    if ($Explicit) { $candidates += $Explicit }
    $localProps = Join-Path $root "local.properties"
    if (Test-Path $localProps) {
        $line = Get-Content $localProps | Where-Object { $_ -match '^\s*sdk\.dir\s*=' } | Select-Object -First 1
        if ($line) {
            $raw = ($line -split '=', 2)[1].Trim()
            $candidates += ($raw -replace '\\:', ':' -replace '\\\\', '\')
        }
    }
    if ($env:ANDROID_HOME) { $candidates += $env:ANDROID_HOME }
    if ($env:ANDROID_SDK_ROOT) { $candidates += $env:ANDROID_SDK_ROOT }
    if ($env:LOCALAPPDATA) { $candidates += (Join-Path $env:LOCALAPPDATA "Android\Sdk") }

    # Prefer an SDK that satisfies AGP 9.5 (build-tools 36) and has the compileSdk platform;
    # fall back to any SDK with android-34.
    $fallback = $null
    foreach ($candidate in $candidates) {
        if ([string]::IsNullOrWhiteSpace($candidate)) { continue }
        if (-not (Test-Path $candidate -PathType Container)) { continue }
        $platform = Join-Path $candidate "platforms\android-34\android.jar"
        if (-not (Test-Path $platform)) { continue }
        if (-not $fallback) { $fallback = (Resolve-Path $candidate).Path }
        if (Test-Path (Join-Path $candidate "build-tools\36.0.0")) { return (Resolve-Path $candidate).Path }
    }
    if ($fallback) { return $fallback }
    Fail "Android SDK with platform android-34 not found. Pass -SdkRoot or set ANDROID_HOME (audit H-02)."
}

function Get-BuildTools([string]$Sdk) {
    $dirs = Get-ChildItem -Path (Join-Path $Sdk "build-tools") -Directory -ErrorAction SilentlyContinue |
        Where-Object { (Test-Path (Join-Path $_.FullName "aapt2.exe")) -or (Test-Path (Join-Path $_.FullName "aapt.exe")) } |
        Sort-Object { try { [version]$_.Name } catch { [version]"0.0.0" } } -Descending
    return $dirs | Select-Object -First 1
}

try {
    # ---------------------------------------------------------------- toolchain
    $gradle = Resolve-GradleBat -Explicit $GradleHome
    Write-Host "Gradle: $gradle"

    if (-not $env:JAVA_HOME -or -not (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
        Fail "JAVA_HOME must point at a local JDK 17 installation (audit H-01/C-02)."
    }
    $javaHome = (Resolve-Path $env:JAVA_HOME).Path
    Write-Host "JDK: $javaHome"
    # `java -version` writes to stderr; under Windows PowerShell 5.1 a native command's stderr
    # plus $ErrorActionPreference=Stop can surface as a terminating error, so keep it optional.
    $javaVersion = ""
    try {
        $javaVersion = ((& (Join-Path $javaHome "bin\java.exe") -version 2>&1 | Out-String).Trim())
    } catch { $javaVersion = "" }
    if ($javaVersion) { Write-Host "     $javaVersion" }

    $sdk = Resolve-SdkRoot -Explicit $SdkRoot
    $env:ANDROID_HOME = $sdk
    $env:ANDROID_SDK_ROOT = $sdk
    Write-Host "Android SDK: $sdk"

    # H-02: a fresh clone has no local.properties; create it (gitignored) from the resolved SDK.
    $localProps = Join-Path $root "local.properties"
    $needsLocalProps = $true
    if (Test-Path $localProps) {
        $needsLocalProps = -not (Select-String -Path $localProps -Pattern '^\s*sdk\.dir\s*=' -Quiet)
    }
    if ($needsLocalProps) {
        $escaped = $sdk -replace '\\', '\\' -replace ':', '\:'
        Set-Content -Path $localProps -Value "sdk.dir=$escaped" -Encoding ASCII
        Write-Host "Wrote local.properties (sdk.dir) - this file is gitignored."
    }

    $buildTools = Get-BuildTools -Sdk $sdk
    if (-not $buildTools) { Fail "No usable build-tools (aapt2) found under $sdk\build-tools." }
    Write-Host "Build tools: $($buildTools.Name)"

    # ------------------------------------------------------------- offline env
    $env:GRADLE_USER_HOME = Join-Path $root ".gradle-home"
    $env:ANDROID_USER_HOME = Join-Path $root ".android-home"
    New-Item -ItemType Directory -Force -Path $env:GRADLE_USER_HOME, $env:ANDROID_USER_HOME | Out-Null

    # C-02: pin the daemon JVM; the file lives inside the gitignored GRADLE_USER_HOME.
    $gradleProps = Join-Path $env:GRADLE_USER_HOME "gradle.properties"
    $javaHomeProp = $javaHome.Replace('\', '\\')
    Set-Content -Path $gradleProps -Encoding ASCII -Value @(
        "# Generated by build.ps1 - pins the offline build to the local JDK 17.",
        "org.gradle.java.home=$javaHomeProp"
    )

    # C-02: remove the Studio-injected toolchain lock before Gradle reads it.
    $daemonJvmProps = Join-Path $root "gradle\gradle-daemon-jvm.properties"
    if (Test-Path $daemonJvmProps) {
        Remove-Item $daemonJvmProps -Force
        Write-Warning "Deleted gradle/gradle-daemon-jvm.properties (Studio toolchain injection, needs network)."
    }

    # C-02: drop a previously auto-provisioned JDK so Gradle cannot select it.
    $provisionedJdks = Join-Path $env:GRADLE_USER_HOME "jdks"
    if (Test-Path $provisionedJdks) {
        Remove-Item $provisionedJdks -Recurse -Force -ErrorAction SilentlyContinue
        Write-Warning "Removed .gradle-home/jdks (network-provisioned JDK leftovers)."
    }

    # C-01: fail fast with an actionable message instead of an opaque resolution error.
        # Only a *live* declaration breaks the offline build; the settings file documents the
    # Studio-injected plugin in a comment that must not trigger a false positive.
    $settingsText = (Get-Content (Join-Path $root "settings.gradle.kts") -Raw) `
        -replace '(?m)^\s*//.*$', '' `
        -replace '(?s)/\*.*?\*/', ''
    if ($settingsText -match 'foojay-resolver') {
        Fail "settings.gradle.kts references the foojay toolchain resolver, which cannot resolve offline. Remove it."
    }
    $agpJar = Join-Path $root "local-m2\com\android\tools\build\gradle\9.5.0\gradle-9.5.0.jar"
    if (-not (Test-Path $agpJar)) {
        Fail "Vendored AGP 9.5.0 not found at $agpJar. Run tools/vendor-local-m2.ps1 -SourceCache <seeded cache> first (audit C-01)."
    }
    $r8Jar = Join-Path $root "local-m2\com\android\tools\build\builder\9.5.0\builder-9.5.0.jar"
    if (-not (Test-Path $r8Jar)) {
        Fail "Vendored AGP builder (contains D8/R8 for the release build) not found at $r8Jar."
    }

    # ----------------------------------------------------------------- build
    Push-Location $root
    try {
        Write-Host ""
        Write-Host "==> gradle clean assembleDebug testDebugUnitTest assembleRelease"
        & $gradle --offline --console=plain --no-watch-fs clean assembleDebug testDebugUnitTest assembleRelease
        if ($LASTEXITCODE -ne 0) { Fail "clean assembleDebug testDebugUnitTest assembleRelease failed ($LASTEXITCODE)." }

        if (-not $SkipLint) {
            Write-Host ""
            Write-Host "==> gradle lintDebug"
            & $gradle --offline --console=plain --no-watch-fs lintDebug
            if ($LASTEXITCODE -ne 0) { Fail "lintDebug failed ($LASTEXITCODE)." }
        }
    } finally {
        Pop-Location
    }

    # --------------------------------------------------------------- publish
    $debugApk = Join-Path $root "app\build\outputs\apk\debug\app-debug.apk"
    if (-not (Test-Path $debugApk)) { Fail "Debug APK not produced at $debugApk." }

    $releaseCandidates = @(
        (Join-Path $root "app\build\outputs\apk\release\app-release.apk"),
        (Join-Path $root "app\build\outputs\apk\release\app-release-unsigned.apk")
    )
    $releaseApk = $releaseCandidates | Where-Object { Test-Path $_ } | Select-Object -First 1

    $artifacts = Join-Path (Split-Path $root -Parent) "artifacts"
    New-Item -ItemType Directory -Force -Path $artifacts | Out-Null
    $debugTarget = Join-Path $artifacts "pairspace-debug.apk"
    Copy-Item $debugApk $debugTarget -Force
    Write-Host ""
    Write-Host "Debug APK:   $debugTarget"
    if ($releaseApk) {
        $suffix = if ($releaseApk -like "*unsigned*") { "release-unsigned" } else { "release" }
        $releaseTarget = Join-Path $artifacts "pairspace-$suffix.apk"
        Copy-Item $releaseApk $releaseTarget -Force
        Write-Host "Release APK: $releaseTarget"
    } else {
        Write-Warning "No release APK found (assembleRelease produced nothing)."
    }

    # --------------------------------------------- verification (non-fatal, evidence)
    $aapt2 = Join-Path $buildTools.FullName "aapt2.exe"
    $aaptOld = Join-Path $buildTools.FullName "aapt.exe"
    try {
        if (Test-Path $aapt2) {
            Write-Host ""
            Write-Host "==> aapt2 dump badging (debug)"
            & $aapt2 dump badging $debugTarget | Select-Object -First 4
            if ($releaseApk) {
                $releaseTree = & $aapt2 dump xmltree --file AndroidManifest.xml $releaseApk 2>&1
                # AGP only injects android:debuggable for the debug variant; assert the release
                # manifest does not carry debuggable=true (0x12 = boolean, 0x1 = true).
                if ($releaseTree -match 'debuggable\(0x0101000f\)=\(type 0x12\)0x1') {
                    Fail "Release manifest declares android:debuggable=true."
                }
                Write-Host "Release manifest: android:debuggable=true absent - OK"
                if (-not ($releaseTree -match "dataExtractionRules")) {
                    Fail "Release manifest is missing android:dataExtractionRules."
                }
                Write-Host "Release manifest: android:dataExtractionRules present - OK"
            }
        } elseif (Test-Path $aaptOld) {
            Write-Host ""
            Write-Host "==> aapt dump badging (debug)"
            & $aaptOld dump badging $debugTarget | Select-Object -First 4
        }
    } catch {
        # Verification is informational: never fail a successful build on the dump step.
        Write-Warning "APK verification step could not run: $($_.Exception.Message)"
    }

    Write-Host ""
    Write-Host "BUILD OK" -ForegroundColor Green
    exit 0
} catch {
    Fail $_.Exception.Message
}




