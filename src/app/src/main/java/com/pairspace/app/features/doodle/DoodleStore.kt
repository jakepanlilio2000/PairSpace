// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.doodle

import android.content.Context
import com.pairspace.app.core.Logx
import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.Doodle
import com.pairspace.app.domain.DoodleMeta
import com.pairspace.app.features.media.MediaFiles
import com.pairspace.app.features.media.MediaKind
import org.json.JSONArray
import org.json.JSONObject

/**
 * Preferences-only canvas store (`docs/design/H_WIDGET_WRAPPED.md` §1.6), the `BetaStore` pattern:
 * one private preferences file (`pairspace_canvas`) holds one JSON string, the bytes live in
 * `filesDir/doodles`. No table, no migration, no version bump.
 *
 * A damaged item is skipped and a wholly damaged store reads as empty; the store never throws.
 */
class DoodleStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Newest first (createdAt desc, then id asc). */
    fun items(): List<DoodleMeta> = DoodleMetaCodec.decode(prefs.getString(KEY_ITEMS, null))

    fun latest(): DoodleMeta? = items().firstOrNull()

    fun byId(id: String): DoodleMeta? = items().firstOrNull { it.id == id }

    fun byHash(sha256: String): DoodleMeta? =
        items().firstOrNull { it.sha256.equals(sha256, ignoreCase = true) }

    fun count(): Int = items().size

    fun totalBytes(): Long = items().sumOf { it.bytes }

    /** Adds a canvas, pruning the oldest row (and its file) when the cap is reached. */
    fun add(meta: DoodleMeta): Outcome<DoodleMeta> {
        val clean = Doodle.sanitize(meta)
        if (clean.id.isBlank()) return Outcome.Err("bad_id", "That drawing has no id.")
        if (clean.sha256.isBlank()) return Outcome.Err("bad_hash", "That drawing has no hash.")
        val current = items()
        if (current.any { it.id == clean.id }) return Outcome.Err("duplicate_id", "That drawing is already saved.")
        if (current.any { it.sha256.equals(clean.sha256, ignoreCase = true) }) {
            return Outcome.Err("duplicate_hash", "That drawing is already saved.")
        }
        val next = (listOf(clean) + current).sortedWith(
            compareByDescending<DoodleMeta> { it.createdAtMs }.thenBy { it.id },
        )
        val kept = ArrayList<DoodleMeta>(next.size)
        for ((index, item) in next.withIndex()) {
            if (index >= Doodle.MAX_ITEMS) {
                MediaFiles.delete(item.filePath)
                continue
            }
            kept.add(item)
        }
        prefs.edit().putString(KEY_ITEMS, DoodleMetaCodec.encode(kept)).apply()
        return Outcome.Ok(clean)
    }

    /** Receiver path: true when a new row was written, false when the hash was already known. */
    fun insertIfAbsent(meta: DoodleMeta): Boolean {
        if (byHash(meta.sha256) != null) return false
        return add(meta) is Outcome.Ok
    }

    fun delete(id: String): Boolean {
        val current = items()
        val target = current.firstOrNull { it.id == id } ?: return false
        val next = current.filterNot { it.id == id }
        prefs.edit().putString(KEY_ITEMS, DoodleMetaCodec.encode(next)).apply()
        MediaFiles.delete(target.filePath)
        return true
    }

    fun deleteAll(): Int {
        val current = items()
        current.forEach { MediaFiles.delete(it.filePath) }
        prefs.edit().putString(KEY_ITEMS, DoodleMetaCodec.encode(emptyList())).apply()
        return current.size
    }

    /** The export shape (`doodles[]`): metadata and absolute path, never the bytes. */
    fun exportArray(): JSONArray {
        val array = JSONArray()
        for (meta in items()) {
            array.put(
                JSONObject()
                    .put("id", meta.id)
                    .put("kind", meta.kind.name)
                    .put("createdAt", meta.createdAtMs)
                    .put("senderId", meta.senderId)
                    .put("sha256", meta.sha256)
                    .put("bytes", meta.bytes)
                    .put("mime", meta.mime)
                    .put("width", meta.width)
                    .put("height", meta.height)
                    .put("path", meta.filePath),
            )
        }
        return array
    }

    fun clearAll() {
        prefs.edit().clear().apply()
    }

    /** Directory the widget renders from; kept here so no second path constant exists. */
    fun directory(): java.io.File = java.io.File(appContext.filesDir, MediaKind.DOODLE.dir)

    fun logSummary(): String = runCatching { "canvas rows=${count()} bytes=${totalBytes()}" }
        .getOrElse { "canvas rows=?" }

    companion object {
        const val PREFS_NAME = "pairspace_canvas"
        const val KEY_ITEMS = "doodles.items"
    }
}
