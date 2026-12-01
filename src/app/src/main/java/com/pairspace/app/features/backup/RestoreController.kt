// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.backup

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.pairspace.app.App
import com.pairspace.app.core.FieldCipher
import com.pairspace.app.core.Logx
import com.pairspace.app.core.Outcome
import com.pairspace.app.data.AppDb
import com.pairspace.app.data.BackupSnapshot
import com.pairspace.app.domain.backup.BackupArchiveReader
import com.pairspace.app.domain.backup.BackupCrypto
import com.pairspace.app.domain.backup.BackupFieldColumns
import com.pairspace.app.domain.backup.BackupFormat
import com.pairspace.app.domain.backup.BackupManifestCodec
import com.pairspace.app.domain.backup.BackupPaths
import com.pairspace.app.domain.backup.FieldEnvelope
import com.pairspace.app.features.system.RestoreGuard
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.UUID

/**
 * Restore pipeline (`G §1.10`): stage → verify → atomic rename swap → smoke read → cleanup.
 *
 * The live data is only replaced by same-filesystem `rename()` inside `filesDir`; the previous
 * database and media directories are kept in `pre-restore-<uuid>` until the post-swap smoke read
 * succeeds. A durable [RestoreGuard] marker makes an interrupted swap recoverable on the next
 * start. The archive's `benc:v1` field envelopes are re-encrypted under this device's
 * `FieldCipher`, and path cells are rewritten to this install's `filesDir`.
 */
object RestoreController {

    private val ROOTS = BackupSnapshot.MEDIA_ROOTS

