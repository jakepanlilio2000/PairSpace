// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.features.cropper.CropMath
import com.pairspace.app.features.cropper.FloatRect
import com.pairspace.app.features.cropper.IntRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Contract for the android-free crop geometry (feature item 7,
 * `features/cropper/CropMath.kt`).
 *
 * Properties pinned here: the fitted image keeps the bitmap's aspect ratio; zoom is clamped to
 * `MIN_ZOOM..MAX_ZOOM`; a clamped offset keeps the crop window covered by the image; the
 * bitmap-space crop rectangle always lies inside the image for the square / 4:5 / 16:9 presets;
 * and every degenerate input (0-sized bitmap/view, empty crop) returns an empty rectangle
 * instead of throwing.
 */
class CropMathTest {

    private val viewWidth = 1_000f
    private val viewHeight = 800f

    private fun assertInsideBitmap(rect: IntRect, bitmapWidth: Int, bitmapHeight: Int, label: String) {
        assertTrue("$label: left ${rect.left} < 0", rect.left >= 0)
        assertTrue("$label: top ${rect.top} < 0", rect.top >= 0)
        assertTrue("$label: right ${rect.right} > $bitmapWidth", rect.right <= bitmapWidth)
        assertTrue("$label: bottom ${rect.bottom} > $bitmapHeight", rect.bottom <= bitmapHeight)
        assertTrue("$label: empty rect $rect", !rect.isEmpty)
    }

    // -------------------------------------------------------------------- aspect presets

    @Test
    fun `aspect presets parse case insensitively`() {
        assertEquals(1f, CropMath.aspectValue(CropMath.ASPECT_SQUARE)!!, 1e-6f)
        assertEquals(4f / 5f, CropMath.aspectValue(CropMath.ASPECT_PORTRAIT)!!, 1e-6f)
        assertEquals(16f / 9f, CropMath.aspectValue(CropMath.ASPECT_WIDE)!!, 1e-6f)
        assertEquals(1f, CropMath.aspectValue("square")!!, 1e-6f)
        assertEquals(0.8f, CropMath.aspectValue(" 4:5 ")!!, 1e-6f)
        assertNull("FREE means no forced ratio", CropMath.aspectValue(CropMath.ASPECT_FREE))
        assertNull(CropMath.aspectValue(null))
        assertNull(CropMath.aspectValue("nonsense"))
    }

    @Test
    fun `preset ids are unique non empty and pinned`() {
        val presets = CropMath.presets
        assertEquals("square, portrait, wide and free", 4, presets.size)
        assertEquals("preset ids must be unique", presets.size, presets.toSet().size)
        for (preset in presets) {
            assertTrue("preset id must be non-empty", preset.isNotBlank())
            assertEquals("preset ids are uppercase", preset, preset.uppercase())
        }
        assertEquals(listOf("1:1", "4:5", "16:9", "FREE"), presets)
    }

    @Test
    fun `centered crop of each preset keeps the aspect and stays in the view`() {
        for (preset in CropMath.presets) {
            val aspect = CropMath.aspectValue(preset) ?: continue
            val crop = CropMath.centeredCrop(viewWidth, viewHeight, aspect, inset = 0f)
            assertTrue("$preset crop empty: $crop", !crop.isEmpty)
            assertEquals("$preset aspect drifted", aspect, crop.width / crop.height, 1e-3f)
            assertTrue("$preset left<0", crop.left >= 0f)
            assertTrue("$preset top<0", crop.top >= 0f)
            assertTrue("$preset right>view", crop.right <= viewWidth + 1e-3f)
            assertTrue("$preset bottom>view", crop.bottom <= viewHeight + 1e-3f)
        }
    }

    @Test
    fun `centered crop honours the handle inset`() {
        val inset = 24f
        val crop = CropMath.centeredCrop(viewWidth, viewHeight, 1f, inset)
        assertTrue("left handle hidden: ${crop.left}", crop.left >= inset - 1e-3f)
        assertTrue("top handle hidden: ${crop.top}", crop.top >= inset - 1e-3f)
        assertTrue("right handle hidden: ${crop.right}", crop.right <= viewWidth - inset + 1e-3f)
        assertTrue("bottom handle hidden: ${crop.bottom}", crop.bottom <= viewHeight - inset + 1e-3f)
        // A negative inset must not invert the rectangle.
        assertTrue(!CropMath.centeredCrop(viewWidth, viewHeight, 1f, -50f).isEmpty)
    }

    // --------------------------------------------------------------------- fitted rect

