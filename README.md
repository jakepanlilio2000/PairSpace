# PairSpace

**A private, offline-first, ad-free Android alternative to Couple360.**

PairSpace is a native Android app for two people in a relationship: live presence and distance, a
pair of home-screen widgets, chat, memories and a memory calendar, daily stories, count-up and
countdown timers, a Love Map, an optional cycle tracker with a partner care view, and six local
beta modules (shared expenses, chores, lists, question decks, love languages and game night).
Everything runs on the phone. There is no account server, no telemetry pipeline and no advertising:
the app ships with empty provider defaults and only talks to a server you configure yourself.

Current status: **1.0.1-beta, early and actively developed.** 469 JVM tests across 33 classes, 0 failures.

## Why PairSpace?

- **No ads, no billing, no subscriptions.** There is no ad placement, purchase flow or paywall in the
  app, and no attribution or tracking SDK in the source tree.
- **Local-first storage.** Accounts, chat, memories, settings and cycle data live in SQLite and
  app-private preferences on the device. User-authored text is encrypted at rest with AES/GCM keys
  held in the Android Keystore.
- **Complete JSON export and one-tap delete.** Export every stored record as unencrypted JSON
  through the system share sheet, or delete everything: database rows and file, photos, tile
  caches, diagnostics, Keystore keys, alarms, notifications and widget state.
- **Biometric app lock.** Optional biometric or device-credential gate with a configurable re-lock
  grace. While locked, every window is `FLAG_SECURE`, so it cannot be captured or previewed, and the
  widgets hide the relationship day count.
- **Configurable endpoints.** An optional HTTPS server and map-tile templates are entered in the
  app; cleartext is allowed only for loopback and emulator hosts.
- **Offline-reproducible build.** Gradle 9.6 and AGP 9.5 come from local installations, every
  dependency resolves from a vendored Maven repository, and the full build runs with `--offline`.

## Features

### Live Presence & Widgets

- Distance and movement state for your partner — resting, walking, running, cycling or driving —
  with a last-update label. The built-in partner is a deterministic local demo and is always
  labelled as simulated; a configured server can supply a real fix.
- Places: saved locations with arrival alerts, once-per-day de-duplication and a location history.
- Love Map: trips and their stops, a standard/satellite style switch, a tile template per style, a
  live travel simulation and a bounded on-disk tile cache with an offline grid fallback.
- Two home-screen widgets: days together, and couple status (connection, last update, pinned
  status). Every tappable zone opens the matching screen; colours follow the in-app theme; while
  the app lock is on, the widget shows a neutral label instead of the day count.
- Daily check-ins and streaks.

### Communication & Stories

- Chat with stored history, read receipts, unread counts and day grouping; the local demo partner
  answers deterministically so the screen is usable without a server.
- Inbox with typed entries, plus local notifications only — place arrivals, the daily check-in
  reminder and cycle reminders. No push service, no remote trigger.
- Daily stories with a 24-hour display window, photo or gradient backgrounds and reactions.
  Expired stories are kept for up to a year so the memory calendar can still show the day.
- Status pinning: pin a line — optionally from a story — to your partner card and the couple widget.

### Memories, Calendar & Media

- Memories with title, note, place, date, photos and an optional milestone label; entries can be
  authored by either partner.
- Memory Calendar: a month grid combining memories and stories, with per-day detail.
- Offline photo cropper for picked or captured images, used before attaching memory, story and
  profile photos. Images are downscaled and stored in app-private storage.

### Timers & Rituals

- Live count-up of time together, derived from the anniversary date.
- Saved countdowns with target dates; formatting is plural-correct and clamps at zero, so no
  `-1 days` labels and no epoch-0 artefacts.
- Anniversary day counts and next-milestone labels.

### Cycle Sync & Care

- Cycle tracker: log flow intensity, symptoms and notes per day; configure cycle and period length;
  record the actual end of a period.
- Phase estimate — menstrual, follicular, ovulation, luteal — with documented windows and an
  explicit "not enough data" state. Estimates only: never medical advice, contraception or a
  diagnosis.
- Partner care view that shows a phase label and a short, non-medical tip, never dates, flow or
  notes; "pause sharing" hides the phase entirely.
