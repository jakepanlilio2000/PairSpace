# I_MODULARIZATION — incremental module split of the Android project

**Status: DESIGN ONLY. No source file has been changed for this document.** Every edit listed
here is a proposal for a later wave. This file is the single source of truth for module names,
namespaces, ownership and build rules; it must be updated in the same change as any module move.

- Snapshot: 2026-12-01 (source tree at `src/`, Android project `src/`, single Gradle module `:app`).
- Snapshot facts: **130 Kotlin files / 39 429 lines** under
  `src/app/src/main/java/com/pairspace/app/`, **55 test classes** under `src/app/src/test/`
  (`AGENTS.md` §5 still records the older 54/723 figure — see wave 5 doc updates).
- The tree is **live**: `:app` is being edited by another agent while this design is written.
  During the snapshot window `features/notify/CheckInReminders.kt` disappeared and
  `CheckInReminders` became an object inside `CheckInReminderReceiver.kt`, and six new pure-rule
  files appeared (`domain/BackupArchive.kt`, `domain/CoupleWrapped.kt`, `domain/DoodlePayload.kt`,
  `domain/QrMatrix.kt`, `domain/RelayQueue.kt`, `pairing/PairingQrPayload.kt`).
  **Therefore every "what moves" list below is a package/glob rule plus counts, never a frozen
  file list: each wave re-derives its move list from the tree at wave start.**

## 0. Invariants that must survive every wave

These are non-negotiable and are checked by the existing static contracts; a module move may not
relax any of them.

1. Offline build: `src/local-m2` only, no network, no new remote dependency, no
   `foojay-resolver-convention`, no `gradle/gradle-daemon-jvm.properties`.
2. Kotlin + framework Views only. No AndroidX, Compose, Room, Retrofit, OkHttp, Play Services.
3. `minSdk 29`, `compileSdk 34`, `targetSdk 34`, JDK 17, Kotlin `jvmTarget` 17, AGP 9.5 /
   Gradle 9.6, built-in Kotlin for Android modules (never apply `org.jetbrains.kotlin.android`).
4. Security: only `.features.splash.SplashActivity` exported; widget receivers exported only for
   `APPWIDGET_UPDATE`; reminder/boot receivers `exported="false"`; HTTPS everywhere with cleartext
   only for `10.0.2.2`/`localhost`/`127.0.0.1`; `FieldCipher`/`TokenCipher` unchanged; no secret
   committed; `android:allowBackup="false"` plus the existing backup/data-transfer rules.
5. Privacy registry in one change: `data/Db.kt` (`TABLES`), `Repositories.exportData()`,
   `App.wipeAllData()`. After the split these three stay in **one file each**, in
   `:core:data` / `:app`, and are the highest-conflict files in the repository — see §8.2.
6. Quality gate unchanged in meaning: `clean assembleDebug testDebugUnitTest assembleRelease
   lintDebug` through `src/build.ps1`, 0 failures.
7. Every Kotlin file keeps `// SPDX-License-Identifier: Apache-2.0`.
8. **No behaviour change**: user-visible strings, colours, navigation targets, manifest
   attributes, exported set, JSON export keys, table set, wipe order, preference file names,
   intent extras and activity names are byte-identical before and after each wave.

## 1. Baseline: what a single module costs today

### 1.1 Measured dependency edges (first segment after `com.pairspace.app.`)

| From | To | Concrete evidence |
|---|---|---|
| `App` | `core`, `data`, `features.beta`, `features.notify`, `features.security`, `features.system`, `providers` | `App.onCreate` builds everything; `wipeAllData()` calls `AppLock.reset`, `CheckInReminders.cancel`, `CycleReminders.cancel`, `WidgetRefresh.requestAll`, `beta.clearAll()` |
| `data.Repositories` | `App`, `core`, `domain`, `features.lists`, `features.media`, `providers` | 6 × `App.instance` (`ListsStore(App.instance)`, `MediaFiles.copy(App.instance, …)`, `App.instance.betaExportJson()`), `ListsStore`/`ListRules`/`SharedItem`, `MediaFiles`/`MediaKind`, `providers.StorageProvider` |
| `data.Db` | `core`, `domain` | `FieldCipher`, 40+ `domain` models |
| `ui.Theme` | `App`, `R`, `data`, `features.security` | `BaseActivity` does `application as App`, reads `settings`, calls `AppLock.onScreenResumed/Paused` |
| `ui.MapCanvas` | `core`, `domain`, `providers` | `MapTileProvider`, `TileDiskCache`, `ui.MapStyle*` |
| `providers.LocalProviders` | `core`, `data`, `domain`, `features.location`, `features.notify` | `Repositories`, `SettingsStore`, `MapStyleStore`, `LocalNotifier`, `TileDiskCache` |
| `features.hub` | 12 feature packages + `features.settings` + `features.security` | hard-coded tile → Activity class literals |
| `features.settings` | 17 feature packages + `App` + `data` + `BuildConfig` | every module row is a class literal |
| `features.main` | 11 feature packages + `data` | home cards deep-link into every feature |
| `features.widget` | `App`, `data`, `domain`, `features.chat/main/stories/timers`, `ui` | widget pending intents name four activities |
| `features.notify`, `features.system`, `features.security` | `App`, `features.main`, `features.cycle`, `features.onboarding`, `features.splash`, `features.widget` | receivers and the app-lock gate navigate into screens |
| `pairing/` | `core.Outcome` only | already clean: pure transport/crypto |
| `domain/` | `core.Validation`, `core.TimeFmt`, `core.Outcome` only | already Android-free |
| `providers/Providers.kt` | `core`, `domain` only | already Android-free |

### 1.2 The cycles that actually exist (and must be broken, not tolerated)

| # | Cycle | Why it hurts |
|---|---|---|
| C1 | `App` ↔ `data.Repositories` | `Repositories` calls `App.instance` for `BetaStore`, `filesDir`, export; nothing can move below `:app` while this holds |
| C2 | `App` ↔ `features.*` | `App.onCreate`/`wipeAllData` import five feature packages, and those packages import `App` back |
| C3 | `ui` ↔ `features.security` | `BaseActivity` calls `AppLock`; `AppLock` and `AppLockActivity` extend/use `BaseActivity` |
| C4 | `data` → `features.lists`, `features.media` | data depends on features, so no feature can be moved out cleanly |
| C5 | `providers` ↔ `data` | `LocalProviders` needs `Repositories`/`SettingsStore`; `Repositories` needs `providers.StorageProvider` |
| C6 | `providers` → `features.location.MapStyleStore`; `MapStyleStore` → `data`, `ui` | a feature package is load-bearing infrastructure |
| C7 | `ui` ↔ `providers` | `MapCanvas` uses `providers`; `MapStyleStore` uses `ui.MapStyle` |
| C8 | `features.*` ↔ `features.*` | hub/settings/main fan out; cropper, `TickerView`, `WidgetRefresh`, `ListsActivity`, `ProfileActivity` are shared by other features |
| C9 | `App` singleton init order | `BaseActivity`, receivers, widgets and `ScreenCaptureGuard` all assume `App.instance` exists; ordering is implicit |
| C10 | `domain` → `core` | not a cycle today, but it fixes the layer order: `:core:common` must sit **below** `:domain` (pure rules call `core.Validation`, `core.TimeFmt`, `core.Outcome`) |

## 2. Target module graph

### 2.1 Layer diagram (arrows point down only)

```
                         :app  (application, composition root, manifest, BuildConfig, icons)
                          │
        ┌─────────────────┼──────────────────────────────────────────────┐
        │                 │                                              │
  :feature:widget   :feature:onboarding  :feature:home  :feature:memories
  :feature:location :feature:cycle       :feature:settings (settings + hub)
  :feature:beta     :feature:roadmap (12 roadmap screens + pairing UI)
        │                 │
        └────────┬────────┘
                 ▼
           :core:platform      (app lock, reminders, boot resync, widget refresh)
                 │
              :core:ui         (BaseActivity/Palette/Ui/Colorful/MapCanvas/crop screen/
                 │              ScreenCaptureGuard/PlatformHooks/ScreenRoute/shared res)
        ┌────────┴─────────┐
     :core:data        :core:providers   (ProviderRegistry + local/remote impls, MapStyleStore)
        │                   │
     :core:contracts  ───────┘           (capability interfaces, MapStyle, TileCache,
        │                                 OperatorDefaults, AppInfo, PeerStore seam)
        ├───────────────┬──────────────┐
     :domain      :core:pairing   :core:crypto      (Android lib: Keystore ciphers)
        │               │               │
        └───────────────┴───────────────┘
                    :core:common   (pure JVM: Outcome/Clock/Ids/Logx/TimeFmt/Validation)
```

`:testing:sources` is test-only (never in the APK) and is the **only** module allowed to read
other modules' sources.

### 2.2 Module table

