# PROJECT_INDEX — PairSpace (agent navigation)

**Read this first**, then [`AGENTS.md`](AGENTS.md). Keep §1 and §2 current whenever screens,
providers, tables or routes change.

- Native Android, Kotlin + framework Views only (no AndroidX, Compose, Room, Play Services).
- Package `com.pairspace.app`; `minSdk 29` / `targetSdk 34` / `compileSdk 34`.
- Source root: `src/app/src/main/java/com/pairspace/app/` (written below as
  `<src>/…`). Resources: `src/app/src/main/res/`. Tests:
  `src/app/src/test/java/com/pairspace/app/`.
- Manifest: `src/app/src/main/AndroidManifest.xml`.

> **Scope honesty.** The couples feature set in §1 is implemented and tested. The larger
> "super-app catalogue" in §6 is **not implemented** — do not point changes at files that do not
> exist, and do not describe roadmap items as shipped.

## 1. Feature → file map (implemented)

`<src>` = `src/app/src/main/java/com/pairspace/app/`.

| Domain | Feature | UI screen(s) | Logic / controller | Data | Tests |
|---|---|---|---|---|---|
| Accounts | Register, login, profile, invite-code binding | `<src>/features/onboarding/{Welcome,Login,Register,ProfileSetup,BindPartner}Activity.kt`, `<src>/features/settings/ProfileActivity.kt` | `Repositories.register/login/updateProfile/bindPartner/unbindPartner`, `core/Crypto.kt`, `core/Validation.kt`, `core/Ids.kt` | `users`, `couples`; session prefs | `ValidationAndCryptoTest`, `ValidationEdgeTest`, `IdsOutcomeTest`, `CryptoEdgeTest` |
| Presence | Distance, movement state, last update | `<src>/features/location/LocationServicesActivity.kt`, `<src>/features/main/MainActivity.kt` (`buildLocation`), `<src>/features/love/LoveMapActivity.kt` | `<src>/domain/Presence.kt` (`PresenceSimulator`), `<src>/domain/Activity.kt`, `<src>/features/location/ActivityTracker.kt` | `locations` (+ `activity` column) | `PresenceTest`, `RoutePositionTest`, `ActivityLabelTest` |
| Presence | Places, arrival alerts, location history | `<src>/features/location/{PlaceAlert,LocationHistory}Activity.kt` | `Repositories.arrivedPlace/recordLocation`, `domain/Rules.kt` (`Geo`, `GeofenceRules`) | `places`, `locations`, `inbox` | `DomainRulesTest`, `DomainEdgeTest` |
| Love Map | Trips and stops, style switch, live travel, tile cache | `<src>/features/love/LoveMapActivity.kt`, `<src>/ui/MapCanvas.kt` | `<src>/features/location/MapStyleStore.kt`, `<src>/features/location/LiveTravel.kt`, `<src>/providers/LocalProviders.kt` (`TemplateMapTileProvider`, `TileDiskCache`) | `trips`, `trip_places`; map-style prefs; `cacheDir/tiles` | `TileDiskCacheTest`, `DomainRulesTest` |
| Widgets | Days-together and couple-status widgets, deep links | `<src>/features/widget/{DaysTogether,Couple}WidgetProvider.kt`, `res/layout/widget_{days_together,couple}.xml`, `res/xml/{days_together,couple}_widget_info.xml` | `<src>/features/system/WidgetRefresh.kt`; route constants in `MainActivity` and `StoriesActivity` | reads `couples`, `checkins`, `pinned_status`, `messages` | `WidgetDeepLinkTest`, `WidgetRouteContractTest`, `ManifestContractTest` |
| Communication | Chat, read receipts, unread counts | `<src>/features/chat/ChatActivity.kt` | `Repositories.sendMessage/schedulePartnerReply/markThreadRead`, `domain/Rules.kt` (`ChatRules`, `LocalPartnerBrain`) | `messages` (`FieldCipher` text, `read_at`, `state`) | `DomainRulesTest`, `InboxTextTest` |
| Communication | Inbox, local notifications | `MainActivity` recent card, `<src>/features/notify/Notifications.kt` | `Repositories.addInbox`, `LocalNotifier`, `features/notify/CheckInReminders` | `inbox` | `InboxTextTest`, `ExportDeleteContractTest` |
| Memories | Journal with photos and milestones | `<src>/features/memories/{Memories,AddMemory,MemoryDetail}Activity.kt`, `MemoryAuthor.kt`, `MilestoneBadge.kt` | `Repositories.addMemory/setMemoryMilestone/deleteMemory`, `providers/LocalProviders.kt` (`LocalStorageProvider`) | `memories` (`milestone`, encrypted text) | `DomainRulesTest`, `ExportDeleteGapTest` |
| Memories | Memory Calendar (memories + stories) | `<src>/features/memories/MemoryCalendarActivity.kt`, `<src>/features/memories/CalendarGrid.kt` | `Repositories.storiesBetween/purgeStoryHistory` | `memories`, `stories` | `CalendarMonthGridTest` |
| Media | Offline photo cropper | `<src>/features/cropper/{PhotoCropperActivity,CropView}.kt` | `<src>/features/cropper/CropMath.kt`, `ui/ImageDecode.kt` | files under `filesDir/store` | `CropMathTest` |
| Stories | Daily stories, reactions, pinned status | `<src>/features/stories/{Stories,AddStory}Activity.kt`, home pinned card | `Repositories.postStory/reactToStory/pinStatus/unpinStatus`, `PinnedStatusDao` | `stories`, `pinned_status` | `WidgetDeepLinkTest`, `ExportDeleteContractTest` |
| Timers | Live count-up, saved countdowns | `<src>/features/timers/{TimersActivity,TickerView}.kt`, home timer card | `<src>/domain/Timers.kt` (`TimerFormat`) | `countdowns` | `TimerFormatTest`, `DomainRulesTest` |
| Cycle | Tracker, phase estimate, care view, reminders | `<src>/features/cycle/{CycleTracker,CycleCare}Activity.kt` | `<src>/domain/Cycle.kt` (`CycleMath`), `<src>/domain/CycleReminders.kt` (`CycleReminderPolicy`), `<src>/features/notify/{CycleReminders,CycleReminderReceiver,CycleReminderNotifier}.kt` | `cycle_days`, `cycle_meta` (encrypted text); reminder prefs | `CycleEdgeTest`, `CyclePeriodEndTest`, `CycleReminderPolicyTest` |
| Beta | Shared expenses, splitting, monthly cap, savings goals | `<src>/features/money/ExpensesActivity.kt` | `<src>/domain/ExpenseSplit.kt`, `<src>/features/money/MoneyStore.kt`, `<src>/features/beta/BetaStore.kt` | `pairspace_beta` prefs (module `money`) | `ExpenseSplitTest` |
| Beta | Rotating chores and whose turn is next | `<src>/features/chores/ChoresActivity.kt` | `<src>/domain/ChoreRotation.kt`, `<src>/features/chores/ChoreStore.kt`, `<src>/features/beta/BetaStore.kt` | `pairspace_beta` prefs (module `chores`) | `ChoreRotationTest` |
| Beta | Shared grocery and wish lists | `<src>/features/lists/ListsActivity.kt` | `<src>/features/lists/{ListsStore,ListRules}.kt`, `<src>/features/beta/BetaStore.kt` | `pairspace_beta` prefs (module `lists`) | `SharedListsTest` |
| Beta | Daily question decks and two-sided reveals | `<src>/features/decks/QuestionDeckActivity.kt` | `<src>/domain/QuestionDeck.kt`, `<src>/features/beta/BetaStore.kt` | `pairspace_beta` prefs (module `decks`) | `QuestionDeckTest` |
| Beta | Love languages quiz, tanks, weekly goal | `<src>/features/lovelang/LoveLanguageActivity.kt` | `<src>/domain/LoveTank.kt`, `<src>/features/beta/BetaStore.kt` | `pairspace_beta` prefs (module `lovelang`) | `LoveTankTest` |
| Beta | Game night card decks and daily streak | `<src>/features/games/GameNightActivity.kt` | `<src>/domain/GameDeck.kt`, `<src>/features/beta/BetaStore.kt` | `pairspace_beta` prefs (module `games`) | `GameDeckTest` |
| Privacy | App lock, screenshot notice, boot resync, export/delete | `<src>/features/security/{AppLock,AppLockActivity,ScreenCaptureGuard}.kt`, `<src>/features/settings/SettingsActivity.kt` | `App.wipeAllData()`, `Repositories.exportData()`, `<src>/features/system/BootReceiver.kt`, `<src>/features/notify/CheckInReminderReceiver.kt` | prefs + Keystore aliases | `SecurityFixContractTest`, `ManifestContractTest`, `NetworkPolicyTest`, `ExportDeleteContractTest` |
| Settings | Providers, theme, reminders, about | `<src>/features/settings/{Settings,ProviderSettings,About}Activity.kt` | `<src>/data/SettingsStore.kt`, `<src>/providers/{Providers,LocalProviders,RemoteProviders}.kt` | settings prefs | `HttpJsonContractTest`, `NetworkPolicyTest` |
| UI system | Palette, components, map canvas, secure base activity | `<src>/ui/Theme.kt` (`BaseActivity`), `<src>/ui/Ui.kt`, `<src>/ui/Colorful.kt`, `<src>/ui/MapCanvas.kt` | `BaseActivity` applies palette, theme mode and the app-lock `FLAG_SECURE` | — | `ThemeManager` behaviour is covered indirectly by the contracts above |

