// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import java.util.Locale

/**
 * The pure doodle engine (`docs/design/H_WIDGET_WRAPPED.md` §1.2).
 *
 * Strokes live in a fixed **1000 × 1000 logical square**, never in view pixels, so a rotation, a
 * different phone or a 1024-pixel export all render the same drawing. The document is immutable:
 * every edit returns a new [DoodleDoc] and one committed stroke is one undo step.
 *
 * Colour note (the one documented exception to "palette tokens only"): the eight brush colours and
 * [PAPER_ARGB] are **stored image content**, not chrome. They must look identical in a future
 * dark-mode export and on the partner's phone, so they cannot be `Palette` tokens. This follows the
 * existing `Ui.AVATAR_INK` / `Palette.cropScrim` precedent; every screen element still uses
 * `palette.*`.
 */
enum class DoodleKind { DOODLE, PHOTO }

enum class DoodleBackground { PAPER, NONE }

enum class BrushWidth(val logical: Float) {
    FINE(3f), MEDIUM(7f), BOLD(14f);

    companion object {
        fun of(index: Int): BrushWidth = entries[index.coerceIn(0, entries.size - 1)]
        fun indexOf(width: BrushWidth): Int = entries.indexOf(width).coerceAtLeast(0)
    }
}

/** One point in the res-independent logical canvas (`0f..Doodle.LOGICAL_SIZE`). */
data class DoodlePoint(val x: Float, val y: Float)

/** One committed stroke: a full stroke is one undo step. */
data class DoodleStroke(val points: List<DoodlePoint>, val colorIndex: Int, val widthStep: Int)

/** Undo is a stack of whole-stroke operations; `Clear` restores the strokes it removed. */
sealed interface DoodleEdit {
    data class Add(val stroke: DoodleStroke) : DoodleEdit
    data class Clear(val removed: List<DoodleStroke>) : DoodleEdit
}

/** The editable document (immutable). */
data class DoodleDoc(
    val strokes: List<DoodleStroke> = emptyList(),
    val undoStack: List<DoodleEdit> = emptyList(),
    val redoStack: List<DoodleEdit> = emptyList(),
    val background: DoodleBackground = DoodleBackground.PAPER,
    val photoPath: String? = null,
) {
    val kind: DoodleKind get() = if (photoPath == null) DoodleKind.DOODLE else DoodleKind.PHOTO
    val isEmpty: Boolean get() = strokes.isEmpty() && photoPath == null
    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    fun add(stroke: DoodleStroke): DoodleDoc {
        if (strokes.size >= Doodle.MAX_STROKES) return this
        return copy(
            strokes = strokes + stroke,
            undoStack = (undoStack + DoodleEdit.Add(stroke)).takeLast(Doodle.UNDO_DEPTH),
            redoStack = emptyList(),
        )
    }

    fun clear(): DoodleDoc {
        if (strokes.isEmpty()) return this
        val edit = DoodleEdit.Clear(strokes)
        return copy(
            strokes = emptyList(),
            undoStack = (undoStack + edit).takeLast(Doodle.UNDO_DEPTH),
            redoStack = emptyList(),
        )
    }

    fun undo(): DoodleDoc {
        val edit = undoStack.lastOrNull() ?: return this
        val restored = when (edit) {
            is DoodleEdit.Add -> strokes.dropLast(1)
            is DoodleEdit.Clear -> edit.removed
        }
        return copy(
            strokes = restored,
            undoStack = undoStack.dropLast(1),
            redoStack = (redoStack + edit).takeLast(Doodle.UNDO_DEPTH),
        )
    }

    fun redo(): DoodleDoc {
        val edit = redoStack.lastOrNull() ?: return this
        val restored = when (edit) {
            is DoodleEdit.Add -> strokes + edit.stroke
            is DoodleEdit.Clear -> emptyList()
        }
        return copy(
            strokes = restored,
            undoStack = (undoStack + edit).takeLast(Doodle.UNDO_DEPTH),
            redoStack = redoStack.dropLast(1),
        )
    }

    fun withBackground(background: DoodleBackground): DoodleDoc = copy(background = background)

    fun withPhoto(path: String?): DoodleDoc = copy(photoPath = path)
}

