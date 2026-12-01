// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.doodle

import com.pairspace.app.domain.Doodle
import com.pairspace.app.domain.DoodleKind
import com.pairspace.app.domain.DoodleMeta
import com.pairspace.app.domain.Json

/**
 * Hand-written JSON codec for the doodle metadata store
 * (`docs/design/H_WIDGET_WRAPPED.md` §1.6). It must not use `org.json`: the JVM test runtime has
 * no Android implementation of it, and this is the file the unit tests pin. A damaged item is
 * skipped, never fatal, and a whole damaged store reads as an empty list (the `BetaStore` rule).
 */
object DoodleMetaCodec {

    const val FORMAT: String = "pairspace.doodles.v1"
    const val MAX_ITEMS: Int = Doodle.MAX_ITEMS

    fun encode(items: List<DoodleMeta>): String {
        val entries = items.take(MAX_ITEMS).map { meta ->
            linkedMapOf<String, Any?>(
                "id" to meta.id,
                "kind" to meta.kind.name,
                "createdAt" to meta.createdAtMs,
                "senderId" to meta.senderId,
                "sha256" to meta.sha256,
                "bytes" to meta.bytes,
                "mime" to meta.mime,
                "width" to meta.width,
                "height" to meta.height,
                "path" to meta.filePath,
            )
        }
        return Json.encode(linkedMapOf("format" to FORMAT, "items" to entries))
    }

    fun decode(raw: String?): List<DoodleMeta> = runCatching {
        if (raw.isNullOrBlank()) return emptyList()
        val root = Json.parseObject(raw)
        if (root["format"] != FORMAT) return emptyList()
        (root["items"] as? List<*>).orEmpty().mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            val id = map["id"] as? String ?: return@mapNotNull null
            if (id.isBlank()) return@mapNotNull null
            val kind = runCatching { DoodleKind.valueOf(map["kind"] as? String ?: "") }.getOrNull() ?: return@mapNotNull null
            val path = map["path"] as? String ?: return@mapNotNull null
            if (path.isBlank()) return@mapNotNull null
            DoodleMeta(
                id = id,
                kind = kind,
                createdAtMs = (map["createdAt"] as? Long) ?: 0L,
                senderId = map["senderId"] as? String ?: "",
                sha256 = map["sha256"] as? String ?: "",
                bytes = (map["bytes"] as? Long) ?: 0L,
                mime = map["mime"] as? String ?: Doodle.mimeOf(kind),
                width = ((map["width"] as? Long) ?: 0L).toInt(),
                height = ((map["height"] as? Long) ?: 0L).toInt(),
                filePath = path,
            )
        }.sortedWith(compareByDescending<DoodleMeta> { it.createdAtMs }.thenBy { it.id })
    }.getOrDefault(emptyList())
}
