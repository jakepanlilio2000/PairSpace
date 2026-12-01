# PROJECT_INDEX — PairSpace (agent navigation)

**Read this first**, then [`AGENTS.md`](AGENTS.md). Keep §1 and §2 current whenever screens,
providers, tables or routes change.

- Native Android, Kotlin + framework Views only (no AndroidX, Compose, Room, Play Services).
- Package `com.pairspace.app`; `minSdk 29` / `targetSdk 34` / `compileSdk 34`.
- Source root: `src/app/src/main/java/com/pairspace/app/` (written below as
  `<src>/…`). Resources: `src/app/src/main/res/`. Tests:
  `src/app/src/test/java/com/pairspace/app/`.
- Manifest: `src/app/src/main/AndroidManifest.xml`.

> **Scope honesty.** Both the couples feature set and the roadmap surfaces (hub, recipes/meal
> planner, gift vault, watch party, co-working, virtual pet, repair journeys, albums, time capsules,
> song of the day, voice/video postcards, LAN pairing UI, lock-screen redaction) are implemented and
> tested in `1.1.0`. §6 lists what is deliberately still open — remote sync, the v7 `peers`
> table, and a platform keyguard host. Do not describe an open item as shipped.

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
| Roadmap | Explore hub: four groups, fourteen tiles, three entry rows (Home / You / Settings) | `<src>/features/hub/RoadmapHubActivity.kt`, `res/values/strings_roadmap_hub.xml` | `MainActivity.OPEN_EXPLORE` + `pendingOpen`, Settings Explore/Security rows | — | `RoadmapNavContractTest` |
| Roadmap | Recipes, weekly meal planner, grocery diff | `<src>/features/recipes/{RecipesActivity,RecipeDraft}.kt` | `<src>/domain/MealPlan.kt`, `Repositories.recipe*/setPlanSlot/groceryDiff/addMissingToGrocery` | `recipes`, `meal_plans` (`FieldCipher`) | `MealPlanTest`, `RecipeDraftTest` |
| Roadmap | Gift vault with shared/private visibility | `<src>/features/gifts/GiftVaultActivity.kt` | `<src>/domain/GiftVault.kt`, `Repositories.gift*` | `gifts`; PRIVATE rows are encrypted and excluded from partner/sync surfaces | `GiftVaultTest` |
| Roadmap | Watch party: local playback log, reactions, countdown | `<src>/features/watchparty/WatchPartyActivity.kt` | `<src>/domain/WatchParty.kt`, `Repositories.watchParty*/partyEvents/appendPartyEvent` | `watch_parties`, `watch_events` | `RoadmapPlayScreenContractTest` |
| Roadmap | Co-working room: focus blocks, breaks, daily goal/streak | `<src>/features/coworking/CoWorkingActivity.kt` | `<src>/domain/Pomodoro.kt`, `Repositories.focusConfig/saveFocusConfig/startFocusSession/finishFocusSession` | `focus_sessions`, `focus_meta` | `PomodoroTest`, `RoadmapPlayScreenContractTest` |
| Roadmap | Virtual pet and room, care log, stages | `<src>/features/pet/VirtualPetActivity.kt` | `<src>/domain/PetState.kt`, `Repositories.pet/createPet/petCare/renamePet/setRoomTheme` | `pet_state`, `pet_events` | `PetStateTest`, `RoadmapPlayScreenContractTest` |
| Roadmap | Conflict-repair journeys and complement jar | `<src>/features/repair/RepairJourneyActivity.kt` | `<src>/domain/Journeys.kt`, `Repositories.answerJourneyStep/answerJourneyPartnerStep/advanceJourney/abandonJourney/addAffirmation` | `journeys`, `journey_steps`, `affirmations` | `JourneysTest`, `RoadmapPlayScreenContractTest` |
| Roadmap | LAN pairing and peer management UI (phase 2) | `<src>/features/pairing/{PairingActivity,PeersActivity}.kt` | `<src>/pairing/{LanTransport,PeerDirectory,PairingCrypto,PairingCode,FrameCodec,ReplayWindow,SyncMerge}.kt` | pairing session/peer discovery today; the persistent `peers` table is v7 (Phase 3) | `LanTransportTest`, `PairingCryptoTest`, `PairingCodeTest`, `FrameCodecTest`, `ReplayWindowTest`, `SyncMergeTest` |
| Roadmap | Shared albums with on-this-day | `<src>/features/albums/SharedAlbumsActivity.kt` | `<src>/domain/Albums.kt`, `Repositories.album*/createAlbum/addAlbumItem`, `<src>/features/media/MediaFiles.kt` | `albums`, `album_items`; `filesDir/albums` | `AlbumsTest` |
| Roadmap | Time capsules: sealed letters with a date gate | `<src>/features/capsules/TimeCapsuleActivity.kt` | `<src>/domain/CapsuleLock.kt`, `Repositories.capsule*/openCapsule` | `capsules`; `filesDir/capsules` | `CapsuleLockTest` |
| Roadmap | Song of the day and history | `<src>/features/song/SongOfTheDayActivity.kt` | `<src>/domain/SongOfDay.kt`, `Repositories.song*` | `songs` | — (pure date/streak display through `TimeFmt`) |
| Roadmap | Voice and video postcards | `<src>/features/postcards/PostcardsActivity.kt` | `<src>/domain/Postcard.kt` (`PostcardRules`), `Repositories.postcard*` | `postcards`; `filesDir/postcards`; `RECORD_AUDIO` requested lazily | `PostcardRulesTest` |
| Roadmap | Lock-screen redaction engine and widget compact variants | `<src>/domain/{LockScreen,WidgetRedaction,WidgetSizeBucket}.kt`, `res/layout/widget_*_compact.xml` | `LockScreen.project`, `WidgetRedaction.forZone`, providers' `variantFor`; `SettingsActivity` refreshes widgets on the app-lock toggle | `lock_screen_meta` | `LockScreenTest`, `WidgetRedactionTest`, `WidgetKeyguardContractTest` |
| v1.1 | Encrypted `.pairspace` backup and restore | `<src>/features/backup/{BackupActivity,BackupController,RestoreController,BackupDocuments}.kt`, `<src>/features/system/RestoreGuard.kt`, `<src>/data/BackupSnapshot.kt` | `<src>/domain/backup/*` (`BackupFormat`, `BackupCrypto`, `BackupArchive`, `BackupManifest`, `BackupPolicy`, `FieldEnvelope`, `BackupPaths`, `BackupFieldColumns`, `RestorePlan`), `core/FieldCipher.decryptStrict`, `TokenCipher.decryptFieldStrict`, `data/SettingsStore.backupJson()` | `filesDir/backup` (staging/pre-restore/marker), `cacheDir/backup` (share scratch); no table | `BackupFormatTest`, `BackupArchiveTest`, `BackupContractTest` |
| v1.1 | LAN discovery (`_pairspace._tcp.`) and pure QR pairing | `PairingActivity` (nearby list + QR), `<src>/features/pairing/{NsdDiscovery,QrView}.kt` | `<src>/pairing/DiscoveryRecord.kt`, `<src>/domain/qr/{QrMatrix,QrPayload}.kt`, `PairingCrypto.fingerprintLong` | — | `DiscoveryRecordTest`, `QrMatrixTest`, `QrPayloadTest` |
| v1.1 | Zero-knowledge relay (operator component) | `providers/RelayProvider.kt` (`HttpJson.requestText`) | `relay/server.mjs` + `relay/contract/v1.json` (repo root, outside Gradle), `<src>/pairing/{RelayFrames,RelayWire}.kt` | — | `RelayWireTest`, `relay/test/*.test.mjs` (node) |
| v1.1 | Doodle canvas and live canvas widget | `<src>/features/doodle/{DoodleActivity,DoodleView,DoodleRenderer,DoodleStore,DoodleMetaCodec}.kt`, `<src>/features/widget/LiveCanvasWidgetProvider.kt`, `res/layout/widget_live_canvas*.xml`, `res/xml/live_canvas_widget_info.xml` | `<src>/domain/{Doodle,CanvasWidget}.kt`, `features/widget/WidgetRequestCodes.kt`, `pairing/CanvasTransfer.kt` | `pairspace_canvas` prefs, `filesDir/doodles`; export key `doodles` | `DoodleTest`, `CanvasTransferTest`, `WidgetDeepLinkTest` |
| v1.1 | Couple Wrapped | `<src>/features/wrapped/{WrappedActivity,WrappedCardRenderer,WrappedPoster,WrappedSourcesLoader}.kt`, `<src>/features/share/ShareProvider.kt` | `<src>/domain/CoupleWrapped.kt` (periods/stats/cards) | `cacheDir/wrapped` (share PNG) | `CoupleWrappedTest` || Privacy | App lock, screenshot notice, boot resync, export/delete | `<src>/features/security/{AppLock,AppLockActivity,ScreenCaptureGuard}.kt`, `<src>/features/settings/SettingsActivity.kt` | `App.wipeAllData()`, `Repositories.exportData()`, `<src>/features/system/BootReceiver.kt`, `<src>/features/notify/CheckInReminderReceiver.kt` | prefs + Keystore aliases | `SecurityFixContractTest`, `ManifestContractTest`, `NetworkPolicyTest`, `ExportDeleteContractTest` |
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
| Export / delete registry | `<src>/data/Repositories.kt` (`exportData`), `<src>/data/Db.kt` (`TABLES` = 34 tables), `<src>/App.kt` (`wipeAllData`) | Every table in `TABLES` is wiped and, except the internal `outbox` queue, exported (34 top-level JSON keys, including the roadmap objects `recipes`, `mealPlan`, `gifts`, `watchParty`, `focus`, `pet`, `journeys`, `affirmations`, `albums`, `capsules`, `songs`, `postcards`, `lockScreen`, `beta` and the v1.1 `doodles` key). Export also carries stored photo paths, milestones, the `locations.activity` column, cycle data, trips, pinned status, countdowns, inbox and the beta modules' whole JSON store under the top-level `beta` key. Wipe order: notifications → rows and preferences (including the `pairspace_beta` JSON store) → app-private files (`filesDir/store`, diagnostics, tile caches, `albums`, `capsules`, `postcards`, `doodles`, `backup`, `cacheDir/backup`, whole cache dir) → database file → Keystore keys → alarms → app-lock reset → provider refresh → widget refresh |
| Beta module storage | `<src>/features/beta/BetaStore.kt` | One app-private preferences file (`pairspace_beta`) holds `<module>.<key>` JSON objects; `App.beta` owns it, `App.betaExportJson()` is attached by `Repositories.exportData()` as top-level `beta`, and `App.wipeAllData()` calls `BetaStore.clearAll()`. Reads are defensive (missing/corrupt → null); modules are `money`, `chores`, `lists`, `decks`, `lovelang`, `games` |
| Encryption at rest | `<src>/core/TokenCipher.kt`, `<src>/core/FieldCipher.kt` | AES/GCM with Android Keystore aliases `pairspace.token.v1`, `pairspace.field.v1`, `pairspace.applock.v1`; stored values use the `enc:v1:` prefix; legacy plaintext reads unchanged; decryption failure returns empty, never ciphertext |
| Screen capture | `<src>/features/security/ScreenCaptureGuard.kt` | API 34+ only, idempotent, installed from `onResume`; skips windows that are already `FLAG_SECURE` or app-locked |
| Boot resync | `<src>/features/system/BootReceiver.kt` | `BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, `TIME_SET`, `TIMEZONE_CHANGED`; re-arms check-in and cycle reminders and refreshes both widgets; work runs off the main thread via `goAsync()` |
| App lock | `<src>/features/security/AppLock.kt`, `<src>/ui/Theme.kt` (`BaseActivity`) | Biometric or device-credential gate; 30 s / 1 min / 5 min re-lock grace normalised to the supported set; `FLAG_SECURE` is set in one place (the base activity) and only while the lock is enabled |
| Meal plan | `<src>/domain/MealPlan.kt` | Monday-based week bucket, 21 slots; `dayDate` clamps an out-of-range index; ingredients are lowercased, whitespace-collapsed, quantity-only tokens dropped and a leading quantity stripped; recipe text is capped and the servings clamped 1..24; `diff`/`diffForWeek` keep required order, dedupe and ignore a deleted recipe |
| Gift privacy | `<src>/domain/GiftVault.kt` | PRIVATE gifts are encrypted at rest **and** excluded from `partnerFacing` and `syncable`; `visibleToPartner`/`isSyncable` are the only gates the partner and pairing layers may use |
| Capsule lock | `<src>/domain/CapsuleLock.kt` | Date-first, instant-second: `unlockDate` is authoritative and the cached `unlockAtMs` is recomputed by `normalize`; `canOpen` requires an unopened capsule, `today >= unlockDate`, `now >= unlock instant` and `now >= createdAt` (clock rollback unlocks nothing); sealed overlays read title/date only |
| Pet state | `<src>/domain/PetState.kt` | `hunger` is a **satiety** meter (100 full, 0 starving): feeding adds, time decays 4/2/1 per hour, drift is capped at 168 h, and the yesterday/check-in mood rule runs once per local day (never on a clock rollback); `hungerLabel` reads low values as hungry |
| Co-working / pomodoro | `<src>/domain/Pomodoro.kt` | Phases clamp to 60 s .. 90 min; a long break lands every `roundsBeforeLong` completed work rounds; elapsed is clamped at zero; the daily summary counts only completed WORK sessions that started today; the streak forgives today when it has not ended yet |
| Repair journeys | `<src>/domain/Journeys.kt` | Four append-only templates; `advance` moves exactly one step and enters a 20-minute cool-down; `isStepAnswered` is the one gate (TOGETHER: one answer, EACH: both). The second answer is a clearly-labelled local stand-in until LAN sync (v7) |
| Shared albums | `<src>/domain/Albums.kt` | On This Day matches `today ± 1 day` for years 1..10 back and a 29 February only matches a leap window; month buckets sort newest first; the cover falls back to the newest item; 500 items per album |
| Postcards | `<src>/domain/Postcard.kt` (`PostcardRules`) | Clips clamp to 1..30 s; payload must be a non-empty file under 8 MiB; the waveform is 32 buckets in 16 levels and a corrupt stored value decodes to empty; a `createdAt` of 0 is never expired |
| Lock-screen redaction | `<src>/domain/LockScreen.kt`, `<src>/domain/WidgetRedaction.kt`, `<src>/domain/WidgetSizeBucket.kt` | Two bits per card kind hold HIDDEN/TITLES_ONLY/FULL; HIDDEN renders only the fixed placeholder, TITLES_ONLY an empty body and FULL a sanitized body; `isSafe` rejects a "public" card that still carries prose. Widgets: locked ⇒ static neutral label, compact ⇒ text-only, missing host options ⇒ full layout |
| Encrypted backup | `<src>/domain/backup/` | `PSBK1` header (103 bytes) authenticated by an HMAC header tag (the passphrase check); AES-256-GCM chunks with nonce = 8-byte prefix ‖ u32 index and uniform AAD; a FINAL chunk closes the stream, so truncation/reorder/splice fail. Field cells travel as `benc:v1` bound to `table|column` and are re-encrypted under the target Keystore. Restore is stage → verify → rename swap → smoke read → cleanup, with a durable marker recovered before the database opens. |
| QR payload and discovery | `<src>/domain/qr/`, `<src>/pairing/DiscoveryRecord.kt` | Byte mode, ECC M, versions 1–10; capacity is derived and pinned per version; Reed–Solomon over GF(256); all eight masks with ISO penalty. `pairspace://pair/1?c&e&f` is strict (no unknown/duplicate keys, ASCII only, ≤128 chars, worst case 64 → version 5). Discovery TXT is a hint only: the SAS remains the key check. |
| Live canvas widget | `<src>/features/widget/LiveCanvasWidgetProvider.kt` | App lock on ⇒ neutral placeholder for every target, no `DoodleStore` read, no bitmap decode, no `setImageViewBitmap`; the placeholder layout has no `ImageView`. Unlocked ⇒ one bounded sampled bitmap (128..512 px) decoded once per update and recycled. |
| Relay | `relay/server.mjs`, `<src>/pairing/RelayFrames.kt` | Opaque `box` = `0x01` ‖ nonce12 ‖ AES-256-GCM under the paired root keys, AAD `relay/1|from|to|frameId`; the server has no key, no account and no plaintext, and logs only method/path/status/bytes/ms. Caps/TTL/lease are pinned in `relay/contract/v1.json`, read by both suites. || LAN pairing | `<src>/pairing/` | ECDH P-256 + HKDF-SHA256 + AES-256-GCM; 8-char invite without look-alike characters; 6-digit SAS compared by the humans; u32 length-prefixed frames with a 64 KiB cap and `1|dir|seq` AAD; 64-frame replay window; LWW merge with tombstones. Pairing/peer screens install the capture guard; the pairing screen aborts an attempt when it is screenshotted |