| Module | Kind | Namespace | Owns (packages / files) | Exposes (one sentence) | Depends on |
|---|---|---|---|---|---|
| `:core:common` | **pure JVM** (kotlin-jvm) | — | `com.pairspace.app.core`: `Outcome`, `Clock`, `SystemClock`, `Ids`, `TimeFmt`, `Validation`, `Logx` (sink-based) | The Android-free primitives every other module compiles against: result type, clock, ids, dates, validation, logging façade. | — |
| `:core:crypto` | Android library | `com.pairspace.app.core.crypto` | `com.pairspace.app.core`: `TokenCipher`, `FieldCipher`, `Crypto` | Keystore-backed AES/GCM for tokens and user text, plus PBKDF2 password hashing; no key ever leaves the device. | `:core:common` |
| `:domain` | **pure JVM** (kotlin-jvm) | — | `com.pairspace.app.domain` (all 36+ rule files) + moved `CropMath`, `RecipeDraft`, `CalendarGrid`, `MemoryAuthor`, `ListRules`/`SharedItem` | Every user-visible rule as a pure function or data class — no `android.*`, no I/O, fully unit-tested on the JVM. | `:core:common` |
| `:core:pairing` | **pure JVM** (kotlin-jvm) | — | `com.pairspace.app.pairing`: `PairingCrypto`, `PairingCode`, `FrameCodec`, `ReplayWindow`, `SyncMerge`, `LanTransport`, `PeerDirectory`, `PairingQrPayload` | The LAN pairing protocol (ECDH/HKDF/AES-GCM, framed transport, replay window, LWW merge) with no Android dependency. | `:core:common`, `:domain` |
| `:core:contracts` | **pure JVM** (kotlin-jvm) | — | `com.pairspace.app.contracts`: `AuthProvider`, `BackendProvider`, `WeatherProvider`, `MapTileProvider`, `StorageProvider`, `AnalyticsProvider`, `Notifier` (moved out of `providers/Providers.kt`); `MapStyle` + `MapStyleAccessor` (moved out of `ui/MapCanvas.kt`); `TileCache` (new interface); `OperatorDefaults` + `AppInfo` (new value types); `PeerStore` (new v7 seam) | The dependency-free capability and configuration contracts that both the app shell and the modules implement, so no module must know an implementation. | `:core:common`, `:domain` |
| `:core:data` | Android library | `com.pairspace.app.data` | `com.pairspace.app.data`: `AppDb`, `Repositories`, `SettingsStore` (`BackendMode`/`ThemeMode`/`WeatherMode`/`AppLockGrace`), `BetaStore` (moved from `features.beta`), `MediaFiles`/`MediaKind` (from `features.media`), `ListsStore` (from `features.lists`), `TileDiskCache` (moved out of `providers`), `AppServices` + `ServiceLocator` (new) | The single persistence facade (one SQLite helper, one `Repositories` object, one preferences layer) plus the locator objects the UI binds to. | `:core:common`, `:core:crypto`, `:core:contracts`, `:domain` |
| `:core:providers` | Android library | `com.pairspace.app.providers` | `com.pairspace.app.providers`: `ProviderRegistry`, `LocalAuthProvider`, `LocalBackendProvider`, `MockWeatherProvider`, `TemplateMapTileProvider`, `LocalStorageProvider`, `LocalAnalytics`/`NoopAnalytics`, `HttpBackendProvider`, `OpenMeteoWeatherProvider`, `MapStyleStore` (from `features.location`) | Builds the capability bindings from settings (local, mock or operator-configured remote) and owns the map-style preferences file. | `:core:common`, `:core:contracts`, `:core:data`, `:domain` |
| `:core:ui` | Android library | `com.pairspace.app.ui` | `com.pairspace.app.ui`: `Palette`/`Palettes`/`ThemeManager`/`BaseActivity` (`Theme.kt`), `Ui`, `Colorful`, `ImageDecode`, `MapCanvas`, `TickerView` (from `features.timers`), `CropView` + `PhotoCropperActivity` (from `features.cropper`), `ScreenCaptureGuard` (from `features.security`), `PlatformHooks` + `ScreenRoute`/`RouteGroup` + `Routes` (new); resources: `colors`, `values-night/colors`, `themes`, `values-night/themes`, `dimens`, `strings_core`/`strings_nav`, `splash_background`, `ic_logo` | The only place that decides how a screen looks and behaves chrome-wise (palette, theme mode, `FLAG_SECURE`, capture guard, crop screen, map canvas) plus the hook slots the shell fills. | `:core:common`, `:core:contracts`, `:core:data`, `:domain` |
| `:core:platform` | Android library | `com.pairspace.app.platform` | `com.pairspace.app.platform.security`: `AppLock`, `AppLockActivity`; `com.pairspace.app.platform.notify`: `CheckInReminders`, `CheckInReminderReceiver`, `CycleReminders`, `CycleReminderReceiver`, `CycleReminderNotifier`, `LocalNotifier`; `com.pairspace.app.platform.system`: `BootReceiver`, `WidgetRefresh` | Cross-cutting platform services that are neither UI nor storage: app lock, reminder alarms, boot resync and the (reflective) widget refresh dispatcher. | `:core:common`, `:core:contracts`, `:core:data`, `:core:ui`, `:domain` |
| `:feature:onboarding` | Android library | `com.pairspace.app.features.onboarding` | `features/splash/SplashActivity.kt`, `features/onboarding/*.kt` (Welcome, Login, Register, ProfileSetup, BindPartner) + its manifest entries (launcher) + `splash` strings | First-run journey: splash, sign-in/registration, profile setup, invite-code binding. | core stack (see §3.1) |
| `:feature:home` | Android library | `com.pairspace.app.features.home` | `features/main/MainActivity.kt`, `features/timers/TimersActivity.kt`, `features/chat/ChatActivity.kt` + `home_*`/`timer_*`/`chat_*` strings | The home tab and the two screens it opens directly: timers and chat. | core stack |
| `:feature:memories` | Android library | `com.pairspace.app.features.memories` | `features/memories/*.kt` (Memories, AddMemory, MemoryDetail, MemoryCalendar, MilestoneBadge), `features/stories/*.kt` (Stories, AddStory) + its strings | Journal, photo memories, memory calendar and daily stories with pinning/reactions. | core stack |
| `:feature:location` | Android library | `com.pairspace.app.features.location` | `features/location/*.kt` (LocationServices, PlaceAlert, LocationHistory, ActivityTracker, LiveTravel), `features/love/LoveMapActivity.kt` + its strings | Presence, places/geofences, location history, live travel and the love map. | core stack |
| `:feature:cycle` | Android library | `com.pairspace.app.features.cycle` | `features/cycle/CycleTrackerActivity.kt`, `CycleCareActivity.kt` + `cycle_*` strings | The private cycle tracker and care view (own reminder surface, own prefs). | core stack |
| `:feature:beta` | Android library | `com.pairspace.app.features.beta` | `features/money/*.kt`, `features/chores/*.kt`, `features/lists/ListsActivity.kt`, `features/decks/*.kt`, `features/lovelang/*.kt`, `features/games/*.kt` + its strings | The six local-only beta surfaces backed by the shared `pairspace_beta` store (money, chores, lists, decks, love languages, game night). | core stack |
| `:feature:roadmap` | Android library | `com.pairspace.app.features.roadmap` | `features/recipes/RecipesActivity.kt`, `features/gifts/*.kt`, `features/watchparty/*.kt`, `features/coworking/*.kt`, `features/pet/*.kt`, `features/repair/*.kt`, `features/albums/*.kt`, `features/capsules/*.kt`, `features/song/*.kt`, `features/postcards/*.kt`, `features/pairing/{PairingActivity,PeersActivity}.kt`, `res/values/strings_roadmap_{food,gifts,play,media}.xml` | The twelve Explore destinations, including the LAN pairing/peers screens; one module because they are one navigation surface, one risk profile and one resource group. | core stack, `:core:pairing` |
| `:feature:settings` | Android library | `com.pairspace.app.features.settings` | `features/settings/*.kt` (Settings, Profile, ProviderSettings, About), `features/hub/RoadmapHubActivity.kt`, `res/values/strings_roadmap_hub.xml` + `settings_*` strings | Operator settings, profile, provider configuration, About, and the Explore hub (navigation chrome rendered from the route registry). | core stack, `:core:platform` |
| `:feature:widget` | Android library | `com.pairspace.app.features.widget` | `features/widget/*.kt` (today: both providers + `WidgetRequestCodes.kt`), `res/layout/widget_*.xml`, `res/xml/*_widget_info.xml`, `widget_*` strings + the two exported receiver manifest entries | Both home-screen widget providers and their layouts: reads persistence, builds `RemoteViews`, nothing else. | core stack |
| `:app` | **application** | `com.pairspace.app` | `App.kt` (composition root), `RouteCatalog.kt`, `AndroidManifest.xml` (`<application>` attrs + permissions only), `BuildConfig` fields, `ic_launcher` mipmaps + foreground, `xml/backup_rules`, `xml/data_extraction_rules`, `xml/network_security_config`, `proguard-rules.pro` | Assembles the process: builds the object graph, installs `ServiceLocator`/`PlatformHooks`/`Routes`, owns the merged manifest, signing, versioning and the release R8 configuration. | all feature modules + `:core:platform`, `:core:ui`, `:core:data`, `:core:providers` |
| `:testing:sources` | **pure JVM**, test-only | — | `RepoRoot`, `ModuleSources` (new) | Locates the repository root and every module's source/res/manifest files so static contract tests keep working after the split. | — |

19 production modules + 1 test-only module (20 Gradle projects in total). `:feature:timers`, `:feature:chat`, `:feature:hub`,
`:feature:cropper`, `:feature:media`, `:feature:pairing` deliberately **do not exist as modules**
(see §8.1).

## 3. Dependency rules and cycle-breaking

### 3.1 Allowed arrows (anything else fails `ModuleBoundaryTest`)

```
:app            → any module
:feature:*      → :core:platform, :core:ui, :core:data, :core:providers, :core:contracts,
                  :core:pairing (roadmap only), :domain, :core:common
:core:platform  → :core:ui, :core:data, :core:contracts, :domain, :core:common
:core:ui        → :core:data, :core:contracts, :domain, :core:common
:core:providers → :core:data, :core:contracts, :domain, :core:common
:core:data      → :core:contracts, :core:crypto, :domain, :core:common
:core:contracts → :domain, :core:common
:core:pairing   → :domain, :core:common
:domain         → :core:common
:core:crypto    → :core:common
:core:common    → (nothing)
```

Hard rules:

- **R1** No `:feature:*` → `:feature:*` import, ever (not even a class literal, a string resource
  or an activity name).
- **R2** Nothing depends on `:app`; `:app` is a leaf at the top.
- **R3** `:domain`, `:core:common`, `:core:contracts`, `:core:pairing`, `:testing:sources`
  contain **no `import android.` / `import androidx.`** and no Android Gradle plugin.
- **R4** `:core:data` never imports `:core:ui` or `:core:platform`; `:core:ui` never imports
  `:core:platform` or `:core:providers`.
- **R5** A module declares every module whose types appear in its own code, even when the type is
  already transitive (use `implementation`; `api` only for `:core:contracts`, `:domain`,
  `:core:data`, `:core:ui` whose types are in public signatures).
- **R6** Only the `:app` module may contain `BuildConfig` references or a `namespace` equal to
  `com.pairspace.app`.

### 3.2 Cycle resolution — one row per real cycle

| Cycle | Resolution (exact seam) | New abstraction | Module receiving the contract |
|---|---|---|---|
| **C1** `App` ↔ `Repositories` | `Repositories` stops calling `App.instance`: constructor takes `beta: BetaStore`, `appContext: Context`, `filesDir: File`. The 6 call sites (`ListsStore(App.instance)` ×2, `MediaFiles.copy(App.instance, …)` ×3, `App.instance.betaExportJson()`) become injected values. | — | `:core:data` |
| **C2** `App` ↔ `features.*` | `App` keeps only *shell* knowledge: `:core:platform` objects (`AppLock`, `CheckInReminders`, `CycleReminders`, `WidgetRefresh`) and `:core:data` (`BetaStore`, `MediaFiles`). Feature packages are reached **only** through `Routes` + `PlatformHooks`, so no `import com.pairspace.app.features.*` remains in `:app` src (only in `RouteCatalog.kt`). | `AppServices`, `Routes`, `PlatformHooks` | `:core:data`, `:core:ui` |
| **C3** `ui` ↔ `features.security` | `BaseActivity` calls `PlatformHooks.appLock?.onScreenResumed(this)` / `onScreenPaused(this)` / `install(this)`; `:core:platform` installs the real `AppLock` implementation into the slot from `:app`. `AppLockActivity` moves into `:core:platform` and still extends `BaseActivity` (one-directional). | `AppLockGate` (in `:core:ui`) | `:core:ui` (slot) / `:core:platform` (impl) |
| **C4** `data` → `features.lists`, `features.media` | `BetaStore`, `MediaFiles`/`MediaKind`, `ListsStore` move **down** into `:core:data`; `ListRules`/`SharedItem` move **down** into `:domain`. No feature types remain in data. | — | `:core:data`, `:domain` |
| **C5** `providers` ↔ `data` | Capability interfaces move to `:core:contracts`; `Repositories.storage: StorageProvider` now types against contracts, so `:core:data` no longer imports `:core:providers`. Provider *implementations* stay in `:core:providers` and depend on data. | `ProviderRegistry` receives `notifier: Notifier` (and `LocalNotifier`) from `:app` instead of constructing `features.notify.LocalNotifier`. | `:core:contracts` |
| **C6** `providers` → `MapStyleStore` | `MapStyleStore` moves into `:core:providers` itself (it is provider configuration, not a location screen) and reads `MapStyle` from `:core:contracts`. | `MapStyle`/`MapStyleAccessor` in contracts | `:core:contracts` |
| **C7** `ui` ↔ `providers` | `TileDiskCache` moves to `:core:data` and implements the new `TileCache` interface from contracts; `MapCanvas` takes `TileCache` (no provider import). `MapStyle` leaves `ui` for contracts. `:core:ui` then depends on contracts+data only. | `TileCache` | `:core:contracts` |
| **C8** `features.*` ↔ `features.*` | Three mechanisms, no exceptions: **(a)** shared widgets → `:core:ui` (`TickerView`, `CropView`, `PhotoCropperActivity`, `ScreenCaptureGuard`); **(b)** shared data helpers → `:core:data`/`:domain` (`BetaStore`, `ListsStore`, `ListRules`, `MediaFiles`, pure math); **(c)** navigation → `Routes` registry. `WidgetRefresh` moves to `:core:platform` and is reached through `PlatformHooks.widgets`. | `ScreenRoute`, `RouteGroup`, `Routes`, `WidgetRefresher`, `Crop` helper | `:core:ui` |
| **C9** implicit `App` init order | `App.onCreate` becomes an explicit, ordered composition root; `ServiceLocator.install(this)` is the first statement after `super.onCreate()`, then stores, then providers, then `PlatformHooks`/`Routes`, then `AppLock.installGate`. Enforced by a source-order test (§6 R7). | `ServiceLocator` | `:core:data` |
| **C10** `domain` → `core` | Layer order fixed by construction: `:core:common` is the pure bottom (`Outcome`, `Clock`, `Ids`, `TimeFmt`, `Validation`, `Logx`); `:domain` depends on it and on nothing else. `domain/Json.kt` stays in `:domain` (only `DoodlePayload` uses it today). | — | `:core:common` |

