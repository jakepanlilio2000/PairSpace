# Changelog

All notable changes to PairSpace are recorded here. The project is early and actively developed;
version numbers follow `MAJOR.MINOR.PATCH`.

## [1.1.0] — encrypted backup, LAN discovery/QR, zero-knowledge relay, live doodle widget and Couple Wrapped

### Features

- **Encrypted `.pairspace` backup and restore.** Settings → *Encrypted backup* writes a
  passphrase-protected archive (`PSBK1`, PBKDF2-HMAC-SHA256 at 600 000 iterations, AES-256-GCM in
  per-chunk frames closed by a final integrity tag) straight into a SAF document, or shares the
  ciphertext through the system share sheet. Restore stages, verifies every hash and table, then
  swaps the live tree by same-filesystem `rename` with a durable rollback marker; field-encrypted
  values are carried in a portable `benc:v1` envelope and re-encrypted under the target device's
  Keystore. Wrong passphrase, tampering and truncation fail cleanly with copy, never a partial
  restore. Welcome gains *Restore from backup*.
- **LAN discovery and a pure-Kotlin QR pairing code.** Pair devices now lists the phones on the same
  Wi-Fi through `_pairspace._tcp.` mDNS (advertise + discover + serialised resolve queue) and shows a
  scannable QR (`pairspace://pair/1?c=…&e=…&f=…`) rendered by our own byte-mode/ECC-M encoder
  (versions 1–10, Reed–Solomon, all eight masks, penalty scoring). The eight-character manual code,
  the six-digit safety code and the subnet warning are unchanged.
- **Zero-knowledge relay (operator-hosted, optional).** `relay/` is a single-file Node 20 server
  (standard library only) with `/v1/sync/push|pull|ack|health`, opaque boxes sealed under the paired
  keys, per-recipient and global caps, TTL, lease-and-ack delivery, rate limits and no payload logs,
  plus a Dockerfile, a deploy README (Cloudflare Tunnel and nginx) and node/JVM contract tests. The
  app's relay client is default-off and only speaks HTTPS (loopback excepted by the shipped config).
- **Doodle canvas and the live canvas widget.** Draw with eight brush colours, three widths, an
  undoable clear and a 1:1 photo (SAF + the existing cropper); saves as a ≤1024 px PNG/WebP under
  512 KiB into `filesDir/doodles` with preferences-only metadata. The third home-screen widget shows
  the latest canvas and opens the editor ("tap to reply"); **with the app lock on it renders a
  neutral placeholder and never decodes the bitmap**. A `canvas.post` metadata event and 16 KiB
  chunk codec are ready for the Phase-3 sync channel.
- **Couple Wrapped.** A month/year story in five Canvas-rendered cards (days together, check-ins,
  places and distance, moments and moods, shared costs and chores) with leap-year-aware periods, a
  year-to-date mode, currency-correct money formatting, a sparse-history note and a shareable
  1080 × 1920 PNG through a hand-written read-only content provider (no AndroidX).
- The JSON export gains a top-level `doodles` key (metadata and paths only, never bytes).

### Privacy and security

- Still **10 permissions**, one exported launcher, no service; the three new screens are private and
  guarded, and the one new provider is `exported="false"` with a single read grant per share.
- No new table, no schema bump (still version 6, 34 tables) and no new Keystore alias; delete-all now
  also removes `filesDir/backup`, `cacheDir/backup`, `filesDir/doodles` and the canvas preferences.
- The relay never holds a key and never logs a payload; every document states the accepted metadata
  leakage (fingerprint pairs, sizes, timing).

### Build

- `clean assembleDebug testDebugUnitTest assembleRelease lintDebug` passes offline; the JVM suite
  totals are recorded in `PROJECT_INDEX.md` §4 from the measured run. `relay/` is outside `src/`, so
  Gradle and the dependency set are untouched.

## [1.0.1-beta] — roadmap completion, LAN pairing phase 2 and lock-screen privacy

### Features

