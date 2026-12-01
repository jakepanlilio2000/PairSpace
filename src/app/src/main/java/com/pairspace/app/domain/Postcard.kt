// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import kotlin.math.abs

/**
 * S1 — voice / video postcards.
 *
 * The data class is [Postcard]; the pure rules live in [PostcardRules] because Kotlin cannot
 * declare a class and an object with the same name in one package. Phase 1 is attachment-first
 * (SAF picker copied into `filesDir/postcards`), so the 30 s cap is enforced by [clampDuration]
 * on the write path and by [validate] on the payload, not by a recorder.
 */
enum class PostcardKind { VOICE, VIDEO }

data class Postcard(
    val id: String,
    val kind: PostcardKind,
    val durationMs: Long,
    val waveform: List<Int> = emptyList(),
    val mediaPath: String,
    val thumbPath: String? = null,
    val caption: String = "",
    val authorId: String = "",
    val createdAt: Long = 0L,
    val openedAtMs: Long? = null,
)

object PostcardRules {

    const val MAX_DURATION_MS = 30_000L
    const val MIN_DURATION_MS = 1_000L
    const val WAVEFORM_BUCKETS = 32
    const val WAVEFORM_LEVELS = 16
    const val CAPTION_MAX = 200
    const val MAX_BYTES = 8L * 1024L * 1024L
    const val RETENTION_DAYS = 365

    private const val WAVEFORM_PREFIX = "v1:"
    private const val HEX = "0123456789abcdef"

    /** Clamps a requested duration into the supported 1 s .. 30 s window. */
    fun clampDuration(requestedMs: Long): Long = requestedMs.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)

    fun isWithinCap(durationMs: Long): Boolean = durationMs in MIN_DURATION_MS..MAX_DURATION_MS

    /** `null` when the payload is usable, otherwise the user-facing reason. */
    fun validate(kind: PostcardKind, durationMs: Long, sizeBytes: Long, mediaPath: String): String? = when {
        mediaPath.isBlank() -> "Attach a photo first."
        sizeBytes <= 0L -> "That file is empty."
        sizeBytes > MAX_BYTES -> "That file is too large to keep on this device."
        !isWithinCap(durationMs) -> "Keep the clip between 1 and 30 seconds."
        kind != PostcardKind.VOICE && kind != PostcardKind.VIDEO -> "Unsupported postcard kind."
        else -> null
    }

    /**
     * Resamples raw sample peaks into exactly [buckets] values in `0 until WAVEFORM_LEVELS`.
     * Empty input yields all-zero buckets (a silent preview, never a crash).
     */
    fun waveformFrom(samples: List<Int>, buckets: Int = WAVEFORM_BUCKETS): List<Int> {
        val size = buckets.coerceAtLeast(1)
        if (samples.isEmpty()) return List(size) { 0 }
        val peak = samples.maxOf { abs(it) }.coerceAtLeast(1)
        return List(size) { index ->
            val from = index * samples.size / size
            val to = ((index + 1) * samples.size / size).coerceAtLeast(from + 1)
                .coerceAtMost(samples.size)
            val windowPeak = (from until to).maxOfOrNull { abs(samples[it]) } ?: 0
            ((windowPeak.toLong() * (WAVEFORM_LEVELS - 1)) / peak).toInt()
                .coerceIn(0, WAVEFORM_LEVELS - 1)
        }
    }

    /** `"v1:4,f,9,…"` — one hex char per bucket (0..15). */
    fun encodeWaveform(buckets: List<Int>): String =
        WAVEFORM_PREFIX + buckets.joinToString(",") { value ->
            HEX[value.coerceIn(0, WAVEFORM_LEVELS - 1)].toString()
        }

    /** Tolerant decode: an absent/foreign/corrupt value is an empty list, never a crash. */
    fun decodeWaveform(raw: String): List<Int> {
        if (raw.isBlank() || !raw.startsWith(WAVEFORM_PREFIX)) return emptyList()
        val body = raw.removePrefix(WAVEFORM_PREFIX)
        if (body.isBlank()) return emptyList()
        return body.split(',').map { token ->
            token.trim().takeIf { it.length == 1 }?.toIntOrNull(16) ?: return emptyList()
        }
    }

    /** "0:07", "0:30". */
    fun durationLabel(durationMs: Long): String {
        val seconds = (durationMs.coerceAtLeast(0L) / 1_000L)
        return "%d:%02d".format(seconds / 60, seconds % 60)
    }

    fun remainingMs(startedAtMs: Long, nowMs: Long, durationMs: Long): Long =
        (durationMs.coerceAtLeast(0L) - (nowMs - startedAtMs).coerceAtLeast(0L)).coerceAtLeast(0L)

    /** Retention: a postcard expires once [RETENTION_DAYS] have passed since [createdAtMs]. */
    fun isExpired(createdAtMs: Long, nowMs: Long): Boolean {
        if (createdAtMs <= 0L) return false
        return nowMs - createdAtMs > RETENTION_DAYS * 24L * 60L * 60L * 1_000L
    }
}
