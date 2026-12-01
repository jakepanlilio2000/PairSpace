// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.cropper

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.pairspace.app.ui.Palette

/**
 * Crop surface for [PhotoCropperActivity]: shows the image under a fixed crop window and lets the
 * user pinch-zoom and drag it. All geometry lives in [CropMath] (android-free, unit-tested); this
 * class only draws and forwards touch input.
 *
 * The overlay colours come from the [Palette] passed by the activity (`cropScrim`/`cropBorder`/
 * `cropGrid`) instead of hardcoded literals — AGENTS §6 / gap-2 B item G-B9.
 *
 * No AndroidX: framework [ScaleGestureDetector] and [View] only.
 */
@SuppressLint("ViewConstructor") // Created programmatically with an explicit palette.
class CropView(context: Context, palette: Palette) : View(context) {

    private var bitmap: Bitmap? = null
    private var aspectKey: String = CropMath.ASPECT_SQUARE
    private var zoom = 1f
    private var offsetX = 0f
    private var offsetY = 0f
    private var minimumZoom = CropMath.MIN_ZOOM
    private var crop = FloatRect(0f, 0f, 0f, 0f)

    private val inset = dp(6f)
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val dimPaint = Paint().apply { color = palette.cropScrim }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = palette.cropBorder
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.7f)
        color = palette.cropGrid
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = palette.cropBorder
    }
    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val next = (zoom * detector.scaleFactor).coerceIn(minimumZoom, CropMath.MAX_ZOOM)
                // Scale around the pinch focus so the image does not slide away under the fingers.
                val focusX = detector.focusX
                val focusY = detector.focusY
                val base = currentImage()
                if (!base.isEmpty) {
                    val imageCenterX = base.left + base.width / 2f
                    val imageCenterY = base.top + base.height / 2f
                    val ratio = next / zoom
                    offsetX += (imageCenterX - focusX) * (ratio - 1f)
                    offsetY += (imageCenterY - focusY) * (ratio - 1f)
                }
                zoom = next
                clamp()
                invalidate()
                return true
            }
        },
    )

    private var dragging = false
    private var lastX = 0f
    private var lastY = 0f

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    /** Attaches a (already EXIF-corrected, bounded) bitmap and re-centres the transform. */
    fun setBitmap(value: Bitmap) {
        bitmap = value
        zoom = CropMath.MIN_ZOOM
        offsetX = 0f
        offsetY = 0f
        recomputeCrop()
        // I-M1: the fresh bitmap may need more than MIN_ZOOM to cover the crop window (a 4:3
        // photo under the square preset). Without this the overlay showed a crop the saved JPEG
        // did not have, because cropRectInBitmap() clamps to the letterboxed image.
        zoom = zoom.coerceAtLeast(minimumZoom)
        clamp()
        invalidate()
    }

    fun setAspect(key: String) {
        aspectKey = key
        recomputeCrop()
        zoom = zoom.coerceAtLeast(minimumZoom)
        clamp()
        invalidate()
    }

    fun aspect(): String = aspectKey

    /** Current crop in bitmap pixels, or null before a bitmap/measure pass exists. */
    fun cropRectInBitmap(): IntRect? {
        val source = bitmap ?: return null
        val rect = CropMath.cropRect(currentImage(), crop, source.width, source.height)
        return if (rect.isEmpty) null else rect
    }

    fun currentZoom(): Float = zoom

    fun currentOffset(): Pair<Float, Float> = offsetX to offsetY

    /** Restores a transform saved across a configuration change (position only, not content). */
    fun restore(zoomValue: Float, restoredOffsetX: Float, restoredOffsetY: Float) {
        zoom = zoomValue.coerceIn(CropMath.MIN_ZOOM, CropMath.MAX_ZOOM)
        offsetX = restoredOffsetX
        offsetY = restoredOffsetY
        recomputeCrop()
        // I-M1: same clamp as setBitmap/setAspect — a restored zoom below the fit is under-zoomed.
        zoom = zoom.coerceAtLeast(minimumZoom)
        clamp()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recomputeCrop()
        // I-M1: the first measure pass is what computes `minimumZoom`; a bitmap attached before
        // layout would otherwise stay at zoom 1 and under-fill a non-matching crop window.
        zoom = zoom.coerceAtLeast(minimumZoom)
        clamp()
    }

    private fun recomputeCrop() {
        if (width <= 0 || height <= 0) return
        crop = CropMath.centeredCrop(width.toFloat(), height.toFloat(), CropMath.aspectValue(aspectKey), inset)
        val source = bitmap
        minimumZoom = if (source == null) {
            CropMath.MIN_ZOOM
        } else {
            CropMath.minimumZoom(source.width, source.height, width.toFloat(), height.toFloat(), crop)
        }
    }

    private fun currentImage(): FloatRect {
        val source = bitmap ?: return FloatRect(0f, 0f, 0f, 0f)
        return CropMath.fittedRect(
            source.width,
            source.height,
            width.toFloat(),
            height.toFloat(),
            zoom,
            offsetX,
            offsetY,
        )
    }

    private fun clamp() {
        val source = bitmap ?: return
        if (width <= 0 || height <= 0) return
        val clamped = CropMath.clampOffset(
            offsetX,
            offsetY,
            source.width,
            source.height,
            width.toFloat(),
            height.toFloat(),
            zoom,
            crop,
        )
        offsetX = clamped.first
        offsetY = clamped.second
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bitmap == null) return false
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                lastX = event.x
                lastY = event.y
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scaleDetector.isInProgress && dragging) {
                    offsetX += event.x - lastX
                    offsetY += event.y - lastY
                    clamp()
                    invalidate()
                }
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // Continuing with the remaining finger: resync the drag anchor so the image
                // does not jump by the distance between the two pointers.
                val index = event.actionIndex
                val other = if (index == 0) 1 else 0
                if (other < event.pointerCount) {
                    lastX = event.getX(other)
                    lastY = event.getY(other)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val source = bitmap ?: return
        if (crop.isEmpty) return
        val image = currentImage()
        val destination = RectF(image.left, image.top, image.right, image.bottom)
        canvas.save()
        canvas.clipRect(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawBitmap(source, null, destination, bitmapPaint)
        canvas.restore()

        // Dim everything outside the crop window (four rects, no saveLayer needed).
        canvas.drawRect(0f, 0f, width.toFloat(), crop.top, dimPaint)
        canvas.drawRect(0f, crop.bottom, width.toFloat(), height.toFloat(), dimPaint)
        canvas.drawRect(0f, crop.top, crop.left, crop.bottom, dimPaint)
        canvas.drawRect(crop.right, crop.top, width.toFloat(), crop.bottom, dimPaint)

        // 3x3 rule-of-thirds grid + border + corner handles.
        for (step in 1..2) {
            val x = crop.left + crop.width * step / 3f
            val y = crop.top + crop.height * step / 3f
            canvas.drawLine(x, crop.top, x, crop.bottom, gridPaint)
            canvas.drawLine(crop.left, y, crop.right, y, gridPaint)
        }
        canvas.drawRect(crop.left, crop.top, crop.right, crop.bottom, borderPaint)
        val radius = dp(4f)
        val corners = floatArrayOf(
            crop.left, crop.top,
            crop.right, crop.top,
            crop.left, crop.bottom,
            crop.right, crop.bottom,
        )
        for (index in 0 until corners.size step 2) {
            canvas.drawCircle(corners[index], corners[index + 1], radius, handlePaint)
        }
    }
}