    fun restore(
        context: Context,
        input: InputStream,
        passphrase: CharArray,
        onProgress: (String) -> Unit = {},
    ): Outcome<BackupManifestCodec.BackupManifest> {
        if (passphrase.isEmpty()) return Outcome.Err(BackupFormat.ERR_WRONG_PASSPHRASE, "Enter the backup passphrase.")
        val app = context.applicationContext as App
        val backupRoot = File(context.applicationContext.filesDir, "backup").apply { mkdirs() }
        val staging = File(backupRoot, "staging-${UUID.randomUUID()}")
        val preRestore = File(backupRoot, "pre-restore-${UUID.randomUUID()}")
        var keys: BackupCrypto.ArchiveKeys? = null
        var swapped = false
        var success = false
        try {
            if (!RestoreGuard.begin(context, staging.name, preRestore.name)) {
                return Outcome.Err("backup_busy", "Another restore is already in progress.")
            }
            onProgress("Reading the archive…")
            val headerBytes = readExactly(input, BackupFormat.HEADER_BYTES)
                ?: return Outcome.Err(BackupFormat.ERR_TRUNCATED, "This file ends before the backup does.")
            val parsedHeader = when (val parsed = BackupFormat.readHeader(headerBytes)) {
                is Outcome.Err -> return parsed
                is Outcome.Ok -> parsed.value
            }
            val derived = BackupCrypto.deriveKeys(passphrase, parsedHeader.header.salt, parsedHeader.header.iterations)
            keys = derived
            val verified = BackupCrypto.verifyHeader(headerBytes, derived)
            if (verified is Outcome.Err) return verified

            val reader = BackupArchiveReader(
                SequenceInputStream(java.io.ByteArrayInputStream(headerBytes), input),
                derived,
            )
            if (reader.readHeader() is Outcome.Err) return Outcome.Err(BackupFormat.ERR_BAD_HEADER, "The backup header is unreadable.")
            val manifest = when (val read = reader.readManifest()) {
                is Outcome.Err -> return read
                is Outcome.Ok -> read.value
            }
            if (manifest.schemaVersion > AppDb.VERSION) {
                return Outcome.Err(BackupFormat.ERR_BACKUP_TOO_NEW, "This backup was made by a newer app version.")
            }
            if (!staging.mkdirs() && !staging.isDirectory) {
                return Outcome.Err(BackupFormat.ERR_IO, "Could not create the restore staging area.")
            }
            RestoreGuard.mark(context, staging.name, preRestore.name, 1)
            var written = 0
            val readEntries = reader.forEachEntry { entry, stream ->
                if (!BackupSnapshot.isKnownEntry(entry.entry)) {
                    return@forEachEntry Outcome.Err(BackupFormat.ERR_BAD_ENTRY, "The backup holds an unknown entry.")
                }
                val target = File(staging, entry.entry)
                target.parentFile?.mkdirs()
                FileOutputStream(target).use { output -> stream.copyTo(output) }
                written++
                Outcome.Ok(Unit)
            }
            if (readEntries is Outcome.Err) {
                return readEntries
            }
            if (written != 1 + manifest.files.size) {
                return Outcome.Err(BackupFormat.ERR_MISSING_ENTRY, "The backup is missing entries.")
            }
            RestoreGuard.mark(context, staging.name, preRestore.name, RestoreGuard.PHASE_STAGED)

            onProgress("Checking the snapshot…")
            val stagingDb = File(staging, AppDb.NAME)
            if (!stagingDb.isFile) return Outcome.Err(BackupFormat.ERR_MISSING_ENTRY, "The backup has no database.")
            if (parsedHeader.header.totalPayloadLength < 0) return Outcome.Err(BackupFormat.ERR_BAD_HEADER, "Bad payload length.")

            val migrated = migrateDatabase(stagingDb, derived, context.filesDir.absolutePath, manifest)
            if (migrated is Outcome.Err) return migrated
            RestoreGuard.mark(context, staging.name, preRestore.name, RestoreGuard.PHASE_VERIFIED)

            onProgress("Replacing your data…")
            preRestore.mkdirs()
            writePreRestorePrefs(context, app, preRestore)
            RestoreGuard.mark(context, staging.name, preRestore.name, RestoreGuard.PHASE_SWAPPING)
            app.db.close()
            swapped = true
            val swap = swapIn(context, staging, preRestore)
            if (swap is Outcome.Err) {
                rollback(context, app, preRestore)
                return swap
            }
            restorePrefs(app, manifest)
            app.reopenDatabase()
            RestoreGuard.mark(context, staging.name, preRestore.name, RestoreGuard.PHASE_DONE)
            val smoke = smokeRead(app)
            if (smoke is Outcome.Err) {
                rollback(context, app, preRestore)
                return Outcome.Err("restore_rolled_back", "The restored data could not be opened; your previous data is back.")
            }
            preRestore.deleteRecursively()
            staging.deleteRecursively()
            RestoreGuard.clear(context)
            success = true
            onProgress("Done")
            return Outcome.Ok(manifest)
        } catch (t: Throwable) {
            Logx.w("Restore: pipeline failed", t)
            if (swapped) runCatching { rollback(context, app, preRestore) }
            return Outcome.Err(BackupFormat.ERR_IO, "The restore did not finish (${t.javaClass.simpleName}).")
        } finally {
            passphrase.fill('\u0000')
            keys?.wipe()
            if (!success) {
                // A failed restore leaves no staging tree and no marker: the live data continues
                // to be the authority and a retry must not answer "backup_busy".
                runCatching { staging.deleteRecursively() }
                runCatching { preRestore.deleteRecursively() }
                RestoreGuard.clear(context)
            }
        }
    }

    // ------------------------------------------------------------------ migration

