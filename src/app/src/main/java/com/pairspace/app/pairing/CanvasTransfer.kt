// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.pairing

import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.Doodle
import com.pairspace.app.domain.Json
import java.security.MessageDigest
import java.util.Base64

/**
 * The doodle/photo sync payload (`docs/design/H_WIDGET_WRAPPED.md` §3), pure JVM.
 *
 * One metadata event plus N transport-only chunk frames. Chunks are 16 KiB raw because the
 * `SyncEntities` per-entity payload cap is 32 KiB and `16 384 × 4/3 ≈ 21 846` bytes of base64 plus
 * the JSON keys fits under it; 512 KiB / 16 KiB = 32 chunks is therefore the maximum. The entity id
 * is the image's SHA-256, so a replayed, retried or double-transported canvas converges on one row.
 */
object CanvasTransfer {

    const val CHUNK_RAW_BYTES: Int = 16 * 1024
    const val MAX_CHUNKS: Int = 32
    const val MAX_BYTES: Int = 512 * 1024
    const val ENTITY: String = "canvas.post"
    const val OP_UPSERT: String = "upsert"
    const val OP_DELETE: String = "delete"
    const val MAX_ENVELOPE_BYTES: Int = 60 * 1024

    private val HEX64 = Regex("[0-9a-f]{64}")
    private val BASE64 = Regex("[A-Za-z0-9+/=_-]+")

    /** The persisted metadata event. */
    data class Post(
        val id: String,
        val kind: String,
        val senderId: String,
        val createdAtMs: Long,
        val sha256: String,
        val bytes: Int,
        val mime: String,
        val width: Int,
        val height: Int,
        val chunks: Int,
    ) {
        fun payloadJson(): String = Json.encode(
            linkedMapOf<String, Any?>(
                "v" to 1,
                "id" to id,
                "kind" to kind,
                "senderId" to senderId,
                "createdAt" to createdAtMs,
                "sha256" to sha256,
                "bytes" to bytes,
                "mime" to mime,
                "width" to width,
                "height" to height,
                "chunks" to chunks,
            ),
        )

        companion object {
            fun fromJson(raw: String?): Post? = runCatching {
                if (raw.isNullOrBlank()) return null
                val root = Json.parseObject(raw)
                Post(
                    id = root["id"] as? String ?: return null,
                    kind = root["kind"] as? String ?: return null,
                    senderId = root["senderId"] as? String ?: "",
                    createdAtMs = (root["createdAt"] as? Long) ?: 0L,
                    sha256 = root["sha256"] as? String ?: return null,
                    bytes = ((root["bytes"] as? Long) ?: return null).toInt(),
                    mime = root["mime"] as? String ?: "",
                    width = ((root["width"] as? Long) ?: 0L).toInt(),
                    height = ((root["height"] as? Long) ?: 0L).toInt(),
                    chunks = ((root["chunks"] as? Long) ?: 0L).toInt(),
                )
            }.getOrNull()
        }
    }

    /** One transport-only chunk frame (never persisted). */
    data class Chunk(
        val id: String,
        val index: Int,
        val total: Int,
        val sha256: String,
        val data: String,
    ) {
        fun payloadJson(): String = Json.encode(
            linkedMapOf<String, Any?>(
                "v" to 1,
                "id" to id,
                "index" to index,
                "total" to total,
                "sha256" to sha256,
                "data" to data,
            ),
        )

        fun bytes(): ByteArray? = runCatching { Base64.getDecoder().decode(data) }.getOrNull()

        companion object {
            fun fromJson(raw: String?): Chunk? = runCatching {
                if (raw.isNullOrBlank()) return null
                val root = Json.parseObject(raw)
                val chunk = Chunk(
                    id = root["id"] as? String ?: return null,
                    index = ((root["index"] as? Long) ?: return null).toInt(),
                    total = ((root["total"] as? Long) ?: return null).toInt(),
                    sha256 = root["sha256"] as? String ?: return null,
                    data = root["data"] as? String ?: return null,
                )
                if (chunk.data.isEmpty() || !BASE64.matches(chunk.data)) return null
                chunk
            }.getOrNull()
        }
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return buildString(digest.size * 2) {
            for (byte in digest) {
                val value = byte.toInt() and 0xFF
                append(HEX[value ushr 4]).append(HEX[value and 0x0F])
            }
        }
    }

    /** Number of 16 KiB chunks for [bytes]; 0 for an empty payload, never above [MAX_CHUNKS]. */
    fun chunkCount(bytes: Int): Int {
        if (bytes <= 0) return 0
        return ((bytes + CHUNK_RAW_BYTES - 1) / CHUNK_RAW_BYTES).coerceAtMost(MAX_CHUNKS)
    }

