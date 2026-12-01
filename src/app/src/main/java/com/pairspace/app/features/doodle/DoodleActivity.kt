// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.doodle

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.pairspace.app.core.Ids
import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.BrushWidth
import com.pairspace.app.domain.Doodle
import com.pairspace.app.domain.DoodleBackground
import com.pairspace.app.domain.DoodleDoc
import com.pairspace.app.domain.DoodleKind
import com.pairspace.app.domain.DoodleMeta
import com.pairspace.app.features.cropper.CropMath
import com.pairspace.app.features.cropper.PhotoCropperActivity
import com.pairspace.app.features.media.MediaFiles
import com.pairspace.app.features.media.MediaKind
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.features.system.WidgetRefresh
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui
import java.io.File

/**
 * Doodle canvas screen (`docs/design/H_WIDGET_WRAPPED.md` §1.4–§1.7).
 *
 * Private, guarded, palette chrome only. Saving renders through [DoodleRenderer] at ≤1024 px,
 * re-encodes down the ladder until the 512 KiB cap fits, stores the bytes in `filesDir/doodles`
 * through [MediaFiles], writes the metadata row through [DoodleStore] and refreshes the widget.
 * A photo is picked with SAF and cropped by the existing 1:1 cropper; the cropper is not modified.
 */
class DoodleActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var canvas: DoodleView
    private lateinit var hint: android.widget.TextView
    private lateinit var colorRow: LinearLayout
    private lateinit var widthRow: LinearLayout
    private lateinit var backgroundRow: LinearLayout
    private lateinit var photoRow: LinearLayout
    private lateinit var footer: LinearLayout

    private var doc: DoodleDoc = DoodleDoc()
    private var colorIndex = 0
    private var widthIndex = 1
    private var selectedId: String? = null
    private var pendingStaged: String? = null
    private var pendingCropped: String? = null
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        restore(savedState = savedInstanceState)
        handleDeepLink(intent)

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(20))
            addView(ui.topBar(getString(com.pairspace.app.R.string.doodle_title)) { finish() })
        }

        val canvasBox = FrameLayout(this).apply {
            setBackgroundColor(palette.surfaceAlt)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        canvas = DoodleView(this, palette).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            setBrush(colorIndex, widthIndex)
            setDocument(doc)
            onDocumentCommitted { updated -> doc = updated; renderChrome() }
        }
        canvasBox.addView(canvas)
        hint = ui.text(getString(com.pairspace.app.R.string.doodle_hint), 14f, palette.inkFaint).apply {
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }
        canvasBox.addView(hint)
        canvasBox.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = ui.dp(8) }
        page.addView(canvasBox)

        colorRow = ui.horizontal()
        page.addView(colorRow)
        widthRow = ui.horizontal()
        page.addView(widthRow)
        backgroundRow = ui.horizontal()
        page.addView(backgroundRow)
        photoRow = ui.horizontal()
        page.addView(photoRow)
        footer = ui.vertical(0)
        page.addView(footer)

        setContentView(ui.scroll(page))
        renderChrome()
        setBusy(false)
    }

    override fun onResume() {
        super.onResume()
        ScreenCaptureGuard.install(this)
        if (themeChangePending() || isGone()) return
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            handleDeepLink(intent)
        }
    }

    private fun handleDeepLink(intent: Intent?) {
        if (intent?.getStringExtra(EXTRA_OPEN) == OPEN_DOODLE) {
            // "Tap to reply": the editor is already in draw mode with the brush selected.
            colorIndex = 0
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_DRAFT, Doodle.encodeDraft(doc))
        outState.putInt(KEY_COLOR, colorIndex)
        outState.putInt(KEY_WIDTH, widthIndex)
        outState.putString(KEY_SELECTED, selectedId)
        outState.putString(KEY_PHOTO, doc.photoPath)
        outState.putString(KEY_BACKGROUND, doc.background.name)
    }

    private fun restore(savedState: Bundle?) {
        if (savedState == null) return
        doc = Doodle.decodeDraft(savedState.getString(KEY_DRAFT))
        colorIndex = savedState.getInt(KEY_COLOR, 0)
        widthIndex = savedState.getInt(KEY_WIDTH, 1)
        selectedId = savedState.getString(KEY_SELECTED)
        val background = runCatching {
            DoodleBackground.valueOf(savedState.getString(KEY_BACKGROUND) ?: "")
        }.getOrDefault(DoodleBackground.PAPER)
        doc = doc.withBackground(background)
    }

    // ------------------------------------------------------------------- chrome

    private fun renderChrome() {
        hint.visibility = if (doc.isEmpty) View.VISIBLE else View.GONE
        renderColors()
        renderWidths()
        renderBackgrounds()
        renderPhotoRow()
        renderFooter()
    }

    private fun renderColors() {
        colorRow.removeAllViews()
        for (index in 0 until Doodle.PALETTE_SIZE) {
            val swatch = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)).apply { marginEnd = ui.dp(4) }
                setBackgroundColor(Doodle.colorArgb(index))
                contentDescription = "Colour ${index + 1}"
                isClickable = true
                setOnClickListener {
                    colorIndex = index
                    canvas.setBrush(colorIndex, widthIndex)
                    renderColors()
                }
            }
            ui.minTarget(swatch)
            val holder = FrameLayout(this).apply {
                setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4))
                addView(swatch)
                if (index == colorIndex) {
                    setBackgroundColor(palette.ink)
                    layoutParams = LinearLayout.LayoutParams(ui.dp(52), ui.dp(52)).apply { marginEnd = ui.dp(4) }
                } else {
                    layoutParams = LinearLayout.LayoutParams(ui.dp(52), ui.dp(52)).apply { marginEnd = ui.dp(4) }
                }
            }
            colorRow.addView(holder)
        }
    }

    private fun renderWidths() {
        widthRow.removeAllViews()
        BrushWidth.entries.forEachIndexed { index, width ->
            widthRow.addView(ui.chip(width.name.lowercase().replaceFirstChar { it.uppercase() }, index == widthIndex) {
                widthIndex = index
                canvas.setBrush(colorIndex, widthIndex)
                renderWidths()
            })
        }
    }

    private fun renderBackgrounds() {
        backgroundRow.removeAllViews()
        backgroundRow.addView(ui.chip(getString(com.pairspace.app.R.string.doodle_background_paper), doc.background == DoodleBackground.PAPER) {
            doc = doc.withBackground(DoodleBackground.PAPER)
            canvas.setDocument(doc)
            renderBackgrounds()
        })
        backgroundRow.addView(ui.chip(getString(com.pairspace.app.R.string.doodle_background_none), doc.background == DoodleBackground.NONE) {
            doc = doc.withBackground(DoodleBackground.NONE)
            canvas.setDocument(doc)
            renderBackgrounds()
        })
        backgroundRow.addView(ui.chip(getString(com.pairspace.app.R.string.doodle_undo), false) {
            if (doc.canUndo) {
                doc = doc.undo()
                canvas.setDocument(doc)
                renderChrome()
            }
        }.apply { alpha = if (doc.canUndo) 1f else 0.5f })
        backgroundRow.addView(ui.chip(getString(com.pairspace.app.R.string.doodle_clear), false) {
            if (doc.strokes.isEmpty()) return@chip
            ui.confirm(
                getString(com.pairspace.app.R.string.doodle_clear),
                getString(com.pairspace.app.R.string.doodle_clear_confirm),
                getString(com.pairspace.app.R.string.doodle_clear),
            ) {
                doc = doc.clear()
                canvas.setDocument(doc)
                renderChrome()
            }
        })
    }

    private fun renderPhotoRow() {
        photoRow.removeAllViews()
        photoRow.addView(ui.chip(getString(com.pairspace.app.R.string.doodle_add_photo), false) { pickPhoto() })
        if (doc.photoPath != null) {
            photoRow.addView(ui.chip(getString(com.pairspace.app.R.string.doodle_remove_photo), false) {
                doc = doc.withPhoto(null)
                canvas.setDocument(doc)
                renderChrome()
            })
        }
    }

    private fun renderFooter() {
        footer.removeAllViews()
        footer.addView(ui.submitButton(getString(com.pairspace.app.R.string.doodle_save)) { release ->
            save(release)
        })
        if (selectedId != null) {
            footer.addView(ui.ghostButton(getString(com.pairspace.app.R.string.doodle_delete)) {
                ui.confirm(
                    getString(com.pairspace.app.R.string.doodle_delete),
                    getString(com.pairspace.app.R.string.doodle_delete_confirm),
                    getString(com.pairspace.app.R.string.doodle_delete),
                ) {
                    app.canvas.delete(selectedId!!)
                    WidgetRefresh.requestAll(this)
                    finish()
                }
            })
        }
        footer.addView(ui.text(app.canvas.logSummary(), 11f, palette.inkFaint))
    }

    // -------------------------------------------------------------------- save

    private fun save(release: () -> Unit) {
        if (busy) {
            release()
            return
        }
        if (doc.isEmpty) {
            ui.toast(getString(com.pairspace.app.R.string.doodle_empty))
            release()
            return
        }
        busy = true
        val snapshot = doc
        runIo {
            var result: Outcome<DoodleMeta> = Outcome.Err("encode_failed", "That drawing could not be saved.")
            var bitmap: Bitmap? = null
            try {
                var maxDim = Doodle.MAX_DIM_PX
                var bytes: ByteArray? = null
                while (maxDim >= 512) {
                    bitmap?.recycle()
                    bitmap = DoodleRenderer.render(this, snapshot, maxDim)
                    val candidate = bitmap?.let { DoodleRenderer.compress(it, snapshot.kind) }
                    if (candidate == null) break
                    bytes = candidate
                    if (candidate.size <= Doodle.MAX_BYTES) break
                    maxDim /= 2
                }
                val payload = bytes
                if (payload == null) {
                    result = Outcome.Err("encode_failed", "That drawing could not be saved.")
                } else if (payload.size > Doodle.MAX_BYTES) {
                    result = Outcome.Err("too_large", "This drawing is too large to save.")
                } else {
                    val copied = MediaFiles.copy(this, MediaKind.DOODLE, payload, Doodle.fileExtension(snapshot.kind))
                    if (copied is Outcome.Err) {
                        result = copied
                    } else {
                        val path = (copied as Outcome.Ok).value
                        val meta = DoodleMeta(
                            id = selectedId ?: Ids.newId(),
                            kind = snapshot.kind,
                            createdAtMs = System.currentTimeMillis(),
                            senderId = repos.currentUser()?.id.orEmpty(),
                            sha256 = DoodleRenderer.sha256(payload),
                            bytes = payload.size.toLong(),
                            mime = Doodle.mimeOf(snapshot.kind),
                            width = maxDim,
                            height = maxDim,
                            filePath = path,
                        )
                        val saved = app.canvas.add(meta)
                        if (saved is Outcome.Err) {
                            MediaFiles.delete(path)
                            result = saved
                        } else {
                            result = saved
                        }
                    }
                }
            } finally {
                bitmap?.recycle()
            }
            runOnUi {
                busy = false
                release()
                if (isGone()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> {
                        ui.toast(getString(com.pairspace.app.R.string.doodle_saved))
                        WidgetRefresh.requestAll(this)
                        finish()
                    }
                    is Outcome.Err -> ui.toast(
                        if (result.code == "too_large") getString(com.pairspace.app.R.string.doodle_too_large)
                        else getString(com.pairspace.app.R.string.doodle_save_failed),
                    )
                }
            }
        }
    }

    // ---------------------------------------------------------------- photo path

    private fun pickPhoto() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        runCatching { startActivityForResult(intent, RC_PICK_IMAGE) }
            .onFailure { ui.toast(getString(com.pairspace.app.R.string.doodle_crop_failed)) }
    }

    private fun onPicked(bytes: ByteArray, extension: String) {
        runIo {
            val staged = providers.storage.saveImage(bytes, extension)
            runOnUi {
                if (isGone()) return@runOnUi
                when (staged) {
                    is Outcome.Err -> ui.toast(getString(com.pairspace.app.R.string.doodle_crop_failed))
                    is Outcome.Ok -> {
                        pendingStaged = (staged as Outcome.Ok).value
                        runCatching {
                            startActivityForResult(
                                PhotoCropperActivity.intent(
                                    this,
                                    pendingStaged!!,
                                    CropMath.ASPECT_SQUARE,
                                    Doodle.MAX_DIM_PX,
                                ),
                                PhotoCropperActivity.RC_CROP,
                            )
                        }.onFailure { ui.toast(getString(com.pairspace.app.R.string.doodle_crop_failed)) }
                    }
                }
            }
        }
    }

    private fun onCropped(path: String?) {
        if (path.isNullOrBlank()) return
        runIo {
            var bitmap: Bitmap? = null
            var result: Outcome<String> = Outcome.Err("crop_failed", "That photo could not be used.")
            try {
                bitmap = com.pairspace.app.ui.ImageDecode.sampled(path, Doodle.MAX_DIM_PX)
                val bytes = bitmap?.let { DoodleRenderer.compress(it, DoodleKind.PHOTO) }
                if (bytes != null) {
                    result = MediaFiles.copy(this, MediaKind.DOODLE, bytes, "webp")
                }
            } finally {
                bitmap?.recycle()
                providers.storage.delete(path)
            }
            runOnUi {
                if (isGone()) return@runOnUi
                when (result) {
                    is Outcome.Err -> ui.toast(getString(com.pairspace.app.R.string.doodle_crop_failed))
                    is Outcome.Ok -> {
                        doc = doc.withPhoto((result as Outcome.Ok).value)
                        canvas.setDocument(doc)
                        renderChrome()
                    }
                }
            }
        }
    }

    @Deprecated("Framework result callback; no AndroidX ActivityResult API is available.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        when (requestCode) {
            RC_PICK_IMAGE -> {
                if (resultCode != RESULT_OK || data?.data == null) return
                val uri = data.data!!
                runIo {
                    val bytes = runCatching {
                        contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    }.getOrNull()
                    runOnUi {
                        if (isGone() || bytes == null) {
                            ui.toast(getString(com.pairspace.app.R.string.doodle_crop_failed))
                        } else {
                            onPicked(bytes, "jpg")
                        }
                    }
                }
                return
            }
            PhotoCropperActivity.RC_CROP -> {
                if (resultCode != RESULT_OK) return
                onCropped(data?.getStringExtra(PhotoCropperActivity.EXTRA_OUTPUT))
                return
            }
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun setBusy(value: Boolean) {
        busy = value
    }

    override fun onDestroy() {
        pendingStaged?.let { providers.storage.delete(it) }
        pendingCropped?.let { providers.storage.delete(it) }
        if (::canvas.isInitialized) canvas.recycle()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_OPEN = "extra_open"
        const val OPEN_DOODLE = "open_doodle"

        private const val KEY_DRAFT = "doodle_state_draft"
        private const val KEY_COLOR = "doodle_state_color"
        private const val KEY_WIDTH = "doodle_state_width"
        private const val KEY_SELECTED = "doodle_state_selected_id"
        private const val KEY_PHOTO = "doodle_state_photo_path"
        private const val KEY_BACKGROUND = "doodle_state_background"
        private const val RC_PICK_IMAGE = 7_501
    }
}