- Local period and care reminders, at most one per day, with no exact-alarm permission, re-armed
  after reboot, app update or a clock/timezone change.

### Beta modules

Six local-only modules, opened from **Settings → Beta modules** and still marked beta. They keep
their records as JSON in one app-private preferences file (`pairspace_beta`) instead of SQLite
tables, so no schema migration is involved; every record is included in the JSON export and removed
by delete-all.

- **Expenses.** Split costs between the two of you, set a monthly spending cap and track savings
  goals; each expense records who paid, a category and a deterministic split rule.
- **Chores.** A rotating chore list with dated turns, so "whose turn is next" is never ambiguous.
- **Lists.** Shared grocery and wish lists with check-off state and progress.
- **Question decks.** Curated question banks (Love Maps, Open-Ended, Rituals of Connection) with a
  deterministic daily card, per-deck progress, and answers that reveal only once both partners
  have written one.
- **Love languages.** A ten-question quiz scored per language, two love-tank gauges, and one
  rotating weekly goal.
- **Game night.** Four modes (Truth or Dare, Would You Rather, Deep Talk, Spicy) over a fixed local
  card bank, with deterministic draws and a daily streak.

Beta status means the set and its local storage may still change; everything is offline, uses the
same palette and privacy rules as the rest of the app, and is already covered by export/delete.

### Privacy & Security

- Local accounts with PBKDF2-HMAC-SHA256 password hashing (120,000 iterations, random salt,
  constant-time comparison); no plaintext password is stored.
- Biometric app lock with a 30 s / 1 min / 5 min re-lock grace, backed by its own Keystore alias.
- Screenshot detection notice on Android 14 and later for private screens when the lock is off, and
  `FLAG_SECURE` while it is on.
- Unencrypted JSON export of your own records, and a delete-all path that clears rows, files,
  caches, the database file, Keystore keys, alarms, notifications and widget state in one tap.
- `allowBackup=false`; no credential, key or certificate is committed to the repository.

### Personalisation

- System, light and dark themes driven by one shared palette token set across screens and widgets.
- Per-person avatar colour, invite codes without look-alike characters.
- Map style and per-style tile templates, including a fully offline grid.

## Roadmap

Explicitly **not shipped** — the following are planned and have no implementation in this release:

- Recipes and a meal planner
- A gift vault
- Watch party and a co-working room
- A virtual pet or shared room
- Conflict-repair journeys
- Shared albums, time capsules and song of the day
- Voice and video postcards
- Remote two-device sync
- Lock-screen widgets

## Tech stack & architecture

| Area | What it is |
|---|---|
| Language & UI | Kotlin against framework `android.view` Views. No AndroidX, Compose, Room, Retrofit or Play Services at runtime; one `BaseActivity` applies palette, theme mode and the app-lock window flag. |
| Platform | `minSdk 29`, `targetSdk 34`, `compileSdk 34`, package `com.pairspace.app`. |
| Build | Gradle 9.6, AGP 9.5 (built-in Kotlin support), JDK 17, vendored Maven repository, `--offline` only, no network at build time. |
| Persistence | SQLite through `SQLiteOpenHelper` (`data/Db.kt`, 16 tables, additive and idempotent migrations v2–v5) plus `SharedPreferences` for settings and the beta modules' JSON store (`features/beta/BetaStore.kt`). |
| Wiring | `App` is a small manual service locator (database, settings store, provider registry, 3-thread IO executor). `data/Repositories` is the only write path; screens never touch SQLite directly. |
| Domain | Pure Kotlin rules in `domain/` — distance, activity classification, presence simulation, cycle math, timers, day arithmetic — with no Android imports, which is what makes them unit-testable. |
| Providers | Interfaces for auth, backend, weather, map tiles, storage, analytics and notifications, with local, mock and HTTPS implementations selected at runtime. Defaults are local and empty. |
| Security | `TokenCipher` (AES/GCM, Android Keystore) underlying `FieldCipher` for user text; `res/xml/network_security_config.xml` denies cleartext except loopback hosts. |

## Getting started

Prerequisites:

- JDK 17, with `JAVA_HOME` pointing at it
- An Android SDK with platform `android-34` and build-tools 36
- A local Gradle 9.6 installation (`GRADLE_HOME`, or `-GradleHome` for the build script)
- The vendored Maven repository `src/local-m2`, generated once while offline with
  `src/tools/vendor-local-m2.ps1`

All commands run from `src`:

```powershell
cd src

# Keep Gradle, Android and Kotlin daemons inside the checkout instead of the user profile.
$env:GRADLE_USER_HOME = "$PWD/.gradle-home"
$env:ANDROID_USER_HOME = "$PWD/.android-home"
$env:ANDROID_HOME      = "$env:LOCALAPPDATA\Android\Sdk"
$env:LOCALAPPDATA      = "$PWD/work/buildenv/localappdata"
$env:TEMP              = "$PWD/work/buildenv/tmp"
$env:TMP               = $env:TEMP
$gradle = "<GRADLE_HOME>\bin\gradle.bat"   # local Gradle 9.6 installation

# Build the debug app and run the JVM unit suite.
& $gradle --offline --console=plain --no-watch-fs clean assembleDebug testDebugUnitTest

# Install on a connected device or emulator, then launch it.
& $gradle --offline --console=plain :app:installDebug
adb shell am start -n com.pairspace.app/.features.splash.SplashActivity
```

`build.ps1` performs the same steps with toolchain discovery and adds the full quality gate:

```powershell
.\build.ps1
```

The gate is `clean assembleDebug testDebugUnitTest assembleRelease lintDebug`. Build output lives in
`app/build/outputs/`; the release build is shrunk with R8 and resource shrinking, and is unsigned
unless release signing credentials are supplied through the environment.

## Privacy & security notes

- **Local by default.** The default backend is local: accounts, chat, memories, locations and cycle
  data are written to on-device SQLite and preferences. Nothing leaves the device unless you enter
  an HTTPS server URL and token, or a map-tile template, in Provider settings.
- **Network policy.** `res/xml/network_security_config.xml` denies cleartext traffic globally and
  permits it only for `10.0.2.2`, `localhost` and `127.0.0.1`, so a local development server is
  possible while real providers must use TLS.
- **Exported surface.** Only the launcher activity is exported. Every feature screen is
  `exported="false"`; the two widget receivers are exported solely for `APPWIDGET_UPDATE`; the
  reminder and boot receivers are not exported.
- **Encryption at rest.** User-authored text carries an `enc:v1:` prefix and is encrypted with
  AES/GCM keys in the Android Keystore. Identifiers, timestamps, coordinates and file paths stay
  plain by design, because they are needed for ordering and indexes.
- **Export is deliberately unencrypted.** It is produced for you, handed to the system share sheet
  and should be treated as sensitive.
- **Delete-all is complete.** It clears rows (`PRAGMA secure_delete` + `VACUUM`), then the database
  file, photos and avatars, diagnostics, tile caches, preferences, Keystore keys, scheduled alarms,
  notifications, app-lock state and widget content.

## Status & license

Early, actively developed. Version `1.0.1-beta`; the roadmap items above are not implemented, and
the beta modules remain local-only and may still change.


## License

PairSpace is released under the **Apache License 2.0**. You may use, modify and
redistribute it, including commercially, provided you keep the license and NOTICE
notices. The license includes an explicit patent grant and does not grant rights
to the "PairSpace" name or logo, so redistributions that change the product must
use their own name and icon. See [LICENSE](LICENSE) and [NOTICE](NOTICE).

## Provenance

PairSpace is an independent, clean-room implementation. It contains no
third-party application code, assets or binaries: every screen, data model and
algorithm in this repository was written for this project, and all artwork is
original or generated. Product names used in comparisons remain the trademarks
of their respective owners; the comparison is nominative only.

## LAN pairing (beta)

Phase 1 of serverless pairing is in `pairing/`: ECDH P-256 + HKDF + AES-GCM frames, an
8-character invite code, a 6-digit safety code the two people compare, replay protection and
an LWW sync merge. Transport, pairing UI and peer management are the next milestone; see
[docs/LAN_PAIRING.md](docs/LAN_PAIRING.md).

## Releases and signing

Debug builds need no setup. Release builds are signed from an out-of-repo
keystore described in [docs/SIGNING.md](docs/SIGNING.md) — never commit a key or
its passwords.
