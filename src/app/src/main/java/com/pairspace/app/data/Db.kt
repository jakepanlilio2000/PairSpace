// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.pairspace.app.core.FieldCipher
import com.pairspace.app.core.Logx
import com.pairspace.app.domain.CheckIn
import com.pairspace.app.domain.Couple
import com.pairspace.app.domain.Gender
import com.pairspace.app.domain.InboxItem
import com.pairspace.app.domain.InboxKind
import com.pairspace.app.domain.LocationPoint
import com.pairspace.app.domain.Memory
import com.pairspace.app.domain.Message
import com.pairspace.app.domain.MessageKind
import com.pairspace.app.domain.MessageState
import com.pairspace.app.domain.Countdown
import com.pairspace.app.domain.CycleDayEntry
import com.pairspace.app.domain.CycleMeta
import com.pairspace.app.domain.FlowIntensity
import com.pairspace.app.domain.Partner
import com.pairspace.app.domain.PlaceAlert
import com.pairspace.app.domain.RelationshipType
import com.pairspace.app.domain.Story
import com.pairspace.app.domain.User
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
     */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        Logx.w("Upgrading database ${NAME} from v$oldVersion to v$newVersion (non-destructive)")
        if (oldVersion < 2) createV2Schema(db)
        if (oldVersion < 3) createV3Schema(db)
        if (oldVersion < 4) createV4Schema(db)
        if (oldVersion < 5) createV5Schema(db)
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
    }

    /** Creates every table/index that is missing. Safe to call on an existing database. */
    private fun createSchema(db: SQLiteDatabase) {
        createV2Schema(db)
        createV3Schema(db)
        createV4Schema(db)
        createV5Schema(db)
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
         */
        const val VERSION = 5

        internal val TABLES = listOf(
            "users", "couples", "messages", "memories", "stories", "places",
            "locations", "checkins", "inbox", "outbox",
            "trips", "trip_places", "pinned_status", "countdowns", "cycle_days", "cycle_meta",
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



