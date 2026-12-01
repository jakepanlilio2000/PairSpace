// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.pairspace.app.core.FieldCipher
import com.pairspace.app.core.Logx
import com.pairspace.app.domain.Album
import com.pairspace.app.domain.AlbumItem
import com.pairspace.app.domain.Affirmation
import com.pairspace.app.domain.Capsule
import com.pairspace.app.domain.CapsuleMediaKind
import com.pairspace.app.domain.CheckIn
import com.pairspace.app.domain.Couple
import com.pairspace.app.domain.FocusConfig
import com.pairspace.app.domain.FocusPhase
import com.pairspace.app.domain.FocusSession
import com.pairspace.app.domain.Gender
import com.pairspace.app.domain.Gift
import com.pairspace.app.domain.GiftState
import com.pairspace.app.domain.GiftVisibility
import com.pairspace.app.domain.InboxItem
import com.pairspace.app.domain.InboxKind
import com.pairspace.app.domain.Journey
import com.pairspace.app.domain.JourneyAnswer
import com.pairspace.app.domain.JourneyState
import com.pairspace.app.domain.LocationPoint
import com.pairspace.app.domain.LockPrefs
import com.pairspace.app.domain.MealSlot
import com.pairspace.app.domain.Memory
import com.pairspace.app.domain.Message
import com.pairspace.app.domain.MessageKind
import com.pairspace.app.domain.MessageState
import com.pairspace.app.domain.Countdown
import com.pairspace.app.domain.CycleDayEntry
import com.pairspace.app.domain.CycleMeta
import com.pairspace.app.domain.FlowIntensity
import com.pairspace.app.domain.Party
import com.pairspace.app.domain.PartyEvent
import com.pairspace.app.domain.PartyEventKind
import com.pairspace.app.domain.PartyState
import com.pairspace.app.domain.Partner
import com.pairspace.app.domain.Pet
import com.pairspace.app.domain.PetEvent
import com.pairspace.app.domain.PetEventKind
import com.pairspace.app.domain.PetStage
import com.pairspace.app.domain.PlaceAlert
import com.pairspace.app.domain.PlanSlot
import com.pairspace.app.domain.Postcard
import com.pairspace.app.domain.PostcardKind
import com.pairspace.app.domain.PostcardRules
import com.pairspace.app.domain.Recipe
import com.pairspace.app.domain.RelationshipType
import com.pairspace.app.domain.Song
import com.pairspace.app.domain.Story
import com.pairspace.app.domain.User
import org.json.JSONArray
import java.time.LocalDate

// ---------------------------------------------------------------- v3 row models
// These are persistence row shapes for the v3 tables. They live next to the DAOs that own
// them (the data layer is D's file set); UI code imports them from `com.pairspace.app.data`.

/** A trip shown on the Love Map. [title]/[note] are encrypted at rest. */
data class Trip(
    val id: String,
    val title: String,
    val note: String = "",
    val startedAt: Long,
    val endedAt: Long? = null,
    val coverUri: String? = null,
    val createdAt: Long = 0L,
    val places: List<TripPlace> = emptyList(),
)

/** One stop on a trip. [name] is encrypted at rest; coordinates stay plain for the map. */
data class TripPlace(
    val id: String,
    val tripId: String,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val createdAt: Long = 0L,
)

/** The single pinned status row (`pinned_status.id = 'current'`); [text] is encrypted. */
data class PinnedStatus(
    val text: String,
    val storyId: String? = null,
    val updatedAt: Long = 0L,
)

class AppDb(context: Context) : SQLiteOpenHelper(context, NAME, null, VERSION) {

    private val appContext: Context = context.applicationContext

    override fun onCreate(db: SQLiteDatabase) {
        createSchema(db)
    }

    /**
     * SEC-06: migrations are additive and idempotent. Every statement uses
     * `IF NOT EXISTS`, so an upgrade reconciles the schema without ever dropping user data.
     * New versions are added as `if (oldVersion < N) { ... }` blocks.
     *
     * v3 adds the feature set feature tables (trips, trip_places, pinned_status, countdowns,
     * cycle_days, cycle_meta) plus two guarded columns (`locations.activity`,
     * `memories.milestone`). Nothing is dropped or renamed, and running the v3 block twice is a
     * no-op, so an interrupted upgrade can be retried safely.
     *
     * v4 adds one guarded column: `cycle_meta.period_end` (the logged inclusive end of the last
     * period). It is additive only — no table is created, renamed or dropped — and re-running
     * the v4 block is a no-op (same `PRAGMA table_info` guard as v3).
     *
     * v5 adds one guarded column: `users.avatar_uri` (absolute path of the cropped profile
     * photo). Additive only; the same `PRAGMA table_info` guard makes the block idempotent.
     *
     * v6 ("phase 1 roadmap") is **table-only**: eighteen new tables and their indexes are created
     * by [createV6Schema] with `CREATE TABLE/INDEX IF NOT EXISTS`, so a fresh install, a v5
     * upgrade and a retried/interrupted upgrade all converge on the same schema without data
     * loss. No column is dropped, renamed or retyped; no `ensureColumn` call is needed.
     */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        Logx.w("Upgrading database ${NAME} from v$oldVersion to v$newVersion (non-destructive)")
        if (oldVersion < 2) createV2Schema(db)
        if (oldVersion < 3) createV3Schema(db)
        if (oldVersion < 4) createV4Schema(db)
        if (oldVersion < 5) createV5Schema(db)
        if (oldVersion < 6) createV6Schema(db)
    }

    /**
     * SEC-06: an older build opening a newer schema keeps the file (and its data) rather than
     * dropping tables half-way; unknown columns are ignored by the DAOs' explicit reads.
     */
    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        Logx.w("Downgraded database ${NAME} from v$oldVersion to v$newVersion; keeping existing data")
        // Future versions only add tables/columns, so re-asserting both levels is lossless.
        createV2Schema(db)
        createV3Schema(db)
        createV4Schema(db)
        createV5Schema(db)
        createV6Schema(db)
    }

    /** Creates every table/index that is missing. Safe to call on an existing database. */
    private fun createSchema(db: SQLiteDatabase) {
        createV2Schema(db)
        createV3Schema(db)
        createV4Schema(db)
        createV5Schema(db)
        createV6Schema(db)
    }

    /** v2 baseline tables. Idempotent; unchanged by v3. */
    private fun createV2Schema(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS users(
                id TEXT PRIMARY KEY, email TEXT UNIQUE NOT NULL, password TEXT NOT NULL,
                nickname TEXT NOT NULL, gender TEXT NOT NULL, birthday TEXT, bio TEXT,
                avatar_hue INTEGER NOT NULL, created_at INTEGER NOT NULL)"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS couples(
                id TEXT PRIMARY KEY, invite_code TEXT NOT NULL, self_id TEXT NOT NULL,
                partner_id TEXT, partner_nickname TEXT, partner_hue INTEGER,
                anniversary TEXT, relationship TEXT NOT NULL)"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS messages(
                id TEXT PRIMARY KEY, thread_id TEXT NOT NULL, sender_id TEXT NOT NULL,
                kind TEXT NOT NULL, text TEXT NOT NULL, created_at INTEGER NOT NULL,
                read_at INTEGER, state TEXT NOT NULL)"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_thread ON messages(thread_id, created_at)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS memories(
                id TEXT PRIMARY KEY, title TEXT NOT NULL, note TEXT NOT NULL, place TEXT NOT NULL,
                date TEXT NOT NULL, photos TEXT NOT NULL, author_id TEXT NOT NULL,
                created_at INTEGER NOT NULL)"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS stories(
                id TEXT PRIMARY KEY, text TEXT NOT NULL, bg_index INTEGER NOT NULL,
                photo_uri TEXT, author_id TEXT NOT NULL, created_at INTEGER NOT NULL,
                expires_at INTEGER NOT NULL, reaction TEXT)"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS places(
                id TEXT PRIMARY KEY, name TEXT NOT NULL, lat REAL NOT NULL, lon REAL NOT NULL,
                radius INTEGER NOT NULL, active INTEGER NOT NULL, created_at INTEGER NOT NULL)"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_places_created ON places(created_at)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS locations(
                id TEXT PRIMARY KEY, lat REAL NOT NULL, lon REAL NOT NULL, accuracy REAL NOT NULL,
                battery INTEGER, created_at INTEGER NOT NULL, shared INTEGER NOT NULL)"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_locations_created ON locations(created_at)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS checkins(
                date TEXT NOT NULL, user_id TEXT NOT NULL, value TEXT NOT NULL,
                created_at INTEGER NOT NULL, PRIMARY KEY(date, user_id))"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS inbox(
                id TEXT PRIMARY KEY, title TEXT NOT NULL, body TEXT NOT NULL,
                kind TEXT NOT NULL, created_at INTEGER NOT NULL, read INTEGER NOT NULL)"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_inbox_created ON inbox(created_at)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS outbox(
                id TEXT PRIMARY KEY, endpoint TEXT NOT NULL, payload TEXT NOT NULL,
                created_at INTEGER NOT NULL, attempts INTEGER NOT NULL, last_error TEXT)"""
        )
    }

    /**
     * v3 feature set tables plus the two guarded columns. User-authored text columns are encrypted
     * by the DAOs with [FieldCipher]; ids, dates, numbers, enums and file paths stay plain.
     */
    private fun createV3Schema(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS trips(
                id TEXT PRIMARY KEY, title TEXT NOT NULL, note TEXT NOT NULL DEFAULT '',
                started_at INTEGER NOT NULL, ended_at INTEGER, cover_uri TEXT,
                created_at INTEGER NOT NULL)"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS trip_places(
                id TEXT PRIMARY KEY, trip_id TEXT NOT NULL, name TEXT NOT NULL,
                latitude REAL NOT NULL, longitude REAL NOT NULL, created_at INTEGER NOT NULL)"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_trip_places_trip ON trip_places(trip_id, created_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_trips_started ON trips(started_at)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS pinned_status(
                id TEXT PRIMARY KEY, text TEXT NOT NULL, story_id TEXT,
                updated_at INTEGER NOT NULL)"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS countdowns(
                id TEXT PRIMARY KEY, label TEXT NOT NULL, target_date TEXT NOT NULL,
                created_at INTEGER NOT NULL)"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_countdowns_target ON countdowns(target_date)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS cycle_days(
                date TEXT PRIMARY KEY, flow TEXT NOT NULL DEFAULT 'NONE',
                symptoms TEXT NOT NULL DEFAULT '', notes TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL)"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS cycle_meta(
                id TEXT PRIMARY KEY, last_start TEXT, cycle_length INTEGER NOT NULL DEFAULT 28,
                period_length INTEGER NOT NULL DEFAULT 5, sharing_paused INTEGER NOT NULL DEFAULT 0)"""
        )
        // Guarded additive columns: an older v2 file gains them without losing data.
        ensureColumn(db, "locations", "activity", "TEXT")
        ensureColumn(db, "memories", "milestone", "TEXT")
    }

    /**
     * v4: the logged end of the most recent period (`cycle_meta.period_end`). Additive only and
     * idempotent — `ensureColumn` checks `PRAGMA table_info` first, so a fresh install, a v3
     * upgrade and a retried/interrupted upgrade all converge on the same schema without data
     * loss. `TABLES` deliberately does not change: this is a column, not a table.
     */
    private fun createV4Schema(db: SQLiteDatabase) {
        ensureColumn(db, "cycle_meta", "period_end", "TEXT")
    }

    /**
     * v5: the cropped profile photo. `users.avatar_uri` is an absolute file path (a plain path,
     * like `memories.photos`, so it is not ciphered). Additive and idempotent — a fresh install,
     * a v4 upgrade and a retried/interrupted upgrade all converge on the same schema.
     * `TABLES` deliberately does not change: this is a column, not a table.
     */
    private fun createV5Schema(db: SQLiteDatabase) {
        ensureColumn(db, "users", "avatar_uri", "TEXT")
    }

    /**
     * v6: the eighteen Phase-1 roadmap tables (recipes/meal planner, gift vault, watch party,
     * co-working, pet, repair journeys, albums, capsules, song of the day, postcards and the
     * lock-screen preference mask) plus their indexes.
     *
     * Every statement is `IF NOT EXISTS`, so the block is additive and idempotent: a fresh
     * install, a v5 upgrade and a retried/interrupted upgrade converge. There is deliberately no
     * `ALTER`/`ensureColumn` here — v6 is table-only. User-authored prose columns are encrypted by
     * the DAOs with [FieldCipher]; ids, epochs, ISO dates, enums, numbers, waveform strings and
     * file paths stay plain (see docs/design/A_SCHEMA_DOMAIN.md §2).
     */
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

    /**
     * Adds [column] to [table] only when `PRAGMA table_info` does not already list it.
     * SQLite has no `ADD COLUMN IF NOT EXISTS`, and an unguarded ALTER would throw on the
     * second run of the v3 block (idempotency requirement).
     */
    private fun ensureColumn(db: SQLiteDatabase, table: String, column: String, type: String) {
        val existing = runCatching {
            db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
                buildList {
                    val nameIndex = cursor.getColumnIndexOrThrow("name")
                    while (cursor.moveToNext()) add(cursor.getString(nameIndex))
                }
            }
        }.getOrElse { emptyList() }
        if (column in existing) return
        runCatching { db.execSQL("ALTER TABLE $table ADD COLUMN $column $type") }
            .onFailure { Logx.w("Could not add $table.$column during the schema migration", it) }
    }

    /**
     * Empties every table, then compacts the file so the deleted rows are not left in free
     * pages (`PRAGMA secure_delete` + `VACUUM`). Callers that need the physical file gone use
     * [deleteDatabaseFiles] afterwards.
     */
    fun wipe() {
        writableDatabase.apply {
            execSQL("PRAGMA secure_delete=ON")
            beginTransaction()
            try {
                TABLES.forEach { execSQL("DELETE FROM $it") }
                setTransactionSuccessful()
            } finally {
                endTransaction()
            }
            // Compaction is best-effort: a busy statement must not block the rest of the wipe.
            runCatching { execSQL("VACUUM") }
                .onFailure { Logx.w("Could not VACUUM the database after clearing it", it) }
        }
    }

    /**
     * SEC-01: closes and deletes the database file (plus -wal/-shm journals) so "delete all
     * local data" cannot be undone by carving free pages. The helper re-opens an empty schema
     * on the next access.
     */
    fun deleteDatabaseFiles() {
        runCatching { close() }.onFailure { Logx.w("Could not close the database before deletion", it) }
        runCatching { appContext.deleteDatabase(NAME) }
            .onFailure { Logx.w("Could not delete the database file", it) }
    }

    companion object {
        const val NAME = "pairspace.db"

        /**
         * v2 introduced idempotent schema reconciliation (no user-visible column change).
         * v3 adds the feature set feature tables (trips/pins/countdowns/cycle) + guarded columns.
         * v4 adds one guarded column (`cycle_meta.period_end`) — no table change.
         * v5 adds one guarded column (`users.avatar_uri`) — no table change.
         * v6 adds the eighteen Phase-1 roadmap tables and their indexes — no column change.
         */
        const val VERSION = 6

        /**
         * Every table the app owns, parents before children. [wipe] iterates this list, and the
         * static contract tests pin it exactly, so a new table must be added here in the same
         * change that creates it.
         */
        internal val TABLES = listOf(
            "users", "couples", "messages", "memories", "stories", "places",
            "locations", "checkins", "inbox", "outbox",
            "trips", "trip_places", "pinned_status", "countdowns", "cycle_days", "cycle_meta",
            // v6 phase 1: recipes/meal planner, gifts, watch party, co-working, pet,
            // journeys/affirmations, albums, capsules, songs, postcards, lock-screen prefs.
            "recipes", "meal_plans", "gifts", "watch_parties", "watch_events",
            "focus_sessions", "focus_meta", "pet_state", "pet_events",
            "journeys", "journey_steps", "affirmations",
            "albums", "album_items", "capsules", "songs", "postcards", "lock_screen_meta",
        )
    }
}

