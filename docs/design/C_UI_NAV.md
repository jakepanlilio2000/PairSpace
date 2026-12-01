# C — UI & navigation blueprint (Phase 1)

Status: **design only, nothing implemented.** No source, manifest, resource or test file has been
changed by this document. It is the naming and navigation contract that the implementation batches
must follow so independently written screens wire together without renames.

Scope: the roadmap surfaces listed in `PROJECT_INDEX.md` §6 that need UI — recipes and a meal
planner, gift vault, watch party, co-working room, virtual pet/room, conflict-repair journeys,
shared albums, time capsules, song of the day, and voice/video postcards — plus the LAN pairing
screens from [`docs/LAN_PAIRING.md`](../LAN_PAIRING.md) Phase 3, and the widget/lock-screen work
that goes with them.

Count note: the brief says "nine roadmap features"; this note covers **ten** content surfaces
because the roadmap lists voice/video postcards as its own item alongside the nine feature areas.
Nothing in §6 of `PROJECT_INDEX.md` that needs a screen is left out, and pairing/peers are the
eleventh/twelfth destinations on top of the ten.

> **Scope honesty (AGENTS §7).** Every screen named here is a *plan*. The manifest, navigation and
> `PROJECT_INDEX.md` §1/§3 entries are added **in the same change that lands the class**, never
> before. Until then, no entry point may point at a missing file, and no roadmap item is described
> as shipped.

Files read to ground this design: `PROJECT_INDEX.md`, `AGENTS.md`, `ui/Theme.kt`, `ui/Ui.kt`,
`ui/Colorful.kt`, `features/main/MainActivity.kt`, `features/settings/SettingsActivity.kt`,
`features/widget/CoupleWidgetProvider.kt`, `features/widget/DaysTogetherWidgetProvider.kt`,
`features/system/WidgetRefresh.kt`, `features/security/ScreenCaptureGuard.kt`,
`features/money/ExpensesActivity.kt`, `res/layout/widget_couple.xml`,
`res/layout/widget_days_together.xml`, `res/xml/couple_widget_info.xml`,
`res/xml/days_together_widget_info.xml`, `res/values/{colors,strings}.xml`,
`AndroidManifest.xml`, `ManifestContractTest`, `WidgetRouteContractTest`, `WidgetDeepLinkTest`,
and `docs/LAN_PAIRING.md`.

---

## 0. Shared constraints every screen inherits

These are not negotiable in the implementation batches; they come from `AGENTS.md` §4/§6 and the
existing `BaseActivity`/`Ui`/`Colorful` code.

| Rule | Concretely |
|---|---|
| Base class | `BaseActivity` (`ui/Theme.kt`). Never `Activity` directly. It owns palette apply, the app-lock `FLAG_SECURE`, background anchoring and the mixed-palette `recreate()`. |
| Palette | `palette.*` only — no literal colour ints in a screen. Tokens: `background`, `surface`, `surfaceAlt`, `cardTint`, `ink`, `inkSoft`, `inkFaint`, `primary`, `primaryDark`, `accent`, `accent2`, `accent3`, `accent4`, `heroStart`, `heroEnd`, `onHero`, `onPrimary`, `line`, `success`, `sky`, `glow`. |
| Components | `Ui` (`vertical/horizontal/text/display/headline/body/label/sectionLabel/card/row/topBar/chip/primaryButton/secondaryButton/ghostButton/submitButton/empty/scroll/divider/space/hgap/minTarget/avatar/input/prefilledInput/confirm/confirmWithView/toast`) and `Colorful` (`gradientCard/tintedCard/tintedIcon/badge/statPill/coloredSection/gradientButton/gradientText/ring`). No new design library, no Compose, no AndroidX. |
| Touch targets | ≥ 48 dp. `ui.minTarget(view)` on glyph and text actions; `ui.row(...)` and `ui.chip(...)` already meet it; widget layouts keep `android:minHeight="48dp"` on clickable zones. |
| State | Every screen overrides `onSaveInstanceState` and restores in `onCreate` (the pattern in `features/money/ExpensesActivity.kt`: `KEY_*` constants + `restoreDraft(state)`), because `BaseActivity` calls `recreate()` on a palette change. Async callbacks guard on `isGone()` / `themeChangePending()` / a `renderGeneration` counter (see `MainActivity.buildHomeAsync`). |
| Threading | Reads/writes via `runIo { }` + `runOnUi { }` (`BaseActivity.runIo`); never SQLite/prefs-heavy or bitmap work on the main thread. |
| Copy | Singular/plural correct (`R.string` with `%1$d`, or `Days`/`TimerFormat` helpers). Never render epoch 0 as 1970 — a missing date renders as a word ("Not sealed yet"), not a timestamp. |
| Private screens | `ScreenCaptureGuard.install(this)` in `onResume` (idempotent, API 34+, self-disables under app lock). Do **not** set `FLAG_SECURE` locally. |
| Encryption | Any user-authored text persisted by a roadmap feature goes through `FieldCipher`; tokens/keys through `TokenCipher`. |
| Storage registration | A new table must be added to `Db.TABLES`, `Repositories.exportData()` and `App.wipeAllData()`. A preferences-only store follows the `features/beta/BetaStore.kt` pattern (top-level export object + explicit wipe). Phase 1 below avoids new SQLite tables on purpose. |
| Licensing | Every new `.kt` starts with `// SPDX-License-Identifier: Apache-2.0`. |
| Dependencies | None added. No media/playback/streaming library, no QR library, no network use in these screens. |

### Permission limits that shape the feature set

`ManifestContractTest` pins 9 permissions and forbids the tokens `CAMERA` and `RECORD_AUDIO`
(among others). Therefore, in the phases described here:

- **Postcards** are text + emoji + a photo *chosen from existing app-private photos* (or the
  no-permission system photo picker). No in-app camera capture, no microphone, no audio recording.
- **Watch party** is a shared "what we are watching / countdown / who is in" board. No streaming,
  no embed, no video player dependency.
- **Co-working** is a focus-block timer plus a shared note. No calls, no signalling, no sockets in
  this phase (transport is LAN pairing Phase 2+ and stays gated by the pairing design).
- **Song of the day** is title/artist/lyric-snippet text with a dedication. No bundled audio asset
  (licensing) and no new storage provider.

### Phase 1 storage contract

No new SQLite table in Phase 1. Each feature screen keeps its draft in the `Bundle` and, once a
feature becomes save-backed, uses **one** new preferences-only store
`features/roadmap/RoadmapStore.kt` shaped exactly like `BetaStore`:

- file `pairspace_roadmap`, keys `<module>.<key>`;
- exported by `Repositories.exportData()` as a top-level `roadmap` object;
- wiped by `App.wipeAllData()` via `RoadmapStore.clearAll()`;
- modules named after the feature packages: `recipes`, `gifts`, `watch`, `cowork`, `pet`, `repair`,
  `albums`, `capsules`, `song`, `postcards`.

That store is **not** Phase-1 UI work; it is listed so an implementing batch does not invent a
second storage shape. Pairing's `peers` table is a real table and lands with Phase 3 of
`docs/LAN_PAIRING.md`, including its export/wipe wiring.

---

## 1. Navigation map

### 1.1 What exists today (as-is)

- `MainActivity` owns four bottom tabs: **Home**, **Places**, **Chat**, **You** (`Tab` enum +
  `renderTabBar()`, 48 dp columns, selected tab saved as `KEY_TAB = "main_selected_tab"`).