## 3. Navigation & manifest map

- **Launcher:** `.features.splash.SplashActivity` — the only exported activity (theme
  `Theme.PairSpace.Splash`). All other 48 activities are `exported="false"`: the 32 non-launcher
  pre-roadmap screens (onboarding, chat, memories, stories, location, love map, timers, cropper,
  cycle, settings, security and the six beta modules), the 13 roadmap screens below and the three
  v1.1 screens (`features.backup.BackupActivity`, `features.doodle.DoodleActivity`,
  `features.wrapped.WrappedActivity`).
- **Roadmap activities (13, all private, no intent filters):**
  `.features.hub.RoadmapHubActivity` (the hub), `.features.recipes.RecipesActivity`,
  `.features.gifts.GiftVaultActivity`, `.features.watchparty.WatchPartyActivity`,
  `.features.coworking.CoWorkingActivity`, `.features.pet.VirtualPetActivity`,
  `.features.repair.RepairJourneyActivity`, `.features.albums.SharedAlbumsActivity`,
  `.features.capsules.TimeCapsuleActivity`, `.features.song.SongOfTheDayActivity`,
  `.features.postcards.PostcardsActivity`, `.features.pairing.PairingActivity` and
  `.features.pairing.PeersActivity`. The hub is reached from one Home row, one You row and one
  Settings row; pairing/peers are also in Settings › Security. The hub now has **14 tiles** (Doodle
  in Play, Couple Wrapped in Media); the backup screen is reached from Settings › Privacy and from
  Welcome ("Restore from backup").
