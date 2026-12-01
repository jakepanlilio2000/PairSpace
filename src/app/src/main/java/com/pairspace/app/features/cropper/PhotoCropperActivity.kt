// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.cropper

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.providers.LocalStorageProvider
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui
import java.io.ByteArrayOutputStream

/**
 * Offline photo cropper (v3 content item 4). No third-party crop library, no
 * `FileProvider` and no camera permission: callers pass an **absolute path already inside app
 * storage** and receive the cropped JPEG path back in [EXTRA_OUTPUT].
 *
 * ```kotlin
 * startActivityForResult(
 *     PhotoCropperActivity.intent(this, stagedPath, CropMath.ASPECT_PORTRAIT),
 *     PhotoCropperActivity.RC_CROP,
 * )
 * // onActivityResult: data?.getStringExtra(PhotoCropperActivity.EXTRA_OUTPUT)
 * ```
 *
 * Contract:
 * * `RESULT_OK` + [EXTRA_OUTPUT] — absolute path of the cropped file, written through
 *   `providers.storage.saveImage` so it lives in the same directory as every other app photo.
 * * `RESULT_CANCELED` — nothing is written; the caller owns (and should delete) its staged copy.
 *
 * The source is decoded with a bounded `inSampleSize` (long edge ≤ [EXTRA_MAX_EDGE], default
 * [LocalStorageProvider.MAX_EDGE_PX]) and EXIF-rotated before cropping, so portrait phone photos
 * are no longer stored sideways.
 */
class PhotoCropperActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var cropView: CropView
    private lateinit var chipsRow: LinearLayout
    private lateinit var useButton: TextView
    private lateinit var hint: TextView

    private var sourcePath: String = ""
    private var aspectKey: String = CropMath.ASPECT_SQUARE
    private var sourceBitmap: Bitmap? = null
    private var busy = false

    /** Transform restored after a configuration change (content itself is re-decoded). */
    private var restoredZoom = 1f
    private var restoredOffsetX = 0f
    private var restoredOffsetY = 0f
    private var restoreTransform = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        sourcePath = intent.getStringExtra(EXTRA_SOURCE)?.takeIf { it.isNotBlank() } ?: run {
            finish()
            return
        }
        aspectKey = intent.getStringExtra(EXTRA_ASPECT)?.let { key ->
            if (CropMath.aspectValue(key) != null || key.equals(CropMath.ASPECT_FREE, ignoreCase = true)) key else CropMath.ASPECT_SQUARE
        } ?: CropMath.ASPECT_SQUARE
        savedInstanceState?.let { state ->
            state.getString(KEY_ASPECT)?.let { aspectKey = it }
            restoredZoom = state.getFloat(KEY_ZOOM, 1f)
            restoredOffsetX = state.getFloat(KEY_OFFSET_X, 0f)
            restoredOffsetY = state.getFloat(KEY_OFFSET_Y, 0f)
            restoreTransform = true
        }
        val maxEdge = intent.getIntExtra(EXTRA_MAX_EDGE, LocalStorageProvider.MAX_EDGE_PX)
            .coerceIn(MIN_EDGE_PX, MAX_EDGE_PX)

        // G-B9: the crop-view overlay colours come from the palette, not literals.
        cropView = CropView(this, palette).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val canvas = FrameLayout(this).apply {
            setBackgroundColor(palette.surfaceAlt)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ).apply { topMargin = ui.dp(6) }
            addView(cropView)
        }
        hint = ui.text(getString(R.string.crop_hint), 12f, palette.inkFaint).apply {
            gravity = Gravity.CENTER
            setPadding(0, ui.dp(6), 0, ui.dp(6))
        }
        // G-B10: the preset row scrolls horizontally so four chips + large font never clip.
        chipsRow = ui.horizontal(Gravity.CENTER_VERTICAL).apply {
            setPadding(ui.dp(2), ui.dp(6), ui.dp(2), ui.dp(2))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        renderChips()
        val chipsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            addView(
                chipsRow,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        val header = ui.horizontal()
        header.addView(
            ui.text(getString(R.string.cancel), 16f, palette.inkSoft, medium = true).apply {
                gravity = Gravity.CENTER
                setPaddingRelative(ui.dp(6), ui.dp(10), ui.dp(16), ui.dp(10))
                ui.minTarget(this, 48)
                isClickable = true
                setOnClickListener { finish() }
            }
        )
        header.addView(
            ui.text(getString(R.string.crop_title), 17f, palette.ink, medium = true).apply {
                gravity = Gravity.CENTER_VERTICAL
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )

        useButton = ui.submitButton(getString(R.string.crop_use)) { release -> submit(release) }
        useButton.isEnabled = false

        val root = ui.vertical(0).apply {
            setBackgroundColor(palette.background)
            addView(header)
            addView(canvas)
            addView(hint)
            addView(chipsScroll)
            addView(ui.vertical(0).apply {
                setPadding(ui.dp(20), 0, ui.dp(20), ui.dp(16))
                addView(useButton)
            })
        }
        setContentView(root)
        loadBitmap(maxEdge)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_ASPECT, aspectKey)
        if (::cropView.isInitialized) {
            outState.putFloat(KEY_ZOOM, cropView.currentZoom())
            outState.putFloat(KEY_OFFSET_X, cropView.currentOffset().first)
            outState.putFloat(KEY_OFFSET_Y, cropView.currentOffset().second)
        }
    }

    override fun onDestroy() {
        sourceBitmap?.recycle()
        sourceBitmap = null
        super.onDestroy()
    }

    // -------------------------------------------------------------------- loading

    private fun loadBitmap(maxEdge: Int) {
        runIo {
            val decoded = runCatching { decodeBounded(sourcePath, maxEdge) }.getOrNull()
            val oriented = decoded?.let { runCatching { applyExif(sourcePath, it) }.getOrDefault(it) }
            if (decoded != null && oriented !== decoded) decoded.recycle()
            runOnUi {
                if (isGone()) {
                    oriented?.recycle()
                    return@runOnUi
                }
                if (oriented == null) {
                    ui.toast(getString(R.string.crop_failed))
                    return@runOnUi
                }
                sourceBitmap = oriented
                cropView.setBitmap(oriented)
                cropView.setAspect(aspectKey)
                if (restoreTransform) cropView.restore(restoredZoom, restoredOffsetX, restoredOffsetY)
                useButton.isEnabled = true
            }
        }
    }

    /** Bounded decode: never more than [maxEdge] pixels on the long edge, ARGB for cropping. */
    private fun decodeBounded(path: String, maxEdge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge) sample *= 2
        return BitmapFactory.decodeFile(
            path,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        )
    }

    /** Applies the camera JPEG's EXIF orientation (framework [ExifInterface]; not AndroidX). */
    private fun applyExif(path: String, bitmap: Bitmap): Bitmap {
        val orientation = runCatching {
            @Suppress("DEPRECATION")
            ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return bitmap
        }
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrDefault(bitmap)
    }

    // ------------------------------------------------------------------- toolbar

    private fun renderChips() {
        chipsRow.removeAllViews()
        CropMath.presets.forEach { key ->
            chipsRow.addView(
                ui.chip(aspectLabel(key), key == aspectKey) {
                    if (aspectKey == key) return@chip
                    aspectKey = key
                    cropView.setAspect(key)
                    renderChips()
                }
            )
        }
    }

    private fun aspectLabel(key: String): String = when (key) {
        CropMath.ASPECT_SQUARE -> getString(R.string.crop_square)
        CropMath.ASPECT_PORTRAIT -> getString(R.string.crop_portrait)
        CropMath.ASPECT_WIDE -> getString(R.string.crop_wide)
        else -> getString(R.string.crop_free)
    }

    // ---------------------------------------------------------------------- save

    private fun submit(release: () -> Unit) {
        if (busy) return
        val source = sourceBitmap
        if (source == null) {
            ui.toast(getString(R.string.crop_failed))
            release()
            return
        }
        val rect = cropView.cropRectInBitmap()
        if (rect == null || rect.isEmpty) {
            ui.toast(getString(R.string.crop_failed))
            release()
            return
        }
        val cropped = runCatching {
            Bitmap.createBitmap(source, rect.left, rect.top, rect.width, rect.height)
        }.getOrNull()
        if (cropped == null) {
            ui.toast(getString(R.string.crop_failed))
            release()
            return
        }
        busy = true
        useButton.isEnabled = false
        hint.text = getString(R.string.crop_hint)
        runIo {
            val bytes = runCatching {
                ByteArrayOutputStream().use { out ->
                    if (cropped.compress(Bitmap.CompressFormat.JPEG, OUTPUT_QUALITY, out)) out.toByteArray() else null
                }
            }.getOrNull()
            if (cropped !== source) cropped.recycle()
            val stored = bytes?.let { providers.storage.saveImage(it) }
            runOnUi {
                busy = false
                if (isGone()) {
                    (stored as? Outcome.Ok)?.let { providers.storage.delete(it.value) }
                    return@runOnUi
                }
                when (stored) {
                    is Outcome.Ok -> {
                        setResult(
                            Activity.RESULT_OK,
                            Intent().putExtra(EXTRA_OUTPUT, stored.value),
                        )
                        finish()
                    }
                    is Outcome.Err -> {
                        useButton.isEnabled = true
                        ui.toast(stored.message)
                        release()
                    }
                    null -> {
                        useButton.isEnabled = true
                        ui.toast(getString(R.string.crop_failed))
                        release()
                    }
                }
            }
        }
    }

    companion object {
        /** Absolute path of the image to crop (must already live in app-private storage). */
        const val EXTRA_SOURCE = "crop_source"

        /** Initial aspect preset: "1:1", "4:5", "16:9" or "FREE". */
        const val EXTRA_ASPECT = "crop_aspect"

        /** Longest-edge cap for the working bitmap (default [LocalStorageProvider.MAX_EDGE_PX]). */
        const val EXTRA_MAX_EDGE = "crop_max_edge"

        /** Result extra: absolute path of the cropped JPEG. */
        const val EXTRA_OUTPUT = "crop_output"

        /** Request code for `startActivityForResult`. */
        const val RC_CROP = 4_202

        private const val MIN_EDGE_PX = 256
        private const val MAX_EDGE_PX = 4_096
        private const val OUTPUT_QUALITY = 92

        private const val KEY_ASPECT = "crop_state_aspect"
        private const val KEY_ZOOM = "crop_state_zoom"
        private const val KEY_OFFSET_X = "crop_state_offset_x"
        private const val KEY_OFFSET_Y = "crop_state_offset_y"

        /** Intent factory: keeps every call site on the same contract. */
        fun intent(
            context: Context,
            sourcePath: String,
            aspect: String = CropMath.ASPECT_SQUARE,
            maxEdge: Int = LocalStorageProvider.MAX_EDGE_PX,
        ): Intent = Intent(context, PhotoCropperActivity::class.java).apply {
            putExtra(EXTRA_SOURCE, sourcePath)
            putExtra(EXTRA_ASPECT, aspect)
            putExtra(EXTRA_MAX_EDGE, maxEdge)
        }
    }
}