- Home (in order): days hero card → pinned card → timer card → distance card → partner card →
  check-in card → weather card → **Shortcuts** (`coloredSection`, 2×2 grid of `tintedCard`:
  Chat, Memories, Places, Stories) → **Journal** section with five `ui.row`s (Journal, Memory
  calendar, Timers, Love map, Cycle) → **Recent** inbox cards (max 3).
- Settings sections (in order): header card → Appearance → Notifications → Cycle → **Beta modules**
  (one card, exactly 6 rows: Expenses, Chores, Lists, Question decks, Love languages, Game night,
  plus a beta footnote) → Security (app lock + re-lock grace) → Providers → Privacy (export,
  delete) → About → disconnect/sign-out.
- You tab: profile header card → Relationship card → six content rows (Timers, Journal, Calendar,
  Love map, Cycle, Cycle care) → divider → Settings/Providers/About rows → sign out.
- Widgets: `MainActivity.EXTRA_OPEN`/`OPEN_CHECKIN` and `StoriesActivity.EXTRA_OPEN`/`OPEN_PINNED`
  are the only deep-link contracts. Widget request-code space is `id * 16 + offset + slot`, couple
  widget offset 0 with slots 0–6 used (7 free), days widget offset 8 with slots 0 and 5.

### 1.2 Target model: one hub, no fifth tab, three entry points

Adding a fifth bottom tab would crowd the 48 dp tab row and duplicate the "one tap to content"
idea; adding rows for twelve destinations to Home would turn Home into a directory. The roadmap
therefore mounts into **one new screen**:

```
features/hub/RoadmapHubActivity      top bar "Explore"
```

and is reached from exactly three rows that already exist in the app shell:

| Entry point | Where exactly | Row copy | Count |
|---|---|---|---|
| Home | Shortcuts section, full-width row directly **after** the existing 2×2 tile grid | "Explore" / "Recipes, watch party, albums and more" | 1 row |
| Settings | New `coloredSection("Explore", palette.accent2)` placed after the Modules card, one row | "Everything else" / "Roadmap modules in one place" | 1 section + 1 row |
| You | First row of the content-link block, above the Timers row | "Explore" / "Recipes, watch party, albums and more" | 1 row |

Rules for this model:

1. **One canonical entry per screen.** A destination appears in exactly one place, so a screen can
   never be half-moved. The only deliberate exception is pairing/peers, which is reachable from the
   hub **and** from Settings › Security, because it is a security task users look for in Settings.
2. **No nested hubs.** The hub never links to another hub, and no feature screen links to a sibling
   feature screen (cross-feature jumps go back through the hub).
3. **No new bottom tab, no launcher entry, no drawer, no URI scheme.** All navigation stays
   explicit `Intent(this, XActivity::class.java)`.
4. **The hub is a leaf of the shell and the root of the roadmap.** Its back arrow always finishes
   it; it never clears the task.

### 1.3 Hub layout — four groups, maximum 16 tiles

`RoadmapHubActivity` renders, top to bottom: `ui.topBar(getString(R.string.hub_title)) { finish() }`,
a one-line `ui.body` intro ("Local-only for now. Everything is stored on this device."), then four
`Colorful.coloredSection` groups, each with a 2-column grid of the same `shortcut(...)` tile used on
Home (`Colorful.tintedCard` + `tintedIcon` + title + subtitle). Accent tokens per group:

| Group (section header string) | Accent | Tiles (order is fixed, 2-column grid) |
|---|---|---|
| `hub_group_home` — "Home & rituals" | `palette.accent4` | Recipes & meal planner, Gift vault, Time capsules, Song of the day |
| `hub_group_play` — "Play" | `palette.accent3` | Watch party, Co-working room, Virtual pet & room |
| `hub_group_connection` — "Connection" | `palette.accent2` | Conflict-repair journeys, LAN pairing, Paired devices |
| `hub_group_media` — "Media" | `palette.heroEnd` | Shared albums, Postcards |

Hard caps: **4 groups**, **4 tiles per group**, **16 tiles total**, **no group needs scrolling to
see its header** on a 640 dp-tall screen at default font scale. The two pairing rows share the
Connection group so a user with no peer still sees the feature exists.

Tile subtitle copy is owned by each feature (`<prefix>_subtitle`, see §4), not re-authored in the
hub, so the hub and the feature screen can never disagree.

### 1.4 Back behaviour (exhaustive)

| Start | Navigation | Back result |
|---|---|---|
| Home → Explore row | `startActivity(RoadmapHubActivity)` | hub `finish()` → **Home** tab |
| Settings → Explore row | same | hub `finish()` → **Settings** |
| You → Explore row | same | hub `finish()` → **You** (tab restored from `KEY_TAB`) |
| Hub → any tile | `startActivity(<Feature>Activity)` | feature `topBar { finish() }` → **hub**, same scroll position |
| Widget "Explore" zone (couple widget slot 7) | `MainActivity` + `EXTRA_OPEN = OPEN_EXPLORE`, flags `NEW_TASK or CLEAR_TOP`; `MainActivity` consumes it once and starts the hub | hub back → **Home**; Home back → exit |
| Widget Chat/Timers/Story/Check-in/Status zones | unchanged (see §3.7) | unchanged |
| Settings › Security › Paired devices / hub → Paired devices | `PairedDevicesActivity` | `finish()` → whoever opened it (Settings or hub) |
| Pairing success | `PairingActivity` finishes itself | back to the screen that opened it; peers list refreshed on resume |
| Rotation / palette `recreate()` | no navigation change | hub restores its scroll position; feature screens restore drafts (§2) |
| Process death | relaunch | Splash → Home; drafts restored only where the screen was the resumed task top and Android restores its `Bundle` |

`MainActivity` grows one deep-link value only — no new extra name:

```kotlin
// companion object of MainActivity, next to the existing pair
const val EXTRA_OPEN = "extra_open"        // exists
const val OPEN_CHECKIN = "open_checkin"    // exists
const val OPEN_EXPLORE = "open_explore"    // NEW
```

It is consumed exactly once (same `pendingOpen` mechanism as `OPEN_CHECKIN`: set from `onCreate`
and `onNewIntent`, cleared before `startActivity`) so a rotation cannot open the hub twice.

### 1.5 Row budgets (the anti-clutter numbers)

| Screen | Hard cap after this change | Change |
|---|---|---|
| Home | 4 shortcut tiles + 1 Explore row; 5 Journal rows; 3 Recent cards; ≤ 13 tappable rows total | +1 row |
| Hub | 4 groups, ≤ 4 tiles each, ≤ 16 tiles | new screen |
| Settings | ≤ 8 sections, ≤ 6 rows per section; Modules card stays exactly 6 rows; ≤ 20 tappable rows total | +1 Explore section/row, +1 Paired devices row inside Security |
| You | ≤ 10 tappable rows | +1 Explore row |
| Any feature screen | ≤ 3 `coloredSection` groups above its list; lists paginate at 20 items | new screens |

Adding a 17th hub tile, a 5th shortcut tile, or a 7th Modules row is a design change that must come
back through this document, not a quiet row.

### 1.6 Reorganising the BETA MODULES section

The six implemented beta modules (`money`, `chores`, `lists`, `decks`, `lovelang`, `games`) stay in
Settings — the hub is for roadmap surfaces and must not duplicate them. The section is reorganised
so the shell stays honest about what is beta:

| Before | After |
|---|---|
| Header `Colorful.coloredSection("Beta modules", palette.accent3)`, positioned after the Cycle card | Header `coloredSection(getString(R.string.settings_modules), palette.accent3)` — copy "Modules (beta)" — positioned **directly after the Notifications card, before the Cycle card**, because shared admin tools are reached more often than the cycle screens |
| One card, 6 rows, footnote "Beta: local test data only, included in export and delete-all." | One card, **exactly the same 6 rows in the same order** (Expenses, Chores, Lists, Question decks, Love languages, Game night), footnote unchanged in meaning and reworded to `modules_beta_footer` = "Beta: local test data only — included in export and delete-all." |
| No roadmap row | The new "Explore" section (one row) follows the Modules card, mentioning that roadmap modules live there |

Discoverability is preserved by the hard rule: **the six module class names never move, and the
row count of the Modules card is pinned at 6** in the navigation contract test (§6). The hub does
not list money/chores/lists/decks/love/games.

### 1.7 Where pairing lives

`docs/LAN_PAIRING.md` Phase 3 adds the pairing UI. It is a two-screen flow and both screens are
private:

| Screen | Purpose | Entry points |
|---|---|---|
| `features.pairing.PairingActivity` | Host shows `ip:port` + 8-char invite code (QR only when the field is drawn ourselves), guest enters a code, both display the 6-digit SAS and confirm | Hub › Connection › "LAN pairing"; Settings › Security › "Pair devices" when no peer exists |
| `features.pairing.PairedDevicesActivity` | List of paired devices (public-key fingerprint, last verified, revoke) | Hub › Connection › "Paired devices"; Settings › Security › "Paired devices" |

Deliberately **not** in the hub in Phase 3: sync status, conflict resolution and last-synced
surfaces. Those belong to `docs/LAN_PAIRING.md` Phase 4 and get their own design note.

---

## 2. Screen inventory

One Activity per feature. No feature gets a second detail Activity in Phase 1: each screen is a
single scrolling page with grouped sections, so the manifest delta stays at 13 and every new screen
has one obvious class name. Detail views (a single recipe, one album) open as sections/dialogs on
the same screen until a later phase justifies a second Activity.

All 13 screens:

- extend `BaseActivity`, call `initialisePalette()` then `ui = Ui(this, palette)` in `onCreate`;
- start with `ui.topBar(<title>) { finish() }`, then `ui.scroll(page)`;
- use `Colorful.coloredSection(...)` for group headers and `ui.card(...)` for blocks;
- end their content with `ui.empty(<copy>)` + one primary CTA when there is no data;
- install `ScreenCaptureGuard.install(this)` in `onResume` **and** skip re-render when
  `themeChangePending() || isGone()`;
- save/restore their section index and any draft fields in `onSaveInstanceState`.

### 2.1 Shared visual behaviour

| Concern | Rule |
|---|---|
| Light mode | Cream `palette.background`, white `palette.surface` cards, `palette.line` 1 dp outline, `palette.primary` for primary buttons, `palette.inkFaint` for meta text (already measured AA in `Theme.kt`). |
| Dark mode | `palette.background` near-black brown, `palette.surface` cards, `palette.primary` becomes the light apricot token, `palette.heroStart/heroEnd` for hero cards, `palette.onHero` for text on the gradient. Never mix a light-mode literal. |
| Hero blocks | `Colorful.gradientCard(palette.heroStart, palette.heroEnd)` with `palette.onHero` text (as `MainActivity.buildDaysCard` does). One hero per screen, at most. |
| Status accents | `palette.success` (done/sealed), `palette.sky` (in progress), `palette.accent4` (time/date), `palette.accent2` (shared), `palette.accent3` (play). |
| Icons | Glyph strings through `Colorful.tintedIcon(glyph, accent)` — the existing pattern (`"🏠" .. "🙂"` in the tab bar). No bitmap assets. |
| Empty states | `ui.empty(...)` message + exactly one `ui.primaryButton` ("the next useful action"), never a bare blank area, never a spinner that can hang. |
| Long lists | 20 items per page, then a `ui.secondaryButton("Show more")`; no pagination on scroll listeners. |
| Progress | `Colorful.ring(fraction, accent)` for one aggregate per screen (pet happiness, focus progress, capsule countdown), drawn by hand — no animation dependency. |

### 2.2 Home & rituals group

| Class (`features/<pkg>/<Class>.kt`) | Top bar title | Sections | Primary / secondary actions | Empty state | Light/dark | Guard | Saved state keys |
|---|---|---|---|---|---|---|---|
| `features.hub.RoadmapHubActivity` | "Explore" | 4 groups: Home & rituals / Play / Connection / Media | primary: none at page level (tiles are the actions); secondary: `ui.ghostButton` "Open Settings" → `SettingsActivity` | never empty (static tiles) | group accents per §1.3; hero none; everything else palette tokens | yes | `hub_scroll`, `hub_last_tile` |
| `features.recipes.RecipesActivity` | "Recipes" | "Tonight's plan" (meal planner), "Saved recipes", "Shopping" | primary `ui.primaryButton("Plan a meal")`; secondary `ui.secondaryButton("Add a recipe")`, `ui.ghostButton` "Open lists" → `ListsActivity` | `recipes_empty` = "No recipes yet. Add the first thing you cook together." + "Add a recipe" | accent4 section bars; planned-day chips `ui.chip`; card surfaces | yes | `recipes_section`, `recipes_draft_title`, `recipes_draft_note`, `recipes_day` |
| `features.gifts.GiftVaultActivity` | "Gift vault" | "Ideas", "Occasions", "Reserved" | primary `ui.primaryButton("Add a gift idea")`; secondary per row "Reserve" / "Mark bought" | `gifts_empty` = "Nothing saved yet. Keep the ideas that would land." | accent3 section bar; occasion chips; no photos | yes | `gifts_section`, `gifts_draft_title`, `gifts_draft_occasion` |
| `features.capsules.TimeCapsuleActivity` | "Time capsules" | "Sealed", "Opened" | primary `ui.primaryButton("Seal a letter")`; secondary "Open now" only when the open date has passed | `capsule_empty` = "No capsules yet. Write one to open on a future date." | accent4 date labels; sealed rows use `palette.surfaceAlt` and a lock glyph; never epoch 0 — undated shows "Not sealed yet" | yes | `capsules_section`, `capsules_draft_body`, `capsules_open_date` |
| `features.song.SongOfTheDayActivity` | "Song of the day" | "Today", "History" | primary `ui.primaryButton("Pick today's song")`; secondary "Swap" while today is unanswered | `song_empty` = "No song yet today. Pick one and leave a line." | heroEnd section bar; title in `medium`, artist in `inkSoft`; no artwork bitmaps | yes | `song_draft_title`, `song_draft_artist`, `song_draft_note` |

### 2.3 Play group

