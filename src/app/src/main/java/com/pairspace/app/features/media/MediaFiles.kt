// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.media

import android.content.Context
import com.pairspace.app.core.Ids
import com.pairspace.app.core.Logx
import com.pairspace.app.core.Outcome
import java.io.File

/**
 * The three Phase-1 media directories (`filesDir/{albums,capsules,postcards}`), owned in one
 * place so export, wipe and the static contract tests pin a single set of paths.
 *
 * Everything is app-private and unreadable to other apps; the JSON export carries the absolute
 * paths (exactly like `memories.photos`), never the bytes. A wipe deletes all three directories
 * recursively. None of the three is a preferences key, so no `BetaStore`-style registry is needed.
 */
enum class MediaKind(val dir: String) {
    ALBUM("albums"),
    CAPSULE("capsules"),
    POSTCARD("postcards"),
    DOODLE("doodles"),
}

object MediaFiles {

    val ALL: List<MediaKind> = MediaKind.entries

    private val EXTENSION = Regex("[A-Za-z0-9]{1,8}")

    /** `filesDir/<kind.dir>`, created on demand. */
    fun dir(context: Context, kind: MediaKind): File =
        File(context.applicationContext.filesDir, kind.dir).apply { if (!exists()) mkdirs() }

    /**
     * Copies [bytes] into the kind's directory and returns the absolute path. Rejects empty
     * payloads and foreign extensions so a caller cannot escape the directory (path traversal).
     */
    fun copy(
        context: Context,
        kind: MediaKind,
        bytes: ByteArray,
        extension: String,
    ): Outcome<String> {
        if (bytes.isEmpty()) return Outcome.Err("empty_file", "That file is empty.")
        val ext = extension.trim().removePrefix(".").lowercase()
        if (!EXTENSION.matches(ext)) return Outcome.Err("bad_extension", "Unsupported file type.")
        return runCatching {
            val target = File(dir(context, kind), "media_${Ids.newId()}.$ext")
            target.writeBytes(bytes)
            Outcome.Ok(target.absolutePath)
        }.getOrElse {
            Logx.w("Could not copy a ${kind.name.lowercase()} file into app storage", it)
            Outcome.Err("write_failed", "Could not save that file on this device.")
        }
    }

    /** Deletes one stored file; a missing/blank path is a no-op, never a throw. */
    fun delete(path: String): Boolean {
        if (path.isBlank()) return false
        return runCatching { File(path).delete() }.getOrDefault(false)
    }

    /** Total bytes stored in the three directories (shown by the storage row). */
    fun totalBytes(context: Context): Long = ALL.sumOf { kind ->
        runCatching {
            dir(context, kind).walkTopDown()
                .filter { it.isFile }
                .sumOf { it.length() }
        }.getOrDefault(0L)
    }
}