### 3.3 The four abstractions that replace the singleton soup

```kotlin
// :core:data — what the process provides. :app implements it; nobody casts Context to App.
interface AppServices {
    val settings: SettingsStore
    val repos: Repositories
    val providers: ProviderRegistry        // type erasure: see note below
    val beta: BetaStore
    val io: ExecutorService
    val appInfo: AppInfo                 // version name/code, from BuildConfig in :app
}

object ServiceLocator {
    private var installed: AppServices? = null
    fun install(services: AppServices) { installed = services }
    fun require(): AppServices = installed ?: error("AppServices not installed")
    fun settings(): SettingsStore = require().settings
    fun repos(): Repositories = require().repos
    fun io(): ExecutorService = require().io
}
```

Note on `providers`: `ProviderRegistry` lives in `:core:providers`, and `:core:data` must not
depend on it (R4). `AppServices` therefore exposes it as `Any`/a narrow interface
`ProviderAccess` declared in `:core:contracts` (`fun provider(id: String): Any?`,
`val storage: StorageProvider`, `val notifier: Notifier`, `val mapStyles: MapStyleAccessor`),
which `ProviderRegistry` implements. Screens keep `app.providers.storage` etc. through
`ProviderAccess`; only `:app` and the provider settings screen see the concrete registry type.

```kotlin
// :core:ui — slots the shell fills. All nullable: a missing implementation degrades, never crashes.
interface AppLockGate {
    fun install(application: Application)
    fun onScreenResumed(activity: Activity)
    fun onScreenPaused(activity: Activity)
    fun requireUnlock(activity: Activity)
}
interface WidgetRefresher { fun requestAll(context: Context) }
interface CropRequest { fun start(activity: Activity, targetPath: String, aspect: CropAspect) }

object PlatformHooks {
    @Volatile var appLock: AppLockGate? = null
    @Volatile var widgets: WidgetRefresher? = null
    @Volatile var crop: CropRequest? = null
    @Volatile var appInfo: AppInfo = AppInfo("", 0)     // replaced by :app in onCreate
}

// :core:ui — navigation without feature-to-feature imports.
enum class RouteGroup { HOME, CONNECTION, MEDIA, PLAY; }

interface ScreenRoute {
    val id: String                       // stable, pinned by RoadmapNavContractTest
    val group: RouteGroup
    val order: Int
    fun title(context: Context): CharSequence      // resolves the owning module's R.string
    fun subtitle(context: Context): CharSequence   // blank when the tile has none
    fun intent(context: Context): Intent
}

object Routes {
    @Volatile private var all: Map<String, ScreenRoute> = emptyMap()
    fun install(routes: List<ScreenRoute>) { all = routes.associateBy { it.id } }
    fun byId(id: String): ScreenRoute? = all[id]
    fun group(group: RouteGroup): List<ScreenRoute> = all.values.filter { it.group == group }.sortedBy { it.order }
    fun open(context: Context, id: String, vararg extras: Pair<String, String>) { /* … */ }
}
```

`RouteCatalog.kt` (the only file in `:app` that names feature classes) is a ~40-line list:

```kotlin
object RouteCatalog {
    fun all(): List<ScreenRoute> = listOf(
        RecipesRoute, GiftsRoute, WatchPartyRoute, CoWorkingRoute, PetRoute, RepairRoute,
        AlbumsRoute, CapsulesRoute, SongRoute, PostcardsRoute, PairingRoute, PeersRoute,
    )
}
```

Each feature module exposes exactly one `object <Name>Route : ScreenRoute` in its
`route/` package. That object is the module's **public API**; everything else in the module is
`internal` where the compiler allows it.

## 4. Gradle mechanics

### 4.1 `src/settings.gradle.kts` (target)

```kotlin
pluginManagement {
    repositories {
        maven { url = uri(rootDir.resolve("local-m2")) }   // vendored, offline
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    resolutionStrategy {
        eachPlugin {
            when (requested.id.id) {
                // Plugin markers are not vendored; redirect the id to the vendored module jar.
                "com.android.application", "com.android.library" ->
                    useModule("com.android.tools.build:gradle:${requested.version}")
                "org.jetbrains.kotlin.jvm" ->
                    useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:${requested.version}")
            }
        }
    }
}
// foojay-resolver-convention stays absent (offline).

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        maven { url = uri(rootDir.resolve("local-m2")) }
        google()
        mavenCentral()
    }
}

rootProject.name = "PairSpace"
include(
    ":app",
    ":core:common", ":core:crypto", ":core:contracts", ":core:pairing",
    ":domain", ":core:data", ":core:providers", ":core:ui", ":core:platform",
    ":feature:onboarding", ":feature:home", ":feature:memories", ":feature:location",
    ":feature:cycle", ":feature:settings", ":feature:beta", ":feature:roadmap",
    ":feature:widget",
    ":testing:sources",
)
```

Verified feasibility facts for this file (checked in the checkout at snapshot time):

- `local-m2/com/android/tools/build/gradle/9.5.0` exists (AGP includes the library plugin; only
  the *plugin marker* is missing, which `useModule` bypasses).
- `local-m2/org/jetbrains/kotlin/kotlin-gradle-plugin/2.2.10/…-gradle813.jar` exists and its
  `META-INF/gradle-plugins/` contains `org.jetbrains.kotlin.jvm.properties`, so the pure-JVM
  plugin id resolves offline through the same `useModule` redirect.
- `local-m2/junit/junit/4.13.2` exists; no other test library is needed.
- `org.gradle.java.installations.auto-download=false` and `org.gradle.configuration-cache=false`
  stay as they are; `org.gradle.parallel=true` stays (more valuable with 20 modules).

### 4.2 `src/build.gradle.kts` (target, root)

```kotlin
plugins {
    id("com.android.application") version "9.5.0" apply false
    id("com.android.library") version "9.5.0" apply false
    id("org.jetbrains.kotlin.jvm") version "2.2.10" apply false
}
```

`org.jetbrains.kotlin.android` is still never applied anywhere (AGP 9.5 built-in Kotlin).

### 4.3 Android library template (`<module>/build.gradle.kts`)

Duplicated per module on purpose (no `buildSrc`, no convention plugins: see §8.1). Replace
`<ns>` and the dependency list.

```kotlin
plugins { id("com.android.library") }

android {
    namespace = "<ns>"
    compileSdk = 34
    defaultConfig { minSdk = 29 }                 // targetSdk belongs to :app only
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { buildConfig = false }
    testOptions { unitTests.isReturnDefaultValues = true }
    lint {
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
    implementation(project(":core:common"))
    /* … only the arrows allowed in §3.1 … */
    testImplementation("junit:junit:4.13.2")
}
```

No `targetSdk`, `applicationId`, `versionCode`, `signingConfigs` or `isMinifyEnabled` in a
library module.

### 4.4 Pure JVM template (`<module>/build.gradle.kts`)

```kotlin
plugins { id("org.jetbrains.kotlin.jvm") }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core:common"))
    testImplementation("junit:junit:4.13.2")
}
```

**Never call `jvmToolchain(17)`** — Gradle would try to provision or locate a toolchain
(`auto-download=false` makes that a hard failure). The daemon JVM is pinned to JDK 17 by
`src/build.ps1` through `$GRADLE_USER_HOME/gradle.properties`, and `sourceCompatibility` +
`jvmTarget` are what the compiler honours.

### 4.5 Tests: where each test lives

| Test kind | Module | Notes |
|---|---|---|
| Pure rule tests (`PresenceTest`, `CycleEdgeTest`, `MealPlanTest`, `PetStateTest`, `JourneysTest`, `AlbumsTest`, `CropMathTest`, `CalendarMonthGridTest`, `ExpenseSplitTest`, `ChoreRotationTest`, `SharedListsTest`, `QuestionDeckTest`, `LoveTankTest`, `GameDeckTest`, `GiftVaultTest`, `CapsuleLockTest`, `PostcardRulesTest`, `LockScreenTest`, `WidgetRedactionTest`, `TimerFormatTest`, `DomainRulesTest`, `DomainEdgeTest`, `RoutePositionTest`, `ActivityLabelTest`, `InboxTextTest`, `CurrencyCatalogTest`, `RecipeDraftTest`, `CyclePeriodEndTest`, `CycleReminderPolicyTest`, …) | `:domain/src/test/java/…` | Plain JUnit 4, no Android stubs, fastest feedback loop. |
| Common primitives (`TimeFmtTest`, `IdsOutcomeTest`, `ValidationEdgeTest`) | `:core:common` (+ `:core:crypto` for `ValidationAndCryptoTest`, `CryptoEdgeTest`) | |
| Pairing protocol (`PairingCryptoTest`, `PairingCodeTest`, `FrameCodecTest`, `ReplayWindowTest`, `SyncMergeTest`, `LanTransportTest`) | `:core:pairing/src/test/java/…` | Includes the loopback end-to-end run: still plain JVM, still offline (localhost socket). |
| Store/cache tests (`TileDiskCacheTest`, any future `BetaStore`/`ListsStore` test) | `:core:data/src/test/java/…` | Android unit test variant (`testDebugUnitTest`) with `isReturnDefaultValues = true`. |
| **Static contract tests** (`ManifestContractTest`, `ExportDeleteContractTest`, `ExportDeleteGapTest`, `NetworkPolicyTest`, `NoTrackingSdkTest`, `WidgetRouteContractTest`, `WidgetDeepLinkTest`, `WidgetKeyguardContractTest`, `RoadmapNavContractTest`, `RoadmapPlayScreenContractTest`, `SecurityFixContractTest`, `Phase1SchemaContractTest`, `HttpJsonContractTest`, and the new `ModuleBoundaryTest`) | **stay in `:app/src/test/java/…`** | They read sources across the whole repository; keeping them in one place means one path helper, one writer, no per-module duplication. `:app` gets `testImplementation(project(":testing:sources"))`. |
| Behaviour tests needing a real `Context` | none today (no Robolectric is vendored) | If one is ever added, it stays in the module it tests. |

Source-set mapping is the default AGP layout (`src/main/java`, `src/main/res`,
`src/main/AndroidManifest.xml`, `src/test/java`). No `sourceSets { srcDirs += … }` tricks are
allowed — they break module ownership and Gradle up-to-date checks.

`src/app/src/main/res` → split by ownership (§4.6). `:domain`/`:core:*` pure modules get no
`res/` and no manifest.

### 4.6 Resources: ownership, R classes, collisions

`android.nonTransitiveRClass=true` is already set, so **each module gets its own `R`** and a
moved file must import the R class of the module that owns the resource. Rules:

1. One resource **name** is declared in exactly one module. Names are global at link time; a
   duplicate across two libraries is resolved silently by dependency order, which is how
   string/colour drift starts. `ModuleBoundaryTest` fails on any duplicate.