| Class | Top bar title | Sections | Primary / secondary actions | Empty state | Light/dark | Guard | Saved state keys |
|---|---|---|---|---|---|---|---|
| `features.watchparty.WatchPartyActivity` | "Watch party" | "Tonight", "Past nights" | primary `ui.primaryButton("Start a watch night")`; secondary "Mark finished", "Add a note" | `watch_empty` = "No watch night planned. Pick something to watch together." | accent3 section bar; countdown via `TimerFormat.humanCountdown`; completed rows `palette.surfaceAlt` | yes | `watch_draft_title`, `watch_countdown_ms` |
| `features.coworking.CoWorkingActivity` | "Co-working room" | "Focus block", "Today", "Room note" | primary `ui.primaryButton("Start a focus block")`; secondary "End block", "Save note" | `cowork_empty` = "No focus blocks yet. Start one and work alongside each other." | accent2 section bar; running block uses `Colorful.ring` + `TickerView` (same self-ticking pattern as Home's timer card) | yes | `cowork_running`, `cowork_started_ms`, `cowork_draft_note` |
| `features.pet.VirtualPetActivity` | "Our pet" | "Pet", "Room", "Care" | primary `ui.primaryButton("Adopt a pet")` (only while no pet); otherwise "Feed" / "Play" / "Rest" | `pet_empty` = "No pet yet. Adopt one and give it a room." | pet drawn with `Colorful.ring` + `Ui.text` glyph, colours from `palette.accent4`/`palette.success`; room swatches are palette tokens only | yes | `pet_name_draft`, `pet_room`, `pet_section` |

### 2.4 Connection group

| Class | Top bar title | Sections | Primary / secondary actions | Empty state | Light/dark | Guard | Saved state keys |
|---|---|---|---|---|---|---|---|
| `features.repair.RepairJourneyActivity` | "Repair a moment" | "Active journey" (4 steps), "Paused", "Finished" | primary `ui.primaryButton("Start a repair journey")`; secondary "Pause", "Continue", "Mark reconnected" | `repair_empty` = "Nothing to repair right now. Start a journey when a moment needs one." | accent2 section bar; step progress as four `ui.row`s with a `palette.success` tick; no red/alarm colours | **yes — highest-sensitivity screen**; copy never carries quotes of the argument | `repair_journey_id`, `repair_step`, `repair_draft_note` |
| `features.pairing.PairingActivity` | "Pair devices" | "Invite", "Enter a code", "Verify" | primary `ui.primaryButton("Show my invite")`; secondary "Enter a code", "Confirm code matches" / "Cancel" | `pair_empty` = "No invite open. Show one, or enter the code from the other phone." | accent2 section bar; the 8-char invite and 6-digit SAS use `ui.display` (large, tabular) on `palette.surfaceAlt`; no QR bitmap in Phase 3 unless drawn with `Canvas` | **yes** — and the capture callback regenerates the SAS and aborts the attempt | `pair_mode`, `pair_code_draft`, `pair_sas_confirmed` |
| `features.pairing.PairedDevicesActivity` | "Paired devices" | "Devices", "Last verified" | primary `ui.primaryButton("Pair a device")` → `PairingActivity`; secondary "Revoke" (confirm dialog `ui.confirm`) | `peers_empty` = "No devices paired. Pair the other phone over Wi-Fi to start." | accent2 section bar; fingerprint shown as 8 uppercase chars in `inkFaint`; revoke action uses `ui.ghostButton` on `palette.line` | yes | none (data from `peers` table) |

### 2.5 Media group

| Class | Top bar title | Sections | Primary / secondary actions | Empty state | Light/dark | Guard | Saved state keys |
|---|---|---|---|---|---|---|---|
| `features.albums.SharedAlbumsActivity` | "Albums" | "Albums", "Recent photos" | primary `ui.primaryButton("Create an album")`; secondary per album "Add photo" (system photo picker), "Rename" | `albums_empty` = "No albums yet. Put your first set of photos in one." | album covers are app-private photos decoded off-thread (`ui.ImageDecode`); grid 2×N `ui.card`s; dark uses `palette.cropScrim` for overlay captions | yes | `albums_selected`, `albums_draft_name` |
| `features.postcards.PostcardsActivity` | "Postcards" | "Write", "Sent", "Received" | primary `ui.primaryButton("Write a postcard")`; secondary "Attach a photo" (existing app-private photo), "Send to this device" (Phase 1: saves locally) | `postcard_empty` = "No postcards yet. Write one with a photo you already have." | heroEnd section bar; postcard preview uses `palette.cardTint`; no audio/video rows in Phase 1 (permission contract) | yes | `postcard_draft_text`, `postcard_photo_path`, `postcard_section` |

### 2.6 Private-screen call sites (exact)

Every screen above installs the guard. Two need the callback form:

```kotlin
// PairingActivity.onResume — a screenshot of the safety code must invalidate the attempt.
override fun onResume() {
    super.onResume()
    ScreenCaptureGuard.install(this) { abortPairing(SasAbortReason.SCREENSHOT) }
    if (themeChangePending() || isGone()) return
    render()
}

// RepairJourneyActivity.onResume — no extra handling, but the note preview is hidden on capture.
override fun onResume() {
    super.onResume()
    ScreenCaptureGuard.install(this) { hideJourneyPreview() }
    if (themeChangePending() || isGone()) return
    render()
}
```

The hub is guarded too: it is the gateway to content and will carry per-tile badge counts from
Phase 2 on (counts are user data).

---

## 3. Widgets and lock screen

The two existing providers stay the only providers; no new receiver, no new service, no new
collection-view code. Phase 1 of this area is: **keyguard declaration + compact layouts + a
complete redaction rule + a size-bucket rule**, all reachable through the existing
`WidgetRefresh.requestAll(context)` path.

### 3.1 Exact `res/xml` changes

`res/xml/days_together_widget_info.xml` — becomes:

```xml
<?xml version="1.0" encoding="utf-8"?>
<appwidget-provider xmlns:android="http://schemas.android.com/apk/res/android"
    android:minWidth="110dp"
    android:minHeight="40dp"
    android:updatePeriodMillis="1800000"
    android:initialLayout="@layout/widget_days_together"
    android:initialKeyguardLayout="@layout/widget_days_together_compact"
    android:previewLayout="@layout/widget_days_together"
    android:description="@string/widget_days_together_description"
    android:resizeMode="horizontal|vertical"
    android:widgetCategory="home_screen|keyguard" />
```

`res/xml/couple_widget_info.xml` — keeps its existing attributes and gains two:

```xml
    android:initialKeyguardLayout="@layout/widget_couple_compact"
    android:widgetCategory="home_screen|keyguard"        <!-- was: home_screen -->
```

Everything else is unchanged: `minWidth 250dp`/`minHeight 160dp`, `targetCellWidth 4`/
`targetCellHeight 2`, `updatePeriodMillis 1800000`, `initialLayout`/`previewLayout`
`@layout/widget_couple`, `description @string/widget_couple_description`, `resizeMode
horizontal|vertical`.

Constraints kept green by the existing static tests (`WidgetDeepLinkTest`): the category string
still **contains** `home_screen`; `updatePeriodMillis >= 1800000`; every `initialLayout` /
`initialKeyguardLayout` resolves to a real file; no service is declared.

> **Platform note, stated plainly.** App widgets on the lock screen were a platform surface only on
> the API levels where `widgetCategory="keyguard"` had a host; on today's shipping Android (the app
> is `minSdk 29`) there is no such system surface, so the keyguard category and keyguard layout are
> declared for completeness and future hosts, and the compact layouts are given a second, real job
> immediately: the **small size bucket** on the home screen (see §3.3). This is a deliberate,
> documented declaration, not a claim that a lock-screen widget appears today.

### 3.2 New compact layouts (text-only, RemoteViews-legal)

Two new files. They are the keyguard layout **and** the small-size layout, so they must be
self-contained, never use theme attributes and never show user-authored text.

`res/layout/widget_days_together_compact.xml`

```xml
<?xml version="1.0" encoding="utf-8"?>
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:id="@+id/widget_compact_root"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:orientation="vertical"
    android:gravity="center"
    android:padding="8dp"
    android:clickable="true"
    android:background="@color/widget_bg">

    <TextView
        android:id="@+id/widget_compact_primary"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:textSize="20sp"
        android:maxLines="1"
        android:ellipsize="end"
        android:fontFamily="sans-serif-light"
        android:textColor="@color/widget_primary"
        android:text="@string/widget_days_none" />
</LinearLayout>
```

