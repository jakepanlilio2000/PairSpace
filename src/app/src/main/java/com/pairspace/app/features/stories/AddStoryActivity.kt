// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.stories

import android.app.Activity
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.widget.ImageView
import android.widget.LinearLayout
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.Validation
import com.pairspace.app.features.cropper.CropMath
import com.pairspace.app.features.cropper.PhotoCropperActivity
import com.pairspace.app.features.system.WidgetRefresh
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.ImageDecode
import com.pairspace.app.ui.Ui
import java.io.ByteArrayOutputStream

class AddStoryActivity : BaseActivity() {

    private var backgroundIndex = 0
    private lateinit var ui: Ui
    private lateinit var input: android.widget.EditText
    private lateinit var preview: android.widget.TextView
    private lateinit var photoPreview: ImageView
    private lateinit var photoButton: android.widget.TextView

    /** Cropped photo attached to the story; null for a text-only story. */
    private var photoPath: String? = null

    /** Saved copy staged for the cropper (never a story photo, so always cleaned up). */
    private var cropSource: String? = null

    /** True once the story is persisted, so staged photos are no longer orphans. */
    private var posted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        // Q-05: the draft line, background and photo survive rotation/process death.
        backgroundIndex = savedInstanceState?.getInt(KEY_BACKGROUND, 0) ?: 0
        val draft = savedInstanceState?.getString(KEY_TEXT) ?: ""
        photoPath = savedInstanceState?.getString(KEY_PHOTO)?.takeIf { it.isNotBlank() }
        cropSource = savedInstanceState?.getString(KEY_CROP_SOURCE)?.takeIf { it.isNotBlank() }

        input = ui.input(
            getString(R.string.story_hint),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
            singleLine = false,
            maxLength = Validation.STORY_MAX,
        ).apply {
            minLines = 3
            setText(draft)
        }

