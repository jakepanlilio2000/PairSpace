// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain.backup

import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.Json

/**
 * The archive manifest (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §1.4), pure JVM.
 *
 * The manifest is written first, inside the authenticated chunk stream. It lists the database
 * snapshot, every media file (relative entry, size, SHA-256), the preference snapshots, the
 * field-encryption column inventory and display-only counts. Required members are validated;
 * unknown members are ignored for forward compatibility; `files` must be sorted by entry and
 * unique, and every entry must be a relative POSIX path.
 */
object BackupManifestCodec {

    const val FORMAT: String = "pairspace.backup.v1"

    data class AppInfo(
        val name: String = "PairSpace",
        val versionName: String = "",
        val versionCode: Int = 0,
        val schemaVersion: Int = 0,
    )

    data class DatabaseInfo(
        val entry: String = BackupPaths.DB_ENTRY,
        val schemaVersion: Int = 0,
        val size: Long = 0L,
        val sha256: String = "",
        val integrityCheck: String = "ok",
        val tables: List<String> = emptyList(),
    )

    data class FileInfo(val entry: String, val size: Long, val sha256: String)

    data class PrefsBlock(val name: String, val entries: Map<String, Any?>)

    data class FieldColumn(val table: String, val columns: List<String>)

    data class BackupManifest(
        val createdAt: Long,
        val app: AppInfo,
        val schemaVersion: Int,
        val database: DatabaseInfo,
        val files: List<FileInfo>,
        val prefs: List<PrefsBlock>,
        val fieldColumns: List<FieldColumn>,
        val counts: Map<String, Int>,
        val omitted: List<String>,
        val packageName: String = "com.pairspace.app",
        val filesRoot: String = "files",
    )

    fun encode(manifest: BackupManifest): String {
        val root = linkedMapOf<String, Any?>(
            "format" to FORMAT,
            "createdAt" to manifest.createdAt,
            "app" to linkedMapOf(
                "name" to manifest.app.name,
                "versionName" to manifest.app.versionName,
                "versionCode" to manifest.app.versionCode,
                "schemaVersion" to manifest.app.schemaVersion,
            ),
            "source" to linkedMapOf("package" to manifest.packageName, "filesRoot" to manifest.filesRoot),
            "database" to linkedMapOf(
                "entry" to manifest.database.entry,
                "schemaVersion" to manifest.database.schemaVersion,
                "size" to manifest.database.size,
                "sha256" to manifest.database.sha256,
                "integrityCheck" to manifest.database.integrityCheck,
                "tables" to manifest.database.tables,
            ),
            "fieldEncryption" to linkedMapOf(
                "envelope" to "benc:v1",
                "columns" to manifest.fieldColumns.map { column ->
                    linkedMapOf("table" to column.table, "columns" to column.columns)
                },
            ),
            "prefs" to manifest.prefs.map { block ->
                linkedMapOf("name" to block.name, "entries" to block.entries)
            },
            "files" to manifest.files.sortedBy { it.entry }.map { file ->
                linkedMapOf("entry" to file.entry, "size" to file.size, "sha256" to file.sha256)
            },
            "counts" to manifest.counts,
            "omitted" to manifest.omitted,
            "passphrase" to linkedMapOf(
                "kdf" to "pbkdf2-hmac-sha256",
                "iterations" to BackupFormat.WRITE_ITERATIONS,
                "normalization" to "NFC",
            ),
        )
        return Json.encode(root)
    }