`res/layout/widget_couple_compact.xml`

```xml
<?xml version="1.0" encoding="utf-8"?>
<!-- Compact / keyguard variant: two text rows, no avatar, no user text. -->
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:id="@+id/widget_compact_root"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:orientation="vertical"
    android:gravity="center"
    android:padding="8dp"
    android:clickable="true"
    android:background="@color/widget_bg">

    <TextView
        android:id="@+id/widget_compact_primary"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:textSize="22sp"
        android:maxLines="1"
        android:ellipsize="end"
        android:fontFamily="sans-serif-light"
        android:textColor="@color/widget_primary"
        android:text="@string/widget_days_none" />

    <TextView
        android:id="@+id/widget_compact_secondary"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:textSize="11sp"
        android:maxLines="1"
        android:ellipsize="end"
        android:textColor="@color/widget_text_soft"
        android:text="@string/home_days_together" />
</LinearLayout>
```

No new colour resources are needed: both reuse `widget_bg`, `widget_primary`, `widget_text_soft`
(and `widget_surface` if a footer is ever added). If an implementer does add a `widget_*` colour,
it needs the matching `res/values-night/colors.xml` entry in the same change — that is the existing
pattern and the reason `WidgetDeepLinkTest` can read the layouts statically.

### 3.3 Which layout a widget renders (pure, testable)

Add `features/widget/WidgetSizeBucket.kt` — no Android imports:

```kotlin
enum class WidgetLayoutVariant { FULL, COMPACT }

object WidgetSizeBucket {
    const val COMPACT_MAX_WIDTH_DP = 180
    const val COMPACT_MAX_HEIGHT_DP = 100

    /** Compact when the host box is small in either axis. Options may be missing (0). */
    fun variantFor(widthDp: Int, heightDp: Int): WidgetLayoutVariant =
        if (widthDp in 1 until COMPACT_MAX_WIDTH_DP || heightDp in 1 until COMPACT_MAX_HEIGHT_DP) {
            WidgetLayoutVariant.COMPACT
        } else {
            WidgetLayoutVariant.FULL
        }
}
```

`onUpdate` and `onAppWidgetOptionsChanged` read `AppWidgetManager.getAppWidgetOptions(id)`
(`OPTION_APPWIDGET_MIN_WIDTH`/`OPTION_APPWIDGET_MIN_HEIGHT`), pass the numbers through
`WidgetSizeBucket.variantFor(...)`, and build the matching `RemoteViews`. Missing options (0) mean
"assume FULL", which is today's behaviour, so an upgrade repaints identically before the host sends
options.

### 3.4 Neutral-label rules while the app lock is on

A "neutral label" is a **static string resource** — never substring/prefix of user text, never a
nickname, never a person's initial, never a day count, never a pinned status, story or message.
Today the days widget already redacts its day count, but the couple widget still renders the day
count and the "since" row while locked; the design closes that.

| Widget / variant | Zone | App lock OFF | App lock ON |
|---|---|---|---|
| days · full | day count | `widget_days_format_one` / `widget_days_format` | `widget_private` = "Private — open the app" |
| days · full | caption | `home_days_together` (static) | unchanged (static) |
| days · compact | primary | day count (singular/plural) | `widget_private` |
| couple · full | day count | plural-aware `widget_days_format*` | `widget_private` |
| couple · full | since row | `widget_since_short` / `widget_since_missing` | `widget_locked_title` = "Your space" |
| couple · full | status row | `widget_couple_connected` ("Connected to %1$s") or `widget_none` | `widget_locked_title` (never the nickname) |
| couple · full | update row | pinned text → partner story → last partner message preview | `widget_private` |
| couple · full | pinned row | `widget_couple_pinned`, VISIBLE when present | text `widget_private`, row stays VISIBLE but neutral |
| couple · full | avatar | 96 px generated pastel disc with initial | view `GONE`, and the bitmap is **never generated** (perf + leak) |
| couple · full | action row | `widget_action_timers/story/checkin/status/explore` | unchanged — action labels are static |
| couple · compact | both rows | `widget_days_*` + `home_days_together` | `widget_locked_title` + `widget_private` |
| both · any | tap targets | unchanged routes (§3.7) | unchanged routes |

Implementation shape (pure, JVM-testable): `features/widget/WidgetRedaction.kt`

```kotlin
object WidgetRedaction {
    /** Text for a zone that may carry user content. Never derives a locked label from [userText]. */
    fun forZone(locked: Boolean, compact: Boolean, userText: String?, fallback: String, privateLabel: String, lockedLabel: String): String

    /** User-authored text may only be painted on the FULL variant while the lock is off. */
    fun showsUserText(locked: Boolean, compact: Boolean): Boolean = !locked && !compact

    /** The avatar bitmap is only generated for the FULL variant with the lock off. */
    fun showsAvatar(locked: Boolean, compact: Boolean): Boolean = !locked && !compact
}
```

Rules: if `showsUserText(...)` is false → return `privateLabel` (or `lockedLabel` for the status
row); if the lock is off but `userText` is blank/null → `fallback`. No branch may concatenate
`userText` into a locked label.

### 3.5 RemoteViews constraints (non-negotiable list)

1. **Allowed view types only:** `LinearLayout`, `FrameLayout`, `TextView`, `ImageView`, plus
   `Button` if needed. No custom views, no `RecyclerView`, no `<include>`, no `<merge>`, no
   collection-view service (the manifest declares 0 services and `WidgetDeepLinkTest` pins that).
2. **No theme attributes.** `?attr/...` and `?android:attr/...` are unresolvable in the host.
   Initial visuals come from `@color/widget_*` resources (with `values-night` counterparts);
   runtime repaint uses `RemoteViews.setInt(id, "setBackgroundColor" | "setTextColor", paletteToken)`.
3. **Fixed colours via palette constants.** The provider reads
   `ThemeManager.palette(app)` with `Palettes.light` as the documented fallback, exactly as the two
   providers do today. Never read `R.color.*` at runtime for a repaint.
4. **No bitmaps except the generated avatar.** The only bitmap is the 96 px pastel disc built in
   `CoupleWidgetProvider.avatarBitmap(...)` and recycled after `updateAppWidget`. While locked it is
   not built at all. No content URIs, no `FileProvider` (0 providers pinned).
5. **No `android:onClick`.** Every click is a `PendingIntent` built with
   `requestCode = appWidgetId * 16 + providerOffset + slot` and
   `FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE`. Cancellations keep `FLAG_IMMUTABLE`.
6. **All copy resolved with `context.getString(...)`** in the provider, singular/plural handled
   there (RemoteViews cannot pluralise).
7. **No animation, no `setChronometer`, no `setProgressBar` tricks.** Progress on a widget is text
   or a tinted background, not a custom drawing.
8. **Text safety:** `maxLines` + `ellipsize="end"` on every user-text zone in the full layout; the
   compact layouts carry no user-text zone at all.

### 3.6 Refresh paths

`features/system/WidgetRefresh.requestAll(context)` stays the single entry point (it already
refreshes `DaysTogetherWidgetProvider` directly and the couple provider by reflection; no change to
that shape). Call sites, after this change:

| Trigger | Path |
|---|---|
| `MainActivity` first render | `requestAll` (exists) |
| App-lock flip detected in `MainActivity.onResume` | `requestAll` (exists) |
| Check-in via Home or widget | `requestAll` (exists) |
| Pinned status change/unpin | `requestAll` (exists) |
| **App lock toggled in Settings** | **new:** `requestAll(this)` on both the enable and the authenticated-disable success paths (today only `recreate()` runs, so a private pinned row can survive until the next periodic update) |
| Palette/theme change | `MainActivity` re-render calls `requestAll` (exists) |
| Boot / time / package replace | `BootReceiver` (exists) |
| Roadmap screen writes a widget-visible value (Phase 2+) | `requestAll(this)` from that screen after the write |
| Widget resize / layout bucket change | provider's `onAppWidgetOptionsChanged` repaints the variant for that one id |
| Roadmap item created in the hub (Phase 2+) | `requestAll(this)` only if a widget surfaces it; Phase 1 widgets surface no roadmap data, so **no change** |

The 30-minute `updatePeriodMillis` floor is not relaxed, and no provider starts a timer or an alarm.

### 3.7 Widget deep links into the hub

The couple widget has exactly one free slot (`7`) in its 0–7 half; the days widget has no spare
action row and is left alone.

| Provider | Slot | Constant | Extra | Target |
|---|---|---|---|---|
| `CoupleWidgetProvider` | 7 (**new**) | `SLOT_EXPLORE` | `MainActivity.EXTRA_OPEN = MainActivity.OPEN_EXPLORE` (new value) | `MainActivity` with `NEW_TASK or CLEAR_TOP` |
| `CoupleWidgetProvider` | 0–6 | unchanged | unchanged | `MainActivity`/`TimersActivity`/`AddStoryActivity`/`StoriesActivity`/`ChatActivity` |
| `DaysTogetherWidgetProvider` | 0, 5 | unchanged | none | `MainActivity`, `TimersActivity` |

Why the extra hop through `MainActivity` instead of pointing the widget at the hub: a widget tap on
a cold app must not make the hub the task root (back would drop the user straight to the launcher
with no Home underneath). `MainActivity` already implements the one-shot `pendingOpen` pattern, so
`OPEN_EXPLORE` costs one constant and one branch, and back behaviour is uniform (§1.4).

`onDeleted` cancels the new slot like the others: `cancelPending(context, id, SLOT_EXPLORE, exploreIntent(context))`.
`onCreate`/`onNewIntent` of `MainActivity` consume `OPEN_EXPLORE` exactly once and clear it before
`startActivity(Intent(this, RoadmapHubActivity::class.java))`.

Over the wire, the widget must not use raw strings for extras (pinned by
`WidgetDeepLinkTest.widget deep link extras and actions use shared constants`); the new value is
referenced as `MainActivity.OPEN_EXPLORE`. The exploration target (`RoadmapHubActivity`) is declared
in the manifest (§5) so `WidgetDeepLinkTest.every widget intent target is a declared component`
stays green.

---

## 4. Strings and resources

### 4.1 Naming scheme

`<prefix>_<role>`, one prefix per feature package: `hub_`, `recipes_`, `gifts_`, `watch_`,
`cowork_`, `pet_`, `repair_`, `albums_`, `capsule_`, `song_`, `postcard_`, `pair_`, `peers_`,
`widget_` (additions), `settings_modules*` (beta section re-copy). Existing `home_*` strings are
reused where a label is genuinely the same (`home_days_together`, `home_timers`).

### 4.2 New `res/values/strings.xml` entries

| Name | Value (English) | Used by |
|---|---|---|
| `hub_title` | Explore | hub top bar |
| `hub_group_home` | Home & rituals | hub group header |
| `hub_group_play` | Play | hub group header |
| `hub_group_connection` | Connection | hub group header |
| `hub_group_media` | Media | hub group header |
| `hub_intro` | Local-only for now. Everything is stored on this device. | hub body |
| `hub_entry_home` | Explore | Home row title |
| `hub_entry_home_subtitle` | Recipes, watch party, albums and more | Home row subtitle |
| `hub_entry_settings` | Everything else | Settings row title |
| `hub_entry_settings_subtitle` | Roadmap modules in one place | Settings row subtitle |
| `settings_modules` | Modules (beta) | Settings section header (replaces literal "Beta modules") |
| `modules_beta_footer` | Beta: local test data only — included in export and delete-all. | Settings footnote |
| `recipes_title` / `recipes_subtitle` | Recipes / Cook together, plan the week | hub tile + screen |
| `recipes_empty` / `recipes_empty_action` | No recipes yet. Add the first thing you cook together. / Add a recipe | empty state |
| `recipes_action_plan` / `recipes_action_add` | Plan a meal / Add a recipe | actions |
| `recipes_section_plan` / `recipes_section_saved` / `recipes_section_shopping` | Tonight's plan / Saved recipes / Shopping | sections |
| `gifts_title` / `gifts_subtitle` | Gift vault / Ideas worth keeping | hub tile + screen |
| `gifts_empty` / `gifts_empty_action` | Nothing saved yet. Keep the ideas that would land. / Add a gift idea | empty state |
| `gifts_action_add` / `gifts_action_reserve` / `gifts_action_bought` | Add a gift idea / Reserve / Mark bought | actions |
| `gifts_section_ideas` / `gifts_section_occasions` / `gifts_section_reserved` | Ideas / Occasions / Reserved | sections |
| `watch_title` / `watch_subtitle` | Watch party / One screen, two couches | hub tile + screen |
| `watch_empty` / `watch_empty_action` | No watch night planned. Pick something to watch together. / Start a watch night | empty state |
| `watch_action_start` / `watch_action_finish` / `watch_action_note` | Start a watch night / Mark finished / Add a note | actions |
| `watch_section_tonight` / `watch_section_past` | Tonight / Past nights | sections |
| `cowork_title` / `cowork_subtitle` | Co-working room / Focus blocks, side by side | hub tile + screen |
| `cowork_empty` / `cowork_empty_action` | No focus blocks yet. Start one and work alongside each other. / Start a focus block | empty state |
| `cowork_action_start` / `cowork_action_end` / `cowork_action_save_note` | Start a focus block / End block / Save note | actions |
| `cowork_section_active` / `cowork_section_today` / `cowork_section_note` | Focus block / Today / Room note | sections |
| `pet_title` / `pet_subtitle` | Our pet / A small room that is ours | hub tile + screen |
| `pet_empty` / `pet_empty_action` | No pet yet. Adopt one and give it a room. / Adopt a pet | empty state |
| `pet_action_feed` / `pet_action_play` / `pet_action_rest` | Feed / Play / Rest | actions |
| `pet_status_happy` / `pet_status_hungry` / `pet_status_sleepy` | Happy / Hungry / Sleepy | status label |
| `pet_section_pet` / `pet_section_room` / `pet_section_care` | Our pet / Room / Care | sections |
| `repair_title` / `repair_subtitle` | Repair a moment / Four steps, no scorekeeping | hub tile + screen |
| `repair_empty` / `repair_empty_action` | Nothing to repair right now. Start a journey when a moment needs one. / Start a repair journey | empty state |
| `repair_action_start` / `repair_action_pause` / `repair_action_continue` / `repair_action_done` | Start a repair journey / Pause / Continue / Mark reconnected | actions |
| `repair_step_listen` / `repair_step_name` / `repair_step_repair` / `repair_step_reconnect` | Listen / Name it / Repair / Reconnect | four step labels |
| `repair_section_active` / `repair_section_paused` / `repair_section_done` | Active journey / Paused / Finished | sections |
| `albums_title` / `albums_subtitle` | Albums / Sets of photos you both keep | hub tile + screen |
| `albums_empty` / `albums_empty_action` | No albums yet. Put your first set of photos in one. / Create an album | empty state |
| `albums_action_create` / `albums_action_add_photo` / `albums_action_rename` | Create an album / Add photo / Rename | actions |
| `albums_section_albums` / `albums_section_recent` | Albums / Recent photos | sections |
| `capsule_title` / `capsule_subtitle` | Time capsules / Letters with a future date | hub tile + screen |
| `capsule_empty` / `capsule_empty_action` | No capsules yet. Write one to open on a future date. / Seal a letter | empty state |
| `capsule_action_seal` / `capsule_action_open` | Seal a letter / Open now | actions |
| `capsule_opens_on` / `capsule_not_sealed` | Opens %1$s / Not sealed yet | date copy (never epoch 0) |
| `capsule_section_sealed` / `capsule_section_open` | Sealed / Opened | sections |
| `song_title` / `song_subtitle` | Song of the day / One song, one line | hub tile + screen |
| `song_empty` / `song_empty_action` | No song yet today. Pick one and leave a line. / Pick today's song | empty state |
| `song_action_pick` / `song_action_swap` | Pick today's song / Swap | actions |
| `song_section_today` / `song_section_history` | Today / History | sections |
| `postcard_title` / `postcard_subtitle` | Postcards / Words with a photo | hub tile + screen |
| `postcard_empty` / `postcard_empty_action` | No postcards yet. Write one with a photo you already have. / Write a postcard | empty state |
| `postcard_action_write` / `postcard_action_photo` / `postcard_action_send` | Write a postcard / Attach a photo / Keep on this device | actions |
| `postcard_section_write` / `postcard_section_sent` / `postcard_section_received` | Write / Sent / Received | sections |
| `pair_title` / `pair_subtitle` | Pair devices / Same Wi-Fi, verified by both of you | hub tile + screen |
| `pair_empty` / `pair_action_invite` / `pair_action_enter_code` | No invite open. Show one, or enter the code from the other phone. / Show my invite / Enter a code | screen copy |
| `pair_code_hint` / `pair_code_invalid` | 8 characters, no 0/O/1/I/L / That code did not check out. Try again. | invite code field |
| `pair_sas_title` / `pair_sas_confirm` / `pair_sas_mismatch` | Check these six digits on both phones / They match / They do not match — stop | SAS |
| `pair_section_invite` / `pair_section_join` / `pair_section_verify` | Invite / Enter a code / Verify | sections |
| `peers_title` / `peers_subtitle` | Paired devices / Devices you have verified | top bar + hub tile |
| `peers_empty` / `peers_empty_action` | No devices paired. Pair the other phone over Wi-Fi to start. / Pair a device | empty state |
| `peers_action_revoke` / `peers_confirm_revoke` | Revoke / Revoke this device? It must be paired again. | action + dialog |
| `peers_last_verified` | Last verified %1$s | row meta |
| `widget_action_explore` | Explore | couple widget action row (slot 7) |
| `widget_locked_title` | Your space | neutral locked status label |
| `widget_days_together_description` | Days you have been together | days widget picker description |

