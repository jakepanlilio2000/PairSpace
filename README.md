# PairSpace

**A private, offline-first, ad-free Android alternative to Couple360.**

PairSpace is a native Android app for two people in a relationship: live presence and distance, a
pair of home-screen widgets, chat, memories and a memory calendar, daily stories, count-up and
countdown timers, a Love Map, an optional cycle tracker with a partner care view, six local beta
modules (shared expenses, chores, lists, question decks, love languages and game night), and a
roadmap hub with recipes and a meal planner, a gift vault, watch party, co-working, a virtual pet,
conflict-repair journeys, shared albums, time capsules, song of the day and voice/video postcards,
plus serverless LAN pairing. Everything runs on the phone. There is no account server, no telemetry
pipeline and no advertising: the app ships with empty provider defaults and only talks to a server
you configure yourself.

Current status: **1.1.0, early and actively developed.** 816 JVM tests across 65 classes, 0 failures.


### v1.1 Power Upgrades

- **Encrypted backup and restore.** *Settings → Encrypted backup* streams a sealed `PSBK1` archive
  into a document you choose (or shares the ciphertext through the system share sheet), and
  *Welcome → Restore from backup* brings it back: staged, hash-verified, swapped atomically and
  rolled back on any failure, with a durable marker so an interrupted swap recovers on the next
  start. Field-encrypted prose is rewritten into a portable passphrase-derived envelope on export
  and re-encrypted under the new device's Keystore on restore.
- **LAN discovery and QR pairing.** *Pair a phone* advertises and discovers `_pairspace._tcp.` on
  the same Wi-Fi and shows a scannable QR (`pairspace://pair/1?c=…&e=…&f=…`) drawn by the app's own
  pure-Kotlin QR encoder (byte mode, ECC M, versions 1–10). Discovery and QR only prefill the invite:
  the eight-character code, the six-digit safety comparison and the subnet warning still decide.
- **Doodle canvas.** Finger drawing with eight brush colours, three widths, undo/redo, an undoable
  clear and a square photo import (SAF + the existing cropper); saved as a bounded PNG/WebP under
  `filesDir/doodles` with preferences-only metadata and a `doodles` export key.
- **Live canvas widget.** A third home-screen widget shows the latest canvas and opens the editor
  ("tap to reply"). With the app lock on it renders a neutral placeholder — it never touches the
  canvas store, never decodes a bitmap and the placeholder layout has no `ImageView` at all.
- **Couple Wrapped.** A month or year story rendered as five Canvas cards (days together, check-in
  streak, places and distance, moments and top moods, shared costs and chores) with leap-year-aware
  periods, currency-correct money formatting and a shareable 1080 × 1920 PNG through a hand-written
  read-only content provider (AndroidX is not used).
- **Zero-knowledge relay (optional, operator-hosted).** The repo-root `relay/` directory is a
  single-file Node 20 server with Dockerfile and deploy notes: it routes opaque, already-sealed
  frames by fingerprint, needs no accounts, holds no key and logs no payload. The app's relay client
  is default-off and HTTPS-only (loopback excepted by the shipped network-security config).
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

### Explore hub & roadmap rituals

One private "Explore" hub (reached from Home, Settings and You) keeps twelve roadmap screens one tap
away. Everything is local-only in this release.

- **Recipes & meal planner.** Save recipes with ingredients, steps and notes, plan breakfast/lunch/
  dinner for the week, and push a normalised shopping diff ("2 Onions" matches "onions") into the
  shared grocery list.
- **Gift vault.** Ideas with occasion, price and date, in a shared tab or a private tab. Private
  gifts are encrypted at rest and excluded from anything the partner or the pairing layer could see.
- **Watch party.** A local watch-night log: what you are watching, a playback clock with seek,
  play/pause events and reactions. No streaming library is bundled.
- **Co-working room.** Focus blocks with short/long breaks, a daily goal, a streak and a room note.
- **Our pet.** A shared virtual pet with satiety, mood and energy meters, care actions, stages, XP
  and a small room; absence decay is capped so a long break never punishes you.