    private fun migrateDatabase(
        database: File,
        keys: BackupCrypto.ArchiveKeys,
        filesRoot: String,
        manifest: BackupManifestCodec.BackupManifest,
    ): Outcome<Unit> = runCatching {
        SQLiteDatabase.openDatabase(database.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            val userVersion = db.rawQuery("PRAGMA user_version", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }
            if (userVersion > AppDb.VERSION) return Outcome.Err(BackupFormat.ERR_BACKUP_TOO_NEW, "The snapshot schema is newer than this app.")
            for (group in BackupFieldColumns.ALL) {
                for (column in group.columns) {
                    val updates = ArrayList<Pair<Long, String>>()
                    var failure: Outcome.Err? = null
                    db.rawQuery("SELECT rowid, \"$column\" FROM \"${group.table}\"", null).use { cursor ->
                        while (cursor.moveToNext()) {
                            if (cursor.isNull(1)) continue
                            val stored = cursor.getString(1)
                            val plain = when {
                                stored.isEmpty() -> ""
                                FieldEnvelope.isEnvelope(stored) -> {
                                    when (val unwrapped = FieldEnvelope.unwrap(keys, group.table, column, stored)) {
                                        is Outcome.Err -> {
                                            failure = unwrapped
                                            ""
                                        }
                                        is Outcome.Ok -> unwrapped.value
                                    }
                                }
                                FieldCipher.isEncrypted(stored) -> {
                                    failure = Outcome.Err(
                                        BackupFormat.ERR_UNSUPPORTED_ENVELOPE,
                                        "This backup holds a value this app cannot re-encrypt.",
                                    )
                                    ""
                                }
                                else -> stored
                            }
                            if (failure != null) break
                            val target = if (plain.isEmpty()) "" else FieldCipher.encrypt(plain)
                            updates.add(cursor.getLong(0) to target)
                        }
                    }
                    failure?.let { return it }
                    for ((rowid, value) in updates) {
                        db.update(group.table, ContentValues().apply { put(column, value) }, "rowid=?", arrayOf(rowid.toString()))
                    }
                }
            }
            for ((table, column) in BackupPaths.PATH_COLUMNS) {
                val updates = ArrayList<Pair<Long, String>>()
                db.rawQuery("SELECT rowid, \"$column\" FROM \"$table\"", null).use { cursor ->
                    while (cursor.moveToNext()) {
                        if (cursor.isNull(1)) continue
                        val stored = cursor.getString(1)
                        val target = BackupPaths.fromArchiveCell(column, stored, filesRoot)
                        if (target != stored) updates.add(cursor.getLong(0) to target)
                    }
                }
                for ((rowid, value) in updates) {
                    db.update(table, ContentValues().apply { put(column, value) }, "rowid=?", arrayOf(rowid.toString()))
                }
            }
            db.execSQL("VACUUM")
            val integrity = db.rawQuery("PRAGMA integrity_check", null).use { if (it.moveToFirst()) it.getString(0) else "unknown" }
            if (integrity != "ok") return Outcome.Err("integrity_check", "The restored database is not consistent.")
            val missing = AppDb.TABLES.filter { table ->
                db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table)).use { it.moveToFirst() }
                    .not()
            }
            if (missing.isNotEmpty()) return Outcome.Err("schema_snapshot", "The backup is missing tables: $missing")
            val drifted = manifest.counts.entries.firstOrNull { (table, expected) ->
                runCatching {
                    db.rawQuery("SELECT COUNT(*) FROM \"$table\"", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }
                }.getOrDefault(expected) != expected
            }
            if (drifted != null && !manifest.counts.isEmpty()) {
                Logx.d("Restore: row count for ${drifted.key} differs from the manifest; continuing")
            }
            Outcome.Ok(Unit)
        }
    }.getOrElse {
        Logx.w("Restore: could not migrate the snapshot", it)
        Outcome.Err(BackupFormat.ERR_IO, "The backup database could not be migrated.")
    }

    // ----------------------------------------------------------------------- swap

    private fun swapIn(context: Context, staging: File, preRestore: File): Outcome<Unit> {
        val filesDir = context.applicationContext.filesDir
        val liveDb = File(filesDir, AppDb.NAME)
        val keptDb = File(preRestore, AppDb.NAME)
        if (!move(liveDb, keptDb)) return Outcome.Err("restore_failed", "Could not move the live database aside.")
        if (!move(File(staging, AppDb.NAME), liveDb)) return Outcome.Err("restore_failed", "Could not install the restored database.")
        for (root in ROOTS) {
            val live = File(filesDir, root)
            val kept = File(preRestore, root.replace('/', '_'))
            val staged = File(staging, root)
            if (live.exists() && !move(live, kept)) {
                return Outcome.Err("restore_failed", "Could not move live $root aside.")
            }
            if (staged.exists()) {
                live.parentFile?.mkdirs()
                if (!move(staged, live)) return Outcome.Err("restore_failed", "Could not install restored $root.")
            }
        }
        return Outcome.Ok(Unit)
    }

    private fun rollback(context: Context, app: App, preRestore: File) {
        runCatching {
            val filesDir = context.applicationContext.filesDir
            val liveDb = File(filesDir, AppDb.NAME)
            val keptDb = File(preRestore, AppDb.NAME)
            if (keptDb.isFile) {
                liveDb.delete()
                move(keptDb, liveDb)
            }
            for (root in ROOTS) {
                val live = File(filesDir, root)
                val kept = File(preRestore, root.replace('/', '_'))
                if (kept.exists()) {
                    live.deleteRecursively()
                    live.parentFile?.mkdirs()
                    move(kept, live)
                }
            }
            restorePreRestorePrefs(context, app, preRestore)
            app.reopenDatabase()
        }.onFailure { Logx.w("Restore: rollback failed", it) }
        preRestore.deleteRecursively()
        RestoreGuard.clear(context)
    }

    private fun move(from: File, to: File): Boolean {
        if (!from.exists()) return true
        to.parentFile?.mkdirs()
        if (from.renameTo(to)) return true
        return runCatching {
            if (from.isDirectory) from.copyRecursively(to, overwrite = true) else from.copyTo(to, overwrite = true)
            from.deleteRecursively()
        }.getOrDefault(false)
    }

    // -------------------------------------------------------------------- prefs

    private fun writePreRestorePrefs(context: Context, app: App, preRestore: File) {
        runCatching {
            val json = JSONObject()
                .put("settings", app.settings.backupJson())
                .put("beta", app.beta.exportAll())
            File(preRestore, "prefs.json").writeText(json.toString())
        }
    }

    private fun restorePreRestorePrefs(context: Context, app: App, preRestore: File) {
        val file = File(preRestore, "prefs.json")
        if (!file.isFile) return
        val json = JSONObject(file.readText())
        json.optJSONObject("settings")?.let {
            app.settings.restoreBackupJson(it, com.pairspace.app.features.security.AppLock.isAvailable(context))
        }
        json.optJSONObject("beta")?.let { app.beta.importAll(it) }
    }

    private fun restorePrefs(app: App, manifest: BackupManifestCodec.BackupManifest) {
        val settings = manifest.prefs.firstOrNull { it.name == "pairspace_settings" }
        if (settings != null) {
            val json = JSONObject()
            for ((key, value) in settings.entries) json.put(key, value)
            val available = runCatching { com.pairspace.app.features.security.AppLock.isAvailable(app) }.getOrDefault(false)
            app.settings.restoreBackupJson(json, available)
        }
        val beta = manifest.prefs.firstOrNull { it.name == "pairspace_beta" }
        if (beta != null) {
            val json = JSONObject()
            for ((module, value) in beta.entries) {
                if (value is Map<*, *>) {
                    val body = JSONObject()
                    for ((key, item) in value) if (key is String) body.put(key, item)
                    json.put(module, body)
                }
            }
            runCatching { app.beta.importAll(json) }
        }
    }

    // ------------------------------------------------------------------- smoke

    private fun smokeRead(app: App): Outcome<Unit> = runCatching {
        app.db.readableDatabase.rawQuery("SELECT COUNT(*) FROM ${AppDb.TABLES.first()}", null).use { cursor ->
            if (!cursor.moveToFirst()) return Outcome.Err("restore_failed", "The restored database is empty.")
        }
        runCatching { app.repos.currentUser() }
        Outcome.Ok(Unit)
    }.getOrElse { Outcome.Err("restore_failed", "The restored database could not be opened.") }

    private fun readExactly(input: InputStream, count: Int): ByteArray? {
        val buffer = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buffer, offset, count - offset)
            if (read < 0) return null
            offset += read
        }
        return buffer
    }
}