Every `%1$s`/`%1$d` above goes through a plural-aware `getString`/`getQuantityString` call — never
string concatenation in Kotlin.

### 4.3 Drawables

No bitmap assets. Allowed additions, all vector (`res/drawable/*.xml`), and **none of them are
required** because the design uses the existing glyph-tile pattern (`Colorful.tintedIcon` takes a
string glyph, as the tab bar already does):

| Optional vector | Size | Use |
|---|---|---|
| `ic_hub_recipes.xml`, `ic_hub_gift.xml`, `ic_hub_watch.xml`, `ic_hub_cowork.xml`, `ic_hub_pet.xml`, `ic_hub_repair.xml`, `ic_hub_albums.xml`, `ic_hub_capsule.xml`, `ic_hub_song.xml`, `ic_hub_postcard.xml`, `ic_hub_pairing.xml` | 24 dp, `android:tint` applied by the view, single path | hub tiles if emoji glyphs are rejected in review; must be original paths under Apache-2.0, no third-party icon pack |

Explicitly forbidden: PNG/WebP assets in `res/drawable*`, bundled photos, bundled audio, any
third-party icon set, a QR bitmap generator that is not our own `Canvas` canvas. The only bitmaps
in the product remain app-private user photos (`filesDir/store`, already exported/wiped) and the
generated 96 px widget avatar.

### 4.4 Resource files touched

| File | Change |
|---|---|
| `res/values/strings.xml` | ~120 new strings from §4.2 |
| `res/xml/days_together_widget_info.xml` | `initialKeyguardLayout`, `previewLayout`, `description`, `widgetCategory="home_screen|keyguard"` |
| `res/xml/couple_widget_info.xml` | `initialKeyguardLayout`, `widgetCategory="home_screen|keyguard"` |
| `res/layout/widget_days_together_compact.xml` | new (§3.2) |
| `res/layout/widget_couple_compact.xml` | new (§3.2) |
| `res/values/colors.xml` + `res/values-night/colors.xml` | no change expected (reuse `widget_*`); if a new `widget_*` colour is added, both files change together |

---

## 5. Manifest additions

Thirteen activities, every one `exported="false"`, no intent filters, no new permissions, no new
receivers, no services/providers. Declared in the 4.0 manifest, grouped with a comment that names
this document:

```xml
<!-- Roadmap UI, Phase 1 — see docs/design/C_UI_NAV.md. Private like every other feature screen. -->
<activity android:name=".features.hub.RoadmapHubActivity" android:exported="false" />
<activity android:name=".features.recipes.RecipesActivity" android:exported="false" />
<activity android:name=".features.gifts.GiftVaultActivity" android:exported="false" />
<activity android:name=".features.watchparty.WatchPartyActivity" android:exported="false" />
<activity android:name=".features.coworking.CoWorkingActivity" android:exported="false" />
<activity android:name=".features.pet.VirtualPetActivity" android:exported="false" />
<activity android:name=".features.repair.RepairJourneyActivity" android:exported="false" />
<activity android:name=".features.albums.SharedAlbumsActivity" android:exported="false" />
<activity android:name=".features.capsules.TimeCapsuleActivity" android:exported="false" />
<activity android:name=".features.song.SongOfTheDayActivity" android:exported="false" />
<activity android:name=".features.postcards.PostcardsActivity" android:exported="false" />
<activity android:name=".features.pairing.PairingActivity" android:exported="false" />
<activity android:name=".features.pairing.PairedDevicesActivity" android:exported="false" />
```

### 5.1 Exact delta for `ManifestContractTest`

| Pin | Before | After |
|---|---|---|
| Activity count (`only the launcher activity is exported`) | **33** | **46** (33 + 13) |
| `expectedActivities` set | 33 entries | 33 + the 13 above |
| `expectedPermissions` | 9 | **9, unchanged** |
| `expectedReceivers` | 5 (2 widgets exported, 3 internal) | **5, unchanged** |
| Services / providers | 0 / 0 | **0 / 0** |
| Exported activities | 1 (`SplashActivity`) | **1, unchanged** |

Also update, in the same change:

- the `ManifestContractTest` KDoc ("the original 20 + 7 feature set + 6 beta module screens = 33")
  to name the 13 roadmap screens and the new total;
- the test's failure message `"pinned exactly 33 activities ..."` to 46;
- `PROJECT_INDEX.md` §3 ("all other 32 activities") and the UI-system row of §1;
- the test-count sentence in `AGENTS.md` §5 / `PROJECT_INDEX.md` §4 once the new test classes land
  (note: the two documents currently disagree — §4 says "38 classes", the table says "33 classes";
  the change that adds tests must make them agree).