## 2. Core logic & invariants

| Concern | Path | Invariant |
|---|---|---|
| Distance and fences | `<src>/domain/Rules.kt` (`Geo`, `GeofenceRules`) | Haversine metres; `m`/`km` formatting; NaN/Infinity guarded by callers and `PresenceSimulator.safeDistanceMeters` |
| Activity classification | `<src>/domain/Activity.kt` (`ActivityLabel.fromSpeed`) | `< 0.4` STILL, `< 1.8` WALKING, `< 3.5` RUNNING, `< 8.0` CYCLING, else DRIVING; `null`/NaN/negative → UNKNOWN (never guessed as Resting) |
| Presence simulation | `<src>/domain/Presence.kt` | Pure and deterministic on `(nowMs, seed, anchor)`; `partnerLocation` drifts on a 90 s step, `routePosition` follows a continuous 1.2 km closed loop; the result is always flagged `simulated` |
| Cycle phase | `<src>/domain/Cycle.kt` (`CycleMath`) | No start date → UNKNOWN, never a guess; cycle length 20–45 and period 1–15 or UNKNOWN; a logged `periodEnd` wins over `periodLength`; ovulation is a three-day window at `cycleLength - 14`; day-of-cycle is 1-based and wrapped so a stale start still yields a phase |
| Cycle reminders | `<src>/domain/CycleReminders.kt` | Only PERIOD_SOON, PERIOD_STARTED and CARE_TIP; at most one per day; paused sharing suppresses delivery; copy never carries flow, symptoms or notes |
| Timer formatting | `<src>/domain/Timers.kt` | Plural-correct, clamped at zero, invalid/epoch-0 input yields zero rather than a negative or 1970 label |
| Day and milestone labels | `<src>/domain/Rules.kt` (`Days`) | Inclusive day count ("anniversary day is day 1"); singular/plural handled; next milestone from a fixed ladder |
| Inbox display text | `<src>/domain/Rules.kt` (`InboxText`) | Strips internal `PLACE:`/`USER:` de-duplication markers before display |
| Widget deep-link request codes | `<src>/features/widget/*WidgetProvider.kt` | `requestCode = appWidgetId * 16 + providerOffset + slot`, `FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE`. Couple widget: offset `0`, slots HOME 0, TIMERS 1, STORY 2, CHECKIN 3, STATUS 4, SINCE 5, PARTNER 6. Days-together widget: offset `8`, slots APP 0, TIMERS 5. Offsets keep the two providers disjoint. |
| Export / delete registry | `<src>/data/Repositories.kt` (`exportData`), `<src>/data/Db.kt` (`TABLES` = 16 tables), `<src>/App.kt` (`wipeAllData`) | Every table in `TABLES` is wiped and, except the internal `outbox` queue, exported. Export also carries stored photo paths, milestones, the `locations.activity` column, cycle data, trips, pinned status, countdowns, inbox and the beta modules' whole JSON store under the top-level `beta` key. Wipe order: notifications → rows and preferences (including the `pairspace_beta` JSON store) → app-private files (`filesDir/store`, diagnostics, tile caches, whole cache dir) → database file → Keystore keys → alarms → app-lock reset → provider refresh → widget refresh |
| Beta module storage | `<src>/features/beta/BetaStore.kt` | One app-private preferences file (`pairspace_beta`) holds `<module>.<key>` JSON objects; `App.beta` owns it, `App.betaExportJson()` is attached by `Repositories.exportData()` as top-level `beta`, and `App.wipeAllData()` calls `BetaStore.clearAll()`. Reads are defensive (missing/corrupt → null); modules are `money`, `chores`, `lists`, `decks`, `lovelang`, `games` |
| Encryption at rest | `<src>/core/TokenCipher.kt`, `<src>/core/FieldCipher.kt` | AES/GCM with Android Keystore aliases `pairspace.token.v1`, `pairspace.field.v1`, `pairspace.applock.v1`; stored values use the `enc:v1:` prefix; legacy plaintext reads unchanged; decryption failure returns empty, never ciphertext |
| Screen capture | `<src>/features/security/ScreenCaptureGuard.kt` | API 34+ only, idempotent, installed from `onResume`; skips windows that are already `FLAG_SECURE` or app-locked |
| Boot resync | `<src>/features/system/BootReceiver.kt` | `BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, `TIME_SET`, `TIMEZONE_CHANGED`; re-arms check-in and cycle reminders and refreshes both widgets; work runs off the main thread via `goAsync()` |
| App lock | `<src>/features/security/AppLock.kt`, `<src>/ui/Theme.kt` (`BaseActivity`) | Biometric or device-credential gate; 30 s / 1 min / 5 min re-lock grace normalised to the supported set; `FLAG_SECURE` is set in one place (the base activity) and only while the lock is enabled |

## 3. Navigation & manifest map

- **Launcher:** `.features.splash.SplashActivity` — the only exported activity (theme
  `Theme.PairSpace.Splash`). All other 32 activities are `exported="false"`, including the six beta
  module screens (`.features.money.ExpensesActivity`, `.features.chores.ChoresActivity`,
  `.features.lists.ListsActivity`, `.features.decks.QuestionDeckActivity`,
  `.features.lovelang.LoveLanguageActivity`, `.features.games.GameNightActivity`).
- **Exported receivers (2):** `.features.widget.DaysTogetherWidgetProvider` and
  `.features.widget.CoupleWidgetProvider`, each with an `APPWIDGET_UPDATE` intent filter and a
  widget-info meta-data entry. They are exported because the platform discovers app widgets
  through them, and `onUpdate` filters ids against the ids it really manages.
- **Internal receivers (3, `exported="false"`):** `.features.notify.CheckInReminderReceiver`,
  `.features.notify.CycleReminderReceiver`, `.features.system.BootReceiver`.
- **Services / providers:** none (0). Widgets use `RemoteViews`; the cropper passes absolute
  paths; there is no `FileProvider`.
- **Deep links:** no URI schemes and no browser entry points. Navigation from widgets and
  notifications uses explicit in-app activities with extras:
  - `MainActivity.EXTRA_OPEN` (`"extra_open"`) = `"open_checkin"`, handled in `onCreate` and
    `onNewIntent`.
  - `StoriesActivity.EXTRA_OPEN` (`"open"`) = `"pinned"`, handled in `onCreate` to scroll to the
    pinned status section.
- **Permissions (9):** `INTERNET`, `ACCESS_NETWORK_STATE` (only for a configured remote provider),
  `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `POST_NOTIFICATIONS`, `USE_BIOMETRIC`
  (app lock), `ACTIVITY_RECOGNITION` (movement labels, requested lazily with a simulated
  fallback), `DETECT_SCREEN_CAPTURE` (API 34+ notice), `RECEIVE_BOOT_COMPLETED` (resync).