internal fun Cursor.str(name: String): String = getString(getColumnIndexOrThrow(name)) ?: ""
internal fun Cursor.nstr(name: String): String? {
    val index = getColumnIndexOrThrow(name)
    return if (isNull(index)) null else getString(index)
}
internal fun Cursor.long(name: String): Long = getLong(getColumnIndexOrThrow(name))
internal fun Cursor.nlong(name: String): Long? {
    val index = getColumnIndexOrThrow(name)
    return if (isNull(index)) null else getLong(index)
}
internal fun Cursor.int(name: String): Int = getInt(getColumnIndexOrThrow(name))
internal fun Cursor.dbl(name: String): Double = getDouble(getColumnIndexOrThrow(name))

class UserDao(private val db: AppDb) {

    fun emailExists(email: String): Boolean = db.readableDatabase.rawQuery(
        "SELECT 1 FROM users WHERE email = ? LIMIT 1", arrayOf(email.lowercase())
    ).use { it.moveToFirst() }

    fun insert(user: User, passwordHash: String): Boolean {
        val values = ContentValues().apply {
            put("id", user.id)
            put("email", user.email.lowercase())
            put("password", passwordHash)
            put("nickname", user.nickname)
            put("gender", user.gender.name)
            put("birthday", user.birthday?.toString())
            put("bio", user.bio)
            put("avatar_hue", user.avatarHue)
            put("avatar_uri", user.avatarUri)
            put("created_at", user.createdAt)
        }
        return db.writableDatabase.insert("users", null, values) != -1L
    }

    fun findByEmail(email: String): Pair<User, String>? = db.readableDatabase.rawQuery(
        "SELECT * FROM users WHERE email = ? LIMIT 1", arrayOf(email.lowercase())
    ).use { c ->
        if (!c.moveToFirst()) return null
        read(c) to c.str("password")
    }

    fun findById(id: String): User? = db.readableDatabase.rawQuery(
        "SELECT * FROM users WHERE id = ? LIMIT 1", arrayOf(id)
    ).use { c -> if (c.moveToFirst()) read(c) else null }

    fun update(user: User) {
        val values = ContentValues().apply {
            put("nickname", user.nickname)
            put("gender", user.gender.name)
            put("birthday", user.birthday?.toString())
            put("bio", user.bio)
            put("avatar_hue", user.avatarHue)
            put("avatar_uri", user.avatarUri)
        }
        db.writableDatabase.update("users", values, "id = ?", arrayOf(user.id))
    }

    private fun read(c: Cursor) = User(
        id = c.str("id"),
        email = c.str("email"),
        nickname = c.str("nickname"),
        gender = runCatching { Gender.valueOf(c.str("gender")) }.getOrDefault(Gender.UNSPECIFIED),
        birthday = c.nstr("birthday")?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
        bio = c.nstr("bio") ?: "",
        avatarHue = c.int("avatar_hue"),
        avatarUri = c.nstr("avatar_uri"),
        createdAt = c.long("created_at"),
    )
}

class CoupleDao(private val db: AppDb) {

