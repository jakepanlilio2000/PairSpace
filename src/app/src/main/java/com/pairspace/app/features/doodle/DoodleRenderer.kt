// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.doodle

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import com.pairspace.app.core.Logx
import com.pairspace.app.domain.Doodle
import com.pairspace.app.domain.DoodleBackground
import com.pairspace.app.domain.DoodleDoc
import com.pairspace.app.domain.DoodleKind
import com.pairspace.app.ui.ImageDecode

/**
 * The single stroke-geometry implementation (`H §1.1`): the view and the PNG/WebP export both call
 * [draw], so what the user sees is what the widget and the shared image get (WYSIWYG by
 * construction). Strokes are drawn from the logical 1000² space at the caller's scale.
 */
object DoodleRenderer {

    fun draw(
        canvas: Canvas,
        doc: DoodleDoc,
        offsetX: Float,
        offsetY: Float,
        scale: Float,
        photo: Bitmap? = null,
        paperColour: Int = Doodle.PAPER_ARGB,
    ) {
        if (doc.background == DoodleBackground.PAPER) {
            canvas.drawColor(paperColour)
        } else {
            canvas.drawColor(Color.TRANSPARENT)
        }
        if (photo != null) {
            drawCenterCrop(canvas, photo, offsetX, offsetY, Doodle.LOGICAL_SIZE * scale)
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val path = Path()
        for (stroke in doc.strokes) {
            if (stroke.points.isEmpty()) continue
            paint.color = Doodle.colorArgb(stroke.colorIndex)
            paint.strokeWidth = Doodle.strokeWidthPx(stroke.widthStep, scale)
            path.reset()
            val first = stroke.points.first()
            path.moveTo(offsetX + first.x * scale, offsetY + first.y * scale)
            if (stroke.points.size == 1) {
                // A tap is a dot: draw a zero-length segment with a round cap.
                path.lineTo(offsetX + first.x * scale + 0.1f, offsetY + first.y * scale)
            } else {
                for (index in 1 until stroke.points.size) {
                    val point = stroke.points[index]
                    path.lineTo(offsetX + point.x * scale, offsetY + point.y * scale)
                }
            }
            canvas.drawPath(path, paint)
        }
    }

    private fun drawCenterCrop(canvas: Canvas, bitmap: Bitmap, offsetX: Float, offsetY: Float, side: Float) {
        val sourceSide = minOf(bitmap.width, bitmap.height)
        val left = (bitmap.width - sourceSide) / 2
        val top = (bitmap.height - sourceSide) / 2
        canvas.drawBitmap(
            bitmap,
            Rect(left, top, left + sourceSide, top + sourceSide),
            RectF(offsetX, offsetY, offsetX + side, offsetY + side),
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG),
        )
    }

    /** Renders the document at [targetPx]² for saving/sharing; the caller recycles the bitmap. */
    fun render(context: Context, doc: DoodleDoc, targetPx: Int): Bitmap? = runCatching {
        val side = targetPx.coerceIn(64, Doodle.MAX_DIM_PX)
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val photo = doc.photoPath?.let { ImageDecode.sampled(it, side) }
        try {
            draw(Canvas(bitmap), doc, 0f, 0f, side / Doodle.LOGICAL_SIZE, photo)
        } finally {
            photo?.recycle()
        }
        bitmap
    }.onFailure { Logx.w("Could not render a doodle", it) }.getOrNull()

    /** PNG for drawings (crisp line art), lossy WebP for photo canvases (byte budget). */
    fun compress(bitmap: Bitmap, kind: DoodleKind): ByteArray? = runCatching {
        // WEBP (lossy, quality below) works back to API 14; WEBP_LOSSY is API 30 and minSdk is 29.
        @Suppress("DEPRECATION")
        val format = if (kind == DoodleKind.DOODLE) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.WEBP
        val quality = if (kind == DoodleKind.DOODLE) 100 else 90
        java.io.ByteArrayOutputStream().use { stream ->
            bitmap.compress(format, quality, stream)
            stream.toByteArray()
        }
    }.onFailure { Logx.w("Could not encode a doodle", it) }.getOrNull()

    fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