- **Network security:** `src/app/src/main/res/xml/network_security_config.xml` —
  cleartext denied by `base-config`, permitted only for `10.0.2.2`, `localhost` and `127.0.0.1`.
  Do not relax.
- **Backup:** `android:allowBackup="false"`, with backup and device-transfer rules under
  `res/xml/`. Application class `.App`; theme `Theme.PairSpace`.

## 4. Build & test quick reference (offline only)

Prerequisites: JDK 17 (`JAVA_HOME`), an Android SDK with platform `android-34` and build-tools 36,
a local Gradle 9.6 installation, and the vendored Maven repository `src/local-m2`.

```powershell
cd src

# Toolchain homes and daemons stay inside the checkout; the LOCALAPPDATA/TEMP redirection keeps
# the Kotlin daemon out of the real user profile (the sandbox denies that write).
$env:GRADLE_USER_HOME = "$PWD/.gradle-home"
$env:ANDROID_USER_HOME = "$PWD/.android-home"
$env:ANDROID_HOME      = "$env:LOCALAPPDATA\Android\Sdk"
$env:LOCALAPPDATA      = "$PWD/work/buildenv/localappdata"
$env:TEMP              = "$PWD/work/buildenv/tmp"
$env:TMP               = $env:TEMP

# Replace with your Gradle 9.6 installation (bin\gradle.bat).
$gradle = "<GRADLE_HOME>\bin\gradle.bat"

& $gradle --offline --console=plain --no-watch-fs clean assembleDebug testDebugUnitTest assembleRelease lintDebug

# Install the debug build on a connected device or emulator.
& $gradle --offline --console=plain :app:installDebug
adb shell am start -n com.pairspace.app/.features.splash.SplashActivity
```