/** One stored canvas: metadata only, the bytes live in `filesDir/doodles`. */
data class DoodleMeta(
    val id: String,
    val kind: DoodleKind,
    val createdAtMs: Long,
    val senderId: String,
    val sha256: String,
    val bytes: Long,
    val mime: String,
    val width: Int,
    val height: Int,
    val filePath: String,
)

object Doodle {

    const val LOGICAL_SIZE = 1000f
    const val MAX_DIM_PX = 1024
    const val MAX_BYTES = 512 * 1024
    const val MAX_ITEMS = 500
    const val MAX_STROKES = 600
    const val MAX_POINTS_PER_STROKE = 4_000
    const val MIN_POINT_GAP = 2f
    const val UNDO_DEPTH = 100
    const val DRAFT_VERSION = 1

    /** Drawing content colours (ARGB) — theme-independent on purpose (see the file KDoc). */
    const val PALETTE_SIZE = 8
    const val PAPER_ARGB: Int = 0xFFFFF8F2.toInt()

    private val COLORS = intArrayOf(
        0xFF241D1A.toInt(), // ink
        0xFFB4553F.toInt(), // terracotta
        0xFF8E3F5E.toInt(), // plum
        0xFF17807E.toInt(), // teal
        0xFFC98A12.toInt(), // amber
        0xFF4F7A5B.toInt(), // moss
        0xFF6E93A6.toInt(), // sky
        0xFF6C55D9.toInt(), // violet
    )

    fun colorArgb(index: Int): Int = COLORS[normalizeColorIndex(index)]

    fun clampPoint(point: DoodlePoint): DoodlePoint = DoodlePoint(
        x = if (point.x.isFinite()) point.x.coerceIn(0f, LOGICAL_SIZE) else 0f,
        y = if (point.y.isFinite()) point.y.coerceIn(0f, LOGICAL_SIZE) else 0f,
    )

    fun newStroke(point: DoodlePoint, colorIndex: Int, widthStep: Int): DoodleStroke =
        DoodleStroke(listOf(clampPoint(point)), normalizeColorIndex(colorIndex), normalizeWidthStep(widthStep))

    /** Appends a point unless it is too close to the previous one or the stroke is at its cap. */
    fun appendPoint(stroke: DoodleStroke, point: DoodlePoint): DoodleStroke {
        if (stroke.points.size >= MAX_POINTS_PER_STROKE) return stroke
        val clamped = clampPoint(point)
        val last = stroke.points.lastOrNull()
        if (last != null) {
            val dx = clamped.x - last.x
            val dy = clamped.y - last.y
            if (kotlin.math.sqrt(dx * dx + dy * dy) < MIN_POINT_GAP) return stroke
        }
        return stroke.copy(points = stroke.points + clamped)
    }

    fun normalizeColorIndex(index: Int): Int = index.coerceIn(0, PALETTE_SIZE - 1)

    fun normalizeWidthStep(step: Int): Int = step.coerceIn(0, BrushWidth.entries.size - 1)

    /** Never upscales: the export is at most [maxDim] and keeps the source aspect. */
    fun exportSize(sourceWidth: Int, sourceHeight: Int, maxDim: Int = MAX_DIM_PX): Pair<Int, Int> {
        val width = sourceWidth.coerceAtLeast(1)
        val height = sourceHeight.coerceAtLeast(1)
        val cap = maxDim.coerceAtLeast(1)
        val longest = maxOf(width, height)
        if (longest <= cap) return width to height
        val scale = cap.toFloat() / longest
        return maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
    }

    fun fitScale(sourceWidth: Int, sourceHeight: Int, maxDim: Int = MAX_DIM_PX): Float {
        val (width, height) = exportSize(sourceWidth, sourceHeight, maxDim)
        val longest = maxOf(width, height)
        return if (longest <= 0) 1f else maxDim.toFloat() / longest
    }

    fun strokeWidthPx(widthStep: Int, scale: Float): Float {
        val logical = BrushWidth.of(normalizeWidthStep(widthStep)).logical
        return (logical * scale).coerceAtLeast(1f)
    }

    fun isWithinCap(bytes: Int): Boolean = bytes in 1..MAX_BYTES

    /** True when the encoded canvas is over the sync cap and must be re-encoded smaller. */
    fun requiresSyncReencode(bytes: Int): Boolean = bytes > MAX_BYTES

    fun fileExtension(kind: DoodleKind): String = if (kind == DoodleKind.DOODLE) "png" else "webp"