- **Explore hub.** A private hub with four groups (Home & rituals, Play, Connection, Media) and twelve
  tiles, reached from Home, the You tab, Settings and the couple widget's Explore action. All twelve
  destination screens are new, private, `exported="false"` activities.
- **Recipes and a weekly meal planner.** Saved recipes (ingredients, steps, prep, tags), 21 weekly
  planner cells, a normalised grocery diff and a one-tap bridge into the shared grocery list.
- **Gift vault.** Gift ideas with occasion, price, date and state, split into shared and private
  tabs. Private gifts are encrypted at rest and excluded from partner and sync surfaces.
- **Watch party.** A local watch-night log with a playback clock, seek, play/pause events, reactions
  and a finished state. No streaming or media dependency is added.
- **Co-working room.** Focus blocks with short/long breaks, a daily goal, a streak, a room note and
  a self-ticking countdown.
- **Virtual pet and room.** A shared pet with satiety, mood and energy meters, care actions, stages,
  XP, room themes and capped absence decay.
- **Conflict-repair journeys.** Four fixed templates, step prompts, a 20-minute cool-down between
  steps, a complement jar and a local stand-in for the other phone's answer until LAN sync.
- **Shared albums.** Albums of app-private photos with captions, a 2×N grid, month buckets and an
  On This Day window (today ± 1 day, 1–10 years back, leap-day aware).
- **Time capsules.** Sealed letters with a future unlock date, a date-first/instant-second gate and
  a sealed surface that never reads the letter.
- **Song of the day.** One song and one line per day, with history and a streak.
- **Voice and video postcards.** A 1–30 second voice note recorded on-device (microphone permission
  requested only on record), or a video imported through the system picker, with a generated
  waveform and caption.
- **LAN pairing phase 2.** TCP host/join transport with ECDH P-256 + HKDF + AES-256-GCM frames, a
  6-digit safety code compared by both people, replay protection, an LWW merge, and the private
  pairing and peers screens.
- **Lock-screen and widget privacy.** Compact, text-only widget layouts, a declared keyguard
  category, a pure lock-screen redaction engine (hidden / titles-only / full, fixed labels) and an
  immediate widget repaint when the app lock is toggled in Settings.

### Fixes

- **Repair journeys could never advance.** EACH steps required a partner answer that no screen could
  produce; the repository now records a clearly-labelled local stand-in
  (`answerJourneyPartnerStep`) and the pure `Journeys.isStepAnswered` gate owns the rule.
- **The pet's hunger meter was inverted.** The stored value is satiety; the label now reads low
  values as hungry, and the once-per-day mood rule is idempotent (re-rendering no longer drains
  mood).
- **Meal-plan ingredients.** A quantity-only token (`"2"`, `"1 1/2"`) is now rejected as an
  ingredient, matching the documented contract.
- **Widgets did not repaint on an app-lock change** made in Settings; both the enable and the
  authenticated disable path now refresh them.

### Hardening

- Thirteen roadmap screens and the hub are declared `exported="false"` with no intent filters; the
  manifest now pins 46 activities, 10 permissions, 5 receivers, 0 services and 0 providers.
- `RECORD_AUDIO` is declared for voice postcards only, requested lazily on the record action, and a
  denial keeps the text and video-picker paths. No camera, storage, contacts or background-location
  permission is added.
- All new user-authored text goes through `FieldCipher`; no new screen logs user data; the network
  security config is unchanged and no runtime dependency was added.
- The signed release APK is verified with `apksigner` (`CN=PairSpace`, certificate SHA-256
  `84CFD87A…F4B082`).

### Tests

- 723 JVM unit tests in 54 classes, all passing. New suites: `MealPlanTest`, `GiftVaultTest`,
  `CapsuleLockTest`, `PetStateTest`, `PomodoroTest`, `JourneysTest`, `AlbumsTest`,
  `PostcardRulesTest`, `LockScreenTest`, `RoadmapNavContractTest`, plus the integration-owned
  `RoadmapPlayScreenContractTest`; `ManifestContractTest` pins were updated to 46 activities and
  10 permissions.

## [1.0.0] — first release

### Features