`.\build.ps1` is the single entry point: it resolves Gradle and the Android SDK, pins the daemon
JVM, writes the gitignored `local.properties`, and runs the same gate (use `-SkipLint` to omit
`lintDebug`, `-GradleHome`/`-SdkRoot` to override discovery).

Hard constraints: **no network dependencies**, never add
`org.gradle.toolchains.foojay-resolver-convention` to `settings.gradle.kts`, never add
`gradle/gradle-daemon-jvm.properties` (JDK-25 daemon criteria). `gradle.properties` must keep
`org.gradle.java.installations.auto-download=false`.

JVM suite: **543 tests across 33 classes, expected 0 failures.** Static contracts that must be kept
in step with any change: `ManifestContractTest` (exact permission, activity and receiver sets),
`ExportDeleteContractTest` and `ExportDeleteGapTest` (exact table, export and wipe sets),
`NetworkPolicyTest`, `NoTrackingSdkTest`, `WidgetRouteContractTest`.

## 5. Playbooks

- **New table or feature with storage.**
  1. Row model + DAO in `<src>/data/Db.kt`; create the table in a new `createV<N>Schema` (guarded,
     idempotent, additive) and bump `VERSION`; add the table name to `AppDb.TABLES`.
  2. Add the repository API in `<src>/data/Repositories.kt`.
  3. Add the data to `Repositories.exportData()` (choose a stable JSON key) and to
     `App.wipeAllData()` if it introduces a file directory, preferences key or Keystore alias. A
     preferences-only store (the pattern used by `features/beta/BetaStore.kt` for the beta modules)
     still needs both: a top-level export object and an explicit wipe of its prefs file.
  4. Add the screen under `<src>/features/<name>/`, `exported="false"` in the manifest.
  5. Add a JVM test for the pure rules, then update `ExportDeleteContractTest`,
     `ManifestContractTest` and (if a route is involved) `WidgetRouteContractTest`.
