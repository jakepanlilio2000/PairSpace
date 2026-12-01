# D — Integration & security audit (roadmap completion wave)

Scope: the integration of all PairSpace roadmap work into `feat/roadmap-complete` — the thirteen
roadmap activities plus their manifest entries, navigation, engines, tests, LAN pairing Phase 1–2,
the lock-screen/widget work and the final release gate. This note records what was audited, every
finding that was fixed, and what is deliberately still open. Companion documents:
[`A_SCHEMA_DOMAIN.md`](A_SCHEMA_DOMAIN.md), [`B_SYNC_PAIRING.md`](B_SYNC_PAIRING.md),
[`C_UI_NAV.md`](C_UI_NAV.md), [`../LAN_PAIRING.md`](../LAN_PAIRING.md).

## 1. How the wave was verified

| Check | Command / artefact | Result |
|---|---|---|
| Manifest inventory | `ManifestContractTest`, `RoadmapNavContractTest` | 46 activities (1 exported launcher + 45 private), 10 permissions, 5 receivers (2 exported widgets + 3 internal), 0 services, 0 providers |
| Roadmap screens | `RoadmapNavContractTest` (hub shape, targets, entry rows) | 4 groups, 12 tiles, one Intent per tile, every target declared and present on disk |
| JVM suite | `testDebugUnitTest` | **723 tests / 54 classes, 0 failures** |
| Build gate | `clean assembleDebug testDebugUnitTest assembleRelease lintDebug` | BUILD SUCCESSFUL in 3m 04s; lint `0 errors, 117 warnings` (warnings do not fail the gate; `abortOnError = true`) |
| Signed release | `apksigner verify --print-certs` on `artifacts/pairspace-1.0.1-beta-release.apk` | signed; `CN=PairSpace, OU=Open Source, O=PairSpace Contributors, C=US`; certificate SHA-256 `84CFD87A0040CAB986E79AF130EEA123FE0AF49A8F8BD03EBB163A2F54F4B082` |
| Emulator smoke | `adb` on `emulator-5554` (API 37), `adb logcat -b crash` | hub + all 12 tiles opened and returned; light and dark; rotation; export share sheet; delete-all; crash buffer empty |
| Secret hygiene | `git status`, `.gitignore` | no keystore, credentials, APK, cache or build output staged |

Release artefacts (produced by the gate above):

| File | Size | SHA-256 |
|---|---|---|
| `artifacts/pairspace-1.0.1-beta-debug.apk` | 5,207,030 B | `682CECA05AC3B565B2501CCB54B41DFEE45859E05D25C51F87BCDDA8E3DEC2A8` |
| `artifacts/pairspace-1.0.1-beta-release.apk` | 848,810 B | `BD297661BB3B6B8469B3AFDB07D39798A9BD5E02CD9B84CE5619510FC3AF0C1A` |

Emulator evidence: `screenshots/hub.png`, `screenshots/hub-dark.png`,
`screenshots/recipes.png`, `screenshots/pairing.png` (existing screenshots from earlier waves are
kept alongside). The app was installed with `adb install -r` on `emulator-5554`; the export share
sheet displayed the unencrypted JSON and delete-all returned the app to the Welcome screen.
`adb logcat -b crash` stayed empty for the whole run and the main log contained no `FATAL EXCEPTION`
or `ANR in com.pairspace.app` entry.

## 2. Findings and fixes

### INT-01 — Repair journeys could never advance (High, fixed)

`Repositories.answerJourneyStep` stored only `answerSelf`, while `advanceJourney` required a
non-blank `answerPartner` on `StepAudience.EACH` steps. Pairing Phase 3 (the source of a real
partner answer) is not shipped, so a user could answer every remaining step and still be stuck: a
dead end, not a future feature.

Fix:

- `Journeys.isStepAnswered(step, answer)` is the single pure gate (TOGETHER: this device's answer;
  EACH: both), used by `Repositories.advanceJourney`.
- `Repositories.answerJourneyPartnerStep(stepIndex)` records the labelled local stand-in
  (`Repositories.SIMULATED_PARTNER_ANSWER`) on an open EACH step, mirroring the existing
  `LocalPartnerBrain` simulated-partner pattern. It refuses a TOGETHER step or a non-open step, and
  the answer is encrypted at rest by `JourneyDao` like every other answer.
