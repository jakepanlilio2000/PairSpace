// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.doodle

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.MotionEvent
import android.view.View
import com.pairspace.app.domain.Doodle
import com.pairspace.app.domain.DoodleDoc
import com.pairspace.app.domain.DoodlePoint
import com.pairspace.app.domain.DoodleStroke
import com.pairspace.app.ui.ImageDecode
import com.pairspace.app.ui.Palette
import kotlin.math.min

/**
 * Finger-drawing surface (`H §1.3`): square, no allocation in `onDraw`, commits one stroke per
 * touch-up, and maps screen pixels into the logical 1000² space so the drawing is
 * resolution-independent. `readOnly` is the widget-preview path.
 */
class DoodleView(context: Context, private val palette: Palette) : View(context) {

    private var document: DoodleDoc = DoodleDoc()
    private var brushColor: Int = 0
    private var brushWidth: Int = 1
    private var readOnly: Boolean = false
    private var inFlight: DoodleStroke? = null
    private var activePointer: Int = -1
    private var photo: Bitmap? = null
    private var photoPath: String? = null
    private var lastEmitted: ((DoodleDoc) -> Unit)? = null

    init {
        contentDescription = "Drawing canvas"
        isFocusable = true
        setBackgroundColor(palette.surfaceAlt)
    }

    fun setDocument(doc: DoodleDoc) {
        document = doc
        if (doc.photoPath != photoPath) {
            photo?.recycle()
            photo = null
            photoPath = doc.photoPath
            photo = doc.photoPath?.let { ImageDecode.sampled(it, 768) }
        }
        invalidate()
    }

    /** Committed strokes only (never the in-flight one). */
    fun document(): DoodleDoc = document

    fun setBrush(colorIndex: Int, widthStep: Int) {
        brushColor = Doodle.normalizeColorIndex(colorIndex)
        brushWidth = Doodle.normalizeWidthStep(widthStep)
    }

    fun setReadOnly(value: Boolean) {
        readOnly = value
        isClickable = !value
    }

    fun onDocumentCommitted(listener: (DoodleDoc) -> Unit) {
        lastEmitted = listener
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val side = if (width == 0) height else if (height == 0) width else min(width, height)
        setMeasuredDimension(side, side)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val side = min(width, height).toFloat()
        val scale = side / Doodle.LOGICAL_SIZE
        DoodleRenderer.draw(canvas, document, 0f, 0f, scale, photo)
        val live = inFlight ?: return
        DoodleRenderer.draw(canvas, DoodleDoc(strokes = listOf(live)), 0f, 0f, scale)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (readOnly) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                activePointer = event.getPointerId(0)
                inFlight = Doodle.newStroke(toLogical(event.x, event.y), brushColor, brushWidth)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (activePointer < 0) return false
                val index = event.findPointerIndex(activePointer)
                if (index < 0) return false
                val stroke = inFlight ?: return false
                inFlight = Doodle.appendPoint(stroke, toLogical(event.getX(index), event.getY(index)))
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val stroke = inFlight
                inFlight = null
                activePointer = -1
                parent?.requestDisallowInterceptTouchEvent(false)
                if (stroke != null && event.actionMasked == MotionEvent.ACTION_UP) {
                    document = document.add(stroke)
                    lastEmitted?.invoke(document)
                }
                invalidate()
                return true
            }
        }
        return false
    }

    private fun toLogical(x: Float, y: Float): DoodlePoint {
        val side = min(width, height).toFloat()
        if (side <= 0f) return DoodlePoint(0f, 0f)
        return Doodle.clampPoint(DoodlePoint(x / side * Doodle.LOGICAL_SIZE, y / side * Doodle.LOGICAL_SIZE))
    }

    fun recycle() {
        photo?.recycle()
        photo = null
    }
}