- **New widget deep link.**
  1. Define the target activity and a stable extra/value constant on it.
  2. Build the `PendingIntent` with
     `requestCode = appWidgetId * 16 + providerOffset + slot` and
     `FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE`; cancel it in `onDeleted` with `FLAG_NO_CREATE`.
     Keep the offset inside the provider's own range (couple widget 0–7, days-together widget 8–15).
  3. Handle the extra in `onCreate` and `onNewIntent` of the target activity.
  4. Extend `WidgetDeepLinkTest` and the receiver/activity counts pinned in `ManifestContractTest`.
- **New private screen.**
  1. Extend `BaseActivity` (palette, theme mode, app-lock `FLAG_SECURE`); never set
     `FLAG_SECURE` locally.
  2. Install `ScreenCaptureGuard.install(this)` in `onResume`; it is idempotent and self-disables
     below API 34.
  3. Use `Ui`/`Palette`/`Colorful` tokens only, no hardcoded colours, both light and dark correct,
     touch targets ≥48 dp, off-main-thread database and bitmap work, state saved and restored,
     singular/plural copy correct, no epoch-0 rendering.
  4. Manifest entry `exported="false"`; if it needs a widget target, follow the deep-link playbook.
- **New pure rule.** Put it in `<src>/domain/` with no Android imports, test it in
  `app/src/test/java` first, then call it from the screen or repository.
