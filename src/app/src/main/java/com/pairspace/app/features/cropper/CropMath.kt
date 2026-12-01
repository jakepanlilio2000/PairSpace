// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.cropper

import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure crop geometry for [PhotoCropperActivity] (part of the v3 content batch).
 *
 * Deliberately android-free: `android.graphics` types are absent so the maths can be exercised
 * by plain JVM unit tests, while the activity/view only does drawing and touch handling.
 *
 * Coordinate spaces:
 * * **view space** — pixels inside the crop view (`FloatRect`), origin top-left of the view;
 * * **bitmap space** — pixels inside the source bitmap (`IntRect`), origin top-left of the image.
 *
 * The view shows the image "fit + zoom + offset" under a fixed crop window. Every function is
 * total: degenerate inputs (0-sized bitmap/view, tiny crops) return an empty rectangle instead of
 * throwing, so an exotic picker result can never crash the cropper.
 */
data class IntRect(val left: Int, val top: Int, val width: Int, val height: Int) {
    val right: Int get() = left + width
    val bottom: Int get() = top + height
    val isEmpty: Boolean get() = width <= 0 || height <= 0
}

data class FloatRect(val left: Float, val top: Float, val width: Float, val height: Float) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height
    val isEmpty: Boolean get() = width <= 0f || height <= 0f
}

object CropMath {

    /** Aspect preset ids (also stored in the `crop_aspect` intent extra). */
    const val ASPECT_SQUARE = "1:1"
    const val ASPECT_PORTRAIT = "4:5"
    const val ASPECT_WIDE = "16:9"
    const val ASPECT_FREE = "FREE"

    val presets: List<String> = listOf(ASPECT_SQUARE, ASPECT_PORTRAIT, ASPECT_WIDE, ASPECT_FREE)

    const val MIN_ZOOM = 1f
    const val MAX_ZOOM = 8f

    /** Width/height ratio for an aspect preset key; `null` means "free" (no forced ratio). */
    fun aspectValue(key: String?): Float? = when (key?.trim()?.uppercase(Locale.ROOT)) {
        "1:1", "SQUARE" -> 1f
        "4:5", "PORTRAIT" -> 4f / 5f
        "16:9", "WIDE" -> 16f / 9f
        "3:2" -> 3f / 2f
        else -> null
    }

    /** Largest crop window of [aspect] centred in the view; [inset] keeps the handles visible. */
    fun centeredCrop(viewWidth: Float, viewHeight: Float, aspect: Float?, inset: Float = 0f): FloatRect {
        val safeInset = inset.coerceAtLeast(0f)
        val availableWidth = (viewWidth - safeInset * 2f).coerceAtLeast(1f)
        val availableHeight = (viewHeight - safeInset * 2f).coerceAtLeast(1f)
        if (aspect == null || aspect <= 0f || !aspect.isFinite()) {
            return FloatRect(safeInset, safeInset, availableWidth, availableHeight)
        }
        var width = availableWidth
        var height = width / aspect
        if (height > availableHeight) {
            height = availableHeight
            width = height * aspect
        }
        return FloatRect(
            safeInset + (availableWidth - width) / 2f,
            safeInset + (availableHeight - height) / 2f,
            width,
            height,
        )
    }

    /**
     * Rectangle the image occupies in view space: fit inside the view, then scaled by [zoom] and
     * translated by ([offsetX], [offsetY]). Zoom is clamped to [MIN_ZOOM]..[MAX_ZOOM].
     */
    fun fittedRect(
        bitmapWidth: Int,
        bitmapHeight: Int,
        viewWidth: Float,
        viewHeight: Float,
        zoom: Float,
        offsetX: Float,
        offsetY: Float,
    ): FloatRect {
        if (bitmapWidth <= 0 || bitmapHeight <= 0 || viewWidth <= 0f || viewHeight <= 0f) {
            return FloatRect(0f, 0f, 0f, 0f)
        }
        val fitScale = min(viewWidth / bitmapWidth, viewHeight / bitmapHeight)
        val scale = fitScale * zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val width = bitmapWidth * scale
        val height = bitmapHeight * scale
        return FloatRect((viewWidth - width) / 2f + offsetX, (viewHeight - height) / 2f + offsetY, width, height)
    }

    /** Smallest zoom that still lets the image cover [crop] completely. */
    fun minimumZoom(
        bitmapWidth: Int,
        bitmapHeight: Int,
        viewWidth: Float,
        viewHeight: Float,
        crop: FloatRect,
    ): Float {
        val fit = fittedRect(bitmapWidth, bitmapHeight, viewWidth, viewHeight, MIN_ZOOM, 0f, 0f)
        if (fit.width <= 0f || fit.height <= 0f || crop.isEmpty) return MIN_ZOOM
        return max(MIN_ZOOM, max(crop.width / fit.width, crop.height / fit.height))
    }

    /**
     * Clamps a proposed image offset so the crop window stays fully covered at [zoom].
     * When the image cannot cover the window in one axis (mid-gesture, zoom still changing) the
     * axis is centred instead of thrown away, so the gesture never "jumps".
     */
    fun clampOffset(
        offsetX: Float,
        offsetY: Float,
        bitmapWidth: Int,
        bitmapHeight: Int,
        viewWidth: Float,
        viewHeight: Float,
        zoom: Float,
        crop: FloatRect,
    ): Pair<Float, Float> {
        val base = fittedRect(bitmapWidth, bitmapHeight, viewWidth, viewHeight, zoom, 0f, 0f)
        if (base.isEmpty) return 0f to 0f
        val minX = crop.left - base.left
        val maxX = crop.right - base.right
        val minY = crop.top - base.top
        val maxY = crop.bottom - base.bottom
        val x = if (minX <= maxX) offsetX.coerceIn(minX, maxX) else (minX + maxX) / 2f
        val y = if (minY <= maxY) offsetY.coerceIn(minY, maxY) else (minY + maxY) / 2f
        return x to y
    }

    /**
     * Maps the crop window (view space) back to a pixel rectangle inside the bitmap, clamped to
     * the image bounds. The result is never empty for a non-empty [crop].
     */
    fun cropRect(
        image: FloatRect,
        crop: FloatRect,
        bitmapWidth: Int,
        bitmapHeight: Int,
    ): IntRect {
        if (image.isEmpty || crop.isEmpty || bitmapWidth <= 0 || bitmapHeight <= 0) return IntRect(0, 0, 0, 0)
        val scaleX = bitmapWidth / image.width
        val scaleY = bitmapHeight / image.height
        val left = ((crop.left - image.left) * scaleX).roundToInt().coerceIn(0, bitmapWidth - 1)
        val top = ((crop.top - image.top) * scaleY).roundToInt().coerceIn(0, bitmapHeight - 1)
        val width = (crop.width * scaleX).roundToInt().coerceIn(1, bitmapWidth - left)
        val height = (crop.height * scaleY).roundToInt().coerceIn(1, bitmapHeight - top)
        return IntRect(left, top, width, height)
    }
}