    /** Strict decode: missing required members are `manifest_invalid`, unknown members ignored. */
    fun decode(raw: String): Outcome<BackupManifest> {
        val root = runCatching { Json.parseObject(raw) }.getOrElse {
            return Outcome.Err(BackupFormat.ERR_MANIFEST_INVALID, "The backup manifest is not readable.")
        }
        if (root["format"] != FORMAT) {
            return Outcome.Err(BackupFormat.ERR_MANIFEST_INVALID, "The backup manifest format is unknown.")
        }
        val createdAt = (root["createdAt"] as? Long) ?: return invalid("creation time")
        val app = root["app"] as? Map<*, *> ?: return invalid("app")
        val database = root["database"] as? Map<*, *> ?: return invalid("database")
        val files = root["files"] as? List<*> ?: return invalid("files")
        val prefs = root["prefs"] as? List<*> ?: return invalid("prefs")
        val fieldEncryption = root["fieldEncryption"] as? Map<*, *> ?: return invalid("fieldEncryption")

        val entry = database["entry"] as? String ?: return invalid("database.entry")
        if (!BackupPaths.isSafeEntry(entry)) return invalid("database.entry")
        val schemaVersion = (database["schemaVersion"] as? Long)?.toInt() ?: return invalid("database.schemaVersion")
        val dbSize = (database["size"] as? Long) ?: return invalid("database.size")
        val dbSha = database["sha256"] as? String ?: return invalid("database.sha256")
        if (!isHex64(dbSha)) return invalid("database.sha256")

        val fileInfos = ArrayList<FileInfo>(files.size)
        val seen = mutableSetOf<String>()
        for (raw in files) {
            val item = raw as? Map<*, *> ?: return invalid("files[]")
            val fileEntry = item["entry"] as? String ?: return invalid("files[].entry")
            if (!BackupPaths.isSafeEntry(fileEntry)) return invalid("files[].entry")
            if (!seen.add(fileEntry)) return Outcome.Err(BackupFormat.ERR_DUPLICATE_ENTRY, "The manifest lists one file twice.")
            val size = (item["size"] as? Long) ?: return invalid("files[].size")
            val sha = item["sha256"] as? String ?: return invalid("files[].sha256")
            if (size < 0 || !isHex64(sha)) return invalid("files[] value")
            fileInfos.add(FileInfo(fileEntry, size, sha))
        }
        val sortedEntries = fileInfos.map { it.entry }
        if (sortedEntries != sortedEntries.sorted()) {
            return Outcome.Err(BackupFormat.ERR_MANIFEST_INVALID, "The manifest file list is not sorted.")
        }

        val prefsBlocks = ArrayList<PrefsBlock>(prefs.size)
        for (raw in prefs) {
            val block = raw as? Map<*, *> ?: return invalid("prefs[]")
            val name = block["name"] as? String ?: return invalid("prefs[].name")
            val entries = LinkedHashMap<String, Any?>()
            (block["entries"] as? Map<*, *>)?.forEach { (key, value) ->
                if (key is String) entries[key] = value
            }
            prefsBlocks.add(PrefsBlock(name, entries))
        }

        val columns = ArrayList<FieldColumn>()
        (fieldEncryption["columns"] as? List<*>)?.forEach { raw ->
            val item = raw as? Map<*, *> ?: return@forEach
            val table = item["table"] as? String ?: return@forEach
            val cols = (item["columns"] as? List<*>)?.mapNotNull { it as? String } ?: return@forEach
            columns.add(FieldColumn(table, cols))
        }

        val counts = LinkedHashMap<String, Int>()
        (root["counts"] as? Map<*, *>)?.forEach { (key, value) ->
            if (key is String && value is Long) counts[key] = value.toInt()
        }
        val omitted = (root["omitted"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()

        return Outcome.Ok(
            BackupManifest(
                createdAt = createdAt,
                app = AppInfo(
                    name = app["name"] as? String ?: "PairSpace",
                    versionName = app["versionName"] as? String ?: "",
                    versionCode = (app["versionCode"] as? Long)?.toInt() ?: 0,
                    schemaVersion = (app["schemaVersion"] as? Long)?.toInt() ?: schemaVersion,
                ),
                schemaVersion = schemaVersion,
                database = DatabaseInfo(
                    entry = entry,
                    schemaVersion = schemaVersion,
                    size = dbSize,
                    sha256 = dbSha,
                    integrityCheck = database["integrityCheck"] as? String ?: "ok",
                    tables = (database["tables"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList(),
                ),
                files = fileInfos,
                prefs = prefsBlocks,
                fieldColumns = columns,
                counts = counts,
                omitted = omitted,
            ),
        )
    }

    private fun invalid(field: String): Outcome<BackupManifest> =
        Outcome.Err(BackupFormat.ERR_MANIFEST_INVALID, "The backup manifest is missing or has a bad '$field'.")

    private fun isHex64(value: String): Boolean = value.length == 64 && value.all { it in "0123456789abcdef" }
}