- **v1.1 activities (3, all private, no intent filters):**
  `.features.backup.BackupActivity`, `.features.doodle.DoodleActivity`,
  `.features.wrapped.WrappedActivity`.
- **Exported receivers (3):** `.features.widget.DaysTogetherWidgetProvider`,
  `.features.widget.CoupleWidgetProvider` and `.features.widget.LiveCanvasWidgetProvider`, each with
  an `APPWIDGET_UPDATE` intent filter and a widget-info meta-data entry. The canvas widget declares
  `updatePeriodMillis="0"` (provider-driven, never polling). They are exported because the platform
  discovers app widgets through them, and `onUpdate` filters ids against the ids it really manages.
- **Internal receivers (3, `exported="false"`):** `.features.notify.CheckInReminderReceiver`,
  `.features.notify.CycleReminderReceiver`, `.features.system.BootReceiver`.
- **Services / providers:** 0 services and **1 provider** — `.features.share.ShareProvider`
  (`exported="false"`, `grantUriPermissions="true"`, authority `${applicationId}.share`), the
  hand-written read-only endpoint for the Wrapped PNG because AndroidX `FileProvider` is
  unavailable. Widgets still use `RemoteViews` and the cropper passes absolute paths.
- **Deep links:** no URI schemes and no browser entry points. Navigation from widgets and
  notifications uses explicit in-app activities with extras:
  - `MainActivity.EXTRA_OPEN` (`"extra_open"`) = `"open_checkin"` (focus the check-in card) or
    `"open_explore"` (`OPEN_EXPLORE`, open the roadmap hub once), handled in `onCreate` and
    `onNewIntent`; the value is cleared before the activity starts.
  - `StoriesActivity.EXTRA_OPEN` (`"open"`) = `"pinned"`, handled in `onCreate` to scroll to the
    pinned status section.
  - `DoodleActivity.EXTRA_OPEN` (`"extra_open"`) = `"open_doodle"` ("tap to reply" from the live
    canvas widget), handled in `onCreate` and `onNewIntent`.
  - `BackupActivity.EXTRA_MODE` (`"extra_mode"`) = `"restore"` (Welcome's restore entry), which
    opens the SAF picker immediately.
- **Permissions (10):** `INTERNET`, `ACCESS_NETWORK_STATE` (only for a configured remote provider),
  `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `POST_NOTIFICATIONS`, `USE_BIOMETRIC`
  (app lock), `ACTIVITY_RECOGNITION` (movement labels, requested lazily with a simulated
  fallback), `DETECT_SCREEN_CAPTURE` (API 34+ notice), `RECEIVE_BOOT_COMPLETED` (resync) and
  `RECORD_AUDIO` (voice postcards only, requested when the user taps record; a denial keeps the
  text and video-picker paths). There is no `CAMERA`, storage, contacts or background-location
  permission.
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

JVM suite: **816 tests across 65 classes, expected 0 failures.** Static contracts that must be kept
in step with any change: `ManifestContractTest` (exact permission, activity and receiver sets),
`ExportDeleteContractTest` and `ExportDeleteGapTest` (exact table, export and wipe sets),
`NetworkPolicyTest`, `NoTrackingSdkTest`, `WidgetRouteContractTest`, `WidgetDeepLinkTest`,
`WidgetKeyguardContractTest`, `RoadmapNavContractTest` (hub shape/targets/entry rows) and
`RoadmapPlayScreenContractTest` (the four play/connection screens).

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

## 6. Roadmap status (1.1.0)

**Implemented in this release** (all private, local-first and covered by tests): the Explore hub and
its fourteen destinations — recipes + weekly meal planner + grocery diff, gift vault with
shared/private visibility, watch party (local playback log), co-working room (focus blocks), virtual
pet and room, conflict-repair journeys and the complement jar, shared albums with on-this-day, time
capsules with a date lock, song of the day, voice/video postcards, the doodle canvas and Couple
Wrapped; plus LAN pairing phase 1–2 (crypto, transport, pairing/peers screens), the lock-screen
redaction engine, compact/keyguard widget layouts, the `RECORD_AUDIO` permission for voice postcards,
and the v1.1 power upgrades: the encrypted `.pairspace` backup/restore, `_pairspace._tcp.` discovery
with the pure-Kotlin QR payload, the optional zero-knowledge relay (`relay/`) and the live canvas
widget. See `docs/design/D_INTEGRATION_AUDIT.md` and
`docs/design/{G_BACKUP_DISCOVERY_RELAY,H_WIDGET_WRAPPED}.md` for the design contracts.

**Still open — do not describe as shipped:**

- **Remote two-device sync of content** (`B_SYNC_PAIRING.md` Phase 4): the transport, SAS pairing,
  merge primitives and the sealed relay frames exist, but no screen syncs chat/check-ins/location/
  roadmap records yet (the doodle `canvas.post` event and 16 KiB chunk codec are ready for that
  phase), and the optional HTTPS/relay providers remain manual configuration.
- **Persistent `peers` table and peer export/wipe** (`docs/LAN_PAIRING.md` Phase 3 persistence): the
  pairing/peers screens work with an in-memory one-peer session; the table is v7 work together with
  its exact export/wipe registration.
- **Keyguard widget host**: `widgetCategory="home_screen|keyguard"` and compact layouts are declared,
  but Android removed the third-party keyguard host in API 21 and `minSdk` is 29; the redaction
  engine is ready for the platform's public/glance surface, which is a platform capability. The live
  canvas widget is deliberately `home_screen` only.
- **Watch-party / co-working real-time sharing**: both are local logs in this phase and the UI says
  so; no streaming, media library or background sync service is bundled.

The six beta modules (money, chores, lists, decks, love languages, game night) remain implemented and
are covered in §1; they are beta and still local-only.


## 8. Licensing

Apache License 2.0 (`LICENSE`). Third-party attribution lives in `NOTICE`.
Every Kotlin source file starts with `// SPDX-License-Identifier: Apache-2.0`;
new files must carry the same header. The license grants no rights to the
"PairSpace" name or logo — forks must rename the product.

## 9. LAN pairing, discovery and relay (phase 2 + v1.1 shipped)

`pairing/` implements Phases 1–2 of [docs/LAN_PAIRING.md](docs/LAN_PAIRING.md):
`PairingCrypto` (P-256 ECDH + HKDF-SHA256 + AES-256-GCM, on-curve validation),
`PairingCode`/`Sas` (8-char invite, 6-digit safety code), `FrameCodec` (u32 length prefix,
64 KiB cap, AAD `1|dir|seq`), `ReplayWindow` (64-frame), `SyncMerge` (lamport/device LWW,
tombstones, conflict surfacing), `LanTransport` (TCP host/join, handshake, SAS confirmation,
single-peer session) and `PeerDirectory` (peer lookup/storage seam). Pure JVM tests:
`PairingCryptoTest`, `PairingCodeTest`, `FrameCodecTest`, `ReplayWindowTest`, `SyncMergeTest` and
`LanTransportTest` (including a loopback end-to-end run), `DiscoveryRecordTest`, `QrMatrixTest`,
`QrPayloadTest`, `RelayWireTest` and `CanvasTransferTest`. Phase 3 is partially shipped: the
pairing and peers screens exist and are private, but the persistent `peers` table, its export/wipe
wiring and real peer persistence are v7 work. Phase 4 (content sync UI) is not implemented. v1.1 adds `_pairspace._tcp.` discovery
(`features/pairing/NsdDiscovery.kt`, `pairing/DiscoveryRecord.kt`), the pure-Kotlin QR encoder and
`pairspace://pair/1?c=…&e=…&f=…` payload (`domain/qr/`, `features/pairing/QrView.kt`), and the
zero-knowledge relay transport (`relay/`, `pairing/RelayFrames.kt`, `providers/RelayProvider.kt`);
the relay client is default-off and the sync engine that seals events remains Phase 4 work.