- **Repair journeys.** Four fixed conflict-repair templates with four steps each, a 20-minute
  cool-down between steps and a jar of compliments. Copy never quotes the disagreement.
- **Shared albums.** Albums of app-private photos with captions and an On This Day memory window
  (today ± 1 day, 1–10 years back, leap-day aware).
- **Time capsules.** Sealed letters with a future unlock date; the date gate is enforced by the
  repository and the sealed surface never reads the letter.
- **Song of the day.** One song, one line, a streak and a history.
- **Voice and video postcards.** A 1–30 second voice note (microphone permission requested only when
  you record) or a video picked through the system picker, with a generated waveform.
- **LAN pairing.** Pair two phones on the same Wi-Fi with an 8-character invite code and a 6-digit
  safety code you compare; the transport is end-to-end encrypted. Persistent peer storage and
  content sync are the next milestone.

### Lock screen & widget privacy

- The two existing widgets gain compact, text-only layouts and a declared keyguard category. While
  the app lock is on they show only neutral labels ("Private — open the app", "Your space") — no
  nickname, day count, pinned text or avatar.
- `LockScreen` is the pure redaction engine for any future glance surface: default-hidden cards,
  titles-only cards, or fully sanitised bodies, with a fixed label per card kind. Android removed
  the third-party keyguard-widget host in API 21, so this is the engine and the compact widget
  variants, not a platform-rendered lock-screen widget.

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

## Roadmap status

The roadmap surfaces above **are implemented in this release**. Deliberately still open (and not
presented as shipped):

- Remote two-device content sync (pairing Phase 4) and the sync/conflict UI.
- The persistent `peers` table with its export/wipe wiring (pairing Phase 3 persistence, v7 schema);
  the pairing and peers screens currently work with one in-memory peer session.
- A platform keyguard widget host: the compact keyguard layouts and redaction engine are ready, but
  Android has not offered a third-party keyguard host since API 21 (`minSdk` is 29).
- Real-time watch-party/co-working sharing between the two phones.

The six beta modules remain beta and local-only.

## Tech stack & architecture

| Area | What it is |
|---|---|
| Language & UI | Kotlin against framework `android.view` Views. No AndroidX, Compose, Room, Retrofit or Play Services at runtime; one `BaseActivity` applies palette, theme mode and the app-lock window flag. |
| Platform | `minSdk 29`, `targetSdk 34`, `compileSdk 34`, package `com.pairspace.app`. |
| Build | Gradle 9.6, AGP 9.5 (built-in Kotlin support), JDK 17, vendored Maven repository, `--offline` only, no network at build time. |
| Persistence | SQLite through `SQLiteOpenHelper` (`data/Db.kt`, 34 tables, additive and idempotent migrations v2–v6) plus `SharedPreferences` for settings and the beta modules' JSON store (`features/beta/BetaStore.kt`). The roadmap tables are registered in `AppDb.TABLES`, `Repositories.exportData()` (33 top-level JSON keys) and `App.wipeAllData()`. |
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

Early, actively developed. Version `1.1.0`; the roadmap surfaces and the v1.1 power upgrades are implemented and the open
items are listed under “Roadmap status”, and the beta modules remain local-only and may still change.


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

Phases 1–2 of serverless pairing are in `pairing/`: ECDH P-256 + HKDF + AES-256-GCM frames, an
8-character invite code, a 6-digit safety code the two people compare, replay protection, an LWW
sync merge, the TCP host/join transport with a loopback end-to-end test, and the private pairing and
peers screens. Peer persistence (`peers` table) and content sync are the next milestone; see
[docs/LAN_PAIRING.md](docs/LAN_PAIRING.md).

## Releases and signing

Debug builds need no setup. Release builds are signed from an out-of-repo
keystore described in [docs/SIGNING.md](docs/SIGNING.md) — never commit a key or
its passwords.