2. A resource used by **one** module lives in that module.
3. A resource used by **more than one** module moves **down** to `:core:ui`
   (`strings_core.xml` for generic actions `cancel`/`delete`/`save`/`close`/`done`,
   `strings_nav.xml` for feature titles/subtitles and `hub_entry_*` labels that the hub,
   settings and home all read). Features may import `com.pairspace.app.ui.R`; the opposite
   direction is forbidden.
4. Manifest-only attributes owned by the shell (`app_name`, `ic_launcher`) stay in `:app`;
   manifest-only attributes owned by a screen move with that screen's module (widget labels →
   `:feature:widget`).
5. `:app` keeps `res/xml/network_security_config.xml` (security invariant, read by
   `NetworkPolicyTest`), `res/xml/backup_rules.xml`, `res/xml/data_extraction_rules.xml` and the
   launcher icon.

Current resource files map as follows:

| Current file | New owner |
|---|---|
| `values/colors.xml`, `values-night/colors.xml` | `:core:ui` |
| `values/themes.xml`, `values-night/themes.xml` | `:core:ui` (incl. `Theme.PairSpace`, `.Dark`, `.Splash`) |
| `values/dimens.xml` | `:core:ui` |
| `drawable/ic_logo.xml`, `drawable/splash_background.xml` | `:core:ui` (`splash_background` because `Theme.PairSpace.Splash` references it) |
| `values/strings.xml` (264) | split: `:core:ui/strings_core.xml` + `strings_nav.xml`, then per-module remainder (`:feature:home`, `:feature:memories`, `:feature:settings`, `:feature:beta`, `:feature:location`, `:feature:cycle`, `:feature:onboarding`, `:feature:widget`) |
| `values/strings_roadmap_hub.xml` (21) | `:feature:settings` (hub) |
| `values/strings_roadmap_food.xml` (70), `strings_roadmap_gifts.xml` (49), `strings_roadmap_play.xml` (178), `strings_roadmap_media.xml` (123) | `:feature:roadmap` |
| `layout/widget_couple*.xml`, `layout/widget_days_together*.xml`, `xml/couple_widget_info.xml`, `xml/days_together_widget_info.xml` | `:feature:widget` |
| `mipmap-anydpi-v26/ic_launcher.xml`, `drawable/ic_launcher_foreground.xml` | `:app` |
| `xml/backup_rules.xml`, `xml/data_extraction_rules.xml`, `xml/network_security_config.xml` | `:app` |

Note the pre-existing asymmetry this exposes: the hub tile **titles** live in the four roadmap
string files while some **subtitles** live in `strings_roadmap_hub.xml`. The route registry
fixes it without renaming any string: each `ScreenRoute` resolves its own title/subtitle from its
own module's R, and the hub renders whatever the registry returns. Strings are not renamed and
their values do not change.

### 4.7 Manifest distribution

Library manifests exist per module and use **fully-qualified** component names. A relative name
(`.features.recipes.RecipesActivity`) inside a library resolves against that library's
namespace, not the app's, and would silently point at
`com.pairspace.app.features.roadmap.features.recipes.RecipesActivity` — a crash at launch, not a
compile error. This is the single most dangerous mechanical detail of the whole programme.

| Module | Manifest content |
|---|---|
| `:app` | `<application android:name=".App" …>` attributes only + all 10 `<uses-permission>` + nothing else |
| `:feature:onboarding` | `SplashActivity` with `MAIN`/`LAUNCHER`, `exported="true"`, `@style/Theme.PairSpace.Splash`; the five onboarding activities `exported="false"` |
| `:feature:home` | `MainActivity`, `TimersActivity`, `ChatActivity` |
| `:feature:memories` | `MemoriesActivity`, `AddMemoryActivity`, `MemoryDetailActivity`, `MemoryCalendarActivity`, `StoriesActivity`, `AddStoryActivity` |
| `:feature:location` | `LocationServicesActivity`, `PlaceAlertActivity`, `LocationHistoryActivity`, `LoveMapActivity` |
| `:feature:cycle` | `CycleTrackerActivity`, `CycleCareActivity` |
| `:feature:settings` | `SettingsActivity`, `ProfileActivity`, `ProviderSettingsActivity`, `AboutActivity`, `RoadmapHubActivity` |
| `:feature:beta` | `ExpensesActivity`, `ChoresActivity`, `ListsActivity`, `QuestionDeckActivity`, `LoveLanguageActivity`, `GameNightActivity` |
| `:feature:roadmap` | the 12 destination activities (incl. `PairingActivity`, `PeersActivity`) |
| `:feature:widget` | the 2 exported receivers + `APPWIDGET_UPDATE` filters + `android.appwidget.provider` meta-data |
| `:core:platform` | `AppLockActivity`; `CheckInReminderReceiver`, `CycleReminderReceiver` (`exported="false"`); `BootReceiver` (`exported="false"`, four actions) |
| `:core:ui` | `PhotoCropperActivity` (`exported="false"`) |

Exported set, intent filters, permission list and the `exported` flags are **unchanged**; only
the file that declares them changes. `ManifestContractTest` is adapted to read every module
manifest (§4.8) and keeps its exact pins.

### 4.8 `:testing:sources` (keeps the static contracts alive)

The 12 static contract tests currently resolve files with
`File(workingDir, "src/main/…")` / `File(workingDir, "app/src/main/…")` and hard-coded paths such
as `java/com/pairspace/app/features/widget/CoupleWidgetProvider.kt`. After the split those paths
are wrong in every module. Replace all of it with one helper module:

```kotlin
// :testing:sources
object RepoRoot {
    /** Nearest ancestor of the test working directory that contains settings.gradle.kts. */
    fun dir(): File
}

object ModuleSources {
    fun moduleDirs(): List<String>                       // parsed from settings.gradle.kts include(...)
    fun kotlin(module: String): List<File>               // src/<module>/src/main/java/**/*.kt
    fun allMainKotlin(): List<File>
    fun source(anyRelativePath: String): File            // java/com/pairspace/app/<x>.kt, resolved across modules
    fun res(module: String, relative: String): File
    fun allResValues(): List<File>
    fun manifests(): List<File>                          // every module manifest, app first
    fun mergedManifestElement(): Element                 // all manifests joined under one synthetic root
}
```

Every contract test keeps its assertions verbatim and only swaps `mainFile(…)`/`source(…)` for
`ModuleSources.*`. Test working directory note: Gradle runs unit tests with the **module**
directory as working dir (`src/app`, `src/domain`, …), which is exactly why `RepoRoot` walks up
instead of assuming a depth.

### 4.9 R8 / ProGuard

- `:app` keeps `isMinifyEnabled = true`, `isShrinkResources = true` and
  `proguard-rules.pro` with `-keepattributes SourceFile,LineNumberTable`.
- Component keep rules are generated by AGP from the **merged** manifest; every activity,
  receiver and provider is kept automatically regardless of which module declares it.
- One real reflection seam exists today: `WidgetRefresh.requestCouple` does
  `Class.forName("com.pairspace.app.features.widget.CoupleWidgetProvider")` and then reflects
  `requestUpdate(Context)`. `:core:platform/src/main/consumer-rules.pro` must pin it:

  ```proguard
  -keep class com.pairspace.app.features.widget.CoupleWidgetProvider {
      public static void requestUpdate(android.content.Context);
  }
  -keepclassmembers class com.pairspace.app.features.widget.CoupleWidgetProvider$Companion {
      public final void requestUpdate(android.content.Context);
  }
  ```

  Without this the release build is free to rename/remove the method and widget refresh quietly
  stops working while debug builds look fine — verify in the release mapping file (§6 R6).
- Library modules add no other keep rules; do not add blanket `-keep com.pairspace.app.**`.

### 4.10 `:app` after wave 5 (thin shell, ≤ 8 files)

`App.kt` (Application + `AppServices` implementation + `wipeAllData`), `RouteCatalog.kt`,
`BuildConfig` (via `android { defaultConfig { buildConfigField(…) } }`), `AndroidManifest.xml`,
`res/` (launcher icon, backup/network xml, `app_name`), `proguard-rules.pro`, `build.gradle.kts`.
`main()` order inside `App.onCreate`:

```kotlin
super.onCreate()
ServiceLocator.install(this)                    // 1
Logx.sink = AndroidLogSink                      // 2
db = AppDb(this)                                // 3
settings = SettingsStore(this, operatorDefaultsFromBuildConfig())   // 4
beta = BetaStore(this)                          // 5
io = Executors.newFixedThreadPool(3)            // 6
repos = Repositories(db, settings, SystemClock, beta, this, filesDir) // 7
providers = ProviderRegistry(settings, repos, SystemClock, filesDir, this, LocalNotifier(this)) // 8
PlatformHooks.appInfo = AppInfo(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE) // 9
PlatformHooks.widgets = WidgetRefresherPlatform  // 10  (:core:platform)
PlatformHooks.appLock = AppLockGatePlatform      // 11  (:core:platform)
Routes.install(RouteCatalog.all())               // 12
AppLock.installGate(this)                        // 13
```

### 4.11 `src/build.ps1` stays the only gate

Two edits, both in the invocation section:

1. Run the pure-JVM test tasks explicitly (root `testDebugUnitTest` does not reach
   `kotlin("jvm")` modules, and root `test` would also run release unit-test variants twice):

   ```
   $jvmTests = ":core:common:test", ":core:contracts:test", ":domain:test",
               ":core:pairing:test", ":testing:sources:test"
   & $gradle --offline --console=plain --no-watch-fs clean assembleDebug `
       testDebugUnitTest assembleRelease @jvmTests
   & $gradle --offline --console=plain --no-watch-fs lintDebug
   ```

2. Add a fail-fast invariant: every module that a pure-JVM plugin is applied to must appear in
   `$jvmTests`, and every `include(...)` in `settings.gradle.kts` must exist on disk. A module
   whose tests nobody runs is worse than a failing test.

Nothing else changes: the APK paths
(`src/app/build/outputs/apk/{debug,release}/…`, `artifacts/pairspace-debug.apk`), the
`aapt2 dump xmltree` release checks (`debuggable` absent, `dataExtractionRules` present), the
`foojay` guard and the vendored-AGP guard all keep working because `:app` stays the application
module. Optional: add one more post-build assertion — grep `app/build/outputs/mapping/release/mapping.txt`
for `com.pairspace.app.features.widget.CoupleWidgetProvider -> com.pairspace.app.features.widget.CoupleWidgetProvider`
(the R8 reflection pin, §4.9).

### 4.12 Offline rules that the split must not bend

- Do not add any artifact to `src/local-m2` for this programme. Everything needed is already
  vendored (AGP 9.5.0, KGP 2.2.10 + stdlib, JUnit 4.13.2).
- Do not add `org.gradle.toolchains.foojay-resolver-convention`, do not add
  `gradle/gradle-daemon-jvm.properties`, do not call `jvmToolchain`.
- Do not switch `PREFER_SETTINGS`, do not add a repository, do not enable the configuration
  cache (`org.gradle.configuration-cache=false` stays: AGP offline + 20 modules + agents is not a
  good place to discover configuration-cache incompatibilities).
- `--offline --no-watch-fs` stay in every command.

## 5. Waves (bottom-up, each wave ends green)

**Rule 0 for every wave:** start only from a green tree (`.\build.ps1` passes, `git status`
clean or the in-flight change committed), move files with `git mv` so history follows, and end
with the full gate. **Rule 1:** no wave performs a behaviour change — the only permitted edits
inside a moved file are the listed "seam edits" (imports, constructor parameters, hook calls,
package declarations). Everything else must be byte-identical, which the reviewer verifies with
`git diff -M --stat` (moved files show as `R100`) plus `git diff -M` for the handful of seam files.

Wave 0 is the only wave that adds a module without moving code; wave 5 is the only wave that
deletes code from `:app` without creating a module.

**Tests run in every wave** (no wave is allowed to skip any of these): the whole `.\build.ps1`
sequence (`clean assembleDebug testDebugUnitTest assembleRelease lintDebug`), the explicit
pure-JVM task list of §4.11, and — after wave 2 — `:domain:test` / `:core:pairing:test` plus the
`:app` static contracts. A wave whose move touches `res/` or a manifest additionally runs
`assembleRelease` and the `aapt2 dump xmltree` checks from `build.ps1` in the same run.

**Why this order differs from the obvious sketch** (wave 1 = common + crypto + ui, wave 3 =
data): `:core:ui`'s `BaseActivity` needs `AppServices` (`settings`, `repos`, `providers`, `io`)
and `Palette` needs `ThemeMode`/`BackendMode`, so a `:core:ui` that is complete in wave 1 would
have to duplicate those types or keep casting `application as App` until wave 3. Splitting
`:core:ui` into a resource-free first slice (wave 1d) and a shell-aware completion (wave 3c)
needs no temporary duplicate of `App` or `Repositories`, which is strictly less risk than the
other order. `:core:contracts` is introduced in wave 1 because every later module depends on
those interfaces and adding them afterwards would mean editing already-moved files twice.

---

### Wave 0 — skeleton (no code moves)

**Goal:** 20 compiling modules with empty source sets, so waves 1–5 only ever move files.

Moves: none.

Files created:

- `src/settings.gradle.kts` — the include list and the two `useModule` branches (§4.1).
- `src/build.gradle.kts` — the three `apply false` plugin declarations (§4.2).
- 19 × `<module>/build.gradle.kts` from §4.3/§4.4 (one per module; `:app` keeps its current file).
- `src/testing/sources/build.gradle.kts` + `src/testing/sources/src/main/java/…/RepoRoot.kt`,
  `ModuleSources.kt`.
- `src/app/src/test/java/com/pairspace/app/ModuleBoundaryTest.kt` (assertions from §7.3; at this
  wave it only checks module existence, unique namespaces, allowed `project(":…")` edges).

API frozen: nothing (no production code touched).

Verify: `.\build.ps1` passes and `gradle projects` lists 20 modules; `:app` still produces the
same APK with the same manifest (compare `aapt2 dump xmltree` before/after).

Expected breakages: none. If AGP 9.5 or KGP 2.2.10 refuses to coexist in one build (the one real
unknown in this plan), stop and switch to **fallback B**: every module becomes
`com.android.library`, purity is enforced by `ModuleBoundaryTest` (no `import android.`) instead
of by the plugin. Fallback B costs one wave but keeps the dependency graph and every later wave
identical.

Rollback: `git revert` the wave-0 commit (it adds only build files).

---

### Wave 1 — `:core:common`, `:core:crypto`, `:core:contracts`, `:core:ui` (first slice)

**1a `:core:common`** (pure JVM)
- Moves: `core/Core.kt` split into `Outcome.kt`, `Clock.kt`, `Ids.kt`, `TimeFmt.kt`,
  `Logx.kt`; `core/Validation.kt`. Packages unchanged (`com.pairspace.app.core`), so **no import
  churn anywhere**.
- Seam edit (only one): `Logx` loses `android.util.Log` and becomes
  `object Logx { @Volatile var sink: LogSink = LogSink.Noop; fun d(..); fun w(..) }` +
  `interface LogSink`. `App.onCreate` installs an Android sink (2nd statement).
- Tests: `TimeFmtTest`, `IdsOutcomeTest`, `ValidationEdgeTest` move to
  `src/core/common/src/test/java/…` (packages unchanged).
- API frozen: `Outcome.Ok/Err/map/valueOrNull`, `Clock`, `SystemClock`, `Ids`, `TimeFmt`,
  `Validation`, `Logx.d/w`, `LogSink`.
- Expected breakage: a unit test that asserts logcat output (none exists). `Logx` call sites are
  unchanged.

**1b `:core:crypto`** (Android library)
- Moves: `core/TokenCipher.kt`, `core/FieldCipher.kt`, `core/Crypto.kt` (packages unchanged).
- Tests: `ValidationAndCryptoTest`, `CryptoEdgeTest` → `src/core/crypto/src/test/java/…`.
- API frozen: `TokenCipher.encrypt/decrypt/encryptField/decryptField/isEncrypted/deleteKeys`,
  `FieldCipher.*`, `Crypto.hashPassword/verifyPassword/newSalt`.
- Expected breakage: none (keystore code needs a device, tests use pure helpers only).

**1c `:core:contracts`** (pure JVM)
- Moves: `providers/Providers.kt` → `contracts/Providers.kt` with package
  `com.pairspace.app.contracts`; `MapStyle` + `MapStyleAccessor` out of `ui/MapCanvas.kt`
  (package `com.pairspace.app.contracts`).
- New: `TileCache`, `OperatorDefaults(apiBaseUrl, apiProvider, mapTileUrl)`,
  `AppInfo(versionName, versionCode)`, `ProviderAccess`, `PeerStore`.
- Seam edits: ~10 import lines (`providers/LocalProviders.kt`, `providers/RemoteProviders.kt`,
  `data/Repositories.kt`, `ui/MapCanvas.kt`, `features/location/*`, `features/cropper/*`,
  `features/notify/*`, `features/memories/*`).
- API frozen: the seven capability interfaces (identical signatures), `MapStyle`, `MapStyleAccessor`.

**1d `:core:ui` first slice** (Android library)
- Moves: `ui/Ui.kt`, `ui/Colorful.kt`, `ui/ImageDecode.kt`, `ui/MapCanvas.kt`,
  `features/timers/TickerView.kt` → `ui`, `features/cropper/CropView.kt` → `ui`.
- **Deferred to wave 3 (by design):** `ui/Theme.kt` (needs `AppServices`) and all `res/`
  (nothing moved in 1d uses resources).
- Seam edits: `MapCanvas` takes `tileCache: TileCache` instead of `providers.TileDiskCache`
  (2 call sites + the field type); packages of `TickerView`/`CropView` become
  `com.pairspace.app.ui` (import updates in `features/{coworking,repair,watchparty}` and
  `features/cropper`).
- API frozen: `Palette`/`Palettes` not yet (wave 3), `Ui`, `Colorful`, `ImageDecode`, `MapCanvas`,
  `MapTileProvider` consumption, `TickerView`, `CropView`.
- Tests: none move (no ui tests exist).
- Expected breakage: `ui.MapStyle` moved in 1c while `MapCanvas`/`MapStyleStore` still use it —
  import edits, no behaviour change.

**Gate for wave 1:** `.\build.ps1` plus `:core:common:test`, `:core:crypto:test` green with the
same test count as the `:app` classes they replace. Rollback tag `mod/wave-1`.

---

### Wave 2 — `:domain` and `:core:pairing`

**2a `:domain`** (pure JVM)
- Moves: `domain/**` (36+ files, package unchanged) + pure feature helpers, repackaged to
  `com.pairspace.app.domain`: `features/cropper/CropMath.kt`, `features/recipes/RecipeDraft.kt`,
  `features/memories/CalendarGrid.kt`, `features/memories/MemoryAuthor.kt`,
  `features/lists/ListRules.kt` (`SharedItem` + `ListRules`).
- Tests: every pure rule test listed in §4.5 moves to `src/domain/src/test/java/…`
  (`CropMathTest`, `RecipeDraftTest`, `CalendarMonthGridTest` join them).
- API frozen: every `domain` object/data class as it exists at wave start plus
  `CropMath`, `RecipeDraft`, `CalendarGrid`, `MemoryAuthor`, `ListRules`, `SharedItem`.
- Seam edits: ~8 screens re-point imports (`CropMath`, `RecipeDraft`, `ListRules`, `SharedItem`);
  `data/Repositories.kt` re-points `ListRules`/`SharedItem`.
- Expected breakage: repackaging these five helpers is the first real import churn of the
  programme; every hit is a one-line import.

**2b `:core:pairing`** (pure JVM)
- Moves: `pairing/**` (8 files incl. `PairingQrPayload.kt`, package unchanged) and their six
  tests to `src/core/pairing/src/test/java/…`.
- API frozen: `LanTransport`, `LanConfig`, `LanMode`, `PairRole`, `Invite`, `PeerHandshake`,
  `PeerInfo`, `SyncConflict`, `SyncReport`, `ConflictChoice`, `PairingEnvironmentRegistry`,
  `PairingCrypto`, `PairingCode`, `Sas`, `FrameCodec`, `ReplayWindow`, `SyncMerge`,
  `PeerDirectory`, `PairingQrPayload`.
- The **v7 persistence seam** is introduced here, not in a feature: `PeerStore` (contracts) is
  the interface the future `peers` table implements in `:core:data`; `PeerDirectory` consumes it.
  No `peers` table is added in this programme (it stays v7 work per `PROJECT_INDEX.md` §6).
- Expected breakage: `features/pairing` imports stay valid because the pairing package does not
  change; `SyncMerge`/`LanTransport` tests run without Android stubs for the first time.

**Gate:** `.\build.ps1` + `:domain:test` + `:core:pairing:test`. The JVM suite, not the UI, is
now the primary safety net. Rollback tag `mod/wave-2`.

---

### Wave 3 — the Android spine: `:core:data`, `:core:providers`, `:core:ui` (completion)

**3a `:core:data`**
- Moves: `data/Db.kt`, `data/Repositories.kt`, `data/SettingsStore.kt`;
  `features/beta/BetaStore.kt` → `data/BetaStore.kt` (package `com.pairspace.app.data`);
  `features/media/MediaFiles.kt` → `data/MediaFiles.kt`; `features/lists/ListsStore.kt` →
  `data/ListsStore.kt`; `TileDiskCache` out of `providers/LocalProviders.kt` →
  `data/TileDiskCache.kt` (implements `TileCache`).
- New: `AppServices.kt`, `ServiceLocator.kt`.
- Seam edits (the wave's risk centre):
  - `SettingsStore(context)` → `SettingsStore(context, defaults: OperatorDefaults)`; the two
    `com.pairspace.app.BuildConfig.DEFAULT_*` reads become `defaults.apiBaseUrl` /
    `defaults.mapTileUrl`.
  - `Repositories(db, settings, clock)` → `(db, settings, clock, beta, appContext, filesDir)`;
    the six `App.instance` uses become the injected values.
  - `Repositories.storage` typed `StorageProvider` (contracts) — unchanged behaviour.
  - `App.onCreate` constructs `BetaStore`/`OperatorDefaults`/`Repositories` and installs
    `ServiceLocator`.
  - `features/beta` screens and the three roadmap screens that used `MediaFiles`/`ListsStore`
    re-point imports.
- API frozen: `AppDb` schema constants + `TABLES`, `Repositories` public surface (unchanged
  method names — this is deliberate: the export/wipe contracts are pinned to it), `SettingsStore`
  properties, `BetaStore`, `MediaFiles`/`MediaKind`, `ListsStore`, `AppServices`, `ServiceLocator`.
- Tests: `TileDiskCacheTest` moves to `:core:data/src/test`; `ExportDelete*`,
  `Phase1SchemaContractTest` stay in `:app` and gain the path helper.

**3b `:core:providers`**
- Moves: `providers/LocalProviders.kt` (minus `TileDiskCache`), `providers/RemoteProviders.kt`,
  `features/location/MapStyleStore.kt` → `providers/MapStyleStore.kt` (package
  `com.pairspace.app.providers`).
- Seam edits: `ProviderRegistry` takes `notifier: Notifier` (no `features.notify.LocalNotifier`
  import); `MapStyleStore` builds `TemplateMapTileProvider` from contracts types; the four
  screens using `MapStyleStore` re-point imports and read it through `ProviderAccess`/registry.
- API frozen: `ProviderRegistry` properties (`settings`, `repos`, `auth`, `analytics`, `weather`,
  `map`, `mapStyles`, `storage`, `notifier`, `backend`), `MapStyleStore`.

**3c `:core:ui` completion**
- Moves: `ui/Theme.kt` (Palette/Palettes/ThemeManager/BaseActivity) → `:core:ui`;
  `features/security/ScreenCaptureGuard.kt` → `ui/ScreenCaptureGuard.kt`;
  `features/cropper/PhotoCropperActivity.kt` → `ui/PhotoCropperActivity.kt`;
  `res/` per §4.6 (colors, night colors, themes, night themes, dimens, `strings_core.xml`,
  `strings_nav.xml`, `splash_background`, `ic_logo`).
- New: `PlatformHooks.kt`, `ScreenRoute.kt` (+`RouteGroup`, `Routes`), `Crop.kt` helper.
- Seam edits: `BaseActivity` drops `application as App` for `ServiceLocator.require()`, drops
  `import features.security.AppLock` for `PlatformHooks.appLock?`, keeps `settings`/`repos`
  accessors via `AppServices`; `App` implements `AppServices` and installs the hooks (null in
  this wave); every screen that used `com.pairspace.app.R` for a moved resource gets
  `import com.pairspace.app.ui.R`; `ScreenCaptureGuard` uses `ServiceLocator.settings()`.
- API frozen: `Palette` fields (all of them, including the crop overlay tokens), `Palettes`,
  `ThemeManager`, `BaseActivity` protected members (`app`, `repos`, `settings`, `providers`,
  `palette`, `usePalettePlatformTheme`, `runIo`, `runOnUi`, `backendIsRemote`, `isGone`,
  `themeChangePending`, `initialisePalette`), `Ui`, `Colorful`, `MapCanvas`, `TickerView`,
  `CropView`, `PhotoCropperActivity`, `ScreenCaptureGuard`, `PlatformHooks`, `ScreenRoute`.
- Expected breakage: the R-class switch is the largest single source of compile errors
  (~45 files). Every failure is "unresolved reference: R" and is fixed by importing the owning
  module's R. `SecurityFixContractTest` (pins that `FLAG_SECURE` is set only in `Theme.kt`) must
  find the file in `:core:ui` — path helper, no assertion change.

**Gate:** `.\build.ps1` (which now also runs `:core:common:test`, `:domain:test`,
`:core:pairing:test` and the `:core:data` unit tests), plus `ModuleBoundaryTest` now enforcing
R1–R6 for the core modules and the "no `import android.` in pure modules" rule. Every static
contract test must be green with only its path helper changed. Rollback tag `mod/wave-3`.

---

### Wave 4 — `:core:platform` then the feature modules (5 sub-waves, green after each)

**4a `:core:platform`**
- Moves: `features/security/AppLock.kt`, `AppLockActivity.kt` → `platform/security/`;
  `features/notify/{CheckInReminders* stuff inside CheckInReminderReceiver.kt,
  CheckInReminderReceiver, CycleReminders, CycleReminderReceiver, CycleReminderNotifier,
  Notifications→LocalNotifier}` → `platform/notify/`; `features/system/{BootReceiver,
  WidgetRefresh}.kt` → `platform/system/`; `notify_*` strings; the four manifest entries.
- Seam edits: `AppLock` navigates through `Routes`/`PlatformHooks` instead of importing
  `MainActivity`/`WelcomeActivity`/`SplashActivity`; `AppLock` reads settings via
  `ServiceLocator`; `BootReceiver`/`WidgetRefresh` reach widgets through
  `PlatformHooks.widgets`; `App.wipeAllData()` keeps calling the same three objects (now in
  `platform`); `App` installs `PlatformHooks.appLock`/`widgets`/`crop`.
- API frozen: `AppLock` public functions, `CheckInReminders.{sync,cancel,ACTION_REMIND}`,
  `CycleReminders.{schedule,cancel}`, `LocalNotifier`, `BootReceiver`, `WidgetRefresh.requestAll`.
- Expected breakage: the memory-leak/safety tests (`SecurityFixContractTest`) still find the
  files by name through the helper; the app-lock gate now runs one indirection later — verified
  by the same source pins plus a device smoke check (`installDebug`, lock, rotate, background).

**4b `:feature:widget` + `:feature:onboarding`**
- Moves: widget providers + 4 layouts + 2 widget info xml + `widget_*`/`home_days_together`
  strings + 2 receiver entries; splash + 5 onboarding screens + launcher entry + splash strings.
- Seam edits: onboarding's `DaysTogetherWidgetProvider.requestUpdate` call → `PlatformHooks.widgets`;
  widget pending intents keep naming activities by **class literal** (`MainActivity::class.java`)
  → replace with `Routes.byId("home")!!.intent(context)` so widgets carry no feature import.
- API frozen: `DaysTogetherWidgetProvider.requestUpdate`, `CoupleWidgetProvider.requestUpdate`,
  both `EXTRA_*`/route constants, all widget `requestCode` arithmetic (pinned by
  `WidgetRouteContractTest`/`WidgetDeepLinkTest`).
- Note: `WidgetDeepLinkTest` and `WidgetRouteContractTest` read the provider sources by name —
  the helper finds them in `:feature:widget`; no assertion changes.

**4c `:feature:home`** — `MainActivity`, `TimersActivity`, `ChatActivity`.
- Seam edits: every `startActivity(Intent(this, X::class.java))` becomes
  `Routes.open(this, "<id>")`; `WidgetRefresh.requestAll` → `PlatformHooks.widgets`;
  `ScreenCaptureGuard` stays a `ui` import. `MainActivity.OPEN_EXPLORE`/`pendingOpen` keep their
  names and values (pinned by `RoadmapNavContractTest`).

**4d `:feature:memories` + `:feature:location` + `:feature:cycle`**
- Moves: 7 + 6 + 2 screens, their strings, their manifest entries.
- Seam edits: cropper usage → `ui.Crop` helper; `ListsActivity` launch (in `feature:beta`) is
  reached from `:feature:roadmap` recipes through `Routes`, never a class literal.
- `SecurityFixContractTest` pins `LiveTravel`, `TickerView`, `CycleTrackerActivity`,
  `LoveMapActivity` by path — helper only.

**4e `:feature:beta`** — 8 files (money, chores, lists, decks, lovelang, games) + `beta_*`/module
strings; `BetaStore` was already moved down in 3a, so these screens only lose the `App.instance`
access (they already use `app.beta`).

**4f `:feature:roadmap`** — 12 screens + `strings_roadmap_{food,gifts,play,media}.xml`.
- Seam edits: each screen gains a `route/<Name>Route.kt` object; `RecipesActivity`'s
  "open lists" action and `PairingActivity`'s peers action go through `Routes`; pairing screens
  import `:core:pairing` (allowed: roadmap → pairing) and `ServiceLocator`.
- `RoadmapPlayScreenContractTest` keeps its four screens and its rules; only the path helper
  changes. `RoadmapNavContractTest` is extended (see 4g).

**4g `:feature:settings`** — settings/profile/providers/about + hub.
- Hub switches from 12 hard-coded tile rows to `Routes.group(...)` rendering, preserving group
  order, tile order, labels and targets. `RoadmapNavContractTest` is updated to assert the hub
  shape through `RouteCatalog` (12 ids, 4 groups, 3 entry rows) instead of parsing class
  literals — same pins, new source of truth. This is the only intentional test-shape change in
  the programme and it must land in the same commit as the hub change.
- `AboutActivity`/`SettingsActivity` read `PlatformHooks.appInfo.versionName` instead of
  `com.pairspace.app.BuildConfig.VERSION_NAME`.

**Gate for each sub-wave:** `.\build.ps1` (full sequence, including the pure-JVM list and all
`:app` static contracts); after 4g additionally install the debug APK and walk the hub → 12
destinations → back, plus Settings → 6 beta rows and Home → timers/chat, and check both widgets.
Rollback tags `mod/wave-4a` … `mod/wave-4g`.

---

### Wave 5 — thin `:app`, docs, final gate

- `App.kt` becomes the composition root of §4.10 (implements `AppServices`, installs
  `ServiceLocator`/`PlatformHooks`/`Routes`, keeps `wipeAllData` order byte-compatible).
- New `RouteCatalog.kt`; delete the now-empty `src/app/src/main/java/com/pairspace/app/{core,
  data,domain,features,pairing,providers,ui}` directories.
- `AndroidManifest.xml` reduced to `<application>` attributes + 10 permissions.
- `res/` reduced to launcher icon + backup/network xml + `app_name`.
- `:app/build.gradle.kts` gains `implementation(project(...))` for every feature + core module,
  keeps `applicationId`, `versionCode 2`, `versionName "1.0.1-beta"`, signing, minify and the
  three `buildConfigField`s.
- Docs updated in the same commit: `PROJECT_INDEX.md` §1 (add the module column), §2 (paths),
  §4 (build/test commands and the new test counts), `AGENTS.md` §5 (test count and the new
  module rule), `CHANGELOG.md` (developer-visible: "project split into 20 Gradle modules, no
  behaviour change").
- Final gate: `.\build.ps1` + `aapt2 dump xmltree` release checks + mapping-file R8 pin +
  a manual smoke walk. Rollback tag `mod/wave-5` (and the tag `mod/pre-modularization` before
  wave 0 is the programme-wide rollback point).

## 6. Risk register

| # | Risk | Impact | Mitigation | How it is verified |
|---|---|---|---|---|
| R1 | **Library manifest uses a relative name** (`.features.recipes.RecipesActivity`) → resolves against the library namespace and points at a non-existent class | App crashes at launch, not at build | Hard rule: library manifests use fully-qualified names only; reviewer greps each new manifest for `android:name="\.` | `ManifestContractTest` reads the joined manifests and asserts the exact component set and the exported set; `aapt2 dump xmltree` on the release APK confirms `<activity android:name="com.pairspace.app…">` |
| R2 | **Exported flag drift** while moving manifest entries | Security regression (screens become reachable from outside) | Manifests move verbatim except the qualified name; exported set pinned before and after | `ManifestContractTest` (exact permission/activity/receiver sets, exactly one exported activity, two exported widget receivers); `NetworkPolicyTest` unchanged |
| R3 | **`BuildConfig`/namespace**: `com.pairspace.app.BuildConfig` is unavailable outside `:app` (it is read by `SettingsStore` for the two operator defaults and by Settings/About for the version) | Build failure or a silently blank default URL/version | `OperatorDefaults` injected into `SettingsStore`; `AppInfo` injected through `PlatformHooks`; `ModuleBoundaryTest` forbids `BuildConfig` outside `:app` | Boundary test + `SettingsStore` unit test with explicit defaults + About/Settings smoke check |
| R4 | **Non-transitive `R` switch**: ~45 files reference `com.pairspace.app.R`; resources move to other modules | Compile wall ("unresolved reference: R"), possible wrong-resource bugs if a name is duplicated | One wave-3 commit for the R switch with `git mv`-only moves; ownership map in §4.6; **unique resource names** enforced | `ModuleBoundaryTest` recomputes resource ownership from sources and fails on duplicates or on a name referenced from an unowned module; full app link (`assembleDebug`) |
| R5 | **Resource-name collision** across libraries (e.g. two modules declaring `cancel`) | Silent overlay at merge, one screen shows the other's copy | Rule: names used by >1 module live in `:core:ui`; names are declared once | `ModuleBoundaryTest` duplicate-name assertion; a layout-string audit over all `res/values/*.xml` |
| R6 | **R8 + reflection** (`WidgetRefresh.CoupleWidgetProvider`, class-name string, reflected `requestUpdate`) | Widget refresh stops working only in release builds | `consumer-rules.pro` in `:core:platform` (§4.9); the reflective seam documented | `assembleRelease`, then assert `mapping.txt` maps the provider class and `requestUpdate` to themselves; `WidgetRouteContractTest` keeps asserting no raw-string component resolution for the *deep links* |
| R7 | **`App` init order** (hooks/`ServiceLocator` installed too late for `BaseActivity`, receivers or widgets) | `error("AppServices not installed")` at cold start, worst case only on some entry paths (receiver → activity) | Explicit numbered order (§4.10); `ServiceLocator.install` first; every hook nullable and guarded | New static assertion in `SecurityFixContractTest`: `ServiceLocator.install(` appears before `ProviderRegistry(` and before `AppLock.installGate(` in `App.kt`; device smoke: reboot → `BOOT_COMPLETED` → widget present |
| R8 | **Static contract tests break on paths** (12 tests resolve `src/main/…` from the module dir; after the split the files are elsewhere) | Whole suite red, and easy to "fix" by weakening a pin | `:testing:sources` (`RepoRoot`, `ModuleSources`) adopted in wave 0, before any move; assertions never change | The 12 static tests pass unchanged after every wave; a `git diff` review shows only helper calls changed |
| R9 | **Test duplication / orphaned tests** (a test left in `:app` whose class moved, or a module whose tests are never run) | Silent coverage loss — the worst outcome of a split | Tests move with their subject; static tests stay in `:app`; `build.ps1` runs an explicit JVM-test list and fails if a pure-JVM module is missing from it | `GateCoverageTest` (reads `build.ps1` + `settings.gradle.kts`): every `kotlin("jvm")` module has a test task in the gate; plus a before/after test count per module recorded in the wave PR |
| R10 | **Gradle configuration with 20 modules offline** (plugin ids, stdlib variants, `parallel`, no cache) | Build fails or becomes slow enough that agents skip the gate | Wave-0 proof with one module of each kind; KGP 2.2.10 vendored and its `org.jetbrains.kotlin.jvm` descriptor confirmed; `org.gradle.parallel=true` kept; `org.gradle.caching=false` unchanged | Wave-0 `.\build.ps1` from a clean `GRADLE_USER_HOME`; documented wall-clock before/after; `gradle projects` shows the expected 20 |
| R11 | **`build.ps1` regression** (root `testDebugUnitTest` does not reach pure-JVM modules; root `test` runs release variants twice) | Tests silently skipped or CI doubles | Explicit `$jvmTests` list + module-existence invariant (§4.11) | `GateCoverageTest`; a deliberate red test in `:domain` must fail `build.ps1` |
| R12 | **`internal` visibility** (6 `internal` extension functions in `data/Db.kt`; `internal` becomes module-scoped after the split) | Compile error only if an `internal` symbol is used from another module | Keep the six `Cursor.*` helpers in `:core:data` next to their only users; do not widen to `public`; new cross-module helpers go through `:core:contracts` | `ModuleBoundaryTest` fails on `internal` declarations that appear in a module's public entry package; compile is the primary signal |
| R13 | **`:core:ui` absorbs behaviour** (`BaseActivity` owns `FLAG_SECURE` and palette, `ScreenCaptureGuard` installs capture protection) | A module move quietly changes the security posture or duplicates the flag | `FLAG_SECURE` stays set in exactly one place (`BaseActivity`); guard stays idempotent and API-34-only; palette tokens keep their exact values (including `cropScrim`/`cropBorder`/`cropGrid`) | `SecurityFixContractTest` pins the single `FLAG_SECURE` site and the guard's `install` contract; `LockScreenTest`/`WidgetRedactionTest` unchanged; light/dark visual spot check |
| R14 | **Concurrent feature work in `:app`** (the tree is live: a file was merged and six pure files appeared during this snapshot) | A wave rebases onto half-finished code, moves a file that is being edited, or the gate is red for reasons that are not the wave | Wave precondition (green baseline + recorded `git rev-parse HEAD`); one mover owns the wave; the feature agent is restricted to a frozen package and to files the wave does not own; moves are `git mv` in a single commit | Wave start log: `git status --porcelain` empty (or the in-flight change listed and accepted), gate green; wave end: gate green on the same commit chain |

## 7. Anti-bloat guardrails

### 7.1 Caps

| Rule | Limit |
|---|---|
| Production modules | 19 (20 including `:testing:sources`); a 20th production module needs a row in §2.2 and a written justification |
| Feature module size | ≤ 12 Kotlin files **and** ≤ 8 000 lines |
| Core module size | ≤ 45 Kotlin files **and** ≤ 10 000 lines (`:domain` and `:core:data` sit at the top of this range by design) |
| `:app` size | ≤ 8 Kotlin files; `App.kt` ≤ 200 lines |
| New feature module | ≥ 3 files **or** ≥ 600 lines, **and** its own resource group, **and** it can never be reached by another feature |
| Single-file modules | forbidden (this is why there is no `:feature:chat`, `:feature:hub`, `:feature:timers`) |

### 7.2 Forbidden imports (enforced, not advisory)

- `:feature:*` → `:feature:*` (class, resource, manifest reference or string).
- anything → `:app`.
- `:core:common`, `:domain`, `:core:contracts`, `:core:pairing` → `android.*` / `androidx.*`.
- `:core:data` → `:core:ui`, `:core:providers`, `:core:platform`, `:feature:*`, `:app`.
- `:core:ui` → `:core:platform`, `:core:providers`, `:feature:*`, `:app`.
- `BuildConfig` outside `:app`; `App.instance` anywhere (it is replaced by `ServiceLocator`).

### 7.3 `ModuleBoundaryTest` (JVM, reads sources — in `:app/src/test`)

A single test class, no dependencies beyond JUnit + `:testing:sources`. It recomputes everything
from the tree, so it cannot go stale:

```kotlin
class ModuleBoundaryTest {
    private val modules = ModuleSources.moduleDirs()                  // from settings.gradle.kts
    private val allowed = mapOf(/* module -> set of modules it may depend on, §3.1 */)

    @Test fun `module list is pinned`()                    // 19 production + :testing:sources, no extras
    @Test fun `namespaces are unique and owned`()           // parsed from build.gradle.kts, §3.1 R6
    @Test fun `project dependencies follow the allowed arrows`()  // parsed from build.gradle.kts
    @Test fun `no feature imports another feature`()        // R1: package prefix of every import
    @Test fun `nothing imports the app module`()            // R2
    @Test fun `pure modules contain no android imports`()   // R3
    @Test fun `data never imports ui or platform`()         // R4
    @Test fun `no BuildConfig or App instance outside app`()// R6
    @Test fun `every resource name is declared exactly once`()      // R5 / §4.6
    @Test fun `every R reference is owned by the referencing module or ui`() // §4.6 rule 2/3
    @Test fun `file and line caps hold`()                   // §7.1
    @Test fun `every kotlin file has the SPDX header`()     // AGENTS §8
    @Test fun `every module has a test task in build ps1`() // §4.11 / R9
}
```

The allowed-arrow table lives in the test (one place), and the same table is used to generate a
`git`-friendly hint in the failure message (`"src/feature/home/MainActivity.kt imports
com.pairspace.app.features.chat.ChatActivity — use Routes.open(this, \"chat\")"`).

### 7.4 "No new module without a reason"

Adding a module requires, in the same change: (a) a new row in §2.2, (b) a one-sentence
justification naming the concrete gain (build isolation, dependency direction, test boundary or
resource group), (c) passing `ModuleBoundaryTest`, (d) no new row in the `allowed` table larger
than §3.1 already permits. "It feels cleaner" is not a reason. New features default to the
existing feature module that owns their navigation group.

## 8. Do-not-do list

### 8.1 What not to split (and why)

| Tempting split | Verdict | Reason |
|---|---|---|
| `:feature:chat`, `:feature:hub`, `:feature:timers` as their own modules | **No** | Single-file modules: 100 % build overhead, zero isolation. Chat/timers join `:feature:home`; the hub joins `:feature:settings`. |
| `:feature:cropper`, `:feature:media` (shared media screens) | **No** | Every one of them would be a feature that 3–5 other features call. They are shared UI/data, so they belong to `:core:ui` / `:core:data`. |
| `:core:db` + one module per table/DAO | **No** | `Db.kt` + `Repositories.kt` are the export/wipe registry; splitting them multiplies the files that must be edited together for every table, which is exactly the failure mode AGENTS §4 warns about. Keep one storage facade. |
| `:domain` split per feature | **No** | The pure suite is the fastest safety net and the rules share helpers (`Validation`, `TimeFmt`, `Outcome`). Splitting it would duplicate those helpers or push them into 5 modules. |
| `:core:logging`, `:core:clock`, `:core:ids` micro-modules | **No** | They are 20–100 lines each; `:core:common` is their home. |
| `:core:resources` / `:core:strings` | **No** | A resource-only module adds a merge step and a build variant for no isolation; shared resources live in `:core:ui`. |
| `buildSrc` convention plugins / version catalog / DI framework | **No (this programme)** | A convention plugin is one hot file every wave rewrites (conflict magnet), `buildSrc` recompiles on every build, and DI would add a runtime library the stack forbids. Duplicated 20-line module files are cheaper and reviewable. |
| Source-set redirection (`srcDirs +=` to share code) | **No** | It hides ownership from Gradle and from `ModuleBoundaryTest`, and breaks up-to-date checks. |
| Splitting the manifest into `tools:node` overlays | **No** | Manifest merger `tools:` attributes are exactly how an `exported` flag silently flips. Move entries verbatim. |

### 8.2 Why "10 agents in parallel" is unsafe here

The programme has a small set of **single-writer files** that every wave must touch, and they
cannot be edited concurrently:

| File | Why it is single-writer |
|---|---|
| `src/settings.gradle.kts` | one include list; two agents editing it produce a module that does not exist or a duplicate include |
| `src/build.gradle.kts` | plugin declarations, `apply false` versions |
| `src/app/build.gradle.kts` | dependency block, `buildConfigField`s, signing, R8 |
| `src/app/src/main/AndroidManifest.xml` + 11 module manifests | one component set, one exported set |
| `res/values/strings.xml` (264) + `themes.xml` + `colors.xml` | split across modules in one pass; two agents partitioning the same file duplicate names |
| `src/app/src/main/java/com/pairspace/app/App.kt` | composition root and `wipeAllData` order |
| `data/Repositories.kt` (2 222 lines) / `data/Db.kt` (2 176 lines) | export/wipe registry |
| `ModuleBoundaryTest` + `:testing:sources` | the rules everyone else is judged by |
| `src/build.ps1` | the gate |

Add the live-tree factor: during this design alone, one file was merged away while another agent
was adding features, and six new pure files appeared. With ten agents, a mover can `git mv` a file
an author is editing, or a feature can land against a package that moved ten minutes earlier;
every red build then has ten candidate authors, and the 39 k-line tree is exactly the size where
that is not recoverable in one sitting. The wave contract ("green before, green after, one
commit, one owner") is what keeps attribution possible.

### 8.3 Recommended pattern instead: 2–3 agents per wave

| Role | Owns | Forbidden |
|---|---|---|
| **A — mover** | `settings.gradle.kts`, root `build.gradle.kts`, the wave's `<module>/build.gradle.kts`, `git mv` of the wave's files, seam edits | touching `res/values/strings.xml` outside its wave, feature logic |
| **B — verifier** | `:testing:sources`, `ModuleBoundaryTest`, all static contract tests, `build.ps1` task list, `PROJECT_INDEX.md`/`AGENTS.md`/`CHANGELOG.md` updates, runs the gate and reports | moving files, editing production code |
| **C — feature owner (optional, only if feature work must continue)** | new feature files **inside a frozen package** (e.g. `features/backup/`) and their pure rules/tests in `:domain` if a module already exists | any file in the wave manifest, any shared manifest/resource/`App.kt`/`Repositories.kt` |

Rules for the trio: the wave manifest (exact file list, generated at wave start with
`git status`+`find`) is posted before any edit; C's package is on the do-not-touch list; B's gate
run is the only source of "green"; A does not run two waves at once. This keeps the parallelism
gain (move + verify + feature progress) without the shared-file collision.

## 9. Work order table (hand this to the implementation lead)

| Wave | Order | Moves (paths are relative to `src/`) | Owner | Write scope | Gate | Rollback |
|---|---|---|---|---|---|---|
| W0 | 1 | create `settings.gradle.kts` includes, root plugins, 19 module `build.gradle.kts`, `:testing:sources` | A | `src/settings.gradle.kts`, `src/build.gradle.kts`, `src/*/build.gradle.kts`, `src/testing/**` | `build.ps1`; `gradle projects` = 20 | tag `mod/wave-0` |
| W0 | 2 | `ModuleBoundaryTest` v1 | B | `src/app/src/test/java/com/pairspace/app/ModuleBoundaryTest.kt` | gate | same tag |
| W1 | 1 | `core/{Core,Validation}.kt` → `:core:common` (+ Logx sink) | A | `src/core/common/**`, `src/app/src/main/java/com/pairspace/app/core/**` | `:core:common:test` + gate | tag `mod/wave-1` |
| W1 | 2 | `core/{TokenCipher,FieldCipher,Crypto}.kt` → `:core:crypto` | A | `src/core/crypto/**` | + `:core:crypto:test` | same |
| W1 | 3 | `providers/Providers.kt` → `:core:contracts`; `MapStyle` out of `ui` | A | `src/core/contracts/**`, `src/app/.../providers/Providers.kt`, `src/app/.../ui/MapCanvas.kt` | compile + gate | same |
| W1 | 4 | `ui/{Ui,Colorful,ImageDecode,MapCanvas}.kt`, `TickerView`, `CropView` → `:core:ui` | A | `src/core/ui/**` | gate (no res moved yet) | same |
| W2 | 1 | `domain/**` + 5 pure feature helpers → `:domain` | A | `src/domain/**` | `:domain:test` + gate | tag `mod/wave-2` |
| W2 | 2 | `pairing/**` → `:core:pairing` | A | `src/core/pairing/**` | `:core:pairing:test` + gate | same |
| W2 | 3 | 30+ rule tests into the two modules; contract tests onto the path helper | B | `src/domain/src/test/**`, `src/core/pairing/src/test/**`, `src/app/src/test/**` | full gate, same count | same |
| W3 | 1 | `data/**` + `BetaStore`, `MediaFiles`, `ListsStore`, `TileDiskCache` → `:core:data`; `AppServices`/`ServiceLocator` | A | `src/core/data/**`, `src/app/.../App.kt` (seam only) | gate | tag `mod/wave-3` |
| W3 | 2 | providers impls + `MapStyleStore` → `:core:providers`; notifier injection | A | `src/core/providers/**` | gate | same |
| W3 | 3 | `ui/Theme.kt`, `ScreenCaptureGuard`, `PhotoCropperActivity`, `res/` → `:core:ui`; `PlatformHooks`/`Routes` | A | `src/core/ui/**`, `src/app/src/main/res/**` | gate + `SecurityFixContractTest` | same |
| W3 | 4 | R-class switch review, boundary rules R1–R6 active | B | `ModuleBoundaryTest`, `:testing:sources` | gate | same |
| W4a | 1 | security/notify/system → `:core:platform` + 4 manifest entries | A | `src/core/platform/**` | gate + app-lock smoke | tag `mod/wave-4a` |
| W4b | 1 | widget → `:feature:widget`; splash + onboarding → `:feature:onboarding` | A | `src/feature/widget/**`, `src/feature/onboarding/**` | gate + widget smoke | tag `mod/wave-4b` |
| W4c | 1 | main/timers/chat → `:feature:home` | A | `src/feature/home/**` | gate | tag `mod/wave-4c` |
| W4d | 1 | memories+stories, location+love, cycle | A | `src/feature/{memories,location,cycle}/**` | gate | tag `mod/wave-4d` |
| W4e | 1 | money/chores/lists/decks/lovelang/games → `:feature:beta` | A | `src/feature/beta/**` | gate | tag `mod/wave-4e` |
| W4f | 1 | 12 roadmap screens + pairing UI → `:feature:roadmap`; route objects | A | `src/feature/roadmap/**` | gate | tag `mod/wave-4f` |
| W4g | 1 | settings + hub → `:feature:settings`; hub renders `Routes` | A | `src/feature/settings/**` | gate + hub walk | tag `mod/wave-4g` |
| W4g | 2 | `RoadmapNavContractTest` switches to `RouteCatalog` (same pins) | B | `src/app/src/test/**`, `src/app/.../RouteCatalog.kt` | gate | same |
| W5 | 1 | `App.kt` composition root, `RouteCatalog`, manifest/res reduction, empty dirs removed | A | `src/app/**` | full gate + `aapt2` + mapping pin | tag `mod/wave-5` |
| W5 | 2 | `PROJECT_INDEX.md`, `AGENTS.md`, `CHANGELOG.md`, this document's status line | B | `PROJECT_INDEX.md`, `AGENTS.md`, `CHANGELOG.md`, `docs/design/I_MODULARIZATION.md` | review | same |
| W5 | 3 | device smoke walk (hub 12, settings rows, widgets, app lock, export, delete-all) | B | — | manual checklist | — |

## 10. Acceptance criteria for the programme

1. `.\build.ps1` green (debug, unit tests, release, lint) at every wave tag; no wave tag exists
   without a green gate on its own commit.
2. `gradle projects` shows exactly the 19 production modules of §2.2 plus `:testing:sources`
   (20 Gradle projects).
3. The test suite total is ≥ the pre-split total, and every module's moved tests run in the gate
   (recorded per wave in the PR/commit message).
4. `ModuleBoundaryTest` enforces §3.1, §4.6 and §7.1 and fails on a deliberate violation
   (prove it once in wave 3 with a throwaway commit that is reverted).
5. Release APK: same `applicationId`, `versionCode`, `versionName`, same permission/activity/
   receiver set, no `debuggable`, `dataExtractionRules` present, widget classes/methods unrenamed
   in `mapping.txt`.
6. Behaviour equivalence spot checks: export JSON keys identical; `wipeAllData` order identical;
   light/dark palette identical; the hub still shows 12 tiles in 4 groups; the launcher is still
   the splash screen; the two widget providers still update.

## Appendix A — package map (snapshot → module)

`com.pairspace.app.` + …

| Package | Module |
|---|---|
| `App` (class) | `:app` |
| `core` (`Outcome`, `Clock`, `SystemClock`, `Ids`, `TimeFmt`, `Validation`, `Logx`) | `:core:common` |
| `core` (`TokenCipher`, `FieldCipher`, `Crypto`) | `:core:crypto` |
| `domain` | `:domain` |
| `pairing` | `:core:pairing` |
| `providers` (interfaces) | `:core:contracts` (repackaged) |
| `providers` (impls, `MapStyleStore`) | `:core:providers` |
| `data` | `:core:data` |
| `ui` | `:core:ui` |
| `features.security`, `features.notify`, `features.system` | `:core:platform` |
| `features.splash`, `features.onboarding` | `:feature:onboarding` |
| `features.main`, `features.timers`, `features.chat` | `:feature:home` |
| `features.memories`, `features.stories` | `:feature:memories` |
| `features.location`, `features.love` | `:feature:location` |
| `features.cycle` | `:feature:cycle` |
| `features.settings`, `features.hub` | `:feature:settings` |
| `features.money`, `features.chores`, `features.lists`, `features.decks`, `features.lovelang`, `features.games` | `:feature:beta` |
| `features.{recipes,gifts,watchparty,coworking,pet,repair,albums,capsules,song,postcards,pairing}` | `:feature:roadmap` |
| `features.widget` | `:feature:widget` |
| `features.cropper` (`CropView`, `PhotoCropperActivity`) | `:core:ui` |
| `features.cropper.CropMath`, `features.recipes.RecipeDraft`, `features.memories.{CalendarGrid, MemoryAuthor}`, `features.lists.{ListRules, SharedItem}` | repackaged into `:domain` |
| `features.beta.BetaStore`, `features.media.MediaFiles`, `features.lists.ListsStore` | repackaged into `:core:data` |

## Appendix B — static contract tests that must survive the split

| Test | Reads | Helper needed |
|---|---|---|
| `ManifestContractTest` | all manifests + `res/xml/*` + `res/values/strings.xml` | `ModuleSources.manifests()`, `res(module, …)` |
| `ExportDeleteContractTest`, `ExportDeleteGapTest`, `Phase1SchemaContractTest` | `data/Db.kt`, `data/Repositories.kt`, `App.kt`, `features/beta/BetaStore.kt`, `features/security/AppLock.kt`, `data/SettingsStore.kt`, `features/system/BootReceiver.kt` | `ModuleSources.source(…)` across modules |
| `NetworkPolicyTest` | `res/xml/network_security_config.xml` | `res(":app", …)` |
| `NoTrackingSdkTest` | every source tree + test names | `allMainKotlin()`, `allTestKotlin()` |
| `WidgetRouteContractTest`, `WidgetDeepLinkTest`, `WidgetKeyguardContractTest` | widget providers, widget info xml, layouts, manifest | `kotlin(":feature:widget")`, `res(…)` |
| `RoadmapNavContractTest` | hub, main, settings, widget, manifest, `app/build.gradle.kts` | `source(…)`, `moduleFile(":app")` |
| `RoadmapPlayScreenContractTest` | four play screens + `res/values/strings.xml` | `source(…)`, `allResValues()` |
| `SecurityFixContractTest` | `ui/Theme.kt`, `features/security/*`, widgets, settings, `TickerView`, `MapCanvas`, `LiveTravel`, `CycleTracker`, `CropView`, `LoveMap`, `MainActivity`, `Repositories`, `strings.xml` | `source(…)` |
| `HttpJsonContractTest` | `providers/RemoteProviders.kt` | `source(…)` |
| `ModuleBoundaryTest` | every module dir, every build file, every res value | the whole helper |

## Appendix C — glossary of the seam edits (the only permitted non-move edits)

| Seam | Files touched (approx.) | Nature |
|---|---|---|
| Logging sink install | `core/Core.kt`, `App.kt` | implementation swap, same call sites |
| `OperatorDefaults` injection | `data/SettingsStore.kt`, `App.kt` | constructor parameter replaces `BuildConfig` reads |
| `App.instance` removal | `data/Repositories.kt` (6 lines), screens that called it | injected values |
| `Notifier` injection | `providers/LocalProviders.kt`, `App.kt` | constructor parameter |
| `TileCache` interface | `ui/MapCanvas.kt`, `providers/LocalProviders.kt`, 2 screens | field type + one argument |
| `MapStyle` relocation | `providers/MapStyleStore.kt`, `ui/MapCanvas.kt`, 4 screens | import lines |
| `Routes` adoption | `feature:home`, `feature:settings` (hub), `feature:roadmap` (12 routes), `:core:platform` (app lock, widgets), `:feature:widget` (pending intents) | `startActivity` → `Routes.open`, class literal → route id |
| `PlatformHooks` adoption | `BaseActivity`, app lock, widget refresh callers (6 screens + 2 receivers) | nullable hook call |
| R-class switch | ~45 files | `import com.pairspace.app.<owner>.R` |
| Manifest qualification | 11 library manifests | `android:name=".X"` → `android:name="com.pairspace.app…X"` |
| App-lock navigation | `platform/security/AppLock.kt` | three class literals → `Routes` |
