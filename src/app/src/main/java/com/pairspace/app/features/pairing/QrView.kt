// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.pairing

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import com.pairspace.app.domain.qr.BooleanMatrix
import com.pairspace.app.domain.qr.QrMatrix

/**
 * Palette-aware QR renderer (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §3.6).
 *
 * No library, no bitmap: integer modules drawn with `drawRect`, a four-module quiet zone in the
 * background colour, no allocation in `onDraw` and no anti-aliasing (a scanner needs crisp blocks).
 * The invite code itself is never in the content description, and the pairing screen's screenshot
 * guard still aborts an attempt.
 */
class QrView(context: Context) : View(context) {

    private var matrix: BooleanMatrix? = null
    private var foreground: Int = 0xFF241D1A.toInt()
    private var background: Int = 0xFFFFFFFF.toInt()
    private val modulePaint = Paint()
    private val backgroundPaint = Paint()

    init {
        contentDescription = "Pairing QR code, scan it with the other phone"
        isFocusable = true
    }

    fun setMatrix(value: BooleanMatrix?) {
        matrix = value
        invalidate()
    }

    fun setPalette(foreground: Int, background: Int) {
        this.foreground = foreground
        this.background = background
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val size = if (width > 0) width else MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val value = matrix ?: return
        backgroundPaint.color = background
        modulePaint.color = foreground
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), backgroundPaint)
        val total = value.size + QrMatrix.QUIET_ZONE_MODULES * 2
        val module = minOf(width, height) / total
        if (module < 2) {
            // Too small to scan: draw nothing rather than a blurry block (the screen shows copy).
            return
        }
        val offset = module * QrMatrix.QUIET_ZONE_MODULES
        for (row in 0 until value.size) {
            for (col in 0 until value.size) {
                if (!value[row, col]) continue
                val left = (offset + col * module).toFloat()
                val top = (offset + row * module).toFloat()
                canvas.drawRect(left, top, left + module, top + module, modulePaint)
            }
        }
    }

    /** True when the current bounds can render crisp modules (≥2 px each). */
    fun canRender(): Boolean {
        val value = matrix ?: return false
        val total = value.size + QrMatrix.QUIET_ZONE_MODULES * 2
        return width > 0 && minOf(width, height) / total >= 2
    }
}