        preview = ui.text("", 22f, colors(backgroundIndex).second, light = true).apply {
            setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(18))
            text = draft.ifBlank { PLACEHOLDER }
        }
        photoPreview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                ui.dp(190),
            )
            visibility = android.view.View.GONE
        }
        // v3/feature set G2.1+G2.2: the composer now supports a photo, cropped before it is stored.
        val previewStack = ui.vertical(0).apply {
            background = GradientDrawable().apply {
                cornerRadius = ui.dp(20).toFloat()
                setColor(colors(backgroundIndex).first)
            }
            addView(photoPreview)
            addView(preview)
        }

        val swatches = ui.horizontal()
        fun renderSwatches() {
            swatches.removeAllViews()
            for (index in 0 until StoryPalettes.count()) {
                swatches.addView(android.view.View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(colors(index).first)
                        setStroke(ui.dp(2), if (index == backgroundIndex) palette.primary else palette.line)
                    }
                    layoutParams = LinearLayout.LayoutParams(ui.dp(38), ui.dp(38)).apply { marginEnd = ui.dp(10) }
                    isClickable = true
                    setOnClickListener {
                        backgroundIndex = index
                        previewStack.background = GradientDrawable().apply {
                            cornerRadius = ui.dp(20).toFloat()
                            setColor(colors(index).first)
                        }
                        preview.setTextColor(colors(index).second)
                        renderSwatches()
                    }
                })
            }
        }
        renderSwatches()

        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                preview.text = s?.toString()?.ifBlank { PLACEHOLDER }
            }

            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })

        photoButton = ui.secondaryButton(getString(R.string.story_photo_add)) { pickPhoto() }
        val removePhoto = ui.ghostButton(getString(R.string.story_photo_remove)) { clearPhoto() }

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(24))
            addView(ui.topBar(getString(R.string.stories_add)) { finish() })
            addView(ui.space(8))
            addView(ui.label(getString(R.string.story_background)))
            addView(ui.space(8))
            addView(swatches)
            addView(ui.space(14))
            addView(previewStack)
            addView(ui.space(12))
            addView(photoButton)
            addView(removePhoto)
            addView(ui.space(6))
            addView(input)
            // Fix 4: a rapid double tap posted the same story twice; one flight at a time.
            addView(ui.submitButton(getString(R.string.story_post)) { release ->
                val text = input.text.toString().trim()
                val photo = photoPath
                if (text.isEmpty() && photo == null) {
                    ui.toast(getString(R.string.story_error_empty))
                    release()
                    return@submitButton
                }
                val textError = if (text.isNotEmpty()) Validation.storyText(text) else null
                if (textError != null) {
                    ui.toast(textError)
                    release()
                    return@submitButton
                }
                runIo {
                    val result = repos.postStory(text, backgroundIndex, photo)
                    runOnUi {
                        if (isGone()) return@runOnUi
                        when (result) {
                            is Outcome.Ok -> {
                                posted = true
                                // v3: refresh both widgets after a story write.
                                WidgetRefresh.requestAll(this@AddStoryActivity)
                                finish()
                            }
                            is Outcome.Err -> {
                                ui.toast(result.message)
                                release()
                            }
                        }
                    }
                }
            })
            addView(ui.ghostButton(getString(R.string.cancel)) { finish() })
        }
        setContentView(ui.scroll(page))
        refreshPhoto()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_BACKGROUND, backgroundIndex)
        if (::input.isInitialized) outState.putString(KEY_TEXT, input.text.toString())
        outState.putString(KEY_PHOTO, photoPath)
        outState.putString(KEY_CROP_SOURCE, cropSource)
    }

    override fun onDestroy() {
        // Q-09/SEC-07: an abandoned composer must not leave copied photos behind.
        if (!posted && isFinishing) {
            val orphans = (listOfNotNull(photoPath, cropSource)).filter { it.isNotBlank() }
            if (orphans.isNotEmpty()) {
                runCatching {
                    runIo { orphans.forEach { path -> runCatching { providers.storage.delete(path) } } }
                }
            }
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------------- photos

    private fun pickPhoto() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        startActivityForResult(intent, RC_PHOTO)
    }

    private fun clearPhoto() {
        val existing = photoPath
        photoPath = null
        refreshPhoto()
        existing?.let { path -> runIo { runCatching { providers.storage.delete(path) } } }
    }

    @Deprecated("Framework result API keeps this app free of AndroidX dependencies")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PhotoCropperActivity.RC_CROP) {
            onCropResult(resultCode, data)
            return
        }
        if (requestCode != RC_PHOTO || resultCode != Activity.RESULT_OK) return
        val uri: Uri = data?.data ?: return
        runIo {
            when (val read = readBounded(uri, MAX_PHOTO_BYTES)) {
                is PhotoRead.Ok -> when (val stored = providers.storage.saveImage(read.bytes)) {
                    is Outcome.Ok -> runOnUi {
                        if (isGone()) {
                            runIo { providers.storage.delete(stored.value) }
                            return@runOnUi
                        }
                        cropSource = stored.value
                        startActivityForResult(
                            PhotoCropperActivity.intent(
                                this@AddStoryActivity,
                                stored.value,
                                CropMath.ASPECT_PORTRAIT,
                            ),
                            PhotoCropperActivity.RC_CROP,
                        )
                    }
                    is Outcome.Err -> runOnUi { if (!isGone()) ui.toast(stored.message) }
                }
                PhotoRead.TooLarge -> runOnUi {
                    if (!isGone()) ui.toast("That image is larger than 15 MB. Choose a smaller photo.")
                }
                PhotoRead.Failed -> runOnUi {
                    if (!isGone()) ui.toast("Could not read that image.")
                }
            }
        }
    }

    private fun onCropResult(resultCode: Int, data: Intent?) {
        val staged = cropSource
        cropSource = null
        val cropped = data?.getStringExtra(PhotoCropperActivity.EXTRA_OUTPUT)
        if (resultCode == Activity.RESULT_OK && !cropped.isNullOrBlank()) {
            val previous = photoPath
            photoPath = cropped
            refreshPhoto()
            staged?.let { path -> runIo { runCatching { providers.storage.delete(path) } } }
            if (previous != null && previous != cropped) {
                runIo { runCatching { providers.storage.delete(previous) } }
            }
        } else {
            staged?.let { path -> runIo { runCatching { providers.storage.delete(path) } } }
            if (!isGone()) ui.toast(getString(R.string.crop_failed))
        }
    }

    /** Q-09/SEC-07: bounded stream copy — never `readBytes()` an unbounded content stream. */
    private fun readBounded(uri: Uri, limitBytes: Int): PhotoRead = try {
        val stream = contentResolver.openInputStream(uri) ?: return PhotoRead.Failed
        stream.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > limitBytes) return PhotoRead.TooLarge
                output.write(buffer, 0, read)
            }
            if (total == 0) PhotoRead.Failed else PhotoRead.Ok(output.toByteArray())
        }
    } catch (e: Exception) {
        PhotoRead.Failed
    }

    private fun refreshPhoto() {
        val path = photoPath
        if (path == null) {
            photoPreview.visibility = android.view.View.GONE
            photoPreview.setImageDrawable(null)
            photoButton.text = getString(R.string.story_photo_add)
            return
        }
        photoPreview.visibility = android.view.View.VISIBLE
        photoButton.text = getString(R.string.story_photo_change)
        runIo {
            val bitmap = ImageDecode.sampled(path, ImageDecode.DETAIL_PX)
            runOnUi {
                if (isGone() || photoPath != path || !photoPreview.isAttachedToWindow) {
                    bitmap?.recycle()
                    return@runOnUi
                }
                if (bitmap != null) photoPreview.setImageBitmap(bitmap)
            }
        }
    }

    private fun colors(index: Int): Pair<Int, Int> =
        StoryPalettes.background(index, palette.isDark) to StoryPalettes.foreground(index, palette.isDark)

    private sealed class PhotoRead {
        class Ok(val bytes: ByteArray) : PhotoRead()
        object TooLarge : PhotoRead()
        object Failed : PhotoRead()
    }

    private companion object {
        const val PLACEHOLDER = "Your story will look like this."
        const val KEY_TEXT = "story_draft"
        const val KEY_BACKGROUND = "story_background"
        const val KEY_PHOTO = "story_photo"
        const val KEY_CROP_SOURCE = "story_crop_source"
        const val RC_PHOTO = 4_203
        const val MAX_PHOTO_BYTES = 15 * 1024 * 1024
    }
}



