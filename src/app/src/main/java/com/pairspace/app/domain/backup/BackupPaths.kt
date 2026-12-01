// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain.backup

import com.pairspace.app.core.Outcome

/**
 * Archive path mapping (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §1.8), pure JVM.
 *
 * Absolute paths never enter the archive. The four media roots map to relative POSIX entries, and
 * the seven path-bearing database columns are rewritten to the target install's `filesDir` on
 * restore (a different user profile has a different absolute prefix).
 */
object BackupPaths {

    /** Media roots included in an archive, in a stable order. */
    val MEDIA_ROOTS: List<String> = listOf("store/photos", "albums", "capsules", "postcards", "doodles")

    /** Columns that store absolute paths and must be rewritten on restore. */
    val PATH_COLUMNS: List<Pair<String, String>> = listOf(
        "memories" to "photos",
        "stories" to "photo_uri",
        "users" to "avatar_uri",
        "album_items" to "file_path",
        "capsules" to "media_path",
        "postcards" to "media_path",
        "postcards" to "thumb_path",
    )

    const val DB_ENTRY: String = "pairspace.db"

    /** Maps an absolute app-private path to an archive entry, or fails when it is outside a root. */
    fun toEntry(absolute: String, root: String): Outcome<String> {
        val normalizedRoot = root.trimEnd('/')
        val normalized = absolute.trimEnd('/')
        if (!normalized.startsWith("$normalizedRoot/")) {
            return Outcome.Err(BackupFormat.ERR_BAD_ENTRY, "That file is outside the backup.")
        }
        val entry = normalized.substring(normalizedRoot.length + 1)
        if (!isSafeEntry(entry)) return Outcome.Err(BackupFormat.ERR_BAD_ENTRY, "That file name is not usable.")
        return Outcome.Ok(entry)
    }

    /** Maps a relative entry back to an absolute path under [root]. */
    fun toAbsolute(entry: String, root: String): Outcome<String> {
        if (!isSafeEntry(entry)) return Outcome.Err(BackupFormat.ERR_BAD_ENTRY, "That entry path is not usable.")
        return Outcome.Ok(root.trimEnd('/') + "/" + entry)
    }

    /**
     * Rewrites the absolute prefix inside a stored path cell. The `photos` column of `memories`
     * holds a newline-separated list, so every line is rewritten independently.
     */
    fun rewriteCell(column: String, value: String, oldRoot: String, newRoot: String): String {
        if (value.isEmpty() || oldRoot.isEmpty() || newRoot.isEmpty()) return value
        val from = oldRoot.trimEnd('/')
        val to = newRoot.trimEnd('/')
        return if (column == "photos" || value.contains('\n')) {
            value.split('\n').joinToString("\n") { line ->
                if (line.startsWith("$from/")) to + line.substring(from.length) else line
            }
        } else if (value.startsWith("$from/")) {
            to + value.substring(from.length)
        } else {
            value
        }
    }

    /** Relative, slash-separated, no traversal, no NUL, no drive or UNC prefix. */
    fun isSafeEntry(entry: String): Boolean {
        if (entry.isEmpty() || entry.length > 1_024) return false
        if (entry.startsWith("/") || entry.endsWith("/")) return false
        if (entry.contains('\\') || entry.contains('\u0000')) return false
        if (entry.length >= 2 && entry[1] == ':') return false
        val segments = entry.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return false
        return true
    }

    /**
     * Rewrites a stored absolute path cell to the archive-relative entry (export direction):
     * `/files/store/photos/a.jpg` -> `store/photos/a.jpg`. A newline list (memories.photos) is
     * rewritten line by line; a value outside the root is kept verbatim (never invented).
     */
    fun toArchiveCell(column: String, value: String, filesRoot: String): String {
        if (value.isEmpty() || filesRoot.isEmpty()) return value
        val root = filesRoot.trimEnd('/')
        return rewriteLines(value, column) { line ->
            if (line.startsWith("$root/")) line.substring(root.length + 1) else line
        }
    }

    /** Rewrites an archive-relative path cell back to an absolute path (restore direction). */
    fun fromArchiveCell(column: String, value: String, filesRoot: String): String {
        if (value.isEmpty() || filesRoot.isEmpty()) return value
        val root = filesRoot.trimEnd('/')
        return rewriteLines(value, column) { line ->
            if (line.isEmpty() || line.startsWith("/") || line.contains(':')) line else "$root/$line"
        }
    }

    private fun rewriteLines(value: String, column: String, rewrite: (String) -> String): String =
        if (column == "photos" || value.contains('\n')) {
            value.split('\n').joinToString("\n") { rewrite(it) }
        } else {
            rewrite(value)
        }

    /** True when [entry] is the database snapshot. */
    fun isDatabase(entry: String): Boolean = entry == DB_ENTRY
}
