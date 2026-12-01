// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.wrapped

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.pairspace.app.domain.WrappedCard
import com.pairspace.app.domain.WrappedCardKind
import com.pairspace.app.ui.Palette
import java.text.NumberFormat
import java.util.Locale

/**
 * `Canvas`-only card renderer (`docs/design/H_WIDGET_WRAPPED.md` §4.6). Palette tokens only, both
 * themes correct by construction; integers are formatted with [NumberFormat] and money is already
 * formatted by the pure layer through `ExpenseSplit.formatMinor` (currency-correct).
 */
class WrappedCardRenderer(private val context: Context, private val palette: Palette) {

    fun render(card: WrappedCard, widthPx: Int, heightPx: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        draw(canvas, card, widthPx.toFloat(), heightPx.toFloat(), margin = widthPx * 0.06f)
        return bitmap
    }

    private fun draw(canvas: Canvas, card: WrappedCard, width: Float, height: Float, margin: Float) {
        canvas.drawColor(palette.background)
        val accent = accentFor(card.kind)
        val titlePaint = paint(palette.inkFaint, size = height * 0.028f, medium = true)
        canvas.drawText(card.title.uppercase(Locale.ROOT), margin, margin + height * 0.03f, titlePaint)

        if (card.kind == WrappedCardKind.COVER) {
            drawCover(canvas, card, width, height, margin)
            return
        }
        var cursor = margin + height * 0.07f
        val valuePaint = paint(palette.ink, size = height * 0.085f, light = true)
        val captionPaint = paint(palette.inkSoft, size = height * 0.032f)
        val columns = if (card.stats.size <= 2) 1 else 2
        val cellWidth = (width - margin * 2) / columns
        for ((index, entry) in card.stats.withIndex()) {
            val column = index % columns
            val row = index / columns
            val left = margin + column * cellWidth
            val top = cursor + row * height * 0.13f
            canvas.drawText(entry.second, left, top + height * 0.06f, valuePaint)
            canvas.drawText(entry.first, left, top + height * 0.095f, captionPaint)
        }
        cursor += ((card.stats.size + columns - 1) / columns) * height * 0.13f + height * 0.02f

        if (card.tags.isNotEmpty()) {
            val chipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = accent; alpha = 0x33 }
            val chipText = paint(palette.ink, size = height * 0.028f)
            var x = margin
            var y = cursor
            for (tag in card.tags.take(5)) {
                val textWidth = chipText.measureText(tag)
                val rect = RectF(x, y, x + textWidth + height * 0.04f, y + height * 0.05f)
                canvas.drawRoundRect(rect, height * 0.025f, height * 0.025f, chipPaint)
                canvas.drawText(tag, x + height * 0.02f, y + height * 0.035f, chipText)
                x = rect.right + height * 0.015f
                if (x > width - margin - height * 0.15f) {
                    x = margin
                    y += height * 0.065f
                }
            }
            cursor = y + height * 0.09f
        }
        val linePaint = paint(palette.inkSoft, size = height * 0.03f)
        for (line in card.lines.take(3)) {
            if (cursor > height - margin) break
            canvas.drawText(clamp(line, linePaint, width - margin * 2), margin, cursor, linePaint)
            cursor += height * 0.045f
        }
        val accentBar = Paint().apply { color = accent }
        canvas.drawRect(margin, height - margin - height * 0.012f, width - margin, height - margin, accentBar)
    }

    private fun drawCover(canvas: Canvas, card: WrappedCard, width: Float, height: Float, margin: Float) {
        val rect = RectF(margin, margin + height * 0.06f, width - margin, height - margin)
        val gradient = Paint().apply {
            shader = LinearGradient(
                rect.left, rect.top, rect.right, rect.bottom,
                palette.heroStart, palette.heroEnd, Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRoundRect(rect, height * 0.04f, height * 0.04f, gradient)
        val title = paint(palette.onHero, size = height * 0.075f, light = true)
        var cursor = rect.top + height * 0.16f
        canvas.drawText(card.title, rect.left + height * 0.05f, cursor, title)
        cursor += height * 0.09f
        val label = paint(palette.onHero, size = height * 0.045f)
        for (entry in card.stats.take(2)) {
            canvas.drawText(clamp(entry.first, label, rect.width() - height * 0.1f), rect.left + height * 0.05f, cursor, label)
            cursor += height * 0.07f
            canvas.drawText(clamp(entry.second, label, rect.width() - height * 0.1f), rect.left + height * 0.05f, cursor, label)
            cursor += height * 0.08f
        }
        val note = paint(palette.onHero, size = height * 0.03f)
        for (line in card.lines.take(3)) {
            if (cursor > rect.bottom - height * 0.06f) break
            canvas.drawText(clamp(line, note, rect.width() - height * 0.1f), rect.left + height * 0.05f, cursor, note)
            cursor += height * 0.045f
        }
    }

    private fun accentFor(kind: WrappedCardKind): Int = when (kind) {
        WrappedCardKind.COVER -> palette.primary
        WrappedCardKind.STATS -> palette.accent2
        WrappedCardKind.PLACES -> palette.accent3
        WrappedCardKind.MOMENTS -> palette.accent4
        WrappedCardKind.MONEY -> palette.success
    }

    private fun paint(color: Int, size: Float, medium: Boolean = false, light: Boolean = false): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textSize = size
            typeface = when {
                light -> Typeface.create("sans-serif-light", Typeface.NORMAL)
                medium -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
                else -> Typeface.create("sans-serif", Typeface.NORMAL)
            }
        }

    private fun clamp(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + "…") > maxWidth) end--
        return text.substring(0, end) + "…"
    }

    companion object {
        /** Locale-safe integer formatting reused by the screen labels. */
        fun integer(value: Int, locale: Locale = Locale.getDefault()): String =
            NumberFormat.getIntegerInstance(locale).format(value.toLong())
    }
}