- **Live presence.** Partner distance and movement state (resting, walking, running, cycling,
  driving) with a last-update label, a deterministic local demo partner that is always marked as
  simulated, daily check-ins and streaks, saved places with arrival alerts and a location history.
- **Love Map.** Trips with ordered stops, standard and satellite map styles, a configurable tile
  template per style, a live travel simulation, and a bounded on-disk tile cache with an offline
  grid fallback.
- **Two home-screen widgets.** Days together, and couple status with connection, last update and
  pinned status. Every tappable zone deep-links into the matching screen, colours follow the in-app
  theme, and the day count is replaced by a neutral label while the app lock is on.
- **Communication.** Chat with stored history, read receipts, unread counts and day grouping; a
  deterministic local demo partner; an inbox with typed entries and local notifications only.
- **Stories and status.** Daily stories with a 24-hour display window, photo or gradient
  backgrounds, reactions and history retention; pinned status shown on the home card and widget.
- **Memories and calendar.** Memories with photos, place, date and milestone labels; a memory
  calendar that combines memories and story days; an offline photo cropper used for memory, story
  and profile photos.
- **Timers and rituals.** Live count-up of time together, saved countdowns, anniversary and
  next-milestone labels, all plural-correct and clamped at zero.
- **Cycle sync and care.** Flow, symptom and note logging; configurable cycle and period length;
  logged period end; documented phase windows with an explicit unknown state; a partner care view
  that never exposes dates, flow or notes; a sharing pause; local period and care reminders.
- **Accounts and pairing.** Local accounts with email and password, invite-code partner binding,
  profile setup with an avatar hue and cropped photo, and a local demo partner for offline use.
- **Personalisation.** System, light and dark themes from one palette token set; a map style switch
  with per-style tile templates.

### Hardening

- Passwords are stored as PBKDF2-HMAC-SHA256 hashes (120,000 iterations, 16-byte random salt,
  constant-time comparison); no plaintext password is persisted.
- User-authored text is encrypted at rest with AES/GCM keys held in the Android Keystore, using a
  separate alias for fields and for the operator token (`pairspace.field.v1`, `pairspace.token.v1`,
  `pairspace.applock.v1`).
- Network security config denies cleartext traffic except for `10.0.2.2`, `localhost` and
  `127.0.0.1`; real providers must use HTTPS.
- Only the launcher activity is exported. All 26 feature screens are `exported="false"`; the two
  widget receivers are exported only for `APPWIDGET_UPDATE`; reminder and boot receivers are not
  exported.
- Optional biometric app lock with a 30 s / 1 min / 5 min re-lock grace; `FLAG_SECURE` is applied by
  `BaseActivity` while the lock is on, and a screenshot detection notice runs on Android 14 and
  later when it is off.
- `allowBackup=false`, with backup and device-transfer rules that keep app data on-device.
- Delete-all covers database rows and file, photos and avatars, diagnostics, tile caches,
  preferences, Keystore aliases, scheduled alarms, notifications, app-lock state and widgets.
- The release build shrinks code and resources with R8 and never declares `android:debuggable`.
- Local notifications only: no push service, no billing, no advertising or attribution SDK, and no
  embedded key or certificate in the build.

### Tests

- 376 JVM unit tests in 27 classes, all passing.
- Coverage includes domain rules, crypto, validation, cycle edge cases, period end and reminder
  policy, timer formatting, calendar grid, crop math, widget deep links and routes, tile cache,
  network policy, HTTP/JSON contract, and the static manifest and export/delete contracts.
- Source-level contracts keep tracking, attribution and billing SDK references and embedded
  credentials out of the tree, and keep JVM tests free of framework imports.

### Known limitations

- **Roadmap features are not implemented:** shared finances, chore rotation, recipes and a meal
  planner, grocery lists, wishlists and a gift vault, watch party, co-working room, virtual
  pet/room, game night, question decks and love languages, conflict-repair journeys, shared albums,
  time capsules, song of the day, voice and video postcards, remote two-device sync, and
  lock-screen widgets.