- **Privacy-sensitive change.** Run `ExportDeleteContractTest`, `ExportDeleteGapTest`,
  `ManifestContractTest` and `NetworkPolicyTest`; confirm the table registry, media directories,
  preferences keys, Keystore aliases and alarms are all covered by export and wipe.

## 6. Roadmap (NOT implemented — do not invent paths)

Recipes and a meal planner, a gift vault, watch party, co-working room, virtual pet/room,
conflict-repair journeys, shared albums, time capsules, song of the day, voice and video postcards,
remote two-device sync, and lock-screen widgets. Each would need its own schema, UI and
export/delete registration following §5. The six beta modules (money, chores, lists, decks, love
languages, game night) are implemented and covered in §1; they are beta and still local-only.


## 8. Licensing

Apache License 2.0 (`LICENSE`). Third-party attribution lives in `NOTICE`.
Every Kotlin source file starts with `// SPDX-License-Identifier: Apache-2.0`;
new files must carry the same header. The license grants no rights to the
"PairSpace" name or logo — forks must rename the product.

## 9. LAN pairing core (beta)

`pairing/` implements Phase 1 of [docs/LAN_PAIRING.md](docs/LAN_PAIRING.md):
`PairingCrypto` (P-256 ECDH + HKDF-SHA256 + AES-256-GCM, on-curve validation),
`PairingCode`/`Sas` (8-char invite, 6-digit safety code), `FrameCodec` (u32 length prefix,
64 KiB cap, AAD `1|dir|seq`), `ReplayWindow` (64-frame), `SyncMerge` (lamport/device LWW,
tombstones, conflict surfacing). Pure JVM, 74 tests. Phase 2 adds the TCP transport and a
loopback end-to-end test; Phase 3 adds the pairing UI, `peers` table and export/wipe wiring.

