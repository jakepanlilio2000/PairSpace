# AGENTS.md — working agreement for this repository

PairSpace is a native Android app (`com.pairspace.app`). Keep changes small, offline and
privacy-preserving. This file is short on purpose; the detail lives in
[`PROJECT_INDEX.md`](PROJECT_INDEX.md).

1. **Read first.** [`PROJECT_INDEX.md`](PROJECT_INDEX.md) is the navigation map: feature→file table,
   core invariants, manifest and navigation map, build commands and playbooks. Read the relevant
   section before editing, and keep §1/§2 current in the same change whenever a screen, provider,
   table or route moves.
2. **Build offline only.** Everything resolves from `src/local-m2` plus local Gradle
   and JDK installations; no network is used at build time and no new remote dependency is allowed.
   Never add `org.gradle.toolchains.foojay-resolver-convention` to `settings.gradle.kts` and never
   add `gradle/gradle-daemon-jvm.properties` (the JDK-25 daemon criteria) — both require network.
   Use `src/build.ps1` or the commands in PROJECT_INDEX §4, including the
   `LOCALAPPDATA`/`TEMP` redirection that keeps Gradle, Android and Kotlin daemons inside the
   checkout.
3. **Stack: Kotlin + framework Views only.** No AndroidX, Compose, Room, Retrofit, OkHttp, Play
   Services or any other runtime library. Persistence is `SQLiteOpenHelper` plus
   `SharedPreferences`, networking is `HttpURLConnection`, and biometrics go through
   `android.hardware.biometrics.BiometricPrompt`.
4. **Security invariants — do not regress.**
   - `res/xml/network_security_config.xml`: HTTPS everywhere; cleartext only for `10.0.2.2`,
     `localhost` and `127.0.0.1`.
   - Only `.features.splash.SplashActivity` is exported. Feature screens are `exported="false"`;
     widget receivers are exported only for `APPWIDGET_UPDATE`; reminder and boot receivers are
     `exported="false"`.
   - User-authored text goes through `FieldCipher`; tokens and keys go through `TokenCipher`
     (Android Keystore). No secret, key or certificate is ever committed.
   - **Every new table, media directory or preferences key must be registered in the same change
     in:** `data/Db.kt` (`TABLES`), `Repositories.exportData()` and `App.wipeAllData()` (rows,
     files, Keystore aliases, alarms, notifications, widget refresh). This is the single most
     common way to break the privacy contract. The beta modules' `pairspace_beta` store is the
     reference pattern for a preferences-only store: exported as the top-level `beta` object and
     wiped with `BetaStore.clearAll()`.
5. **Quality gates.** `clean assembleDebug testDebugUnitTest assembleRelease lintDebug` must pass;
   `src/build.ps1` runs the same sequence. The JVM suite is **816 tests in 65
   classes, 0 failures**: add a JVM test for every new pure rule or contract, and update
   `ManifestContractTest` (exact permissions/activities/receivers), `ExportDeleteContractTest`
   (exact tables/export/wipe) and the widget/QR/relay contract classes whenever the manifest,
   schema, export, wire contract or provider set changes. Never weaken an exact pin to a `>=`
   range.
6. **UI rules.** Use the shared `Ui`/`Palette`/`Colorful` tokens — no hardcoded colours; light and
   dark must both be correct. Touch targets ≥48 dp, no database or bitmap work on the main thread,
   save and restore screen state, singular/plural copy correct, and no epoch-0 dates (`0` must
   never render as 1970). Private screens call `ScreenCaptureGuard.install(this)` in `onResume`;
   `FLAG_SECURE` is owned by `BaseActivity` and set only while the app lock is on.
7. **Docs.** Record user-visible changes in `CHANGELOG.md` and keep `PROJECT_INDEX.md` accurate.
   The roadmap surfaces are implemented: the hub and its twelve screens are private activities, and
   the remaining open items are listed in `PROJECT_INDEX.md` §6 — never describe an open item as
   shipped.


8. **Licensing.** The project is Apache-2.0 (`LICENSE`, attribution in `NOTICE`).
   Every new Kotlin file starts with `// SPDX-License-Identifier: Apache-2.0`.
   Do not add a dependency or bundled asset whose license is incompatible with
   Apache-2.0, and record any new third-party attribution in `NOTICE`.