    fun insert(couple: Couple) {
        val values = ContentValues().apply {
            put("id", couple.id)
            put("invite_code", couple.inviteCode)
            put("self_id", couple.selfId)
            put("partner_id", couple.partner?.id)
            put("partner_nickname", couple.partner?.nickname)
            put("partner_hue", couple.partner?.avatarHue)
            put("anniversary", couple.anniversary?.toString())
            put("relationship", couple.relationshipType.name)
        }
        db.writableDatabase.insertWithOnConflict("couples", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun forUser(userId: String): Couple? = db.readableDatabase.rawQuery(
        "SELECT * FROM couples WHERE self_id = ? ORDER BY rowid DESC LIMIT 1", arrayOf(userId)
    ).use { c ->
        if (!c.moveToFirst()) return null
        val partnerId = c.nstr("partner_id")
        Couple(
            id = c.str("id"),
            inviteCode = c.str("invite_code"),
            selfId = c.str("self_id"),
            partner = if (partnerId == null) null else Partner(
                id = partnerId,
                nickname = c.nstr("partner_nickname") ?: "Partner",
                avatarHue = c.nstr("partner_hue")?.toIntOrNull() ?: 200,
                online = false,
            ),
            anniversary = c.nstr("anniversary")?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
            relationshipType = runCatching { RelationshipType.valueOf(c.str("relationship")) }
                .getOrDefault(RelationshipType.COUPLE),
        )
    }

    fun updatePartner(coupleId: String, partner: Partner) {
        val values = ContentValues().apply {
            put("partner_id", partner.id)
            put("partner_nickname", partner.nickname)
            put("partner_hue", partner.avatarHue)
        }
        db.writableDatabase.update("couples", values, "id = ?", arrayOf(coupleId))
    }

    fun updateAnniversary(coupleId: String, date: LocalDate?) {
        val values = ContentValues().apply { put("anniversary", date?.toString()) }
        db.writableDatabase.update("couples", values, "id = ?", arrayOf(coupleId))
    }
}

class MessageDao(private val db: AppDb) {

    fun insert(message: Message) {
        val values = ContentValues().apply {
            put("id", message.id)
            put("thread_id", message.threadId)
            put("sender_id", message.senderId)
            put("kind", message.kind.name)
            put("text", FieldCipher.encrypt(message.text))
            put("created_at", message.createdAt)
            put("read_at", message.readAt)
            put("state", message.state.name)
        }
        db.writableDatabase.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun thread(threadId: String, limit: Int = 500): List<Message> = db.readableDatabase.rawQuery(
        "SELECT * FROM messages WHERE thread_id = ? ORDER BY created_at ASC LIMIT ?",
        arrayOf(threadId, limit.toString())
    ).use { c ->
        buildList { while (c.moveToNext()) add(read(c)) }
    }

    fun latest(threadId: String): Message? = db.readableDatabase.rawQuery(
        "SELECT * FROM messages WHERE thread_id = ? ORDER BY created_at DESC LIMIT 1", arrayOf(threadId)
    ).use { c -> if (c.moveToFirst()) read(c) else null }

    fun markThreadRead(threadId: String, selfId: String, at: Long) {
        val values = ContentValues().apply { put("read_at", at) }
        db.writableDatabase.update(
            "messages", values, "thread_id = ? AND sender_id != ? AND read_at IS NULL",
            arrayOf(threadId, selfId)
        )
    }

    fun clear(threadId: String) {
        db.writableDatabase.delete("messages", "thread_id = ?", arrayOf(threadId))
    }

    fun count(): Int = db.readableDatabase.rawQuery("SELECT COUNT(*) FROM messages", null)
        .use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /** Full dump used by the data export (SEC-09); ordered for a stable JSON document. */
    fun all(limit: Int = 10_000): List<Message> = db.readableDatabase.rawQuery(
        "SELECT * FROM messages ORDER BY created_at ASC LIMIT ?", arrayOf(limit.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    private fun read(c: Cursor) = Message(
        id = c.str("id"),
        threadId = c.str("thread_id"),
        senderId = c.str("sender_id"),
        kind = runCatching { MessageKind.valueOf(c.str("kind")) }.getOrDefault(MessageKind.TEXT),
        text = FieldCipher.decrypt(c.str("text")),
        createdAt = c.long("created_at"),
        readAt = c.nlong("read_at"),
        state = runCatching { MessageState.valueOf(c.str("state")) }.getOrDefault(MessageState.SENT),
    )
}

class MemoryDao(private val db: AppDb) {

    /** [milestone] is the optional v3 journal milestone label (encrypted like the rest). */
    fun insert(memory: Memory, milestone: String? = null) {
        val values = ContentValues().apply {
            put("id", memory.id)
            put("title", FieldCipher.encrypt(memory.title))
            put("note", FieldCipher.encrypt(memory.note))
            put("place", FieldCipher.encrypt(memory.place))
            put("date", memory.date.toString())
            put("photos", memory.photoUris.joinToString("\n"))
            put("author_id", memory.authorId)
            put("created_at", memory.createdAt)
            if (milestone != null) put("milestone", FieldCipher.encrypt(milestone))
        }
        db.writableDatabase.insertWithOnConflict("memories", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Sets/clears the journal milestone label of one memory (v3 column, encrypted). */
    fun setMilestone(id: String, milestone: String?) {
        val values = ContentValues().apply {
            put("milestone", if (milestone.isNullOrBlank()) null else FieldCipher.encrypt(milestone.trim()))
        }
        db.writableDatabase.update("memories", values, "id = ?", arrayOf(id))
    }

    /** Milestone label of one memory, or `null`. */
    fun milestoneOf(id: String): String? = db.readableDatabase.rawQuery(
        "SELECT milestone FROM memories WHERE id = ? LIMIT 1", arrayOf(id)
    ).use { c -> if (c.moveToFirst()) c.nstr("milestone")?.let { FieldCipher.decrypt(it) } else null }

    /** All memory id -> milestone labels, for the calendar and the JSON export. */
    fun milestones(): Map<String, String> = db.readableDatabase.rawQuery(
        "SELECT id, milestone FROM memories WHERE milestone IS NOT NULL", null
    ).use { c ->
        buildMap {
            while (c.moveToNext()) {
                val label = c.nstr("milestone")?.let { FieldCipher.decrypt(it) } ?: continue
                put(c.str("id"), label)
            }
        }
    }

    fun list(limit: Int = 200): List<Memory> = db.readableDatabase.rawQuery(
        "SELECT * FROM memories ORDER BY date DESC, created_at DESC LIMIT ?", arrayOf(limit.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    fun byId(id: String): Memory? = db.readableDatabase.rawQuery(
        "SELECT * FROM memories WHERE id = ? LIMIT 1", arrayOf(id)
    ).use { c -> if (c.moveToFirst()) read(c) else null }

    fun delete(id: String) {
        db.writableDatabase.delete("memories", "id = ?", arrayOf(id))
    }

    fun count(): Int = db.readableDatabase.rawQuery("SELECT COUNT(*) FROM memories", null)
        .use { if (it.moveToFirst()) it.getInt(0) else 0 }

    private fun read(c: Cursor) = Memory(
        id = c.str("id"),
        title = FieldCipher.decrypt(c.str("title")),
        note = FieldCipher.decrypt(c.str("note")),
        place = FieldCipher.decrypt(c.str("place")),
        date = runCatching { LocalDate.parse(c.str("date")) }.getOrDefault(LocalDate.now()),
        photoUris = c.str("photos").split("\n").filter { it.isNotBlank() },
        authorId = c.str("author_id"),
        createdAt = c.long("created_at"),
    )
}

class StoryDao(private val db: AppDb) {

    fun insert(story: Story) {
        val values = ContentValues().apply {
            put("id", story.id)
            put("text", FieldCipher.encrypt(story.text))
            put("bg_index", story.backgroundIndex)
            put("photo_uri", story.photoUri)
            put("author_id", story.authorId)
            put("created_at", story.createdAt)
            put("expires_at", story.expiresAt)
            put("reaction", story.reaction)
        }
        db.writableDatabase.insertWithOnConflict("stories", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun active(nowMs: Long): List<Story> = db.readableDatabase.rawQuery(
        "SELECT * FROM stories WHERE expires_at > ? ORDER BY created_at DESC", arrayOf(nowMs.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    /**
     * Every story, expired or not (newest first), with the text decrypted.
     *
     * Since v5/calendar feature set stories are **kept** after their 24 h display window so the memory
     * calendar can show historical story days; expiry is a query filter ([active]), not a delete.
     * Reading never purges. Callers must run this off the UI thread.
     */
    fun all(): List<Story> = db.readableDatabase.rawQuery(
        "SELECT * FROM stories ORDER BY created_at DESC", null
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    /** Stories created inside `[fromMs, toMs)` (newest first) — the calendar month query. */
    fun byRange(fromMs: Long, toMs: Long): List<Story> = db.readableDatabase.rawQuery(
        "SELECT * FROM stories WHERE created_at >= ? AND created_at < ? ORDER BY created_at DESC",
        arrayOf(fromMs.toString(), toMs.toString()),
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    fun setReaction(id: String, reaction: String) {
        val values = ContentValues().apply { put("reaction", reaction) }
        db.writableDatabase.update("stories", values, "id = ?", arrayOf(id))
    }

    fun delete(id: String) {
        db.writableDatabase.delete("stories", "id = ?", arrayOf(id))
    }

    /** Rows whose display window ended at or before [cutoffMs] (used by the retention purge). */
    fun expiredBefore(cutoffMs: Long): List<Story> = db.readableDatabase.rawQuery(
        "SELECT * FROM stories WHERE expires_at <= ? ORDER BY created_at ASC", arrayOf(cutoffMs.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    /**
     * Drops rows whose display window ended at or before [nowMs] **immediately**.
     *
     * This is the old 24 h behaviour and now exists only as an explicit maintenance hook: the
     * calendar keeps story history, so normal screens must not call it. History-bounded cleanup
     * is [purgeBefore] via `Repositories.purgeStoryHistory()`.
     */
    fun purgeExpired(nowMs: Long) {
        db.writableDatabase.delete("stories", "expires_at <= ?", arrayOf(nowMs.toString()))
    }

    /** Deletes rows whose display window ended at or before [cutoffMs] (retention cleanup). */
    fun purgeBefore(cutoffMs: Long) {
        db.writableDatabase.delete("stories", "expires_at <= ?", arrayOf(cutoffMs.toString()))
    }

    private fun read(c: Cursor) = Story(
        id = c.str("id"),
        text = FieldCipher.decrypt(c.str("text")),
        backgroundIndex = c.int("bg_index"),
        photoUri = c.nstr("photo_uri"),
        authorId = c.str("author_id"),
        createdAt = c.long("created_at"),
        expiresAt = c.long("expires_at"),
        reaction = c.nstr("reaction"),
    )
}

class PlaceDao(private val db: AppDb) {

    fun insert(place: PlaceAlert) {
        val values = ContentValues().apply {
            put("id", place.id)
            put("name", place.name)
            put("lat", place.latitude)
            put("lon", place.longitude)
            put("radius", place.radiusMeters)
            put("active", if (place.active) 1 else 0)
            put("created_at", place.createdAt)
        }
        db.writableDatabase.insertWithOnConflict("places", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun list(): List<PlaceAlert> = db.readableDatabase.rawQuery(
        "SELECT * FROM places ORDER BY created_at DESC", null
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    fun delete(id: String) {
        db.writableDatabase.delete("places", "id = ?", arrayOf(id))
    }

    private fun read(c: Cursor) = PlaceAlert(
        id = c.str("id"),
        name = c.str("name"),
        latitude = c.dbl("lat"),
        longitude = c.dbl("lon"),
        radiusMeters = c.int("radius"),
        active = c.int("active") == 1,
        createdAt = c.long("created_at"),
    )
}

class LocationDao(private val db: AppDb) {

    /**
     * v3: an optional activity label (see `domain/Activity.kt`) is stored in the guarded
     * `locations.activity` column. It is an enum name, not user text, so it stays plain.
     */
    fun insert(point: LocationPoint, activity: String? = null) {
        val values = ContentValues().apply {
            put("id", point.id)
            put("lat", point.latitude)
            put("lon", point.longitude)
            put("accuracy", point.accuracyMeters)
            put("battery", point.batteryPercent)
            put("created_at", point.createdAt)
            put("shared", if (point.shared) 1 else 0)
            put("activity", activity)
        }
        db.writableDatabase.insertWithOnConflict("locations", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Latest non-null activity label, or `null` when every fix predates the v3 column. */
    fun latestActivity(): String? = db.readableDatabase.rawQuery(
        "SELECT activity FROM locations WHERE activity IS NOT NULL ORDER BY created_at DESC LIMIT 1", null
    ).use { c -> if (c.moveToFirst()) c.nstr("activity") else null }

    /**
     * L-1: activity labels keyed by location id, for the data export (`exportData()` used to
     * drop the v3 `locations.activity` column entirely).
     */
    fun activitiesById(limit: Int = 5_000): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        db.readableDatabase.rawQuery(
            "SELECT id, activity FROM locations WHERE activity IS NOT NULL ORDER BY created_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val activity = c.nstr("activity") ?: continue
                result[c.str("id")] = activity
            }
        }
        return result
    }

    fun latest(): LocationPoint? = db.readableDatabase.rawQuery(
        "SELECT * FROM locations ORDER BY created_at DESC LIMIT 1", null
    ).use { c ->
        if (!c.moveToFirst()) return null
        LocationPoint(
            id = c.str("id"),
            latitude = c.dbl("lat"),
            longitude = c.dbl("lon"),
            accuracyMeters = c.getFloat(c.getColumnIndexOrThrow("accuracy")),
            batteryPercent = if (c.isNull(c.getColumnIndexOrThrow("battery"))) null else c.int("battery"),
            createdAt = c.long("created_at"),
            shared = c.int("shared") == 1,
        )
    }

    fun history(limit: Int = 200): List<LocationPoint> = db.readableDatabase.rawQuery(
        "SELECT * FROM locations ORDER BY created_at DESC LIMIT ?", arrayOf(limit.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    fun clear() {
        db.writableDatabase.delete("locations", null, null)
    }

    fun count(): Int = db.readableDatabase.rawQuery("SELECT COUNT(*) FROM locations", null)
        .use { if (it.moveToFirst()) it.getInt(0) else 0 }

    private fun read(c: Cursor) = LocationPoint(
        id = c.str("id"),
        latitude = c.dbl("lat"),
        longitude = c.dbl("lon"),
        accuracyMeters = c.getFloat(c.getColumnIndexOrThrow("accuracy")),
        batteryPercent = if (c.isNull(c.getColumnIndexOrThrow("battery"))) null else c.int("battery"),
        createdAt = c.long("created_at"),
        shared = c.int("shared") == 1,
    )
}

class CheckInDao(private val db: AppDb) {

    fun put(checkIn: CheckIn) {
        val values = ContentValues().apply {
            put("date", checkIn.date.toString())
            put("user_id", checkIn.userId)
            put("value", FieldCipher.encrypt(checkIn.value))
            put("created_at", checkIn.createdAt)
        }
        db.writableDatabase.insertWithOnConflict("checkins", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun forDate(date: LocalDate, userId: String): CheckIn? = db.readableDatabase.rawQuery(
        "SELECT * FROM checkins WHERE date = ? AND user_id = ? LIMIT 1",
        arrayOf(date.toString(), userId)
    ).use { c ->
        if (!c.moveToFirst()) return null
        CheckIn(
            date = runCatching { LocalDate.parse(c.str("date")) }.getOrDefault(date),
            userId = c.str("user_id"),
            value = FieldCipher.decrypt(c.str("value")),
            createdAt = c.long("created_at"),
        )
    }

    fun streak(userId: String, today: LocalDate): Int {
        var streak = 0
        var day = today
        while (true) {
            if (forDate(day, userId) == null) break
            streak++
            day = day.minusDays(1)
        }
        return streak
    }

    fun count(): Int = db.readableDatabase.rawQuery("SELECT COUNT(*) FROM checkins", null)
        .use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /** Full dump used by the data export (SEC-09). */
    fun all(limit: Int = 10_000): List<CheckIn> = db.readableDatabase.rawQuery(
        "SELECT * FROM checkins ORDER BY date ASC LIMIT ?", arrayOf(limit.toString())
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                add(
                    CheckIn(
                        date = runCatching { LocalDate.parse(c.str("date")) }.getOrElse { LocalDate.now() },
                        userId = c.str("user_id"),
                        value = FieldCipher.decrypt(c.str("value")),
                        createdAt = c.long("created_at"),
                    )
                )
            }
        }
    }
}

class InboxDao(private val db: AppDb) {

    fun insert(item: InboxItem) {
        val values = ContentValues().apply {
            put("id", item.id)
            put("title", FieldCipher.encrypt(item.title))
            put("body", FieldCipher.encrypt(item.body))
            put("kind", item.kind.name)
            put("created_at", item.createdAt)
            put("read", if (item.read) 1 else 0)
        }
        db.writableDatabase.insertWithOnConflict("inbox", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun list(limit: Int = 100): List<InboxItem> = db.readableDatabase.rawQuery(
        "SELECT * FROM inbox ORDER BY created_at DESC LIMIT ?", arrayOf(limit.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    /** Entries created at/after [sinceMs]; used by the once-per-day arrival de-dup (Q-17). */
    fun since(sinceMs: Long, limit: Int = 500): List<InboxItem> = db.readableDatabase.rawQuery(
        "SELECT * FROM inbox WHERE created_at >= ? ORDER BY created_at DESC LIMIT ?",
        arrayOf(sinceMs.toString(), limit.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    private fun read(c: Cursor) = InboxItem(
        id = c.str("id"),
        title = FieldCipher.decrypt(c.str("title")),
        body = FieldCipher.decrypt(c.str("body")),
        kind = runCatching { InboxKind.valueOf(c.str("kind")) }.getOrDefault(InboxKind.SYSTEM),
        createdAt = c.long("created_at"),
        read = c.int("read") == 1,
    )

    fun markAllRead() {
        val values = ContentValues().apply { put("read", 1) }
        db.writableDatabase.update("inbox", values, "read = 0", null)
    }

    fun unreadCount(): Int = db.readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM inbox WHERE read = 0", null
    ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
}

// ------------------------------------------------------------------- v3 DAOs

class TripDao(private val db: AppDb) {

    /** Inserts or replaces a trip row (title/note encrypted) and returns it with its places. */
    fun save(trip: Trip): Trip {
        val values = ContentValues().apply {
            put("id", trip.id)
            put("title", FieldCipher.encrypt(trip.title))
            put("note", FieldCipher.encrypt(trip.note))
            put("started_at", trip.startedAt)
            put("ended_at", trip.endedAt)
            put("cover_uri", trip.coverUri)
            put("created_at", trip.createdAt)
        }
        db.writableDatabase.insertWithOnConflict("trips", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        return trip.copy(places = placesFor(trip.id))
    }

    /** Newest trips first, each with its ordered stop list. */
    fun list(limit: Int = 200): List<Trip> {
        val byTrip = placesByTrip()
        return db.readableDatabase.rawQuery(
            "SELECT * FROM trips ORDER BY started_at DESC, created_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c -> buildList { while (c.moveToNext()) add(read(c, byTrip[c.str("id")].orEmpty())) } }
    }

    fun byId(id: String): Trip? = db.readableDatabase.rawQuery(
        "SELECT * FROM trips WHERE id = ? LIMIT 1", arrayOf(id)
    ).use { c -> if (c.moveToFirst()) read(c, placesFor(id)) else null }

    fun delete(id: String) {
        db.writableDatabase.delete("trip_places", "trip_id = ?", arrayOf(id))
        db.writableDatabase.delete("trips", "id = ?", arrayOf(id))
    }

    fun addPlace(place: TripPlace) {
        val values = ContentValues().apply {
            put("id", place.id)
            put("trip_id", place.tripId)
            put("name", FieldCipher.encrypt(place.name))
            put("latitude", place.latitude)
            put("longitude", place.longitude)
            put("created_at", place.createdAt)
        }
        db.writableDatabase.insertWithOnConflict("trip_places", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun placesFor(tripId: String): List<TripPlace> = db.readableDatabase.rawQuery(
        "SELECT * FROM trip_places WHERE trip_id = ? ORDER BY created_at ASC", arrayOf(tripId)
    ).use { c -> buildList { while (c.moveToNext()) add(readPlace(c)) } }

    fun deletePlace(id: String) {
        db.writableDatabase.delete("trip_places", "id = ?", arrayOf(id))
    }

    /** All stops grouped by trip (one query; avoids an N+1 when listing the Love Map). */
    fun placesByTrip(limit: Int = 5_000): Map<String, List<TripPlace>> = db.readableDatabase.rawQuery(
        "SELECT * FROM trip_places ORDER BY created_at ASC LIMIT ?", arrayOf(limit.toString())
    ).use { c ->
        buildMap {
            while (c.moveToNext()) {
                val place = readPlace(c)
                put(place.tripId, get(place.tripId).orEmpty() + place)
            }
        }
    }

    private fun read(c: Cursor, places: List<TripPlace>) = Trip(
        id = c.str("id"),
        title = FieldCipher.decrypt(c.str("title")),
        note = FieldCipher.decrypt(c.str("note")),
        startedAt = c.long("started_at"),
        endedAt = c.nlong("ended_at"),
        coverUri = c.nstr("cover_uri"),
        createdAt = c.long("created_at"),
        places = places,
    )

    private fun readPlace(c: Cursor) = TripPlace(
        id = c.str("id"),
        tripId = c.str("trip_id"),
        name = FieldCipher.decrypt(c.str("name")),
        latitude = c.dbl("latitude"),
        longitude = c.dbl("longitude"),
        createdAt = c.long("created_at"),
    )
}

class PinnedStatusDao(private val db: AppDb) {

    /** The single pinned status row, or `null` when nothing is pinned. */
    fun current(): PinnedStatus? = db.readableDatabase.rawQuery(
        "SELECT * FROM pinned_status WHERE id = ? LIMIT 1", arrayOf(ROW_ID)
    ).use { c ->
        if (!c.moveToFirst()) return null
        PinnedStatus(
            text = FieldCipher.decrypt(c.str("text")),
            storyId = c.nstr("story_id"),
            updatedAt = c.long("updated_at"),
        )
    }

    fun put(status: PinnedStatus) {
        val values = ContentValues().apply {
            put("id", ROW_ID)
            put("text", FieldCipher.encrypt(status.text))
            put("story_id", status.storyId)
            put("updated_at", status.updatedAt)
        }
        db.writableDatabase.insertWithOnConflict("pinned_status", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun clear() {
        db.writableDatabase.delete("pinned_status", null, null)
    }

    /**
     * True when a pinned row exists. The widget uses this while the app lock is on: it must know
     * whether to keep the pinned zone visible **without** decrypting the text.
     */
    fun exists(): Boolean = db.readableDatabase.rawQuery(
        "SELECT 1 FROM pinned_status WHERE id = ? LIMIT 1", arrayOf(ROW_ID)
    ).use { it.moveToFirst() }

    private companion object {
        const val ROW_ID = "current"
    }
}

class CountdownDao(private val db: AppDb) {

    /** Soonest first; a past target stays at the front until deleted. */
    fun list(): List<Countdown> = db.readableDatabase.rawQuery(
        "SELECT * FROM countdowns ORDER BY target_date ASC, created_at ASC", null
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    fun put(countdown: Countdown) {
        val values = ContentValues().apply {
            put("id", countdown.id)
            put("label", FieldCipher.encrypt(countdown.label))
            put("target_date", countdown.targetDate.toString())
            put("created_at", countdown.createdAt)
        }
        db.writableDatabase.insertWithOnConflict("countdowns", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun delete(id: String) {
        db.writableDatabase.delete("countdowns", "id = ?", arrayOf(id))
    }

    fun byId(id: String): Countdown? = db.readableDatabase.rawQuery(
        "SELECT * FROM countdowns WHERE id = ? LIMIT 1", arrayOf(id)
    ).use { c -> if (c.moveToFirst()) read(c) else null }

    private fun read(c: Cursor) = Countdown(
        id = c.str("id"),
        label = FieldCipher.decrypt(c.str("label")),
        targetDate = runCatching { LocalDate.parse(c.str("target_date")) }.getOrDefault(LocalDate.now()),
        createdAt = c.long("created_at"),
    )
}

class CycleDao(private val db: AppDb) {

    /** Days logged inside one month (dates are ISO-8601 text, so lexical order == date order). */
    fun days(month: java.time.YearMonth): List<CycleDayEntry> {
        val first = month.atDay(1).toString()
        val last = month.atEndOfMonth().toString()
        return db.readableDatabase.rawQuery(
            "SELECT * FROM cycle_days WHERE date >= ? AND date <= ? ORDER BY date ASC",
            arrayOf(first, last)
        ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }
    }

    /** Days in an inclusive range, for the tracker's recent history. */
    fun daysBetween(from: LocalDate, to: LocalDate): List<CycleDayEntry> = db.readableDatabase.rawQuery(
        "SELECT * FROM cycle_days WHERE date >= ? AND date <= ? ORDER BY date ASC",
        arrayOf(from.toString(), to.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    /** Full dump for the JSON export (ordered for a stable document). */
    fun allDays(limit: Int = 10_000): List<CycleDayEntry> = db.readableDatabase.rawQuery(
        "SELECT * FROM cycle_days ORDER BY date ASC LIMIT ?", arrayOf(limit.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    fun putDay(entry: CycleDayEntry, updatedAt: Long) {
        val values = ContentValues().apply {
            put("date", entry.date.toString())
            put("flow", entry.flow.name)
            put("symptoms", FieldCipher.encrypt(entry.symptoms.joinToString(SYMPTOM_SEPARATOR)))
            put("notes", FieldCipher.encrypt(entry.notes))
            put("updated_at", updatedAt)
        }
        db.writableDatabase.insertWithOnConflict("cycle_days", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteDay(date: LocalDate) {
        db.writableDatabase.delete("cycle_days", "date = ?", arrayOf(date.toString()))
    }

    /** The singleton settings row; defaults are returned when it is missing. */
    fun meta(): CycleMeta = db.readableDatabase.rawQuery(
        "SELECT * FROM cycle_meta WHERE id = ? LIMIT 1", arrayOf(ROW_ID)
    ).use { c ->
        if (!c.moveToFirst()) return CycleMeta()
        CycleMeta(
            lastStart = c.nstr("last_start")?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
            cycleLength = c.int("cycle_length"),
            periodLength = c.int("period_length"),
            sharingPaused = c.int("sharing_paused") == 1,
            // v4 column; `nstr` is null-safe on a legacy row where the ALTER has not run yet.
            periodEnd = c.nstr("period_end")?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
        )
    }

    fun saveMeta(meta: CycleMeta) {
        val values = ContentValues().apply {
            put("id", ROW_ID)
            put("last_start", meta.lastStart?.toString())
            put("cycle_length", meta.cycleLength)
            put("period_length", meta.periodLength)
            put("sharing_paused", if (meta.sharingPaused) 1 else 0)
            // v4: a null end clears the column (the period is treated as an estimate again).
            put("period_end", meta.periodEnd?.toString())
        }
        db.writableDatabase.insertWithOnConflict("cycle_meta", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun read(c: Cursor) = CycleDayEntry(
        date = runCatching { LocalDate.parse(c.str("date")) }.getOrDefault(LocalDate.now()),
        flow = FlowIntensity.fromName(c.str("flow")),
        symptoms = FieldCipher.decrypt(c.str("symptoms")).split(SYMPTOM_SEPARATOR).filter { it.isNotBlank() },
        notes = FieldCipher.decrypt(c.str("notes")),
    )

    private companion object {
        const val ROW_ID = "current"
        const val SYMPTOM_SEPARATOR = "\n"
    }
}

// ------------------------------------------------------------------ v6 phase-1 DAOs
// One DAO per Phase-1 track (WatchPartyDao and JourneyDao own both parent and child tables).
// Every user-authored prose column is encrypted with [FieldCipher] here at the DAO boundary:
// ids, epochs, ISO dates, enums, numbers, waveform strings and file paths stay plain (see
// docs/design/A_SCHEMA_DOMAIN.md §2). Repositories is the only writer; screens never see a DAO.

class RecipeDao(private val db: AppDb) {

    fun save(recipe: Recipe) {
        val values = ContentValues().apply {
            put("id", recipe.id)
            put("title", FieldCipher.encrypt(recipe.title))
            put("note", FieldCipher.encrypt(recipe.note))
            put("servings", recipe.servings)
            put("ingredients", FieldCipher.encrypt(encodeIngredients(recipe.ingredients)))
            put("steps", FieldCipher.encrypt(recipe.steps.joinToString("\n")))
            put("author_id", recipe.authorId)
            put("created_at", recipe.createdAt)
        }
        db.writableDatabase.insertWithOnConflict("recipes", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun byId(id: String): Recipe? = db.readableDatabase.rawQuery(
        "SELECT * FROM recipes WHERE id = ? LIMIT 1", arrayOf(id)
    ).use { c -> if (c.moveToFirst()) read(c) else null }

    fun list(limit: Int = 500): List<Recipe> = db.readableDatabase.rawQuery(
        "SELECT * FROM recipes ORDER BY created_at DESC LIMIT ?", arrayOf(limit.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    fun delete(id: String) {
        db.writableDatabase.delete("recipes", "id = ?", arrayOf(id))
    }

    private fun encodeIngredients(ingredients: List<String>): String =
        JSONArray().apply { ingredients.forEach { put(it) } }.toString()

    private fun decodeIngredients(raw: String): List<String> = runCatching {
        val array = JSONArray(raw)
        buildList {
            for (index in 0 until array.length()) {
                array.optString(index, "").takeIf { it.isNotBlank() }?.let { add(it) }
            }
        }
    }.getOrDefault(emptyList())

    private fun read(c: Cursor) = Recipe(
        id = c.str("id"),
        title = FieldCipher.decrypt(c.str("title")),
        note = FieldCipher.decrypt(c.str("note")),
        servings = c.int("servings"),
        ingredients = decodeIngredients(FieldCipher.decrypt(c.str("ingredients"))),
        steps = FieldCipher.decrypt(c.str("steps")).split("\n").filter { it.isNotBlank() },
        authorId = c.str("author_id"),
        createdAt = c.long("created_at"),
    )
}

class MealPlanDao(private val db: AppDb) {

    fun week(weekStart: LocalDate): List<PlanSlot> = query(
        "SELECT * FROM meal_plans WHERE week_start = ? ORDER BY day_index ASC, meal ASC",
        arrayOf(weekStart.toString()),
    )

    fun all(limit: Int = 10_000): List<PlanSlot> = query(
        "SELECT * FROM meal_plans ORDER BY week_start DESC, day_index ASC LIMIT ?",
        arrayOf(limit.toString()),
    )

    fun put(slot: PlanSlot, createdAt: Long) {
        val values = ContentValues().apply {
            put("week_start", slot.weekStart.toString())
            put("day_index", slot.dayIndex)
            put("meal", slot.meal.name)
            put("recipe_id", slot.recipeId)
            put("label", FieldCipher.encrypt(slot.title))
            put("created_at", createdAt)
        }
        db.writableDatabase.insertWithOnConflict("meal_plans", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun delete(weekStart: LocalDate, dayIndex: Int, meal: MealSlot) {
        db.writableDatabase.delete(
            "meal_plans", "week_start = ? AND day_index = ? AND meal = ?",
            arrayOf(weekStart.toString(), dayIndex.toString(), meal.name),
        )
    }

    /** Clears a deleted recipe's references without dropping the planner cell (free-text label stays). */
    fun clearRecipe(recipeId: String) {
        val values = ContentValues().apply { putNull("recipe_id") }
        db.writableDatabase.update("meal_plans", values, "recipe_id = ?", arrayOf(recipeId))
    }

    private fun query(sql: String, args: Array<String>): List<PlanSlot> =
        db.readableDatabase.rawQuery(sql, args).use { c ->
            buildList {
                while (c.moveToNext()) {
                    read(c)?.let { add(it) }
                }
            }
        }

    private fun read(c: Cursor): PlanSlot? {
        val meal = MealSlot.fromName(c.str("meal")) ?: return null
        return PlanSlot(
            weekStart = runCatching { LocalDate.parse(c.str("week_start")) }.getOrNull() ?: return null,
            dayIndex = c.int("day_index"),
            meal = meal,
            recipeId = c.nstr("recipe_id"),
            title = FieldCipher.decrypt(c.str("label")),
            createdAt = c.long("created_at"),
        )
    }
}

class GiftDao(private val db: AppDb) {

    fun save(gift: Gift) {
        val values = ContentValues().apply {
            put("id", gift.id)
            put("title", FieldCipher.encrypt(gift.title))
            put("note", FieldCipher.encrypt(gift.note))
            put("url", FieldCipher.encrypt(gift.url))
            put("price_label", FieldCipher.encrypt(gift.priceLabel))
            put("occasion", FieldCipher.encrypt(gift.occasion))
            put("for_date", gift.forDate?.toString())
            put("image_path", gift.imagePath)
            put("visibility", gift.visibility.name)
            put("state", gift.state.name)
            put("author_id", gift.authorId)
            put("created_at", gift.createdAt)
            put("updated_at", gift.updatedAt)
        }
        db.writableDatabase.insertWithOnConflict("gifts", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun byId(id: String): Gift? = db.readableDatabase.rawQuery(
        "SELECT * FROM gifts WHERE id = ? LIMIT 1", arrayOf(id)
    ).use { c -> if (c.moveToFirst()) read(c) else null }

    fun list(limit: Int = 2_000): List<Gift> = db.readableDatabase.rawQuery(
        "SELECT * FROM gifts ORDER BY created_at DESC LIMIT ?", arrayOf(limit.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    fun delete(id: String) {
        db.writableDatabase.delete("gifts", "id = ?", arrayOf(id))
    }

    fun setState(id: String, state: GiftState, updatedAt: Long) {
        val values = ContentValues().apply {
            put("state", state.name)
            put("updated_at", updatedAt)
        }
        db.writableDatabase.update("gifts", values, "id = ?", arrayOf(id))
    }

    private fun read(c: Cursor) = Gift(
        id = c.str("id"),
        title = FieldCipher.decrypt(c.str("title")),
        note = FieldCipher.decrypt(c.str("note")),
        url = FieldCipher.decrypt(c.str("url")),
        priceLabel = FieldCipher.decrypt(c.str("price_label")),
        occasion = FieldCipher.decrypt(c.str("occasion")),
        forDate = c.nstr("for_date")?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
        visibility = runCatching { GiftVisibility.valueOf(c.str("visibility")) }
            .getOrDefault(GiftVisibility.PRIVATE),
        state = runCatching { GiftState.valueOf(c.str("state")) }.getOrDefault(GiftState.IDEA),
        authorId = c.str("author_id"),
        imagePath = c.nstr("image_path"),
        createdAt = c.long("created_at"),
        updatedAt = c.long("updated_at"),
    )
}

class WatchPartyDao(private val db: AppDb) {

    fun save(party: Party) {
        val values = ContentValues().apply {
            put("id", party.id)
            put("title", FieldCipher.encrypt(party.title))
            put("media_ref", FieldCipher.encrypt(party.mediaRef))
            put("state", party.state.name)
            put("position_ms", party.positionMs)
            put("created_at", party.createdAt)
            put("updated_at", party.updatedAt)
        }
        db.writableDatabase.insertWithOnConflict("watch_parties", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun byId(id: String): Party? = db.readableDatabase.rawQuery(
        "SELECT * FROM watch_parties WHERE id = ? LIMIT 1", arrayOf(id)
    ).use { c -> if (c.moveToFirst()) read(c) else null }

    /** Most recent party that has not ended (the "current watch night"). */
    fun open(): Party? = db.readableDatabase.rawQuery(
        "SELECT * FROM watch_parties WHERE state != ? ORDER BY updated_at DESC LIMIT 1",
        arrayOf(PartyState.ENDED.name),
    ).use { c -> if (c.moveToFirst()) read(c) else null }

    fun list(limit: Int = 200): List<Party> = db.readableDatabase.rawQuery(
        "SELECT * FROM watch_parties ORDER BY created_at DESC LIMIT ?", arrayOf(limit.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    fun delete(id: String) {
        db.writableDatabase.delete("watch_events", "party_id = ?", arrayOf(id))
        db.writableDatabase.delete("watch_parties", "id = ?", arrayOf(id))
    }

    fun nextSeq(partyId: String): Int = db.readableDatabase.rawQuery(
        "SELECT COALESCE(MAX(seq), 0) + 1 FROM watch_events WHERE party_id = ?", arrayOf(partyId)
    ).use { if (it.moveToFirst()) it.getInt(0) else 1 }

    fun append(event: PartyEvent) {
        val values = ContentValues().apply {
            put("id", event.id)
            put("party_id", event.partyId)
            put("seq", event.seq)
            put("at_ms", event.atMs)
            put("actor_id", event.actorId)
            put("kind", event.kind.name)
            put("position_ms", event.positionMs)
            put("payload", FieldCipher.encrypt(event.payload))
        }
        db.writableDatabase.insertWithOnConflict("watch_events", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun events(partyId: String, limit: Int = 500): List<PartyEvent> = db.readableDatabase.rawQuery(
        "SELECT * FROM watch_events WHERE party_id = ? ORDER BY seq ASC, actor_id ASC LIMIT ?",
        arrayOf(partyId, limit.toString()),
    ).use { c -> buildList { while (c.moveToNext()) add(readEvent(c)) } }

    fun eventsByParty(limit: Int = 5_000): Map<String, List<PartyEvent>> =
        db.readableDatabase.rawQuery(
            "SELECT * FROM watch_events ORDER BY party_id ASC, seq ASC LIMIT ?", arrayOf(limit.toString())
        ).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    val event = readEvent(c)
                    put(event.partyId, get(event.partyId).orEmpty() + event)
                }
            }
        }

    private fun read(c: Cursor) = Party(
        id = c.str("id"),
        title = FieldCipher.decrypt(c.str("title")),
        mediaRef = FieldCipher.decrypt(c.str("media_ref")),
        state = runCatching { PartyState.valueOf(c.str("state")) }.getOrDefault(PartyState.IDLE),
        positionMs = c.long("position_ms"),
        createdAt = c.long("created_at"),
        updatedAt = c.long("updated_at"),
    )

    private fun readEvent(c: Cursor) = PartyEvent(
        id = c.str("id"),
        partyId = c.str("party_id"),
        seq = c.int("seq"),
        atMs = c.long("at_ms"),
        actorId = c.str("actor_id"),
        kind = runCatching { PartyEventKind.valueOf(c.str("kind")) }.getOrDefault(PartyEventKind.REACTION),
        positionMs = c.long("position_ms"),
        payload = FieldCipher.decrypt(c.str("payload")),
    )
}

class FocusDao(private val db: AppDb) {

    /** The singleton pomodoro config; defaults are returned (and not written) when missing. */
    fun config(): FocusConfig = db.readableDatabase.rawQuery(
        "SELECT * FROM focus_meta WHERE id = ? LIMIT 1", arrayOf(ROW_ID)
    ).use { c ->
        if (!c.moveToFirst()) return FocusConfig()
        FocusConfig(
            workMs = c.long("work_ms"),
            shortBreakMs = c.long("short_break_ms"),
            longBreakMs = c.long("long_break_ms"),
            roundsBeforeLong = c.int("rounds_before_long"),
            goalRoundsPerDay = c.int("goal_rounds_per_day"),
        )
    }

    fun saveConfig(config: FocusConfig) {
        val values = ContentValues().apply {
            put("id", ROW_ID)
            put("work_ms", config.workMs)
            put("short_break_ms", config.shortBreakMs)
            put("long_break_ms", config.longBreakMs)
            put("rounds_before_long", config.roundsBeforeLong)
            put("goal_rounds_per_day", config.goalRoundsPerDay)
        }
        db.writableDatabase.insertWithOnConflict("focus_meta", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun put(session: FocusSession) {
        val values = ContentValues().apply {
            put("id", session.id)
            put("kind", session.phase.name)
            put("started_at", session.startedAtMs)
            put("ended_at", session.endedAtMs)
            put("planned_ms", session.plannedMs)
            put("actual_ms", session.actualMs)
            put("round_index", session.roundIndex)
            put("completed", if (session.completed) 1 else 0)
            put("note", FieldCipher.encrypt(session.note))
            put("created_at", session.createdAt)
        }
        db.writableDatabase.insertWithOnConflict("focus_sessions", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun byId(id: String): FocusSession? = db.readableDatabase.rawQuery(
        "SELECT * FROM focus_sessions WHERE id = ? LIMIT 1", arrayOf(id)
    ).use { c -> if (c.moveToFirst()) read(c) else null }

    fun sessionsBetween(fromMs: Long, toMs: Long, limit: Int = 5_000): List<FocusSession> =
        db.readableDatabase.rawQuery(
            "SELECT * FROM focus_sessions WHERE started_at >= ? AND started_at < ? " +
                "ORDER BY started_at ASC LIMIT ?",
            arrayOf(fromMs.toString(), toMs.toString(), limit.toString()),
        ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    fun allSessions(limit: Int = 5_000): List<FocusSession> = db.readableDatabase.rawQuery(
        "SELECT * FROM focus_sessions ORDER BY started_at ASC LIMIT ?", arrayOf(limit.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    /** Completed WORK blocks only (the streak/day summary input). */
    fun completedWorkSessions(limit: Int = 5_000): List<FocusSession> = db.readableDatabase.rawQuery(
        "SELECT * FROM focus_sessions WHERE kind = ? AND completed = 1 ORDER BY started_at ASC LIMIT ?",
        arrayOf(FocusPhase.WORK.name, limit.toString()),
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    private fun read(c: Cursor) = FocusSession(
        id = c.str("id"),
        phase = runCatching { FocusPhase.valueOf(c.str("kind")) }.getOrDefault(FocusPhase.WORK),
        startedAtMs = c.long("started_at"),
        endedAtMs = c.nlong("ended_at"),
        plannedMs = c.long("planned_ms"),
        actualMs = c.long("actual_ms"),
        roundIndex = c.int("round_index"),
        completed = c.int("completed") == 1,
        note = FieldCipher.decrypt(c.str("note")),
        createdAt = c.long("created_at"),
    )

    private companion object {
        const val ROW_ID = "current"
    }
}

class PetDao(private val db: AppDb) {

    fun pet(): Pet? = db.readableDatabase.rawQuery(
        "SELECT * FROM pet_state WHERE id = ? LIMIT 1", arrayOf(ROW_ID)
    ).use { c -> if (c.moveToFirst()) read(c) else null }

    fun save(pet: Pet) {
        val values = ContentValues().apply {
            put("id", ROW_ID)
            put("name", FieldCipher.encrypt(pet.name))
            put("species", pet.species)
            put("hunger", pet.hunger)
            put("mood", pet.mood)
            put("energy", pet.energy)
            put("stage", pet.stage.name)
            put("xp", pet.xp)
            put("room_theme", pet.roomTheme)
            put("last_tick_at", pet.lastTickAtMs)
            put("updated_at", pet.updatedAt)
        }
        db.writableDatabase.insertWithOnConflict("pet_state", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun insertEvent(event: PetEvent) {
        val values = ContentValues().apply {
            put("id", event.id)
            put("at_ms", event.atMs)
            put("kind", event.kind.name)
            put("actor_id", event.actorId)
            put("note", FieldCipher.encrypt(event.note))
            put("hunger_delta", event.hungerDelta)
            put("mood_delta", event.moodDelta)
            put("energy_delta", event.energyDelta)
            put("xp_delta", event.xpDelta)
        }
        db.writableDatabase.insertWithOnConflict("pet_events", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun events(limit: Int = 200): List<PetEvent> = db.readableDatabase.rawQuery(
        "SELECT * FROM pet_events ORDER BY at_ms DESC LIMIT ?", arrayOf(limit.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(readEvent(c)) } }

    private fun read(c: Cursor) = Pet(
        id = c.str("id"),
        name = FieldCipher.decrypt(c.str("name")),
        species = c.str("species"),
        hunger = c.int("hunger"),
        mood = c.int("mood"),
        energy = c.int("energy"),
        stage = runCatching { PetStage.valueOf(c.str("stage")) }.getOrDefault(PetStage.EGG),
        xp = c.int("xp"),
        roomTheme = c.str("room_theme"),
        lastTickAtMs = c.long("last_tick_at"),
        updatedAt = c.long("updated_at"),
    )

    private fun readEvent(c: Cursor) = PetEvent(
        id = c.str("id"),
        atMs = c.long("at_ms"),
        kind = runCatching { PetEventKind.valueOf(c.str("kind")) }.getOrDefault(PetEventKind.CHECK_IN),
        actorId = c.str("actor_id"),
        note = FieldCipher.decrypt(c.str("note")),
        hungerDelta = c.int("hunger_delta"),
        moodDelta = c.int("mood_delta"),
        energyDelta = c.int("energy_delta"),
        xpDelta = c.int("xp_delta"),
    )

    private companion object {
        const val ROW_ID = "current"
    }
}

class JourneyDao(private val db: AppDb) {

    fun save(journey: Journey) {
        val values = ContentValues().apply {
            put("id", journey.id)
            put("template_id", journey.templateId)
            put("state", journey.state.name)
            put("step_index", journey.stepIndex)
            put("cool_down_until", journey.coolDownUntilMs)
            put("started_at", journey.startedAtMs)
            put("completed_at", journey.completedAtMs)
            put("initiator_id", journey.initiatorId)
        }
        db.writableDatabase.insertWithOnConflict("journeys", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun byId(id: String): Journey? = db.readableDatabase.rawQuery(
        "SELECT * FROM journeys WHERE id = ? LIMIT 1", arrayOf(id)
    ).use { c -> if (c.moveToFirst()) read(c) else null }

    /** The in-progress journey (ACTIVE or waiting out its cool-down), newest first. */
    fun active(): Journey? = db.readableDatabase.rawQuery(
        "SELECT * FROM journeys WHERE state IN (?, ?) ORDER BY started_at DESC LIMIT 1",
        arrayOf(JourneyState.ACTIVE.name, JourneyState.COOLING.name),
    ).use { c -> if (c.moveToFirst()) read(c) else null }

    fun list(limit: Int = 200): List<Journey> = db.readableDatabase.rawQuery(
        "SELECT * FROM journeys ORDER BY started_at DESC LIMIT ?", arrayOf(limit.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    /** Upserts one answer row; the row id is stable per `(journeyId, stepIndex)`. */
    fun putStep(answer: JourneyAnswer, completedAtMs: Long? = null) {
        val values = ContentValues().apply {
            put("id", stepId(answer.journeyId, answer.stepIndex))
            put("journey_id", answer.journeyId)
            put("step_index", answer.stepIndex)
            put("answer_self", FieldCipher.encrypt(answer.answerSelf))
            put("answer_partner", FieldCipher.encrypt(answer.answerPartner))
            put("completed_at", completedAtMs)
        }
        db.writableDatabase.insertWithOnConflict("journey_steps", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun steps(journeyId: String): List<JourneyAnswer> = db.readableDatabase.rawQuery(
        "SELECT * FROM journey_steps WHERE journey_id = ? ORDER BY step_index ASC", arrayOf(journeyId)
    ).use { c -> buildList { while (c.moveToNext()) add(readStep(c)) } }

    fun stepsByJourney(limit: Int = 1_000): Map<String, List<JourneyAnswer>> =
        db.readableDatabase.rawQuery(
            "SELECT * FROM journey_steps ORDER BY journey_id ASC, step_index ASC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    val step = readStep(c)
                    put(step.journeyId, get(step.journeyId).orEmpty() + step)
                }
            }
        }

    fun addAffirmation(id: String, text: String, authorId: String, createdAt: Long) {
        val values = ContentValues().apply {
            put("id", id)
            put("text", FieldCipher.encrypt(text))
            put("author_id", authorId)
            put("created_at", createdAt)
        }
        db.writableDatabase.insertWithOnConflict("affirmations", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun affirmations(limit: Int = 1_000): List<Affirmation> = db.readableDatabase.rawQuery(
        "SELECT * FROM affirmations ORDER BY created_at DESC LIMIT ?", arrayOf(limit.toString())
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                add(
                    Affirmation(
                        id = c.str("id"),
                        text = FieldCipher.decrypt(c.str("text")),
                        authorId = c.str("author_id"),
                        createdAt = c.long("created_at"),
                    )
                )
            }
        }
    }

    private fun stepId(journeyId: String, stepIndex: Int): String = "$journeyId#$stepIndex"

    private fun read(c: Cursor) = Journey(
        id = c.str("id"),
        templateId = c.str("template_id"),
        state = runCatching { JourneyState.valueOf(c.str("state")) }.getOrDefault(JourneyState.ACTIVE),
        stepIndex = c.int("step_index"),
        coolDownUntilMs = c.nlong("cool_down_until"),
        startedAtMs = c.long("started_at"),
        completedAtMs = c.nlong("completed_at"),
        initiatorId = c.str("initiator_id"),
    )

    private fun readStep(c: Cursor) = JourneyAnswer(
        journeyId = c.str("journey_id"),
        stepIndex = c.int("step_index"),
        answerSelf = FieldCipher.decrypt(c.str("answer_self")),
        answerPartner = FieldCipher.decrypt(c.str("answer_partner")),
        completedAtMs = c.nlong("completed_at"),
    )
}

class AlbumDao(private val db: AppDb) {

    fun save(album: Album) {
        val values = ContentValues().apply {
            put("id", album.id)
            put("title", FieldCipher.encrypt(album.title))
            put("cover_item_id", album.coverItemId)
            put("author_id", album.authorId)
            put("created_at", album.createdAt)
            put("updated_at", album.updatedAt)
        }
        db.writableDatabase.insertWithOnConflict("albums", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun byId(id: String): Album? = db.readableDatabase.rawQuery(
        "SELECT * FROM albums WHERE id = ? LIMIT 1", arrayOf(id)
    ).use { c -> if (c.moveToFirst()) read(c) else null }

    fun list(limit: Int = 200): List<Album> = db.readableDatabase.rawQuery(
        "SELECT * FROM albums ORDER BY updated_at DESC LIMIT ?", arrayOf(limit.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    fun delete(id: String) {
        db.writableDatabase.delete("albums", "id = ?", arrayOf(id))
    }

    fun touch(id: String, updatedAt: Long) {
        val values = ContentValues().apply { put("updated_at", updatedAt) }
        db.writableDatabase.update("albums", values, "id = ?", arrayOf(id))
    }

    fun setCover(id: String, itemId: String?, updatedAt: Long) {
        val values = ContentValues().apply {
            put("cover_item_id", itemId)
            put("updated_at", updatedAt)
        }
        db.writableDatabase.update("albums", values, "id = ?", arrayOf(id))
    }

    fun addItem(item: AlbumItem) {
        val values = ContentValues().apply {
            put("id", item.id)
            put("album_id", item.albumId)
            put("file_path", item.filePath)
            put("caption", FieldCipher.encrypt(item.caption))
            put("taken_at", item.takenAtMs)
            put("taken_day", item.takenDay?.toString())
            put("width", item.width)
            put("height", item.height)
            put("created_at", item.createdAt)
        }
        db.writableDatabase.insertWithOnConflict("album_items", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun itemById(id: String): AlbumItem? = db.readableDatabase.rawQuery(
        "SELECT * FROM album_items WHERE id = ? LIMIT 1", arrayOf(id)
    ).use { c -> if (c.moveToFirst()) readItem(c) else null }

    fun items(albumId: String, limit: Int = 500): List<AlbumItem> = db.readableDatabase.rawQuery(
        "SELECT * FROM album_items WHERE album_id = ? ORDER BY taken_at DESC, created_at DESC LIMIT ?",
        arrayOf(albumId, limit.toString()),
    ).use { c -> buildList { while (c.moveToNext()) add(readItem(c)) } }

    fun allItems(limit: Int = 2_000): List<AlbumItem> = db.readableDatabase.rawQuery(
        "SELECT * FROM album_items ORDER BY taken_at DESC, created_at DESC LIMIT ?",
        arrayOf(limit.toString()),
    ).use { c -> buildList { while (c.moveToNext()) add(readItem(c)) } }

    fun itemsByAlbum(limit: Int = 2_000): Map<String, List<AlbumItem>> =
        db.readableDatabase.rawQuery(
            "SELECT * FROM album_items ORDER BY album_id ASC, taken_at DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    val item = readItem(c)
                    put(item.albumId, get(item.albumId).orEmpty() + item)
                }
            }
        }

    fun itemCount(albumId: String): Int = db.readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM album_items WHERE album_id = ?", arrayOf(albumId)
    ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    fun deleteItem(id: String) {
        db.writableDatabase.delete("album_items", "id = ?", arrayOf(id))
    }

    fun deleteItems(albumId: String) {
        db.writableDatabase.delete("album_items", "album_id = ?", arrayOf(albumId))
    }

    private fun read(c: Cursor) = Album(
        id = c.str("id"),
        title = FieldCipher.decrypt(c.str("title")),
        coverItemId = c.nstr("cover_item_id"),
        authorId = c.str("author_id"),
        createdAt = c.long("created_at"),
        updatedAt = c.long("updated_at"),
    )

    private fun readItem(c: Cursor) = AlbumItem(
        id = c.str("id"),
        albumId = c.str("album_id"),
        filePath = c.str("file_path"),
        caption = FieldCipher.decrypt(c.str("caption")),
        takenAtMs = c.nlong("taken_at"),
        takenDay = c.nstr("taken_day")?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
        width = c.int("width"),
        height = c.int("height"),
        createdAt = c.long("created_at"),
    )
}

class CapsuleDao(private val db: AppDb) {

    /**
     * The sealed-list projection: it does **not** select `letter`, so a sealed capsule can never
     * render (or leak) its letter through this path.
     */
    fun list(limit: Int = 1_000): List<Capsule> = db.readableDatabase.rawQuery(
        "SELECT id, title, unlock_date, unlock_at_ms, unlock_zone, media_path, media_kind, " +
            "author_id, created_at, opened_at FROM capsules ORDER BY unlock_date ASC LIMIT ?",
        arrayOf(limit.toString()),
    ).use { c -> buildList { while (c.moveToNext()) add(read(c, includeLetter = false)) } }

    /** Full read including letters; export-only (the user's own data). */
    fun all(limit: Int = 1_000): List<Capsule> = db.readableDatabase.rawQuery(
        "SELECT * FROM capsules ORDER BY unlock_date ASC LIMIT ?", arrayOf(limit.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c, includeLetter = true)) } }

    /** Full row including the letter; callers must have checked the unlock gate first. */
    fun byId(id: String): Capsule? = db.readableDatabase.rawQuery(
        "SELECT * FROM capsules WHERE id = ? LIMIT 1", arrayOf(id)
    ).use { c -> if (c.moveToFirst()) read(c, includeLetter = true) else null }

    /** Sealed capsules whose local unlock date has arrived (letters not selected). */
    fun due(today: LocalDate, limit: Int = 1_000): List<Capsule> = db.readableDatabase.rawQuery(
        "SELECT id, title, unlock_date, unlock_at_ms, unlock_zone, media_path, media_kind, " +
            "author_id, created_at, opened_at FROM capsules " +
            "WHERE unlock_date <= ? AND opened_at IS NULL ORDER BY unlock_date ASC LIMIT ?",
        arrayOf(today.toString(), limit.toString()),
    ).use { c -> buildList { while (c.moveToNext()) add(read(c, includeLetter = false)) } }

    fun save(capsule: Capsule) {
        val values = ContentValues().apply {
            put("id", capsule.id)
            put("title", FieldCipher.encrypt(capsule.title))
            put("letter", FieldCipher.encrypt(capsule.letter))
            put("unlock_date", capsule.unlockDate.toString())
            put("unlock_at_ms", capsule.unlockAtMs)
            put("unlock_zone", capsule.unlockZone)
            put("media_path", capsule.mediaPath)
            put("media_kind", capsule.mediaKind.name)
            put("author_id", capsule.authorId)
            put("created_at", capsule.createdAt)
            put("opened_at", capsule.openedAtMs)
        }
        db.writableDatabase.insertWithOnConflict("capsules", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Write-once: only the first call sets `opened_at` (the second is a no-op). */
    fun markOpened(id: String, atMs: Long): Boolean {
        val values = ContentValues().apply { put("opened_at", atMs) }
        return db.writableDatabase.update(
            "capsules", values, "id = ? AND opened_at IS NULL", arrayOf(id)
        ) > 0
    }

    fun delete(id: String) {
        db.writableDatabase.delete("capsules", "id = ?", arrayOf(id))
    }

    private fun read(c: Cursor, includeLetter: Boolean) = Capsule(
        id = c.str("id"),
        title = FieldCipher.decrypt(c.str("title")),
        letter = if (includeLetter) FieldCipher.decrypt(c.str("letter")) else "",
        unlockDate = runCatching { LocalDate.parse(c.str("unlock_date")) }.getOrNull() ?: LocalDate.now(),
        unlockAtMs = c.long("unlock_at_ms"),
        unlockZone = c.str("unlock_zone"),
        mediaPath = c.nstr("media_path"),
        mediaKind = runCatching { CapsuleMediaKind.valueOf(c.str("media_kind")) }
            .getOrDefault(CapsuleMediaKind.NONE),
        authorId = c.str("author_id"),
        createdAt = c.long("created_at"),
        openedAtMs = c.nlong("opened_at"),
    )
}

class SongDao(private val db: AppDb) {

    fun byId(id: String): Song? = db.readableDatabase.rawQuery(
        "SELECT * FROM songs WHERE id = ? LIMIT 1", arrayOf(id)
    ).use { c -> if (c.moveToFirst()) read(c) else null }

    fun byDate(date: LocalDate): Song? = db.readableDatabase.rawQuery(
        "SELECT * FROM songs WHERE date = ? LIMIT 1", arrayOf(date.toString())
    ).use { c -> if (c.moveToFirst()) read(c) else null }

    fun recent(limit: Int = 60): List<Song> = db.readableDatabase.rawQuery(
        "SELECT * FROM songs ORDER BY date DESC LIMIT ?", arrayOf(limit.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    fun all(limit: Int = 2_000): List<Song> = recent(limit)

    fun save(song: Song) {
        val values = ContentValues().apply {
            put("id", song.id)
            put("date", song.date.toString())
            put("title", FieldCipher.encrypt(song.title))
            put("artist", FieldCipher.encrypt(song.artist))
            put("note", FieldCipher.encrypt(song.note))
            put("media_ref", FieldCipher.encrypt(song.mediaRef))
            put("author_id", song.authorId)
            put("created_at", song.createdAt)
        }
        db.writableDatabase.insertWithOnConflict("songs", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun delete(id: String) {
        db.writableDatabase.delete("songs", "id = ?", arrayOf(id))
    }

    private fun read(c: Cursor) = Song(
        id = c.str("id"),
        date = runCatching { LocalDate.parse(c.str("date")) }.getOrNull() ?: LocalDate.now(),
        title = FieldCipher.decrypt(c.str("title")),
        artist = FieldCipher.decrypt(c.str("artist")),
        note = FieldCipher.decrypt(c.str("note")),
        mediaRef = FieldCipher.decrypt(c.str("media_ref")),
        authorId = c.str("author_id"),
        createdAt = c.long("created_at"),
    )
}

class PostcardDao(private val db: AppDb) {

    fun list(limit: Int = 200): List<Postcard> = db.readableDatabase.rawQuery(
        "SELECT * FROM postcards ORDER BY created_at DESC LIMIT ?", arrayOf(limit.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    fun all(limit: Int = 2_000): List<Postcard> = list(limit)

    fun byId(id: String): Postcard? = db.readableDatabase.rawQuery(
        "SELECT * FROM postcards WHERE id = ? LIMIT 1", arrayOf(id)
    ).use { c -> if (c.moveToFirst()) read(c) else null }

    fun save(postcard: Postcard) {
        val values = ContentValues().apply {
            put("id", postcard.id)
            put("kind", postcard.kind.name)
            put("duration_ms", postcard.durationMs)
            // Waveform is derived signal data (not prose): stored plain for list rendering.
            put("waveform", PostcardRules.encodeWaveform(postcard.waveform))
            put("media_path", postcard.mediaPath)
            put("thumb_path", postcard.thumbPath)
            put("caption", FieldCipher.encrypt(postcard.caption))
            put("author_id", postcard.authorId)
            put("created_at", postcard.createdAt)
            put("opened_at", postcard.openedAtMs)
        }
        db.writableDatabase.insertWithOnConflict("postcards", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Write-once `opened_at`; the second call is a no-op. */
    fun markOpened(id: String, atMs: Long): Boolean {
        val values = ContentValues().apply { put("opened_at", atMs) }
        return db.writableDatabase.update(
            "postcards", values, "id = ? AND opened_at IS NULL", arrayOf(id)
        ) > 0
    }

    fun delete(id: String) {
        db.writableDatabase.delete("postcards", "id = ?", arrayOf(id))
    }

    private fun read(c: Cursor) = Postcard(
        id = c.str("id"),
        kind = runCatching { PostcardKind.valueOf(c.str("kind")) }.getOrDefault(PostcardKind.VOICE),
        durationMs = c.long("duration_ms"),
        waveform = PostcardRules.decodeWaveform(c.str("waveform")),
        mediaPath = c.str("media_path"),
        thumbPath = c.nstr("thumb_path"),
        caption = FieldCipher.decrypt(c.str("caption")),
        authorId = c.str("author_id"),
        createdAt = c.long("created_at"),
        openedAtMs = c.nlong("opened_at"),
    )
}

class LockScreenDao(private val db: AppDb) {

    /** The persisted redaction mask; `DEFAULT_MASK` (hide everything) when the row is missing. */
    fun prefs(): LockPrefs = db.readableDatabase.rawQuery(
        "SELECT * FROM lock_screen_meta WHERE id = ? LIMIT 1", arrayOf(ROW_ID)
    ).use { c ->
        if (!c.moveToFirst()) return LockPrefs()
        LockPrefs(mask = c.int("mask"), updatedAtMs = c.long("updated_at"))
    }

    fun savePrefs(prefs: LockPrefs) {
        val values = ContentValues().apply {
            put("id", ROW_ID)
            put("mask", prefs.mask)
            put("updated_at", prefs.updatedAtMs)
        }
        db.writableDatabase.insertWithOnConflict("lock_screen_meta", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private companion object {
        const val ROW_ID = "current"
    }
}