- `RepairJourneyActivity` offers "Record the other answer (local)" on an EACH step and re-renders;
  the cool-down and step gates are unchanged.
- `JourneysTest` pins the gate (EACH refuses a blank side, both answers advance) and the end-to-end
  wiring; the copy says the other answer is local, never that it came from the partner's own words.

### INT-02 — The pet's hunger meter was inverted (High, fixed)

`PetState.decayed` lowered `hunger` over time and `PetState.apply(FEED)` raised it, so the stored
number is **satiety** — but `hungerLabel` mapped low values to "Full" and high values to
"Very hungry". A week away therefore read as a full, cared-for pet. The same audit pass found a
second defect in the same function: `PetState.tick` re-applied the once-per-day sulk on every call,
so simply re-rendering the room could drain the mood meter.

Fix:

- `hungerLabel` now reads satiety: `>= 80 Full`, `>= 50 Satisfied`, `>= 25 Hungry`, else
  `Very hungry`; `needsCare` (`< 25`) is the matching prompt and is unchanged in direction.
- `tick` applies the yesterday/check-in mood rule **once per local day** and never after a clock
  rollback, so it is idempotent at the same instant and within a day.
- The screen label is `Fullness`, the meter keeps filling with satiety, and the engine/KDoc state
  the direction in one place.
- `PetStateTest` pins decay rates, the 168-hour cap, the clock-rollback no-op, the daily rule,
  labels, `needsCare`, stage thresholds and the seeded pet.

### INT-03 — `normalizeIngredient` did not honour its own promise (Medium, fixed)

The KDoc promised that a value which is only a quantity yields `null`, but `"2"` and `"1 1/2"`
(no trailing space) came back as ingredients. Added a `QUANTITY_ONLY` pattern checked before the
leading-quantity strip; `MealPlanTest` pins both forms and the normal matching/capping rules.

### INT-04 — Thirteen roadmap activities were not reachable (High, fixed)

`features/{hub,recipes,gifts,watchparty,coworking,pet,repair,albums,capsules,song,postcards,pairing}`
existed (or landed in `3257e0c`) but had no manifest entry and no navigation:

- the manifest now declares all thirteen with `exported="false"` and no intent filters;
- `RoadmapHubActivity` (new) is the single hub: four `Colorful.coloredSection` groups and twelve
  tiles, palette tokens only, 48 dp+ targets, `ScreenCaptureGuard` in `onResume`, scroll/last-tile
  state saved;
- entry rows: one under Home's shortcut grid, one at the top of the You content block, one in
  Settings under a new "Explore" section; pairing and paired-devices rows also live in Settings ›
  Security;
- `MainActivity.OPEN_EXPLORE = "open_explore"` is consumed once through the existing `pendingOpen`
  path, matching the value the couple widget's slot 7 already emits.

`ManifestContractTest` pins were updated deliberately: activities 33 → 46, permissions 9 → 10.

### INT-05 — Voice postcards recorded without the microphone permission (Medium, fixed)

`PostcardsActivity` uses `MediaRecorder` for the 30-second voice take but the manifest had no
`RECORD_AUDIO`. Added the install-time permission (requested lazily on the record action; a denial
degrades to the video picker), removed `RECORD_AUDIO` from the test's forbidden-token list, and
kept the exact-set pin at 10 so an accidental extra microphone-class permission still fails.
No `CAMERA`, storage, contacts or background-location permission was added; video is imported
through the system picker.

### INT-06 — Widgets were not repainted when the app lock flipped in Settings (Medium, fixed)

The providers redact user text while `appLockEnabled` is set, but the Settings toggle only called
`recreate()`; a private pinned status could stay on the home screen until the platform's 30-minute
update. Both the enable and the authenticated disable path now call `WidgetRefresh.requestAll(this)`.

### INT-07 — Private-screen guard coverage (verified)