    @Test
    fun `fitted rect preserves the bitmap aspect ratio and fits the view`() {
        val bitmaps = listOf(400 to 200, 200 to 400, 1_600 to 1_200, 3_000 to 1_000)
        for ((bw, bh) in bitmaps) {
            val image = CropMath.fittedRect(bw, bh, viewWidth, viewHeight, 1f, 0f, 0f)
            val expected = bw.toFloat() / bh.toFloat()
            assertEquals(
                "aspect ratio drifted for ${bw}x$bh: $image",
                expected,
                image.width / image.height,
                1e-3f,
            )
            assertTrue("image wider than view for ${bw}x$bh", image.width <= viewWidth + 1e-3f)
            assertTrue("image taller than view for ${bw}x$bh", image.height <= viewHeight + 1e-3f)
            // "Fit" means at least one axis fills the view exactly.
            val fillsWidth = abs(image.width - viewWidth) < 1e-3f
            val fillsHeight = abs(image.height - viewHeight) < 1e-3f
            assertTrue("${bw}x$bh must fit one axis exactly: $image", fillsWidth || fillsHeight)
        }
    }

    @Test
    fun `fitted rect clamps the zoom range`() {
        val base = CropMath.fittedRect(400, 200, viewWidth, viewHeight, 1f, 0f, 0f)
        val zoomedOut = CropMath.fittedRect(400, 200, viewWidth, viewHeight, 0.1f, 0f, 0f)
        assertEquals("zoom below MIN_ZOOM must clamp", base, zoomedOut)

        val maxZoom = CropMath.fittedRect(400, 200, viewWidth, viewHeight, 100f, 0f, 0f)
        assertEquals(
            "zoom above MAX_ZOOM must clamp to 8x",
            base.width * CropMath.MAX_ZOOM,
            maxZoom.width,
            1e-2f,
        )
        assertEquals(base.height * CropMath.MAX_ZOOM, maxZoom.height, 1e-2f)
    }

    @Test
    fun `fitted rect applies the offset`() {
        val base = CropMath.fittedRect(400, 200, viewWidth, viewHeight, 1f, 0f, 0f)
        val moved = CropMath.fittedRect(400, 200, viewWidth, viewHeight, 1f, 30f, -40f)
        assertEquals(base.left + 30f, moved.left, 1e-3f)
        assertEquals(base.top - 40f, moved.top, 1e-3f)
        assertEquals(base.width, moved.width, 1e-3f)
        assertEquals(base.height, moved.height, 1e-3f)
    }

    @Test
    fun `fitted rect handles degenerate sizes`() {
        assertEquals(FloatRect(0f, 0f, 0f, 0f), CropMath.fittedRect(0, 200, viewWidth, viewHeight, 1f, 0f, 0f))
        assertEquals(FloatRect(0f, 0f, 0f, 0f), CropMath.fittedRect(400, 0, viewWidth, viewHeight, 1f, 0f, 0f))
        assertEquals(FloatRect(0f, 0f, 0f, 0f), CropMath.fittedRect(-5, 100, viewWidth, viewHeight, 1f, 0f, 0f))
        assertEquals(FloatRect(0f, 0f, 0f, 0f), CropMath.fittedRect(400, 200, 0f, viewHeight, 1f, 0f, 0f))
        assertEquals(FloatRect(0f, 0f, 0f, 0f), CropMath.fittedRect(400, 200, viewWidth, -1f, 1f, 0f, 0f))
        assertTrue(CropMath.fittedRect(400, 200, 1f, 1f, 1f, 0f, 0f).width > 0f)
    }

    // ---------------------------------------------------------------------- clampOffset

    @Test
    fun `clamped offset keeps the crop window covered`() {
        val crop = CropMath.centeredCrop(viewWidth, viewHeight, 1f, 0f)
        val zoom = CropMath.minimumZoom(400, 200, viewWidth, viewHeight, crop)
        val base = CropMath.fittedRect(400, 200, viewWidth, viewHeight, zoom, 0f, 0f)
        for ((dx, dy) in listOf(10_000f to 10_000f, -10_000f to -10_000f, 500f to -500f)) {
            val (x, y) = CropMath.clampOffset(dx, dy, 400, 200, viewWidth, viewHeight, zoom, crop)
            val image = FloatRect(base.left + x, base.top + y, base.width, base.height)
            assertTrue("clamped image must cover the crop left", image.left <= crop.left + 1e-3f)
            assertTrue("clamped image must cover the crop top", image.top <= crop.top + 1e-3f)
            assertTrue("clamped image must cover the crop right", image.right >= crop.right - 1e-3f)
            assertTrue("clamped image must cover the crop bottom", image.bottom >= crop.bottom - 1e-3f)
        }
    }

    @Test
    fun `clamp offset centres an axis the image cannot cover`() {
        // 4:1 panorama at zoom 1 is narrower than a square crop after fitting: x cannot cover.
        val crop = CropMath.centeredCrop(viewWidth, viewHeight, 1f, 0f)
        val (x, _) = CropMath.clampOffset(10_000f, 0f, 4_000, 1_000, viewWidth, viewHeight, 1f, crop)
        assertTrue("x offset must be a finite centre value, was $x", x.isFinite())
        assertTrue("x offset must stay small, was $x", abs(x) <= viewWidth)
    }

