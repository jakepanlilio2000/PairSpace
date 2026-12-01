// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.pairspace.app.App
import com.pairspace.app.BuildConfig
import com.pairspace.app.core.FieldCipher
import com.pairspace.app.core.FieldValue
import com.pairspace.app.core.Logx
import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.backup.BackupCrypto
import com.pairspace.app.domain.backup.BackupEntryKind
import com.pairspace.app.domain.backup.BackupEntrySource
import com.pairspace.app.domain.backup.BackupFieldColumns
import com.pairspace.app.domain.backup.BackupFormat
import com.pairspace.app.domain.backup.BackupManifestCodec
import com.pairspace.app.domain.backup.BackupPaths
import com.pairspace.app.domain.backup.FieldEnvelope
import com.pairspace.app.features.media.MediaKind
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * The Android snapshot layer of the encrypted backup (`G §1.6`–§1.8).
 *
 * `VACUUM INTO` (Android 11+) or a checkpointed copy (API 29) produces one consistent SQLite file
 * in a staging directory. Every `FieldCipher` cell is then rewritten from the device-bound
 * `enc:v1:` envelope into the passphrase-derived `benc:v1:` envelope, because the Keystore key
 * cannot leave this phone — without that rewrite an archive would restore undecryptable prose.
 * Path-bearing columns are rewritten to archive-relative entries, the snapshot is verified with
 * `PRAGMA integrity_check`, and only then is the manifest (with per-entry SHA-256) built.
 */
object BackupSnapshot {

    const val ROOT_STORE_PHOTOS = "store/photos"
    val MEDIA_ROOTS = listOf(ROOT_STORE_PHOTOS, "albums", "capsules", "postcards", "doodles")

    data class Snapshot(
        val stagingDir: File,
        val manifest: BackupManifestCodec.BackupManifest,
        val entries: List<BackupEntrySource>,
        val databaseFile: File,
    ) {
        val totalBytes: Long get() = entries.sumOf { it.size }
    }

    /** Builds the snapshot in [stagingDir]; the caller deletes the directory in a `finally`. */
    fun prepare(
        context: Context,
        app: App,
        stagingDir: File,
        keys: BackupCrypto.ArchiveKeys,
    ): Outcome<Snapshot> {
        if (!stagingDir.exists() && !stagingDir.mkdirs()) {
            return Outcome.Err(BackupFormat.ERR_IO, "Could not create the backup staging area.")
        }
        val snapshot = File(stagingDir, AppDb.NAME)
        val created = createSnapshot(app, snapshot)
        if (created is Outcome.Err) return created
        return runCatching {
            SQLiteDatabase.openDatabase(snapshot.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                val userVersion = userVersion(db)
                if (userVersion != AppDb.VERSION) {
                    return Outcome.Err("schema_snapshot", "The snapshot has an unexpected schema version.")
                }
                val migrate = migrateFields(db, keys)
                if (migrate is Outcome.Err) return migrate
                migratePaths(db, context.filesDir.absolutePath)
                db.execSQL("VACUUM")
                if (integrityCheck(db) != "ok") {
                    return Outcome.Err("integrity_check", "The snapshot database is not consistent.")
                }
                val tables = AppDb.TABLES
                val missing = tables.filter { !tableExists(db, it) }
                if (missing.isNotEmpty()) {
                    return Outcome.Err("schema_snapshot", "The snapshot is missing tables: $missing")
                }
                val counts = LinkedHashMap<String, Int>()
                for (table in tables) counts[table] = count(db, table)
                buildSnapshot(context, app, stagingDir, snapshot, tables, counts)
            }
        }.getOrElse {
            Logx.w("Backup: could not prepare the snapshot", it)
            Outcome.Err(BackupFormat.ERR_IO, "Could not prepare the backup snapshot.")
        }
    }

    // ------------------------------------------------------------------ snapshot copy

    private fun createSnapshot(app: App, target: File): Outcome<Unit> {
        if (target.exists()) target.delete()
        val direct = runCatching {
            app.db.writableDatabase.execSQL("VACUUM INTO ?", arrayOf(target.absolutePath))
        }
        if (direct.isSuccess && target.isFile && target.length() > 0) return Outcome.Ok(Unit)
        // API 29 fallback: checkpoint the WAL, then copy the single consistent database file.
        return runCatching {
            app.db.writableDatabase.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
            val source = app.db.writableDatabase.path ?: return Outcome.Err(BackupFormat.ERR_IO, "No database path.")
            FileInputStream(source).use { input ->
                FileOutputStream(target).use { output -> input.copyTo(output) }
            }
            if (!target.isFile || target.length() == 0L) {
                return Outcome.Err(BackupFormat.ERR_IO, "Could not snapshot the database.")
            }
            Outcome.Ok(Unit)
        }.getOrElse { Outcome.Err(BackupFormat.ERR_IO, "Could not snapshot the database.") }
    }

    // ------------------------------------------------------------- field migration