    fun mimeOf(kind: DoodleKind): String = if (kind == DoodleKind.DOODLE) "image/png" else "image/webp"

    fun mimeForExtension(extension: String): String = when (extension.lowercase()) {
        "webp" -> "image/webp"
        "jpg", "jpeg" -> "image/jpeg"
        else -> "image/png"
    }

    /** Returns a reason when the canvas cannot be sent, or null when it is fine. */
    fun validateForSync(kind: DoodleKind, bytes: Int, width: Int, height: Int): String? = when {
        bytes !in 1..MAX_BYTES -> "too_large"
        width !in 1..MAX_DIM_PX || height !in 1..MAX_DIM_PX -> "bad_size"
        else -> null
    }

    /** Clamps every number in [meta]; a blank id/hash is the caller's rejection. */
    fun sanitize(meta: DoodleMeta): DoodleMeta = meta.copy(
        sha256 = meta.sha256.lowercase(),
        bytes = meta.bytes.coerceIn(0L, MAX_BYTES.toLong()),
        width = meta.width.coerceIn(0, MAX_DIM_PX),
        height = meta.height.coerceIn(0, MAX_DIM_PX),
        mime = if (meta.mime.startsWith("image/")) meta.mime else mimeOf(meta.kind),
    )

    /** Rotation-safe draft codec: `v1|bg=P|N|photo=<path or ->|s:<c>,<w>,<x>,<y>;<x>,<y>|…`. */
    fun encodeDraft(doc: DoodleDoc): String {
        val out = StringBuilder("v$DRAFT_VERSION|")
        out.append("bg=").append(if (doc.background == DoodleBackground.PAPER) "P" else "N").append('|')
        out.append("photo=").append(doc.photoPath ?: "-").append('|')
        for (stroke in doc.strokes) {
            if (stroke.points.isEmpty()) continue
            out.append("s:").append(stroke.colorIndex).append(',').append(stroke.widthStep)
            for (point in stroke.points) {
                out.append(',').append(String.format(Locale.ROOT, "%.1f", point.x))
                    .append(',').append(String.format(Locale.ROOT, "%.1f", point.y))
            }
            out.append('|')
        }
        return out.toString()
    }

    /** Tolerant decode: anything malformed yields an empty document, never an exception. */
    fun decodeDraft(raw: String?): DoodleDoc {
        if (raw.isNullOrBlank()) return DoodleDoc()
        return runCatching {
            val parts = raw.split('|')
            if (parts.size < 4) return DoodleDoc()
            if (!parts[0].startsWith("v")) return DoodleDoc()
            var background = DoodleBackground.PAPER
            var photo: String? = null
            val strokes = ArrayList<DoodleStroke>()
            for (part in parts.drop(1)) {
                when {
                    part.startsWith("bg=") -> background = if (part == "bg=N") DoodleBackground.NONE else DoodleBackground.PAPER
                    part.startsWith("photo=") -> photo = part.removePrefix("photo=").takeIf { it != "-" && it.isNotBlank() }
                    part.startsWith("s:") -> {
                        val body = part.removePrefix("s:")
                        val segments = body.split(',')
                        if (segments.size < 4) continue
                        val color = segments[0].toIntOrNull() ?: continue
                        val width = segments[1].toIntOrNull() ?: continue
                        val points = ArrayList<DoodlePoint>()
                        var index = 2
                        while (index + 1 < segments.size) {
                            val x = segments[index].toFloatOrNull()
                            val y = segments[index + 1].toFloatOrNull()
                            if (x == null || y == null) break
                            points.add(clampPoint(DoodlePoint(x, y)))
                            index += 2
                        }
                        if (points.isNotEmpty()) {
                            strokes.add(DoodleStroke(points, normalizeColorIndex(color), normalizeWidthStep(width)))
                        }
                    }
                }
            }
            DoodleDoc(strokes = strokes.take(MAX_STROKES), background = background, photoPath = photo)
        }.getOrDefault(DoodleDoc())
    }

    /** Stable identity for "already saved?" checks over committed strokes/background/photo. */
    fun encodeDocKey(doc: DoodleDoc): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.update(encodeDraft(doc).toByteArray(Charsets.UTF_8))
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** "8 colours" copy helper; singular in the 1 case. */
    fun colourCountLabel(count: Int): String = if (count == 1) "1 colour" else "$count colours"
}
