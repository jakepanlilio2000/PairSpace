# Phase 1 blueprint — schema, encryption and domain engines for the roadmap set

Status: **design only — nothing in this document is implemented.** Every table, file and
signature below is a target for the first Phase-1 change; `PROJECT_INDEX.md` §6 must keep
describing these features as roadmap until the code lands.

Companion reading: [`PROJECT_INDEX.md`](../../PROJECT_INDEX.md) (feature map, invariants),
[`AGENTS.md`](../../AGENTS.md) (privacy contract, quality gates) and
[`docs/LAN_PAIRING.md`](../LAN_PAIRING.md) (transport that Phase 2 sync will ride on).

Package root for every Kotlin file below: `com.pairspace.app`, source root
`src/app/src/main/java/com/pairspace/app/`.

---

## 0. Scope reconciliation

The brief says "nine roadmap features" and then names eleven deliverables. All eleven engines are
designed here. They collapse onto **nine storage tracks + two cross-cutting surfaces**, because
`PROJECT_INDEX.md` §6 lists twelve roadmap items of which remote two-device sync already has its
own design note (`docs/LAN_PAIRING.md`) and two items are surfaces over other tracks, not new
storage domains:

| # | Track | Roadmap item | Own tables | Engine |
|---|---|---|---|---|
| F1 | Recipes & meal planner | recipes / meal planner | `recipes`, `meal_plans` | `MealPlan` |
| F2 | Gift vault | gift vault | `gifts` | `GiftVault` |
| F3 | Watch party | watch party | `watch_parties`, `watch_events` | `WatchParty` |
| F4 | Co-working | co-working room | `focus_sessions`, `focus_meta` | `Pomodoro` |
| F5 | Virtual pet / room | virtual pet / room | `pet_state`, `pet_events` | `PetState` |
| F6 | Conflict-repair journeys | conflict-repair journeys | `journeys`, `journey_steps`, `affirmations` | `Journeys` |
| F7 | Shared albums | shared albums | `albums`, `album_items` + `filesDir/albums` | `Albums` |
| F8 | Time capsules | time capsules | `capsules` + `filesDir/capsules` | `CapsuleLock` |
| F9 | Song of the day | song of the day | `songs` | `SongOfDay` |
| S1 | Media postcards *(surface over F7's media pipeline)* | voice / video postcards | `postcards` + `filesDir/postcards` | `Postcard` |
| S2 | Lock-screen surface *(surface over F3/F5/F9 + `pinned_status`)* | lock-screen widgets | `lock_screen_meta` | `LockScreen` |

Totals used throughout this document: **18 new tables** (`TABLES` 16 → 34), **13 new top-level
export keys** (20 → 33), **3 new media directories**, **1 new internal alarm/receiver**,
**12 new activities** (33 → 45), **9 permissions unchanged**.

---

## 1. Persistence design

### 1.1 Rules that apply to every track

1. **One write path.** Screens never touch a DAO and never hold a `SQLiteDatabase`. Every write
   goes through a `Repositories` method. DAOs stay in `data/Db.kt`; the `Repositories` class —
   not the screens — owns the validation call into the pure engine.
2. **Off-main always.** `Repositories` methods are synchronous and do no threading. The caller
   runs them on `App.instance.io` and posts the result back:
   ```kotlin
   // in a screen, never on the main thread:
   App.instance.io.execute {
       val saved = App.instance.repos.saveGift(draft)
       runOnUiThread { render(saved) }
   }
   ```
   `exportData()` and `App.wipeAllData()` keep their existing off-main callers in Settings.
3. **Additive migration only.** New DDL lands in `createV6Schema(db)`, called from `onCreate`
   (`createSchema`), `onUpgrade` (`if (oldVersion < 6)`) and `onDowngrade` (re-assert, lossless).
   Every statement is `CREATE TABLE IF NOT EXISTS` / `CREATE INDEX IF NOT EXISTS`, so a retried or
   interrupted upgrade converges. No column is dropped, renamed or retyped; no `ensureColumn` call
   is needed in v6 (v6 is table-only), but the helper stays for later waves.
4. **Text columns are decrypted at the DAO boundary.** A DAO stores `FieldCipher.encrypt(x)` and
   returns `FieldCipher.decrypt(column)`; the repository and the engine only ever see plaintext in
   memory. There is no `LIKE`/`WHERE` over encrypted text — any matching (ingredient diff, caption
   search, on-this-day) happens in the pure engine on decrypted values.
5. **File paths stay plain.** `album_items.file_path`, `capsules.media_path`,
   `postcards.media_path`/`thumb_path` are absolute paths, exactly like `memories.photos` and
   `users.avatar_uri` — the bytes are app-private, the path is not user-authored prose.

### 1.2 `db.kt` migration — version 6

`data/Db.kt` changes:

* `const val VERSION = 6` (v6 = "phase 1 roadmap tables").
* `createSchema(db)` gains `createV6Schema(db)` as its last call.
* `onUpgrade` gains `if (oldVersion < 6) createV6Schema(db)`; `onDowngrade` gains
  `createV6Schema(db)`.
* `TABLES` gains the 18 names in §1.3, in dependency order (parents before children so
  `DELETE FROM` order is readable, even though SQLite does not enforce it).
* New DAO classes in the same file (one per track, `WatchPartyDao` and `JourneyDao` own both
  parent and child tables): `RecipeDao`, `MealPlanDao`, `GiftDao`, `WatchPartyDao`, `FocusDao`,
  `PetDao`, `JourneyDao`, `AlbumDao`, `CapsuleDao`, `SongDao`, `PostcardDao`, `LockScreenDao`.
* Row models: unlike v3 (`Trip`, `TripPlace`, `PinnedStatus` in `Db.kt`), the Phase-1 row models
  are declared **in the engine files** (`domain/MealPlan.kt`, `domain/GiftVault.kt`, …) and
  imported by `Db.kt`, matching the precedent `domain/Timers.kt` → `Countdown` in `Db.kt`. The
  engine owns the shape; the DAO owns the columns.

### 1.3 DDL — `createV6Schema(db)` (verbatim target)

```kotlin
private fun createV6Schema(db: SQLiteDatabase) {
    // F1 recipes & meal planner -------------------------------------------------
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS recipes(
            id TEXT PRIMARY KEY, title TEXT NOT NULL, note TEXT NOT NULL DEFAULT '',
            servings INTEGER NOT NULL DEFAULT 2, ingredients TEXT NOT NULL DEFAULT '',
            steps TEXT NOT NULL DEFAULT '', author_id TEXT NOT NULL,
            created_at INTEGER NOT NULL)"""
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_recipes_created ON recipes(created_at)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS meal_plans(
            week_start TEXT NOT NULL, day_index INTEGER NOT NULL, meal TEXT NOT NULL,
            recipe_id TEXT, label TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL,
            PRIMARY KEY(week_start, day_index, meal))"""
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_meal_plans_week ON meal_plans(week_start)")

    // F2 gift vault -------------------------------------------------------------
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS gifts(
            id TEXT PRIMARY KEY, title TEXT NOT NULL, note TEXT NOT NULL DEFAULT '',
            url TEXT NOT NULL DEFAULT '', price_label TEXT NOT NULL DEFAULT '',
            occasion TEXT NOT NULL DEFAULT '', for_date TEXT, image_path TEXT,
            visibility TEXT NOT NULL, state TEXT NOT NULL, author_id TEXT NOT NULL,
            created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)"""
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_gifts_visibility ON gifts(visibility, state)")
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_gifts_for_date ON gifts(for_date)")

    // F3 watch party ------------------------------------------------------------
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS watch_parties(
            id TEXT PRIMARY KEY, title TEXT NOT NULL, media_ref TEXT NOT NULL DEFAULT '',
            state TEXT NOT NULL, position_ms INTEGER NOT NULL DEFAULT 0,
            created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)"""
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS watch_events(
            id TEXT PRIMARY KEY, party_id TEXT NOT NULL, seq INTEGER NOT NULL,
            at_ms INTEGER NOT NULL, actor_id TEXT NOT NULL, kind TEXT NOT NULL,
            position_ms INTEGER NOT NULL DEFAULT 0, payload TEXT NOT NULL DEFAULT '')"""
    )
    db.execSQL(
        "CREATE UNIQUE INDEX IF NOT EXISTS idx_watch_events_seq ON watch_events(party_id, seq)"
    )

    // F4 co-working / pomodoro --------------------------------------------------
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS focus_sessions(
            id TEXT PRIMARY KEY, kind TEXT NOT NULL, started_at INTEGER NOT NULL,
            ended_at INTEGER, planned_ms INTEGER NOT NULL, actual_ms INTEGER NOT NULL DEFAULT 0,
            round_index INTEGER NOT NULL DEFAULT 0, completed INTEGER NOT NULL DEFAULT 0,
            note TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL)"""
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_focus_started ON focus_sessions(started_at)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS focus_meta(
            id TEXT PRIMARY KEY, work_ms INTEGER NOT NULL, short_break_ms INTEGER NOT NULL,
            long_break_ms INTEGER NOT NULL, rounds_before_long INTEGER NOT NULL,
            goal_rounds_per_day INTEGER NOT NULL)"""
    )

    // F5 virtual pet / room -----------------------------------------------------
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS pet_state(
            id TEXT PRIMARY KEY, name TEXT NOT NULL, species TEXT NOT NULL,
            hunger INTEGER NOT NULL, mood INTEGER NOT NULL, energy INTEGER NOT NULL,
            stage TEXT NOT NULL, xp INTEGER NOT NULL, room_theme TEXT NOT NULL,
            last_tick_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)"""
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS pet_events(
            id TEXT PRIMARY KEY, at_ms INTEGER NOT NULL, kind TEXT NOT NULL,
            actor_id TEXT NOT NULL, note TEXT NOT NULL DEFAULT '',
            hunger_delta INTEGER NOT NULL DEFAULT 0, mood_delta INTEGER NOT NULL DEFAULT 0,
            energy_delta INTEGER NOT NULL DEFAULT 0, xp_delta INTEGER NOT NULL DEFAULT 0)"""
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_pet_events_at ON pet_events(at_ms)")

    // F6 conflict-repair journeys ----------------------------------------------
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS journeys(
            id TEXT PRIMARY KEY, template_id TEXT NOT NULL, state TEXT NOT NULL,
            step_index INTEGER NOT NULL, cool_down_until INTEGER, started_at INTEGER NOT NULL,
            completed_at INTEGER, initiator_id TEXT NOT NULL)"""
    )
    db.execSQL(
        "CREATE INDEX IF NOT EXISTS idx_journeys_state ON journeys(state, cool_down_until)"
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS journey_steps(
            id TEXT PRIMARY KEY, journey_id TEXT NOT NULL, step_index INTEGER NOT NULL,
            answer_self TEXT NOT NULL DEFAULT '', answer_partner TEXT NOT NULL DEFAULT '',
            completed_at INTEGER)"""
    )
    db.execSQL(
        "CREATE UNIQUE INDEX IF NOT EXISTS idx_journey_steps ON journey_steps(journey_id, step_index)"
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS affirmations(
            id TEXT PRIMARY KEY, text TEXT NOT NULL, author_id TEXT NOT NULL,
            created_at INTEGER NOT NULL)"""
    )

    // F7 shared albums ----------------------------------------------------------
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS albums(
            id TEXT PRIMARY KEY, title TEXT NOT NULL, cover_item_id TEXT,
            author_id TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)"""
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS album_items(
            id TEXT PRIMARY KEY, album_id TEXT NOT NULL, file_path TEXT NOT NULL,
            caption TEXT NOT NULL DEFAULT '', taken_at INTEGER, taken_day TEXT,
            width INTEGER, height INTEGER, created_at INTEGER NOT NULL)"""
    )
    db.execSQL(
        "CREATE INDEX IF NOT EXISTS idx_album_items_album ON album_items(album_id, created_at)"
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_album_items_day ON album_items(taken_day)")

    // F8 time capsules ----------------------------------------------------------
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS capsules(
            id TEXT PRIMARY KEY, title TEXT NOT NULL, letter TEXT NOT NULL DEFAULT '',
            unlock_date TEXT NOT NULL, unlock_at_ms INTEGER NOT NULL,
            unlock_zone TEXT NOT NULL, media_path TEXT, media_kind TEXT NOT NULL DEFAULT 'NONE',
            author_id TEXT NOT NULL, created_at INTEGER NOT NULL, opened_at INTEGER)"""
    )
    db.execSQL(
        "CREATE INDEX IF NOT EXISTS idx_capsules_unlock ON capsules(unlock_date, opened_at)"
    )

    // F9 song of the day --------------------------------------------------------
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS songs(
            id TEXT PRIMARY KEY, date TEXT NOT NULL UNIQUE, title TEXT NOT NULL,
            artist TEXT NOT NULL DEFAULT '', note TEXT NOT NULL DEFAULT '',
            media_ref TEXT NOT NULL DEFAULT '', author_id TEXT NOT NULL,
            created_at INTEGER NOT NULL)"""
    )

    // S1 voice / video postcards ------------------------------------------------
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS postcards(
            id TEXT PRIMARY KEY, kind TEXT NOT NULL, duration_ms INTEGER NOT NULL,
            waveform TEXT NOT NULL DEFAULT '', media_path TEXT NOT NULL, thumb_path TEXT,
            caption TEXT NOT NULL DEFAULT '', author_id TEXT NOT NULL,
            created_at INTEGER NOT NULL, opened_at INTEGER)"""
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_postcards_created ON postcards(created_at)")

    // S2 lock-screen redaction preferences -------------------------------------
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS lock_screen_meta(
            id TEXT PRIMARY KEY, mask INTEGER NOT NULL, updated_at INTEGER NOT NULL)"""
    )
}
```

`TABLES` becomes:

```kotlin
internal val TABLES = listOf(
    "users", "couples", "messages", "memories", "stories", "places",
    "locations", "checkins", "inbox", "outbox",
    "trips", "trip_places", "pinned_status", "countdowns", "cycle_days", "cycle_meta",
    // v6 phase 1
    "recipes", "meal_plans", "gifts", "watch_parties", "watch_events",
    "focus_sessions", "focus_meta", "pet_state", "pet_events",
    "journeys", "journey_steps", "affirmations",
    "albums", "album_items", "capsules", "songs", "postcards", "lock_screen_meta",
)
```

Wipe needs no per-table code: `AppDb.wipe()` already does `TABLES.forEach { DELETE FROM $it }`,
so all 18 tables are covered the moment they join `TABLES` — that is the point of the registry.

### 1.4 Media directories

One helper owns the three new directories so that export, wipe and the tests pin a single place:

```kotlin
// features/media/MediaFiles.kt  (android.* allowed — not a domain engine)
enum class MediaKind(val dir: String) { ALBUM("albums"), CAPSULE("capsules"), POSTCARD("postcards") }

object MediaFiles {
    val ALL: List<MediaKind> = MediaKind.entries
    fun dir(context: Context, kind: MediaKind): File            // filesDir/<kind.dir>, mkdirs()
    fun copy(context: Context, kind: MediaKind, bytes: ByteArray, extension: String): Outcome<String>
    fun delete(path: String): Boolean
    fun totalBytes(context: Context): Long
}
```

| Directory | Written by | Reached from export as | Reached from wipe as |
|---|---|---|---|
| `filesDir/albums` | `AlbumDao` via `MediaFiles.copy(ALBUM)` | `albums[].items[].path` | `File(filesDir, "albums").deleteRecursively()` |
| `filesDir/capsules` | `CapsuleDao` via `MediaFiles.copy(CAPSULE)` | `capsules[].mediaPath` | `File(filesDir, "capsules").deleteRecursively()` |
| `filesDir/postcards` | `PostcardDao` via `MediaFiles.copy(POSTCARD)` | `postcards[].mediaPath` / `.thumbPath` | `File(filesDir, "postcards").deleteRecursively()` |

The JSON export carries **paths, not bytes**, exactly like `memories.photos` — the existing
`unencrypted: true` warning already tells the user the export file itself is not protected.

### 1.5 `Repositories` write paths (one method per intent)

All methods below are added to `data/Repositories.kt` (keep the file single: the contract tests
read `data/Repositories.kt` by path and grep `exportData()` there). Each returns `Outcome<T>` where
validation can fail, and each is the **only** writer for its tables.

```kotlin
// ------------------------------------------------------------------ phase 1: F1 meal planner
val recipeStore = RecipeDao(db)
val mealPlanStore = MealPlanDao(db)

fun weekPlan(weekStart: LocalDate): List<PlanSlot>
fun setPlanSlot(weekStart: LocalDate, dayIndex: Int, meal: MealSlot, recipeId: String?, label: String = ""): Outcome<PlanSlot>
fun clearPlanSlot(weekStart: LocalDate, dayIndex: Int, meal: MealSlot)
fun recipe(id: String): Recipe?
fun recipes(limit: Int = 500): List<Recipe>
fun saveRecipe(recipe: Recipe): Outcome<Recipe>
fun deleteRecipe(id: String)                                  // also clears meal_plans.recipe_id
fun groceryDiff(weekStart: LocalDate): Outcome<MealPlan.ShoppingDiff>
fun addMissingToGrocery(weekStart: LocalDate): Outcome<List<String>>   // bridge into the shared grocery list

// ------------------------------------------------------------------ phase 1: F2 gift vault
val giftStore = GiftDao(db)

fun giftVault(includePrivate: Boolean = true): List<Gift>
fun partnerFacingGifts(): List<Gift>                          // GiftVault.partnerFacing
fun syncableGifts(): List<Gift>                               // GiftVault.syncable — the only sync feed
fun saveGift(gift: Gift): Outcome<Gift>
fun deleteGift(id: String)                                    // deletes gifts.image_path too
fun setGiftState(id: String, state: GiftState): Outcome<Gift>

// ------------------------------------------------------------------ phase 1: F3 watch party
val partyStore = WatchPartyDao(db)

fun watchParty(id: String): Party?
fun openWatchParty(): Party?                                  // most recent non-ENDED party
fun startWatchParty(title: String, mediaRef: String): Outcome<Party>
fun appendPartyEvent(partyId: String, kind: PartyEventKind, positionMs: Long, payload: String = ""): Outcome<PartyEvent>
fun partyEvents(partyId: String, limit: Int = 500): List<PartyEvent>
fun endWatchParty(partyId: String)

// ------------------------------------------------------------------ phase 1: F4 co-working
val focusStore = FocusDao(db)

fun focusConfig(): FocusConfig
fun saveFocusConfig(config: FocusConfig): Outcome<FocusConfig>
fun startFocusSession(phase: FocusPhase, roundIndex: Int): Outcome<FocusSession>
fun finishFocusSession(id: String, nowMs: Long = clock.nowMs(), note: String = ""): Outcome<FocusSession>
fun focusSessions(day: LocalDate): List<FocusSession>
fun focusDay(day: LocalDate = LocalDate.now()): Pomodoro.FocusDay
fun focusStreak(today: LocalDate = LocalDate.now()): Int

// ------------------------------------------------------------------ phase 1: F5 pet / room
val petStore = PetDao(db)

fun pet(): Pet?                                               // decayed to now
fun createPet(name: String, species: String): Outcome<Pet>
fun petCare(kind: PetEventKind, note: String = ""): Outcome<Pet>     // single ritual write path
fun renamePet(name: String): Outcome<Pet>
fun setRoomTheme(theme: String): Outcome<Pet>
fun petEvents(limit: Int = 200): List<PetEvent>

// ------------------------------------------------------------------ phase 1: F6 journeys
val journeyStore = JourneyDao(db)

fun journeyTemplates(): List<JourneyTemplate>
fun activeJourney(): Journey?
fun startJourney(templateId: String): Outcome<Journey>
fun answerJourneyStep(stepIndex: Int, answer: String): Outcome<Journey>
fun advanceJourney(): Outcome<Journey>                        // refuses while cooling down
fun abandonJourney(): Outcome<Journey>
fun journeyAnswers(journeyId: String): List<JourneyAnswer>
fun addAffirmation(text: String): Outcome<String>
fun drawAffirmation(seed: Long = clock.nowMs()): String?

// ------------------------------------------------------------------ phase 1: F7 albums
val albumStore = AlbumDao(db)

fun albumList(limit: Int = 200): List<Album>
fun album(id: String): Album?
fun albumItems(albumId: String, limit: Int = 500): List<AlbumItem>
fun createAlbum(title: String): Outcome<Album>
fun addAlbumItem(albumId: String, bytes: ByteArray, extension: String, caption: String, takenAtMs: Long?): Outcome<AlbumItem>
fun deleteAlbumItem(id: String)                               // row + file
fun deleteAlbum(id: String)                                   // rows + every file
fun onThisDay(today: LocalDate = LocalDate.now()): List<AlbumItem>

// ------------------------------------------------------------------ phase 1: F8 capsules
val capsuleStore = CapsuleDao(db)

fun capsuleList(includeSealed: Boolean = true): List<Capsule>  // sealed rows carry no letter
fun sealCapsule(title: String, letter: String, unlockDate: LocalDate, media: ByteArray? = null, mediaKind: CapsuleMediaKind = CapsuleMediaKind.NONE): Outcome<Capsule>
fun capsuleDueToday(today: LocalDate = LocalDate.now()): List<Capsule>
fun openCapsule(id: String): Outcome<Capsule>                 // CapsuleLock.canOpen gate, write-once opened_at
fun deleteCapsule(id: String)                                 // row + filesDir/capsules file

// ------------------------------------------------------------------ phase 1: F9 song of the day
val songStore = SongDao(db)

fun songOfDay(date: LocalDate = LocalDate.now()): Song?
fun recentSongs(limit: Int = 60): List<Song>
fun setSongOfDay(title: String, artist: String, note: String = "", mediaRef: String = "", date: LocalDate = LocalDate.now()): Outcome<Song>
fun deleteSong(id: String)

// ------------------------------------------------------------------ phase 1: S1 postcards
val postcardStore = PostcardDao(db)

fun postcardList(limit: Int = 200): List<Postcard>
fun sendPostcard(kind: PostcardKind, bytes: ByteArray, extension: String, durationMs: Long, amplitudes: List<Int>, caption: String = ""): Outcome<Postcard>
fun openPostcard(id: String): Outcome<Postcard>                // write-once opened_at
fun deletePostcard(id: String)                                 // row + media + thumb

// ------------------------------------------------------------------ phase 1: S2 lock screen
val lockScreenStore = LockScreenDao(db)

fun lockPrefs(): LockPrefs
fun saveLockPrefs(prefs: LockPrefs): Outcome<LockPrefs>
fun lockCards(): List<LockCard>                                // LockScreen.project over F3/F5/F9 + pin
```

Two write paths deserve special notes:

* **`addMissingToGrocery`** is the only cross-module write. It reads the week's plan, calls
  `MealPlan.diffForWeek(...)` against `ListsStore.items(LIST_GROCERY)`, and writes the missing
  entries back with `ListsStore.saveItems(LIST_GROCERY, …)`. It must **not** introduce a second
  grocery store: the grocery list stays in the existing `pairspace_beta` `lists` module, which is
  already exported under `beta` and wiped by `BetaStore.clearAll()`. That is the whole point of
  the dependency in §6.
* **`groceryDiff` / `MealPlan.diffForWeek`** decrypts ingredient lists in memory. No `LIKE`
  query exists over `recipes.ingredients`; matching is normalised-token equality only (see §3.1).

---

## 2. Encryption at rest (`FieldCipher`, `enc:v1:`)

`FieldCipher` documents its scope in `core/FieldCipher.kt`; that comment must be extended with the
Phase-1 column list in the same change. The rule is unchanged: **user-authored text is encrypted;
identifiers, dates, enum states, counts and file paths are plain** because they are needed for
`WHERE`/`ORDER BY`/indexes or are not prose.

### 2.1 Encrypted columns (all `FieldCipher.encrypt` on write, `decrypt` on read)

| Table | Columns |
|---|---|
| `recipes` | `title`, `note`, `ingredients` (JSON array serialised, then encrypted as one string), `steps` (newline-joined, then encrypted) |
| `meal_plans` | `label` (free-text meal when no recipe is chosen) |
| `gifts` | `title`, `note`, `url`, `price_label`, `occasion` |
| `watch_parties` | `title`, `media_ref` |
| `watch_events` | `payload` (reaction text / note) |
| `focus_sessions` | `note` |
| `pet_state` | `name` |
| `pet_events` | `note` |
| `journey_steps` | `answer_self`, `answer_partner` |
| `affirmations` | `text` |
| `albums` | `title` |
| `album_items` | `caption` |
| `capsules` | `title`, `letter` |
| `songs` | `title`, `artist`, `note`, `media_ref` |
| `postcards` | `caption` |
| `messages`/`memories`/`stories`/`inbox`/`checkins`/`cycle_days`/`cycle_meta`/`trips`/`trip_places`/`pinned_status`/`countdowns` | already encrypted today — unchanged |

### 2.2 Deliberately plain, with the reason

| Table.columns | Why plain |
|---|---|
| every `id TEXT PRIMARY KEY` | Random UUID; needed for keyset paging and joins |
| `*.created_at`, `*.updated_at`, `*.started_at`, `*.ended_at`, `*.at_ms`, `*.last_tick_at`, `*.opened_at`, `*.completed_at` | Epoch millis; support `ORDER BY` and retention windows |
| `*.date`, `*.week_start`, `*.unlock_date`, `*.taken_day`, `*.for_date` | ISO-8601 local dates; support range scans and the on-this-day/unlock queries. A capsule's `unlock_date` is visible to anyone who can read the app-private DB — same documented limitation as the other timestamps |
| `meal_plans.day_index`, `*.seq`, `*.position_ms`, `*.round_index`, `*.duration_ms`, `*.planned_ms`, `*.actual_ms`, `*.width`, `*.height`, `*.servings`, `*.xp`, `*.hunger`, `*.mood`, `*.energy` | Numbers, not prose |
| `gifts.visibility`, `gifts.state`, `meal`, `kind`, `state`, `stage`, `species`, `room_theme`, `media_kind`, `unlock_zone`, `mask`, `completed` | Enum names/flags; the code maps them through `runCatching { valueOf() }` defaults, like `MessageKind` today |
| `*.media_path`, `*.thumb_path`, `album_items.file_path`, `users.avatar_uri`, `memories.photos` | File paths inside app-private storage |
| `postcards.waveform` | Derived signal data (`v1:4,7,…` bucket amplitudes), not user prose; drawn on every list row without a decrypt |
| `capsules.unlock_at_ms` | Cached instant, recomputed from `unlock_date` (see §3.8); never the authority |

A `Gift` whose `visibility = PRIVATE` is encrypted **and** excluded from the sync feed; encryption
alone is not the privacy promise — the exclusion rule in §3.2 is.

---

## 3. Domain engines (pure Kotlin, no `android.*`)

Every file below starts with `// SPDX-License-Identifier: Apache-2.0`, imports only
`java.time.*`/`kotlin.*`, reads no clock (callers pass millis or dates) and is unit-tested on the
JVM first. This follows `domain/Cycle.kt`, `domain/Timers.kt` and `domain/LoveTank.kt`.

### 3.1 `domain/MealPlan.kt`

```kotlin
enum class MealSlot(val label: String) {
    BREAKFAST("Breakfast"), LUNCH("Lunch"), DINNER("Dinner");
    companion object { fun fromName(raw: String?): MealSlot? }
}

data class Recipe(
    val id: String, val title: String, val note: String = "", val servings: Int = 2,
    val ingredients: List<String> = emptyList(), val steps: List<String> = emptyList(),
    val authorId: String = "", val createdAt: Long = 0L,
)

data class PlanSlot(
    val weekStart: LocalDate, val dayIndex: Int, val meal: MealSlot,
    val recipeId: String? = null, val title: String = "",
)

data class ShoppingDiff(
    val required: List<String>, val covered: List<String>, val missing: List<String>,
) { val isEmpty: Boolean get() = missing.isEmpty() }

object MealPlan {
    const val DAYS_PER_WEEK = 7
    const val SLOTS_PER_WEEK = 21
    const val MAX_INGREDIENTS = 40
    const val INGREDIENT_MAX = 80

    fun weekStart(date: LocalDate): LocalDate                 // Monday-based
    fun dayDate(weekStart: LocalDate, dayIndex: Int): LocalDate
    fun emptyWeek(weekStart: LocalDate): List<PlanSlot>       // 21 slots, all empty
    fun slotOf(week: List<PlanSlot>, dayIndex: Int, meal: MealSlot): PlanSlot?
    fun normalizeIngredient(raw: String): String?             // trim, collapse spaces, lowercase, drop trailing punctuation
    fun normalizeRecipe(recipe: Recipe): Recipe               // dedupe ingredients, cap counts and lengths
    fun diff(required: List<String>, have: List<String>): ShoppingDiff
    fun diffForWeek(week: List<PlanSlot>, recipes: Map<String, Recipe>, grocery: List<String>): ShoppingDiff
}
```

Rules worth pinning: `weekStart` is Monday and must agree with `LoveTank.weekIndex`'s Monday
buckets; the diff compares **normalised tokens**, so `"2 Onions"` and `"onions"` match only when
the leading quantity is stripped — document the normaliser as "lowercase, trim, strip a leading
quantity token of the form `\d+(\s+\d+/\d+)?`, strip a trailing `,`/`.`". Missing entries keep the
plan's recipe order, deduped.

### 3.2 `domain/GiftVault.kt`

```kotlin
enum class GiftVisibility { SHARED, PRIVATE }
enum class GiftState { IDEA, BOUGHT, WRAPPED, GIVEN }

data class Gift(
    val id: String, val title: String, val note: String = "", val url: String = "",
    val priceLabel: String = "", val occasion: String = "", val forDate: LocalDate? = null,
    val visibility: GiftVisibility = GiftVisibility.SHARED, val state: GiftState = GiftState.IDEA,
    val authorId: String = "", val imagePath: String? = null,
    val createdAt: Long = 0L, val updatedAt: Long = 0L,
)

object GiftVault {
    const val TITLE_MAX = 80
    const val NOTE_MAX = 500
    const val URL_MAX = 2_048
    const val PRICE_MAX = 24

    fun normalize(gift: Gift): Gift
    fun validateTitle(raw: String): String?
    fun visibleToPartner(gift: Gift): Boolean                  // visibility == SHARED only
    fun partnerFacing(gifts: List<Gift>): List<Gift>
    fun isSyncable(gift: Gift): Boolean                        // SHARED only — the exclusion rule
    fun syncable(gifts: List<Gift>): List<Gift>
    fun upcoming(gifts: List<Gift>, today: LocalDate, withinDays: Long = 45): List<Gift>
    fun stateLabel(state: GiftState): String                   // "Idea", "Bought", "Wrapped", "Given"
    fun visibilityNote(visibility: GiftVisibility): String
}
```

**Sync exclusion rule (normative).** `GiftVault.syncable` is the *only* producer of gift data for
the pairing layer (`pairing/SyncAdapters.kt`, Phase 2/3 of `docs/LAN_PAIRING.md`).
`Repositories.syncableGifts()` delegates to it; nothing else may build a gift sync event. A
`PRIVATE` gift therefore never reaches `SyncEvent`, never leaves the device, and the partner
surface (`partnerFacingGifts`) never sees it either. Both directions are tested in §5.2 — a
regression here is a privacy defect, not a UI bug.

### 3.3 `domain/WatchParty.kt`

```kotlin
enum class PartyState { IDLE, PLAYING, PAUSED, ENDED }
enum class PartyEventKind { CREATE, JOIN, PLAY, PAUSE, SEEK, REACTION, LEAVE, END }

data class Party(
    val id: String, val title: String, val mediaRef: String = "",
    val state: PartyState = PartyState.IDLE, val positionMs: Long = 0L,
    val createdAt: Long = 0L, val updatedAt: Long = 0L,
)

data class PartyEvent(
    val id: String, val partyId: String, val seq: Int, val atMs: Long,
    val actorId: String, val kind: PartyEventKind,
    val positionMs: Long = 0L, val payload: String = "",
)

object WatchParty {
    const val MAX_EVENTS = 500
    const val DRIFT_TOLERANCE_MS = 2_000L
    const val MAX_POSITION_MS = 12L * 60L * 60L * 1_000L

    fun initial(partyId: String, atMs: Long): Party
    fun apply(party: Party, event: PartyEvent): Party          // total: unknown/backwards events are no-ops
    fun replay(events: List<PartyEvent>): Party                // fold over timeline()
    fun timeline(events: List<PartyEvent>): List<PartyEvent>   // sort by (seq, actorId)
    fun positionAt(party: Party, nowMs: Long): Long            // PLAYING advances, clamps to MAX_POSITION_MS
    fun driftMs(party: Party, nowMs: Long, peerPositionMs: Long): Long
    fun inSync(party: Party, nowMs: Long, peerPositionMs: Long): Boolean
    fun stateLabel(state: PartyState): String
}
```

State machine: `IDLE --CREATE--> IDLE`, `IDLE/PAUSED --PLAY--> PLAYING`,
`PLAYING --PAUSE--> PAUSED`, `PLAYING/PAUSED --END--> ENDED`, `ENDED` absorbs everything except a
new `CREATE`. `SEEK` updates `positionMs` and `updatedAt` without changing state; `REACTION` and
`JOIN`/`LEAVE` never change state. Duplicate `(seq, actorId)` events are ignored by `timeline`
(the same rule `SyncMerge` uses for `(id, deviceId)` replay). Phase 1 has no network: the event
log is local, and its shape is already `SyncEvent`-compatible so the pairing adapter can later push
`entity = "watch_event"` without a migration.

### 3.4 `domain/Pomodoro.kt`

```kotlin
enum class FocusPhase { WORK, SHORT_BREAK, LONG_BREAK }

data class FocusConfig(
    val workMs: Long = 25L * 60_000L, val shortBreakMs: Long = 5L * 60_000L,
    val longBreakMs: Long = 15L * 60_000L, val roundsBeforeLong: Int = 4,
    val goalRoundsPerDay: Int = 4,
)

data class FocusSession(
    val id: String, val phase: FocusPhase, val startedAtMs: Long, val endedAtMs: Long? = null,
    val plannedMs: Long, val actualMs: Long = 0L, val roundIndex: Int = 0,
    val completed: Boolean = false, val note: String = "", val createdAt: Long = 0L,
)

data class FocusDay(val date: LocalDate, val workRounds: Int, val focusMs: Long, val goalRounds: Int) {
    val done: Boolean get() = goalRounds > 0 && workRounds >= goalRounds
}

object Pomodoro {
    const val MIN_PHASE_MS = 60_000L
    const val MAX_PHASE_MS = 90L * 60_000L
    const val MAX_ROUNDS_BEFORE_LONG = 8

    fun normalizeConfig(config: FocusConfig): FocusConfig
    fun plannedMs(phase: FocusPhase, config: FocusConfig): Long
    fun phaseAfter(phase: FocusPhase, completedWorkRounds: Int, config: FocusConfig): FocusPhase
    fun elapsedMs(startedAtMs: Long, nowMs: Long): Long        // clamped at 0, no epoch
    fun remainingMs(startedAtMs: Long, nowMs: Long, plannedMs: Long): Long
    fun isComplete(startedAtMs: Long, nowMs: Long, plannedMs: Long): Boolean
    fun dayOf(epochMs: Long, zone: ZoneId): LocalDate
    fun summarise(sessions: List<FocusSession>, day: LocalDate, config: FocusConfig, zone: ZoneId): FocusDay
    fun streak(days: Set<LocalDate>, today: LocalDate, goalRounds: Int = 1): Int
    fun nextPhase(completed: FocusSession, config: FocusConfig): Pair<FocusPhase, Int>
}
```

Rules: a break never counts toward a streak; `phaseAfter` puts a long break after every
`roundsBeforeLong` completed work rounds; `streak` walks backwards from `today` and stops at the
first day without a completed work round (a missing day is never bridged); `normalizeConfig`
clamps each phase into `MIN_PHASE_MS..MAX_PHASE_MS` so a corrupt row cannot produce a zero-length
timer.

### 3.5 `domain/PetState.kt`

```kotlin
enum class PetStage { EGG, BABY, CHILD, TEEN, ADULT }
enum class PetEventKind { FEED, PLAY, RITUAL, CLEAN, NAP, CHECK_IN }

data class Pet(
    val id: String, val name: String, val species: String,
    val hunger: Int = 60, val mood: Int = 70, val energy: Int = 70,
    val stage: PetStage = PetStage.EGG, val xp: Int = 0, val roomTheme: String = "cozy",
    val lastTickAtMs: Long = 0L, val updatedAt: Long = 0L,
)

data class PetEvent(
    val id: String, val atMs: Long, val kind: PetEventKind, val actorId: String,
    val note: String = "", val hungerDelta: Int = 0, val moodDelta: Int = 0,
    val energyDelta: Int = 0, val xpDelta: Int = 0,
)

object PetState {
    const val MIN_STAT = 0
    const val MAX_STAT = 100
    const val HUNGER_DECAY_PER_HOUR = 4
    const val MOOD_DECAY_PER_HOUR = 2
    const val ENERGY_DECAY_PER_HOUR = 1
    const val MAX_DECAY_HOURS = 24L * 7L                       // cap a long absence
    val STAGE_THRESHOLDS: List<Int> = listOf(0, 40, 120, 260, 480)

    fun initial(atMs: Long): Pet
    fun decayed(pet: Pet, nowMs: Long): Pet                    // idempotent for nowMs <= lastTickAtMs
    fun apply(pet: Pet, event: PetEvent): Pet                  // deltas + clamp 0..100, xp never negative
    fun tick(pet: Pet, nowMs: Long, checkInDays: Set<LocalDate>, zone: ZoneId): Pet
    fun stageFor(xp: Int): PetStage
    fun nextStageXp(stage: PetStage): Int?                     // null for ADULT
    fun moodLabel(mood: Int): String
    fun hungerLabel(hunger: Int): String
    fun needsCare(pet: Pet): Boolean                           // any stat below 25
    fun glyph(pet: Pet): String                                // emoji per stage, used by the room screen
}
```

Decay contract: the only inputs are `pet.lastTickAtMs`, `nowMs`, the check-in dates and the ritual
count — so the same row always renders identically on two reads at the same instant. A check-in
for yesterday that is missing costs one `MOOD_DECAY_PER_HOUR * 6` mood (a "sulked" day), and a
completed ritual on the same day adds the mood back; both are pure functions of the date set, never
of the wall clock. `decayed` returns the pet unchanged when `nowMs <= lastTickAtMs` (clock
rollback must never feed the pet).

### 3.6 `domain/Journeys.kt`

```kotlin
enum class JourneyState { ACTIVE, COOLING, DONE, ABANDONED }
enum class StepAudience { TOGETHER, EACH }

data class JourneyStep(val index: Int, val title: String, val prompt: String, val audience: StepAudience)
data class JourneyTemplate(
    val id: String, val title: String, val summary: String,
    val steps: List<JourneyStep>, val estimatedMinutes: Int,
)
data class Journey(
    val id: String, val templateId: String, val state: JourneyState = JourneyState.ACTIVE,
    val stepIndex: Int = 0, val coolDownUntilMs: Long? = null,
    val startedAtMs: Long = 0L, val completedAtMs: Long? = null, val initiatorId: String = "",
)
data class JourneyAnswer(
    val journeyId: String, val stepIndex: Int,
    val answerSelf: String = "", val answerPartner: String = "",
)

object Journeys {
    const val COOL_DOWN_MS = 20L * 60_000L
    const val ANSWER_MAX = 600

    val templates: List<JourneyTemplate>                       // 4 fixed templates, append-only list
    fun template(id: String): JourneyTemplate?
    fun steps(templateId: String): List<JourneyStep>
    fun start(templateId: String, atMs: Long, initiatorId: String): Journey?
    fun canAdvance(journey: Journey, nowMs: Long): Boolean
    fun coolDownRemainingMs(journey: Journey, nowMs: Long): Long
    fun advance(journey: Journey, nowMs: Long, answeredSteps: Int): Journey
    fun abandon(journey: Journey, nowMs: Long): Journey
    fun prompt(journey: Journey): JourneyStep?
    fun progressPercent(journey: Journey): Int
    fun drawAffirmation(texts: List<String>, seed: Long): String?
}
```

Step engine rules: `advance` is total — an unknown template, a missing answer, an expired/absent
cool-down or a finished journey returns the input unchanged (never throws, never skips a step).
Every `EACH` step requires both `answer_self` and `answer_partner` before advancing; `TOGETHER`
steps need only `answer_self`. Entering `COOLING` sets `coolDownUntilMs = nowMs + COOL_DOWN_MS` and
the engine refuses to advance before it (the enforcement lives here, not in the UI). The
affirmation jar draw is `texts.sorted().elementAt(((seed % size) + size) % size)`, so it is stable
for a given seed and testable without randomness — pass `clock.nowMs()` in production.

### 3.7 `domain/Albums.kt`

```kotlin
data class Album(
    val id: String, val title: String, val coverItemId: String? = null,
    val authorId: String = "", val createdAt: Long = 0L, val updatedAt: Long = 0L,
)
data class AlbumItem(
    val id: String, val albumId: String, val filePath: String, val caption: String = "",
    val takenAtMs: Long? = null, val takenDay: LocalDate? = null,
    val width: Int = 0, val height: Int = 0, val createdAt: Long = 0L,
)

object Albums {
    const val MAX_ITEMS_PER_ALBUM = 500
    const val CAPTION_MAX = 200
    const val ON_THIS_DAY_YEARS_BACK = 10
    const val ON_THIS_DAY_WINDOW_DAYS = 1

    fun normalizeTitle(raw: String): String?
    fun normalizeCaption(raw: String): String?
    fun itemDay(takenAtMs: Long, zone: ZoneId): LocalDate
    fun window(today: LocalDate, windowDays: Int = ON_THIS_DAY_WINDOW_DAYS): List<LocalDate>
    fun isOnThisDay(itemDay: LocalDate?, today: LocalDate, windowDays: Int = ON_THIS_DAY_WINDOW_DAYS): Boolean
    fun onThisDay(items: List<AlbumItem>, today: LocalDate, zone: ZoneId, yearsBack: Int = ON_THIS_DAY_YEARS_BACK): List<AlbumItem>
    fun bucketByMonth(items: List<AlbumItem>, zone: ZoneId): Map<YearMonth, List<AlbumItem>>
    fun coverFor(album: Album, items: List<AlbumItem>): AlbumItem?
    fun sortNewest(items: List<AlbumItem>): List<AlbumItem>
    fun atCapacity(count: Int): Boolean
}
```

**On-This-Day window (normative).** An item qualifies when its local `takenDay` has the same
month/day as one of `today ± windowDays` and its year is strictly earlier than `today`'s year and
at most `yearsBack` years back. The ± window exists for leap days: a 29 February item matches
28 February and 1 March in non-leap years. Items dated in the future or today never qualify.
The DAO narrows the scan with the queryable `taken_day` column (one `BETWEEN` per candidate year),
the engine does the month/day matching.

### 3.8 `domain/CapsuleLock.kt`

```kotlin
enum class CapsuleState { SEALED, DUE, OPENED }
enum class CapsuleMediaKind { NONE, PHOTO, VOICE, VIDEO }

data class Capsule(
    val id: String, val title: String, val letter: String = "",
    val unlockDate: LocalDate, val unlockAtMs: Long,
    val unlockZone: String = ZoneId.systemDefault().id,
    val mediaPath: String? = null, val mediaKind: CapsuleMediaKind = CapsuleMediaKind.NONE,
    val authorId: String = "", val createdAt: Long = 0L, val openedAtMs: Long? = null,
)

object CapsuleLock {
    const val MIN_LOCK_DAYS = 1L
    const val MAX_LOCK_DAYS = 3_650L
    const val TITLE_MAX = 80
    const val LETTER_MAX = 4_000

    fun unlockInstantMs(unlockDate: LocalDate, zone: ZoneId): Long
    fun state(capsule: Capsule, today: LocalDate, nowMs: Long, zone: ZoneId): CapsuleState
    fun canOpen(capsule: Capsule, today: LocalDate, nowMs: Long, zone: ZoneId): Boolean
    fun daysRemaining(capsule: Capsule, today: LocalDate): Long
    fun validateUnlockDate(createdOn: LocalDate, unlockDate: LocalDate): LocalDate?
    fun normalize(capsule: Capsule, zone: ZoneId): Capsule     // recomputes unlockAtMs from unlockDate
    fun sealedPreview(capsule: Capsule): Pair<String, LocalDate>   // title + date only, letter never read
}
```

**Locked-until enforcement (normative, no bypass).**

1. `canOpen` is the only gate. `Repositories.openCapsule` calls it *before* it selects the
   `letter` column, and the sealed list read uses a projection that does not select `letter` at
   all — there is no code path that returns a letter for a sealed capsule. The DAO never exposes a
   raw-letter read.
2. `canOpen` requires **all** of: `capsule.openedAtMs == null` (or the row is already OPENED),
   `today >= capsule.unlockDate`, `nowMs >= unlockInstantMs(unlockDate, zone)` and
   `nowMs >= capsule.createdAt`. A device clock moved backwards fails the third/fourth condition,
   so a rollback cannot unlock anything early.
3. `opened_at` is write-once: once set, `state` is `OPENED` permanently and the capsule cannot be
   re-sealed (a "re-lock" action would be a data loss vector).
4. The user is told plainly, in the compose screen and in the export, that this is a **promise,
   not DRM**: a person with root or a DB browser can read the row. The guarantee is that the app
   offers no bypass.

**DST / timezone rules (normative).**

1. `unlock_date` (a local ISO date) is the **authority**; `unlock_at_ms` is a cache recomputed by
   `normalize` on every write and every read. An hour lost or gained to DST can therefore delay an
   unlock by at most an offset, never advance it.
2. `unlockInstantMs` uses `unlockDate.atStartOfDay(zone)`. On a spring-forward day where midnight
   does not exist, `ZonedDateTime` resolves to the first valid instant of that day; on a
   fall-back day it resolves to the earlier of the two instants. Neither can move the *date*.
3. The check is date-first and instant-second (`today >= unlockDate` **and** `nowMs >=
   unlockAtMs`), so a destination timezone can make an unlock *late* but never *early*. Late is
   the accepted trade-off.
4. `unlock_zone` records the zone the capsule was sealed in; it is display/export metadata only
   and never participates in `canOpen`.
5. `DAYLIGHT` transitions in the destination between seal and open cannot skip a day:
   `LocalDate` arithmetic is used for `daysRemaining`, never `(unlockAtMs - nowMs) / 86_400_000`.

### 3.9 `domain/SongOfDay.kt`

```kotlin
data class Song(
    val id: String, val date: LocalDate, val title: String, val artist: String = "",
    val note: String = "", val mediaRef: String = "", val authorId: String = "",
    val createdAt: Long = 0L,
)

object SongOfDay {
    const val TITLE_MAX = 60
    const val ARTIST_MAX = 60
    const val NOTE_MAX = 200

    fun normalize(song: Song): Song
    fun validateTitle(raw: String): String?
    fun byDate(songs: List<Song>, date: LocalDate): Song?
    fun indexByDate(songs: List<Song>): Map<LocalDate, Song>
    fun streak(songs: List<Song>, today: LocalDate): Int
    fun subtitle(song: Song): String                           // "Artist — Title", singular-safe
}
```

One song per calendar day is enforced by the `date UNIQUE` constraint; `setSongOfDay` for an
already-set day is an update (`CONFLICT_REPLACE`), not a second row. `streak` counts consecutive
days ending today (or yesterday, so a streak is not lost before the user has had a chance to pick
today's song) — the "grace day" rule must be stated in the engine KDoc and pinned by a test.

### 3.10 `domain/Postcard.kt`

```kotlin
enum class PostcardKind { VOICE, VIDEO }

data class Postcard(
    val id: String, val kind: PostcardKind, val durationMs: Long,
    val waveform: List<Int> = emptyList(), val mediaPath: String, val thumbPath: String? = null,
    val caption: String = "", val authorId: String = "", val createdAt: Long = 0L,
    val openedAtMs: Long? = null,
)

object Postcard {
    const val MAX_DURATION_MS = 30_000L
    const val MIN_DURATION_MS = 1_000L
    const val WAVEFORM_BUCKETS = 32
    const val WAVEFORM_LEVELS = 16
    const val CAPTION_MAX = 200
    const val MAX_BYTES = 8L * 1024L * 1024L
    const val RETENTION_DAYS = 365

    fun clampDuration(requestedMs: Long): Long
    fun isWithinCap(durationMs: Long): Boolean
    fun validate(kind: PostcardKind, durationMs: Long, sizeBytes: Long, mediaPath: String): String?
    fun waveformFrom(amplitudes: List<Int>, buckets: Int = WAVEFORM_BUCKETS): List<Int>
    fun encodeWaveform(buckets: List<Int>): String              // "v1:4,f,9,..." one hex char per bucket
    fun decodeWaveform(raw: String): List<Int>                 // tolerant: bad input -> emptyList()
    fun durationLabel(durationMs: Long): String                // "0:07", "0:30"
    fun remainingMs(startedAtMs: Long, nowMs: Long, durationMs: Long): Long
    fun isExpired(createdAtMs: Long, nowMs: Long): Boolean
}
```

**30 s cap (normative).** Capture is *attachment-first*: the phase-1 picker copies a file the user
already owns (SAF `ACTION_OPEN_DOCUMENT`) into `filesDir/postcards`, so `durationMs` cannot come
from a live recorder. The cap is therefore enforced twice: `validate` rejects a duration above
`MAX_DURATION_MS` or below `MIN_DURATION_MS`, and `clampDuration` is applied on the write path so a
corrupt metadata value can never render a 4-minute "postcard". The `RECORD_AUDIO` and `CAMERA`
permissions are **not** requested in Phase 1 — they are forbidden by `ManifestContractTest`'s
token list and the nine-permission pin; in-app capture would be a separate, deliberate change.

### 3.11 `domain/LockScreen.kt`

```kotlin
enum class LockCardKind { PINNED, SONG, WATCH_PARTY, PET, CAPSULE, ALBUM, JOURNEY }
enum class LockVisibility { HIDDEN, TITLES_ONLY, FULL }

data class LockCard(
    val kind: LockCardKind, val label: String, val body: String,
    val hasSensitiveText: Boolean = true,
)
data class LockPrefs(val mask: Int = DEFAULT_MASK, val updatedAtMs: Long = 0L)

object LockScreen {
    const val KIND_COUNT = 7
    const val DEFAULT_MASK: Int = 0    // every kind HIDDEN until the user opts in

    fun visibilityOf(kind: LockCardKind, prefs: LockPrefs): LockVisibility
    fun withVisibility(prefs: LockPrefs, kind: LockCardKind, visibility: LockVisibility): LockPrefs
    fun project(cards: List<LockCard>, prefs: LockPrefs): List<LockCard>
    fun placeholder(kind: LockCardKind): String                 // fixed copy, never data
    fun sanitize(text: String): String                          // single line, <= 90 chars
    fun isSafe(card: LockCard): Boolean                         // false when body still carries data
}
```

**Redaction rule (normative).** The lock surface (an ongoing notification's *public* version, and
optionally a future glance widget) may render only: the fixed `label` from code, a count
("2 unread"), and a date. It may **never** render a value that came out of
`FieldCipher.decrypt`: no message text, no capsule letter, no gift title, no postcard caption, no
journal/pin prose. So the projectors in `Repositories.lockCards()` build cards from enum state and
counts (`WatchParty.stateLabel`, `PetState.moodLabel`, `SongOfDay.subtitle` **title/artist are
user data and are therefore hidden by default**), and the notification builder in
`features/notify/LockScreenNotifications.kt` (android layer, allowed to import `android.*`) calls
`LockScreen.project(...)` and then `setPublicVersion(...)` with the redacted build. `DEFAULT_MASK`
hides everything; the user opts a kind in, and `Masked`/`FULL` choices are stored in
`lock_screen_meta.mask` (a plain `Int`, one bit per kind) so the preference rides the existing
export/wipe registry instead of adding a new preferences key.

> Platform note, stated honestly: API 29–34 has no keyguard-widget API (removed in API 21). The
> deliverable is therefore a **redacted lock-screen *surface*** — the public notification version
> — plus the `LockScreen` engine that any future glance widget must reuse. A third widget provider
> is explicitly out of Phase 1 (it would add one exported receiver, one `res/xml` widget-info
> file, one layout and a new request-code offset — see §4.4).

---

## 4. Export / Delete-All hooks

### 4.1 `Repositories.exportData()` — 13 new top-level keys

| Key | Source | Shape |
|---|---|---|
| `recipes` | `recipes(1_000)` | array of `{id,title,note,servings,ingredients[],steps[],authorId,createdAt}` |
| `mealPlan` | `mealPlans.all()` | array of `{weekStart,dayIndex,meal,recipeId,label,createdAt}` |
| `gifts` | `giftVault(2_000)` | array of every gift **including `PRIVATE` ones** (this is the user's own export) plus `visibility` |
| `watchParty` | parties + events | `{parties:[{…,events:[…]}]}` — nested like `trips[].places` |
| `focus` | sessions + meta | `{config:{…},sessions:[…]}` |
| `pet` | state + events | `{state:{…},events:[…]}` |
| `journeys` | journeys + steps | `[{…,steps:[{stepIndex,answerSelf,answerPartner,completedAt}]}]` |
| `affirmations` | all | array of `{id,text,authorId,createdAt}` |
| `albums` | albums + items | `[{…,items:[{id,path,caption,takenAt,takenDay,width,height}]}]` |
| `capsules` | all | array of `{id,title,letter,unlockDate,unlockAtMs,unlockZone,mediaPath,mediaKind,createdAt,openedAt}` — **letters included**, because the export is user-initiated and goes to the user |
| `songs` | all | array of `{id,date,title,artist,note,mediaRef,authorId,createdAt}` |
| `postcards` | all | array of `{id,kind,durationMs,waveform,mediaPath,thumbPath,caption,createdAt,openedAt}` |
| `lockScreen` | `lockPrefs()` | `{mask,updatedAt}` |

Rules: `format` stays `pairspace.export.v1` (additive keys only), `unencrypted: true` stays, and
every new block is `runCatching`-guarded so one damaged row cannot abort the export (the `beta`
block's precedent). Export lists are capped (`recipes` 1_000, `gifts` 2_000, `watchParty`
parties 200/events 5_000, `focus` 5_000 sessions, `pet` events 500, `journeys` 200,
`albums` items 500/album, `capsules` 1_000, `songs` 2_000, `postcards` 2_000) so a pathological
database cannot produce an unopenable JSON file.

### 4.2 `App.wipeAllData()` — exact additions

Inserted into the existing guarded blocks; the wipe order and every existing pin stay untouched:

```kotlin
// inside the "app-private files" runCatching, after the existing lines:
File(filesDir, "albums").deleteRecursively()
File(filesDir, "capsules").deleteRecursively()
File(filesDir, "postcards").deleteRecursively()

// after CycleReminders.cancel(this):
runCatching { CapsuleReminders.cancel(this) }
    .onFailure { Logx.w("Wipe: could not cancel the capsule reminder", it) }
```

Everything else is already covered by the registry: the 18 tables are emptied by
`db.wipe()` → `TABLES.forEach`, the `lock_screen_meta` mask is a table (not a pref), the media
directories are deleted above, `NotificationManager.cancelAll()` (already first) drops every
lock-screen notification version, and `WidgetRefresh.requestAll(this)` (already last) refreshes
the home widgets. **No new preferences key and no new Keystore alias is introduced by Phase 1** —
that is deliberate, so `SettingsStore.clearAll()` and `TokenCipher.deleteKeys()` stay sufficient.

### 4.3 New alarm + receiver (the only manifest growth besides activities)

| Component | Class | Manifest |
|---|---|---|
| Capsule reminder alarm | `features/notify/CapsuleReminders.kt` (`sync(context)`, `cancel(context)`) | — |
| Capsule receiver | `features/notify/CapsuleUnlockReceiver.kt` | `exported="false"`, **no** intent filter (explicit broadcast, same shape as `CheckInReminderReceiver`) |

Policy mirrors `CycleReminderPolicy`: one daily alarm, at most one notification per local day
(deduped by a date column on `lock_screen_meta`? no — by the capsule's `opened_at` and the
notification id being fixed), and copy that never carries a capsule title. `BootReceiver` gains
`CapsuleReminders.sync(app)` next to the two existing `sync` calls, so
`TIME_SET`/`TIMEZONE_CHANGED`/`MY_PACKAGE_REPLACED` re-arm it — which is also what makes the DST
rules in §3.8 hold in practice.

### 4.4 Manifest additions — exact counts

* **Activities 33 → 45** (all `exported="false"`):
  `features.recipes.RecipesActivity`, `features.recipes.MealPlannerActivity`,
  `features.gifts.GiftVaultActivity`, `features.watchparty.WatchPartyActivity`,
  `features.coworking.CoWorkingActivity`, `features.pet.PetRoomActivity`,
  `features.repair.JourneysActivity`, `features.albums.AlbumsActivity`,
  `features.albums.AlbumActivity`, `features.capsules.CapsulesActivity`,
  `features.song.SongOfDayActivity`, `features.postcards.PostcardsActivity`.
* **Receivers 5 → 6**: add `features.notify.CapsuleUnlockReceiver` (internal).
* **Permissions: unchanged at 9.** No `CAMERA`, no `RECORD_AUDIO`, no new dangerous permission.
  Media is picked through SAF and copied into app storage; nothing is captured in-app.
* **Widgets: still 2 providers.** The lock-screen surface is a notification. If a third
  ("glance") widget is ever added it must use `requestCode = appWidgetId * 16 + 16 + slot`
  (offset 16, disjoint from 0 and 8), a new `res/xml/*_widget_info.xml`, one layout, and a
  `WidgetRouteContractTest`/`ManifestContractTest` update — out of Phase 1 scope.

### 4.5 Contract-test pins that will change

| Test | Pin today | Phase-1 change |
|---|---|---|
| `ExportDeleteContractTest.database version is five` | `VERSION = 5`, message names v3/v4/v5 | rename to `… is six`, assert `6`, message names v6 |
| `ExportDeleteContractTest.table list is pinned exactly` | 16 tables via `tableExportKeys.keys` | 34 tables; extend `tableExportKeys` with the 18 new rows (`"watch_parties" to "watchParty"`, `"watch_events" to "watchParty[].events"`, `"journey_steps" to "journeys[].steps"`, `"album_items" to "albums[].items"`, `"focus_sessions" to "focus.sessions"`, `"focus_meta" to "focus.meta"`, `"pet_state" to "pet.state"`, `"pet_events" to "pet.events"`, …); add nested-key assertion branches next to the existing `trips[].places` one |
| `ExportDeleteContractTest.all six v3 tables are in the wipe list` | `v3Tables` list of 6 | keep as-is and add a sibling `phase1Tables` list of 18 with the same assertion |
| `ExportDeleteContractTest.export top level keys are pinned exactly` | 20 keys, `assert 20` | 33 keys, `assert 33`, with the 13 names from §4.1 |
| `ExportDeleteContractTest.wipe deletes every media and cache directory` | pins `store`/`tiles`/`cacheDir` strings | add the three `File(filesDir, "albums"|"capsules"|"postcards").deleteRecursively()` pins |
| `ExportDeleteContractTest.wipe cancels alarms and refreshes both widgets` | pins check-in + widget refresh | add `CapsuleReminders.cancel(this)` and keep the `refresh > cycleCancel > …` ordering assertion, extended to capsules |
| `ExportDeleteGapTest.tables list is pinned at sixteen` | `assert 16` | `assert 34`, keep the cycle-table assertion |
| `ExportDeleteGapTest.the boot receiver re-arms both daily reminders` | pins `CheckInReminders.sync` + `CycleReminders.sync` | add `CapsuleReminders.sync(app)` |
| `ManifestContractTest.only the launcher activity is exported` | 33 activities | 45 activities (list in §4.4) |
| `ManifestContractTest.app widget receivers are declared once each…` | 5 receivers | 6 receivers (`CapsuleUnlockReceiver` `exported="false"`, zero intent filters) |
| `ManifestContractTest.manifest declares exactly the nine intended permissions` | 9 | **unchanged** — asserted explicitly, so a future `RECORD_AUDIO`/`CAMERA` addition fails loudly |
| `WidgetRouteContractTest` | coupling request-code offsets 0–7 / 8–15 | unchanged (no new widget slot in Phase 1) |
| new `Phase1SchemaContractTest` | — | pins `VERSION = 6`, the 18 `CREATE TABLE IF NOT EXISTS` statements, the 18 `TABLES` entries, `createV6Schema` reachable from `createSchema`/`onUpgrade`/`onDowngrade`, and the absence of `ensureColumn` calls in v6 |

Never weaken a pin to a range: the whole value of these tests is that they are exact sets.

---

## 5. Test plan (JVM only, no Android runtime)

New test classes in `src/app/src/test/java/com/pairspace/app/`, one per engine (eleven) plus one
static schema contract. Estimated **+110 tests**, suite 38 → 50 classes; the exact count is pinned
when the code lands (today: 543 tests / 38 classes).

| Class | Engine under test | Edge cases that must be pinned |
|---|---|---|
| `MealPlanTest` | `MealPlan` | Monday-based `weekStart` for a Sunday/Monday input; 21 slots with no duplicates; `diff` ignores case/whitespace/trailing punctuation and a leading quantity; duplicate ingredients collapse; empty plan → empty diff; plan with a missing/deleted `recipeId` → that slot contributes nothing and does not throw; grocery list superset → `missing.isEmpty()` and `covered` preserved in recipe order; unknown meal enum name from storage → slot ignored |
| `GiftVaultTest` | `GiftVault` | `PRIVATE` gift is absent from `partnerFacing` **and** from `syncable`; `SHARED` present in both; a mixed list keeps order; `visibility` default is SHARED; title > 80 rejected, blank rejected; `normalize` trims and caps but never drops the id/visibility; `upcoming` includes today, excludes a past date, orders by date, ignores null dates; `stateLabel` covers every `GiftState` |
| `WatchPartyTest` | `WatchParty` | full happy-path replay CREATE→PLAY→PAUSE→PLAY→END; PAUSE from IDLE is a no-op; a duplicate `(seq, actorId)` is ignored by `timeline`; out-of-order arrival sorts by `(seq, actorId)`; `positionAt` on PAUSED does not advance; on PLAYING advances by elapsed ms and clamps at `MAX_POSITION_MS`; `driftMs` at exactly the tolerance is in sync, one ms over is not; negative/backwards `nowMs` never yields a negative position; `replay(emptyList())` equals `initial` |
| `PomodoroTest` | `Pomodoro` | 25/5/15 default config; long break after exactly `roundsBeforeLong` work rounds and not before; `phaseAfter(WORK, n)` cycles; `normalizeConfig` clamps 0 ms and 99 min into range; `remainingMs` floors at 0 and never returns epoch; `elapsedMs` at `nowMs < startedAtMs` is 0; `streak` stops at the first gap, ignores break-only days, and handles an empty set; `summarise` counts only completed WORK sessions in `workRounds`/`focusMs`; a session crossing midnight lands on its start day |
| `PetStateTest` | `PetState` | decay from a 1 h gap equals `HUNGER_DECAY_PER_HOUR`; decay is capped at `MAX_DECAY_HOURS` (a 30-day absence is not instant death); `decayed` is a no-op when `nowMs <= lastTickAtMs` (clock rollback); stats clamp to 0..100 under a huge negative delta; xp never negative; stage thresholds are inclusive at each boundary and ADULT has no next stage; a missing check-in day costs mood, a ritual restores it; two calls at the same instant are identical (determinism); `needsCare` at exactly 25 is false, 24 true |
| `JourneysTest` | `Journeys` | every template's steps are contiguous from 0 and `templates` is append-only; `advance` during cool-down is a no-op; cool-down remaining is exact at the boundary; `EACH` step requires both answers, `TOGETHER` needs one; `advance` never skips (stepIndex increases by exactly 1); finishing the last step sets DONE and `completedAtMs`; `abandon` leaves answers intact; unknown template id → `start` returns null; `progressPercent` is 0 at start and 100 at DONE; `drawAffirmation` is stable for a seed, wraps a negative seed, and returns null for an empty jar |
| `AlbumsTest` | `Albums` | on-this-day includes last year's same day and excludes today; ±1 day window; a 29 Feb item matches 28 Feb and 1 Mar in a non-leap year; items older than `yearsBack` are excluded; a null `takenDay` never qualifies; `bucketByMonth` groups across a year boundary; `coverFor` returns the first item when `coverItemId` is missing/stale; `atCapacity` at exactly `MAX_ITEMS_PER_ALBUM`; `normalizeCaption` caps and trims |
| `CapsuleLockTest` | `CapsuleLock` | sealed a year out → SEALED, `canOpen` false; unlock date is today but `nowMs` 1 ms before midnight → false; one ms after → true; `openedAt` set → OPENED forever; `nowMs < createdAt` (clock rollback) → false; `validateUnlockDate` rejects today, yesterday and > `MAX_LOCK_DAYS`; `daysRemaining` counts calendar days (not `ms/86_400_000`) across a DST change; a capsule sealed in `Asia/Singapore` and read in `America/New_York` on the unlock date is **late, never early**; `normalize` recomputes `unlockAtMs` and does not change `unlockDate`; `sealedPreview` returns a title but never a letter (call the full `capsule` read and assert the sealed projection path has no letter) |
| `SongOfDayTest` | `SongOfDay` | one song per date (`indexByDate` last-wins); `streak` = 1 for today only; yesterday-only streak survives the grace day; a 2-day gap breaks it; a future-dated song never counts; blank title rejected; `subtitle` handles an empty artist; `normalize` caps lengths |
| `PostcardTest` | `Postcard` | `clampDuration(0)` → `MIN_DURATION_MS`; `clampDuration(45 s)` → 30 000; `isWithinCap` at exactly 30 000 true, 30 001 false; `validate` rejects a 0-byte file, an oversized file and a blank path; `waveformFrom` on 0/1/1000 samples yields exactly `WAVEFORM_BUCKETS` values in `0..WAVEFORM_LEVELS-1`; `encode`/`decode` round-trip and `decode("")`/`decode("junk")` return empty; `durationLabel(7_000)` = `"0:07"`; `remainingMs` floors at 0; `isExpired` at the retention boundary |
| `LockScreenTest` | `LockScreen` | `DEFAULT_MASK` hides every kind; opting one kind in leaves the others hidden; `project` replaces the body with `placeholder` for HIDDEN and never emits a body for TITLES_ONLY either; `isSafe` is false for any card whose body still carries data; `sanitize` strips newlines and caps 90 chars; every kind has a non-empty label/placeholder (exhaustive over `LockCardKind.entries`); a prefs mask with unknown high bits does not throw |
| `Phase1SchemaContractTest` (static) | `data/Db.kt` | `VERSION = 6`; 18 new `CREATE TABLE IF NOT EXISTS` names present; 18 names in `TABLES`; `TABLES` has no duplicates and equals the 34-name pinned set; `createV6Schema` called by `createSchema`, `onUpgrade` and `onDowngrade`; v6 block contains no `DROP`/`RENAME`/`DELETE`; the 3 new media directories appear in `App.wipeAllData()` |

Two more static pins, deliberately added to existing files rather than new ones:
`ExportDeleteContractTest` (§4.5 rows) and `ManifestContractTest` (§4.4 counts).

Rules that keep the suite honest:

* Every new engine gets its test **before** the screen that calls it (the `AGENTS.md` playbook:
  "new pure rule → `domain/`, tested first").
* No test reads the DB: the engines are pure, and the DAOs are covered by the static contract
  tests plus the `Repositories` call sites.
* No test asserts on wall-clock time: every engine takes `nowMs`/`LocalDate`/`ZoneId` as a
  parameter, and `Clock` stays the only source of "now" in the repository layer.

---

## 6. Build order and dependencies

Six waves; each wave ends green (`clean assembleDebug testDebugUnitTest assembleRelease
lintDebug` via `src/build.ps1`) before the next starts, so the contract pins never spend a commit
in a half-updated state.

### Wave 0 — schema, registry, contract (must be alone)

`Db.kt` (VERSION 6, `createV6Schema`, 18 tables, `TABLES`), the twelve DAOs, `features/media/
MediaFiles.kt`, `SettingsStore` untouched, `exportData()` key stubs (each `runCatching`-guarded,
serving empty arrays until the repositories land), `App.wipeAllData()` media dirs +
`CapsuleReminders.cancel`, `features/notify/CapsuleReminders.kt` + `CapsuleUnlockReceiver.kt` +
`BootReceiver` re-arm, manifest receiver entry, and **all** contract-test updates from §4.5.
Gate: full suite green with 34 tables and 33 export keys.

### Wave 1 — pure engines (parallel, no UI)

`domain/MealPlan.kt`, `CapsuleLock.kt`, `Pomodoro.kt`, `PetState.kt`, `Postcard.kt`,
`LockScreen.kt`, `Albums.kt`, plus their test classes. No Android import, no repository change.
Gate: the 8 new engine test classes green.

### Wave 2 — repositories + first screens (data-light features)

`Repositories` writer set for F1/F2/F4/F9, then `RecipesActivity`, `MealPlannerActivity`,
`GiftVaultActivity`, `CoWorkingActivity`, `SongOfDayActivity`. The grocery bridge
(`addMissingToGrocery`) ships here: it reuses `ListsStore`/`ListsActivity` as-is.

### Wave 3 — media batch

`AlbumDao`/`CapsuleDao`/`PostcardDao` writers, `AudioWaveform.kt` (android decoder → amplitudes,
feeding `Postcard.waveformFrom`), then `AlbumsActivity`, `AlbumActivity`, `CapsulesActivity`,
`PostcardsActivity`. Depends on `MediaFiles` (wave 0) and on `LocalStorageProvider` (already
exists) for downscaling before the copy.

### Wave 4 — stateful companion batch

`WatchPartyDao`/`PetDao`/`JourneyDao` writers, then `WatchPartyActivity`, `PetRoomActivity`,
`JourneysActivity`. Pet reads `checkins` through the existing `CheckInDao` (no new plumbing);
journeys read/write `affirmations` in the same track.

### Wave 5 — surfaces and lifecycle audit

`LockScreenDao` + `Repositories.lockCards()`, `features/notify/LockScreenNotifications.kt`
(public notification version), `WidgetRefresh` hook on the couple widget's redacted slot
(optional), then re-run the privacy audit: export every key, wipe everything, confirm 34 tables,
3 media dirs, 6 receivers and the single prefs file are all covered.

### Wave 6 — pairing hand-off (Phase 2/3 of `docs/LAN_PAIRING.md`)

`pairing/SyncAdapters.kt`: `entity` names `gift`, `watch_event`, `song`, `journey_step`,
`album_item`, `capsule_meta`. `GiftVault.syncable` is the gift gate; capsules sync only metadata
(`title`, `unlock_date`, `opened_at`) — never the letter or the media — until both devices can
enforce the same date lock.

### Hard dependencies (a feature that must land first)

| Feature | Depends on | Why |
|---|---|---|
| F1 grocery bridge | `features/lists/ListsStore` + the `pairspace_beta` `lists` module | One grocery list, already exported/wiped; the bridge must not create a second store |
| F1 meal planner | `MealPlan` engine + `recipes` table | Diff runs off decrypted ingredient lists, not SQL |
| F7 albums | `MediaFiles` (wave 0) + `LocalStorageProvider.saveImage` downscale | Reuse the cropper's bounded JPEG path instead of a second decoder |
| S1 postcards | `MediaFiles.POSTCARD` + `Postcard` engine | Shared copy/delete path keeps the wipe pin in one place |
| F8 capsules | `CapsuleLock` + `CapsuleReminders` + `BootReceiver` re-arm + wipe dir | The lock is worthless if the alarm or the wipe path is missing |
| F5 pet | `checkins` table (exists) | Decay/tick is a pure function of the check-in date set |
| F6 journeys | `affirmations` table | The jar draw is part of the same track |
| F3 watch party | `WatchParty` engine; `docs/LAN_PAIRING.md` phase 2 for real sync | Phase 1 is a local state machine + log; the log shape is already `SyncEvent`-compatible |
| S2 lock screen | F3, F5, F9 read models + `pinned_status` | It only projects labels/counts from those tracks |
| F2 gift vault privacy | `pairing/SyncAdapters.kt` (wave 6) | `syncable()` is the only gate; until the adapter exists, nothing syncs at all |

### Risks and open questions to close before coding

1. **Eighteen tables in one version bump.** The DDL is idempotent and statically pinned, but it is
   still the largest single migration so far. Mitigation: wave 0 lands it alone, and the static
   test proves idempotence by construction (`IF NOT EXISTS` everywhere).
2. **`Repositories.kt` size.** It is 1 000 lines today; Phase 1 adds roughly 350. Keep it one
   class (the contract tests read that file by path) and group the new methods under a banner.
3. **Export size.** Capsule letters (4 000 chars each), album/ postcard paths and watch events can
   grow the JSON. The caps in §4.1 are the guard; if they are ever hit, the screen must say so.
4. **Capsule promise vs DRM.** Wording must stay honest in the compose screen, the About screen
   and the export warning: the date lock is enforced by the app, not by cryptography.
5. **Lock-screen surface naming.** "Lock-screen widgets" is the roadmap label, but API 29–34 has
   no keyguard widget. If the product wants a home-screen glance widget instead, that is a
   separate change with its own receiver/widget-info/request-code work (§4.4).
6. **Postcard capture.** Phase 1 is attachment-only. A real recorder would need `RECORD_AUDIO`
   (and video adds `CAMERA`), both of which the manifest contract currently forbids — that is a
   product decision, not an implementation detail.
7. **`songs.date UNIQUE` and multi-device.** One row per local date per device; once sync lands,
   the pairing layer needs an `(date, deviceId)` view or an LWW rule stated in the engine before
   the unique index becomes a conflict bottleneck.