    private fun migrateFields(db: SQLiteDatabase, keys: BackupCrypto.ArchiveKeys): Outcome<Unit> {
        var lost = 0
        for (group in BackupFieldColumns.ALL) {
            for (column in group.columns) {
                val updates = ArrayList<Pair<Long, String>>()
                db.rawQuery(
                    "SELECT rowid, \"$column\" FROM \"${group.table}\"",
                    null,
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        if (cursor.isNull(1)) continue
                        val stored = cursor.getString(1)
                        val wrapped = when (val value = FieldCipher.decryptStrict(stored)) {
                            is FieldValue.Plain -> if (value.text.isEmpty()) "" else {
                                FieldEnvelope.wrap(keys, group.table, column, value.text)
                            }
                            is FieldValue.Encrypted -> FieldEnvelope.wrap(keys, group.table, column, value.text)
                            FieldValue.Undecryptable -> {
                                lost++
                                null
                            }
                        } ?: continue
                        updates.add(cursor.getLong(0) to wrapped)
                    }
                }
                for ((rowid, value) in updates) {
                    val values = ContentValues().apply { put(column, value) }
                    db.update(group.table, values, "rowid=?", arrayOf(rowid.toString()))
                }
            }
        }
        if (lost > 0) {
            return Outcome.Err(
                BackupFormat.ERR_FIELD_KEY_LOST,
                "$lost values cannot be read on this phone; the Keystore key is gone.",
            )
        }
        return Outcome.Ok(Unit)
    }

    private fun migratePaths(db: SQLiteDatabase, filesRoot: String) {
        for ((table, column) in BackupPaths.PATH_COLUMNS) {
            val updates = ArrayList<Pair<Long, String>>()
            db.rawQuery("SELECT rowid, \"$column\" FROM \"$table\"", null).use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.isNull(1)) continue
                    val stored = cursor.getString(1)
                    val rewritten = BackupPaths.toArchiveCell(column, stored, filesRoot)
                    if (rewritten != stored) updates.add(cursor.getLong(0) to rewritten)
                }
            }
            for ((rowid, value) in updates) {
                val values = ContentValues().apply { put(column, value) }
                db.update(table, values, "rowid=?", arrayOf(rowid.toString()))
            }
        }
    }

    // -------------------------------------------------------------------- manifest

    private fun buildSnapshot(
        context: Context,
        app: App,
        stagingDir: File,
        database: File,
        tables: List<String>,
        counts: Map<String, Int>,
    ): Outcome<Snapshot> {
        val filesRoot = context.filesDir.absolutePath
        val fileRows = ArrayList<BackupManifestCodec.FileInfo>()
        val fileSources = ArrayList<BackupEntrySource>()
        for (root in MEDIA_ROOTS) {
            val directory = File(context.filesDir, root)
            if (!directory.isDirectory) continue
            val files = directory.walkTopDown().filter { it.isFile }.sortedBy { it.absolutePath }.toList()
            for (file in files) {
                val entry = BackupPaths.toEntry(file.absolutePath, filesRoot) as? Outcome.Ok
                    ?: continue
                val relative = entry.value
                val size = file.length()
                val hash = sha256(file)
                fileRows.add(BackupManifestCodec.FileInfo(relative, size, hash))
                fileSources.add(
                    BackupEntrySource(relative, BackupEntryKind.FILE, size, hash) { FileInputStream(file) },
                )
            }
        }
        fileRows.sortBy { it.entry }
        fileSources.sortBy { it.entry }

        val databaseHash = sha256(database)
        val databaseSize = database.length()
        val settingsPrefs = jsonToMap(app.settings.backupJson())
        val betaPrefs = jsonToMap(runCatching { app.beta.exportAll() }.getOrElse { JSONObject() })
        val manifest = BackupManifestCodec.BackupManifest(
            createdAt = System.currentTimeMillis(),
            app = BackupManifestCodec.AppInfo(
                name = "PairSpace",
                versionName = BuildConfig.VERSION_NAME,
                versionCode = BuildConfig.VERSION_CODE,
                schemaVersion = AppDb.VERSION,
            ),
            schemaVersion = AppDb.VERSION,
            database = BackupManifestCodec.DatabaseInfo(
                entry = AppDb.NAME,
                schemaVersion = AppDb.VERSION,
                size = databaseSize,
                sha256 = databaseHash,
                integrityCheck = "ok",
                tables = tables,
            ),
            files = fileRows,
            prefs = listOf(
                BackupManifestCodec.PrefsBlock("pairspace_settings", settingsPrefs),
                BackupManifestCodec.PrefsBlock("pairspace_beta", betaPrefs),
            ),
            fieldColumns = BackupFieldColumns.ALL,
            counts = counts,
            omitted = listOf(
                "backend_token",
                "app_lock_unlocked_at",
                "app_lock_backgrounded_at",
            ),
        )
        val entries = ArrayList<BackupEntrySource>(fileSources.size + 1)
        entries.add(
            BackupEntrySource(AppDb.NAME, BackupEntryKind.DATABASE, databaseSize, databaseHash) {
                FileInputStream(database)
            },
        )
        entries.addAll(fileSources)
        return Outcome.Ok(Snapshot(stagingDir, manifest, entries, database))
    }

    /** Flat `name -> value` map of the allowlisted settings object (for the manifest). */
    private fun jsonToMap(json: JSONObject): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        for (key in json.keys()) map[key] = json.opt(key)
        return map
    }

    // ----------------------------------------------------------------- sqlite helpers

    private fun userVersion(db: SQLiteDatabase): Int = db.rawQuery("PRAGMA user_version", null).use {
        if (it.moveToFirst()) it.getInt(0) else -1
    }

    private fun integrityCheck(db: SQLiteDatabase): String =
        db.rawQuery("PRAGMA integrity_check", null).use {
            if (it.moveToFirst()) it.getString(0) else "unknown"
        }

    private fun tableExists(db: SQLiteDatabase, table: String): Boolean =
        db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table)).use {
            it.moveToFirst()
        }

    private fun count(db: SQLiteDatabase, table: String): Int =
        db.rawQuery("SELECT COUNT(*) FROM \"$table\"", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    fun sha256(file: File): String = FileInputStream(file).use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** True when the entry is a media root the archive knows (used by restore validation). */
    fun isKnownEntry(entry: String): Boolean =
        entry == AppDb.NAME || MEDIA_ROOTS.any { entry.startsWith("$it/") } || entry == "prefs.json"

    /** The media kinds whose directories the archive carries. */
    fun mediaKinds(): List<MediaKind> = MediaKind.entries
}
