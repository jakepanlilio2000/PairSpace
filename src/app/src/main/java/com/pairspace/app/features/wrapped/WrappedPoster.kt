// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.wrapped

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import com.pairspace.app.domain.CoupleWrappedCards
import com.pairspace.app.domain.WrappedStats
import com.pairspace.app.domain.WrappedStrings
import com.pairspace.app.ui.Palette

/**
 * Composes the Wrapped cards into one shareable PNG (`H §4.6`), 1080 × 1920 by default. The
 * bitmap is created on `App.io` and recycled by the caller after `compress`.
 */
object WrappedPoster {

    const val WIDTH = 1_080
    const val HEIGHT = 1_920

    fun render(
        context: Context,
        stats: WrappedStats,
        strings: WrappedStrings,
        palette: Palette,
        width: Int = WIDTH,
        height: Int = HEIGHT,
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(palette.background)
        val renderer = WrappedCardRenderer(context, palette)
        val cards = CoupleWrappedCards.cards(stats, strings)
        val gap = 24f
        val cardHeight = (height - gap * (cards.size + 1)) / cards.size
        var top = gap
        for (card in cards) {
            val cardBitmap = renderer.render(card, width - (gap * 2).toInt(), cardHeight.toInt())
            canvas.drawBitmap(cardBitmap, gap, top, Paint(Paint.FILTER_BITMAP_FLAG))
            cardBitmap.recycle()
            top += cardHeight + gap
        }
        return bitmap
    }
}