    @Test
    fun `clamp offset falls back to zero for a degenerate image`() {
        val (x, y) = CropMath.clampOffset(5f, 7f, 0, 0, viewWidth, viewHeight, 1f, FloatRect(0f, 0f, 0f, 0f))
        assertEquals(0f, x, 0f)
        assertEquals(0f, y, 0f)
    }

    // ------------------------------------------------------------------------ cropRect

    @Test
    fun `crop rect lies inside the bitmap for every preset`() {
        val bitmaps = listOf(400 to 200, 200 to 400, 1_600 to 1_200, 1_080 to 1_920)
        for (preset in CropMath.presets) {
            val aspect = CropMath.aspectValue(preset)
            for ((bw, bh) in bitmaps) {
                val crop = CropMath.centeredCrop(viewWidth, viewHeight, aspect, 0f)
                val zoom = CropMath.minimumZoom(bw, bh, viewWidth, viewHeight, crop)
                val (x, y) = CropMath.clampOffset(0f, 0f, bw, bh, viewWidth, viewHeight, zoom, crop)
                val image = CropMath.fittedRect(bw, bh, viewWidth, viewHeight, zoom, x, y)
                val rect = CropMath.cropRect(image, crop, bw, bh)
                assertInsideBitmap(rect, bw, bh, "$preset on ${bw}x$bh")
                if (aspect != null) {
                    assertEquals(
                        "$preset cropped rect lost its aspect on ${bw}x$bh: $rect",
                        aspect,
                        rect.width.toFloat() / rect.height.toFloat(),
                        0.02f,
                    )
                }
            }
        }
    }

    @Test
    fun `crop rect maps the full image window`() {
        val image = FloatRect(0f, 0f, 200f, 100f)
        val crop = FloatRect(0f, 0f, 200f, 100f)
        assertEquals(IntRect(0, 0, 400, 200), CropMath.cropRect(image, crop, 400, 200))
    }

    @Test
    fun `crop rect clamps a window outside the image`() {
        // A square crop over a 2:1 image: the window extends below the bitmap and must be cut.
        val image = FloatRect(0f, 0f, 1_000f, 500f)
        val crop = FloatRect(100f, 0f, 800f, 800f)
        val rect = CropMath.cropRect(image, crop, 400, 200)
        assertInsideBitmap(rect, 400, 200, "clamped square")
        assertEquals(200, rect.height)
        assertEquals(360, rect.right)
    }

    @Test
    fun `crop rect is empty for degenerate input`() {
        assertEquals(IntRect(0, 0, 0, 0), CropMath.cropRect(FloatRect(0f, 0f, 0f, 0f), FloatRect(0f, 0f, 10f, 10f), 100, 100))
        assertEquals(IntRect(0, 0, 0, 0), CropMath.cropRect(FloatRect(0f, 0f, 10f, 10f), FloatRect(0f, 0f, 0f, 0f), 100, 100))
        assertEquals(IntRect(0, 0, 0, 0), CropMath.cropRect(FloatRect(0f, 0f, 10f, 10f), FloatRect(0f, 0f, 5f, 5f), 0, 100))
        assertEquals(IntRect(0, 0, 0, 0), CropMath.cropRect(FloatRect(0f, 0f, 10f, 10f), FloatRect(0f, 0f, 5f, 5f), 100, 0))
    }

    @Test
    fun `minimum zoom is at least one and covers the crop`() {
        val crop = CropMath.centeredCrop(viewWidth, viewHeight, 1f, 0f)
        val zoom = CropMath.minimumZoom(400, 200, viewWidth, viewHeight, crop)
        assertTrue("minimum zoom must not go below MIN_ZOOM", zoom >= CropMath.MIN_ZOOM)
        val image = CropMath.fittedRect(400, 200, viewWidth, viewHeight, zoom, 0f, 0f)
        assertTrue("zoomed image must cover the crop width: $image vs $crop", image.width >= crop.width - 1e-2f)
        assertTrue("zoomed image must cover the crop height: $image vs $crop", image.height >= crop.height - 1e-2f)
    }

    @Test
    fun `minimum zoom falls back to one for degenerate input`() {
        assertEquals(CropMath.MIN_ZOOM, CropMath.minimumZoom(0, 0, viewWidth, viewHeight, FloatRect(0f, 0f, 100f, 100f)), 0f)
        assertEquals(CropMath.MIN_ZOOM, CropMath.minimumZoom(400, 200, viewWidth, viewHeight, FloatRect(0f, 0f, 0f, 0f)), 0f)
    }
}