No manifest change is needed for the hub deep link: `MainActivity` already handles `EXTRA_OPEN`,
and the target activities are declared above.

---

## 6. Test plan

### 6.1 Static contract tests (JVM, `app/src/test/java/com/pairspace/app/`)

| Test class | Status | Asserts |
|---|---|---|
| `ManifestContractTest` | **update** | 46 activities exactly, the 13 new names present, still exactly one exported launcher, 5 receivers, 9 permissions, 0 services/providers. No pin is weakened to a range. |
| `WidgetDeepLinkTest` | **update** | both widget info files still contain `home_screen` in `widgetCategory` and add `keyguard`; `initialKeyguardLayout` resolves to a real file for both; `updatePeriodMillis >= 1_800_000`; compact layouts exist and inflate (XML parse); every widget intent target — including the new `OPEN_EXPLORE` hop — is declared; no `FLAG_MUTABLE`, no `RemoteViewsService`, no `FileProvider`. |
| `WidgetRouteContractTest` | **update** | couple slots stay in 0..7 with the new `SLOT_EXPLORE = 7`; couple and days halves stay disjoint; the formula stays `widgetId * 16 + offset + slot`; exactly one `requestCode` helper per provider; `onDeleted` cancels slot 7. |
| `WidgetKeyguardContractTest` | **new** | `res/layout/widget_*_compact.xml` exist, use only `LinearLayout`/`TextView` (no custom view, no `ImageView` in compact), contain no `?attr`/`?android:attr`, no `android:onClick`, no `tools:` namespace, every colour is one of the `widget_*` resources, and `widgetCategory` in both info files is exactly `home_screen|keyguard`. |
| `WidgetRedactionTest` | **new** | pure `WidgetRedaction`/`WidgetSizeBucket`: locked ⇒ no user text on any variant; compact ⇒ never shows user text even unlocked; locked label never contains the input text; blank user text falls back; day count singular/plural; `variantFor` boundaries (0 ⇒ FULL, 179×100 ⇒ COMPACT, 181×101 ⇒ FULL); avatar hidden when locked or compact. |
| `RoadmapNavContractTest` | **new** | every hub tile constant maps to an activity declared in `AndroidManifest.xml`; every target activity source file exists; hub has ≤ 4 groups and ≤ 4 tiles per group (parsed from the hub source's tile constants); `MainActivity` contains exactly 2 hub entries (Home row + You row) and `SettingsActivity` exactly 1; the Modules card still has exactly the 6 beta rows and their 6 class references; no navigation `Intent(` built from a raw string. |

`WidgetRedactionTest` and `WidgetSizeBucket` need no Android runtime (pure Kotlin), matching the
"pure rule first, JVM test first" playbook in `AGENTS.md` §5.

### 6.2 Navigation-intent checks inside `RoadmapNavContractTest`

For each of the 13 screens: `startActivity(Intent(this, X::class.java))` with no `setClassName`,
no `setComponent`, no `Action` string, and immutability not relevant (in-app start). The hub is
asserted to start feature screens and to never start itself.

### 6.3 Emulator smoke checklist (manual, on a debug build)

Not part of the automated suite and not executed by the design task:

1. Fresh install → Splash → Home. Home still shows the 2×2 shortcuts, Journal rows, Recent; the
   Explore row appears directly under the grid at 48 dp and opens the hub.
2. Hub: exactly 4 group headers and 16 tiles; tiles open their screens; back returns to the hub at
   the same scroll position; rotate on the hub and confirm the group/scroll state is restored.
3. Each feature screen: empty state shows the documented message + one CTA; the CTA opens the
   entry form/dialog; back returns to the hub; rotate mid-draft and confirm the draft survives.
4. Light ↔ dark: Settings › Appearance › Dark; all 13 screens repainted with no near-white text on
   a light card; every gradient hero text uses `onHero`; repeat in Light.
5. Font scale 1.3 and display size Large: no clipped top bar, hub tile titles ellipsize, 48 dp
   targets still comfortable.
6. Settings: "Modules (beta)" header, same 6 rows in the same order, each still opens its screen,
   footnote says export/delete-all; the Explore row sits under the Modules card; Cycle section
   still follows.
7. You tab: Explore row opens the hub; back returns to You (not Home).
8. App lock on → background → resume: every private screen is `FLAG_SECURE`, no screenshot notice
   fires; app lock off → screenshot a private screen → "Screenshot detected" toast + inbox entry.
9. Pairing: show invite, screenshot the SAS screen → attempt aborts and a fresh SAS is required.
10. Widgets: add both widgets at 4×2; couple widget shows the Explore action (slot 7) and opens
    Home then the hub; back from the hub lands on Home.
11. Resize the couple widget down to a small box → it repaints as the compact layout (two text
    rows, no pinned text, no avatar); resize back → full layout returns.
12. App lock on → check both widgets and the compact variant: only neutral labels ("Private — open
    the app" / "Your space"), no nickname, no day count, no avatar, no pinned text; turn the lock
    off → full content returns within one resume (the new `requestAll` call in Settings).
13. Remove a widget instance → re-add it → taps still route correctly (slot intents were cancelled
    and rebuilt, no stale deep link).
14. Back stack: hub opened from Settings, back → Settings; hub opened from Home, back → Home; widget
    Explore on a cold start, back → Home, back again → launcher.

### 6.4 Regression checks that must stay green

`SecurityFixContractTest`, `ExportDeleteContractTest`, `ExportDeleteGapTest`, `NetworkPolicyTest`,
`NoTrackingSdkTest`, `ThemeManager` behaviour via the existing indirect coverage, and the current
543-test suite (no deletion or weakening of a pin). Storage for pairing (`peers` table + export +
wipe) is Phase 3 work and must land with the pairing screens, not after them.

---

## 7. Implementation order (for the batches that follow)

1. `RoadmapHubActivity` + the three entry rows (Home, Settings, You) + `ManifestContractTest`
   update + `RoadmapNavContractTest`. This can land before any feature screen, with the hub showing
   a "coming soon" tile only for screens that are declared in the same commit.

   **Correction to the above, to keep the honesty rule absolute:** a hub tile is added only when
   the destination activity and its manifest entry are in the same change. There is no placeholder
   tile for a missing class, and no entry row points at a hub that has zero tiles.
2. Widget work: compact layouts, info XML, `WidgetSizeBucket`, `WidgetRedaction`, provider repaint
   paths, `OPEN_EXPLORE`, `SettingsActivity` refresh call, and the three widget test classes.
3. Feature screens in group order (Home & rituals → Play → Connection → Media), each with its
   manifest entry and its hub tile in the same change.
4. Pairing screens last, together with the `peers` table, export, wipe and `PairingCode`/`Sas`
   wiring from `docs/LAN_PAIRING.md` Phase 3.

## 8. Non-goals (explicitly out of Phase 1)

- Remote two-device sync UI and conflict resolution (LAN pairing Phases 2–4).
- A fifth bottom tab, a drawer, a launcher shortcut per feature, or URI/App-Link entry points.
- Audio/video capture for postcards, in-app camera, microphone, streaming or a media player
  dependency (blocked by the permission contract).
- New home-screen widget providers; the two existing providers + compact variants are the whole
  widget surface.
- Bundled photos, audio, icon packs or any asset whose licence is not Apache-2.0 compatible.
- A second detail Activity per feature; detail views are sections/dialogs in Phase 1.