All fourteen new activities (the hub + thirteen destinations) extend `BaseActivity`, install
`ScreenCaptureGuard.install(this)` from `onResume`, never touch `FLAG_SECURE` themselves, and
`FLAG_SECURE` remains owned by `BaseActivity` while the app lock is on. `PairingActivity` passes the
capture callback that aborts an attempt; `RepairJourneyActivity` passes the callback that hides the
journey preview. `RoadmapNavContractTest` / `RoadmapPlayScreenContractTest` keep that true.

### INT-08 — Encryption, logging and network invariants (verified)

- Every new table's user-authored columns go through `FieldCipher` (recipes, meal cells, gifts, watch
  party title/media reference/events, focus notes, pet name and notes, journey answers, affirmations,
  album titles/captions, capsule title/letter, songs, postcard captions) — checked in `Db.kt`.
- No new screen logs user text: the only logging in the tree remains `Logx` with class-level
  messages; no `println`, no ciphertext or plaintext in log lines.
- `res/xml/network_security_config.xml` and `app/build.gradle.kts` are untouched in this wave:
  HTTPS everywhere, cleartext only for `10.0.2.2`/`localhost`/`127.0.0.1`, and no new runtime
  dependency (LAN pairing uses `java.net` sockets, not a library).
- No keystore, password, `.env` or APK is tracked; `*.jks`/`keystore.properties`/`*.apk` stay
  ignored, and the release key remains at `%USERPROFILE%\pairspace-signing` outside the checkout.
- LAN pairing frames are AES-GCM ciphertext inside length-prefixed TCP frames; keys live in the
  Keystore; the pairing/peers screens are private and screenshot-guarded.

### INT-09 — Lock-screen host reality (documented limitation)

`LockScreen` (the redaction engine) is pure and unit-tested (`LockScreenTest`), and both widget info
XML files declare `widgetCategory="home_screen|keyguard"` with compact text-only layouts. Android
removed the third-party keyguard-widget host in API 21 and `minSdk` is 29, so on real devices the
"lock screen" surface is the public notification/glance path, not a rendered keyguard widget. The
engine is ready for that host; the platform does not provide one. This is recorded as a limitation,
not claimed as a shipped lock-screen widget.

## 3. Findings left open (deliberately)

| Id | Item | Why it is open |
|---|---|---|
| INT-10 | `peers` table, peer export/wipe and the SAS-verified peer persistence | LAN pairing Phase 3; `abdc6b3` shipped the transport and the pairing/peers UI as a one-peer, in-memory session. The v7 schema change owns the table and its export/wipe wiring — adding it silently now would break the exact export/wipe pins without the migration. |
| INT-11 | Remote HTTPS sync of roadmap entities (recipes, gifts, albums, …) | No remote backend is configured by default and the sync feed is by design the pairing layer (`B_SYNC_PAIRING.md`). The local-only note on each roadmap screen is accurate. |
| INT-12 | Watch-party / co-working real-time sharing | Both are local logs in this phase; the UI says so ("LAN sync arrives with pairing"). No streaming or media library is bundled. |
| INT-13 | Keyguard widget host | See INT-09: platform capability, not app code. |
| INT-14 | One canonical entry per screen | The hub is reachable from Home, You and Settings by design (C §1.2); every destination itself has exactly one entry. |

## 4. Files changed in this wave

- Manifest: `src/app/src/main/AndroidManifest.xml` (13 activities, `RECORD_AUDIO`).
- Navigation: new `features/hub/RoadmapHubActivity.kt`, `res/values/strings_roadmap_hub.xml`,
  `features/main/MainActivity.kt`, `features/settings/SettingsActivity.kt`.
- Fixes: `data/Repositories.kt`, `domain/Journeys.kt`, `domain/PetState.kt`,
  `domain/MealPlan.kt`, `features/repair/RepairJourneyActivity.kt`,
  `res/values/strings_roadmap_play.xml`.
- Tests: `ManifestContractTest` updated; new `RoadmapNavContractTest`, `MealPlanTest`,
  `GiftVaultTest`, `CapsuleLockTest`, `PetStateTest`, `PomodoroTest`, `JourneysTest`,
  `AlbumsTest`, `PostcardRulesTest`, `LockScreenTest`.
- Docs: this note, `PROJECT_INDEX.md`, `README.md`, `CHANGELOG.md`, `docs/LAN_PAIRING.md`,
  `AGENTS.md`.