- **No remote sync.** The built-in partner is a local demo. Real two-device use requires a server
  you run; the HTTPS contract and its failure paths are implemented, but no hosted service ships
  with the app.
- **Unsigned build artifact.** The release build stays unsigned unless signing credentials are
  supplied through the environment; debug builds use the standard debug key.
- **Cycle estimates only.** Phases and next-period dates are estimates from logged dates and
  configured lengths; the app is not medical advice, contraception or a diagnosis.
- **Story retention.** Stories display for 24 hours but are kept locally for a year so the calendar
  can show past days; they are removed by the retention purge or by delete-all.
- **Widget verification.** Widgets are covered by manifest and route contracts and by manual device
  checks; the emulator used during development cannot add app widgets.

## [1.0.1-beta] — Beta modules, documentation and licensing

### Beta modules

Six new screens, opened from **Settings → Beta modules**, shipped as **beta**. They store their
records as JSON in one app-private preferences file (`pairspace_beta`) rather than SQLite tables, so
there is no schema change; the whole store is covered by the JSON export (`beta` key) and by the
delete-all wipe.

- **Expenses.** Expense splitting between the two partners with payer, category and a
  deterministic split rule, a monthly spending cap, and savings goals. Pure rules live in
  `domain/ExpenseSplit.kt`.
- **Chores.** A rotating chore list with dated turns, next-owner labels and a completion log
  (`domain/ChoreRotation.kt`).
- **Lists.** Shared grocery and wish lists with check-off state and progress (`features/lists`).
- **Question decks.** Three curated banks (Love Maps, Open-Ended, Rituals of Connection) with a
  deterministic daily card, per-deck progress, and answers that reveal only once both partners
  have written one (`domain/QuestionDeck.kt`).
- **Love languages.** A ten-question quiz scored per language, two love-tank gauges and one
  rotating weekly goal (`domain/LoveTank.kt`).
- **Game night.** Truth or Dare, Would You Rather, Deep Talk and Spicy modes over a fixed local
  card bank, with deterministic draws, recent-card exclusion and a daily streak
  (`domain/GameDeck.kt`).

Beta notes: the six modules are marked beta in Settings, their storage is a private JSON preference
store rather than a first-class schema, and the feature set may still change. They are offline,
ad-free, palette-driven, and included in export and delete-all from the first build.

### Documentation and licensing

- Added the Apache License 2.0 (`LICENSE`) with `NOTICE` attribution.
- Added SPDX license identifiers to all Kotlin sources.
- Documented licensing, trademark and clean-room provenance in the README.
- Added the new beta modules to the README features list and `PROJECT_INDEX.md`, and moved them
  out of the roadmap.

### Tests

- 469 JVM unit tests in 33 classes, all passing.
- New contracts cover expense splitting, chore rotation, shared-list rules, question decks, the
  love-language score/tank rules and the game deck; the manifest contract now pins 33 activities,
  and the export/delete contracts pin the new `beta` export key and the `pairspace_beta` wipe.

### Added — LAN pairing core (beta, Phase 1)

- New `pairing/` core: ECDH P-256 key agreement with on-curve validation, HKDF-SHA256,
  AES-256-GCM sealed frames, 8-character invite codes, 6-digit SAS comparison, a 64-frame
  replay window and a last-writer-wins sync merge with explicit conflicts (74 new JVM tests).
- Design and threat model: [docs/LAN_PAIRING.md](docs/LAN_PAIRING.md).
- Phase 2 (TCP transport + loopback integration test) and Phase 3 (pairing UI, peers table,
  export/wipe, revocation) are still to come.

### Added — signed release pipeline

- Release signing is configured through `PAIRSPACE_STORE_FILE`,
  `PAIRSPACE_STORE_PASSWORD`, `PAIRSPACE_KEY_ALIAS` and `PAIRSPACE_KEY_PASSWORD`;
  the keystore and its credentials live outside the repository. See
  [docs/SIGNING.md](docs/SIGNING.md).
- First signed build: `pairspace-1.0.1-beta-release.apk` (debug-key beta
  artifacts remain available for testing).