    /** The raw bytes of one chunk, or null when [index] is out of range. */
    fun slice(bytes: ByteArray, index: Int): ByteArray? {
        if (bytes.isEmpty() || index < 0 || index >= chunkCount(bytes.size)) return null
        val from = index * CHUNK_RAW_BYTES
        val to = minOf(bytes.size, from + CHUNK_RAW_BYTES)
        return bytes.copyOfRange(from, to)
    }

    /** Builds one chunk frame; null when the slice does not exist or the hash shape is wrong. */
    fun chunkOf(bytes: ByteArray, id: String, sha256: String, index: Int): Chunk? {
        if (!HEX64.matches(sha256)) return null
        val slice = slice(bytes, index) ?: return null
        return Chunk(
            id = id,
            index = index,
            total = chunkCount(bytes.size),
            sha256 = sha256,
            data = Base64.getEncoder().encodeToString(slice),
        )
    }

    /** Reassembles chunks in any order; null on a gap, a duplicate, a cap breach or a hash mismatch. */
    fun reassemble(chunks: List<Chunk>, expectedSha: String?, expectedBytes: Int): ByteArray? {
        if (chunks.isEmpty()) return null
        val total = chunks.first().total
        if (total <= 0 || total > MAX_CHUNKS) return null
        if (chunks.size != total) return null
        if (chunks.any { it.total != total }) return null
        if (chunks.map { it.index }.toSet().size != total) return null
        val output = java.io.ByteArrayOutputStream(expectedBytes.coerceIn(0, MAX_BYTES))
        for (index in 0 until total) {
            val chunk = chunks.firstOrNull { it.index == index } ?: return null
            val bytes = chunk.bytes() ?: return null
            if (bytes.size > CHUNK_RAW_BYTES) return null
            output.write(bytes, 0, bytes.size)
        }
        val assembled = output.toByteArray()
        if (assembled.isEmpty() || assembled.size > MAX_BYTES) return null
        if (expectedBytes > 0 && assembled.size != expectedBytes) return null
        if (expectedSha != null && sha256Hex(assembled) != expectedSha) return null
        return assembled
    }

    /** Returns a reason when the canvas must not be sent, or null when it is fine. */
    fun validateOutgoing(kind: String, bytes: Int, width: Int, height: Int): String? = when {
        kind !in setOf(DoodleKindName.DOODLE, DoodleKindName.PHOTO) -> "bad_kind"
        bytes !in 1..MAX_BYTES -> "too_large"
        width !in 1..Doodle.MAX_DIM_PX || height !in 1..Doodle.MAX_DIM_PX -> "bad_size"
        else -> null
    }

    /** The receiver validates independently of the sender. */
    fun validateIncoming(post: Post): String? = when {
        post.id.isBlank() || post.id.length > 128 -> "bad_id"
        post.kind !in setOf(DoodleKindName.DOODLE, DoodleKindName.PHOTO) -> "bad_kind"
        post.bytes !in 1..MAX_BYTES -> "too_large"
        post.chunks != chunkCount(post.bytes) -> "bad_chunk_count"
        post.chunks > MAX_CHUNKS -> "too_many_chunks"
        !HEX64.matches(post.sha256) -> "bad_hash"
        post.width !in 1..Doodle.MAX_DIM_PX || post.height !in 1..Doodle.MAX_DIM_PX -> "bad_size"
        else -> null
    }

    fun encodeEvent(post: Post, lamport: Long, deviceId: String): SyncEvent = SyncEvent(
        id = post.id,
        entity = ENTITY,
        op = OP_UPSERT,
        payloadJson = post.payloadJson(),
        lamport = lamport,
        deviceId = deviceId,
    )

    fun deleteEvent(id: String, lamport: Long, deviceId: String): SyncEvent = SyncEvent(
        id = id,
        entity = ENTITY,
        op = OP_DELETE,
        payloadJson = "{\"v\":1,\"id\":\"$id\"}",
        lamport = lamport,
        deviceId = deviceId,
        deleted = true,
    )

    fun isCanvasEntity(entity: String): Boolean = entity == ENTITY

    /** File extension for a MIME type, used when the receiver writes its own file. */
    fun extensionFor(mime: String): String = when (mime.lowercase()) {
        "image/webp" -> "webp"
        "image/jpeg" -> "jpg"
        else -> "png"
    }

    /** Kind literals of [Doodle] as wire strings (the engine uses an enum). */
    object DoodleKindName {
        const val DOODLE: String = "DOODLE"
        const val PHOTO: String = "PHOTO"
    }

    private const val HEX = "0123456789abcdef"
}
