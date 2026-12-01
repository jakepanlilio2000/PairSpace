# Changelog

All notable changes to PairSpace are recorded here. The project is early and actively developed;
version numbers follow `MAJOR.MINOR.PATCH`.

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
