// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.memories

import android.app.Activity
import android.app.DatePickerDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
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
import java.time.LocalDate
import java.time.format.DateTimeParseException

class AddMemoryActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var title: android.widget.EditText
    private lateinit var note: android.widget.EditText
    private lateinit var place: android.widget.EditText
    private lateinit var milestone: android.widget.EditText
    private lateinit var dateButton: android.widget.TextView
    private val photos = mutableListOf<String>()
    private lateinit var photoStrip: LinearLayout
    private var date: LocalDate = LocalDate.now()

    /** Saved copy staged for the cropper; it is not a photo yet, so it is never left behind. */
    private var cropSource: String? = null

    /** True once the memory is persisted, so the staged photos are no longer orphans. */
    private var saved = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)

        // v3: the memory calendar can open this composer pre-dated ("add for this day").
        if (savedInstanceState == null) {
            intent.getStringExtra(EXTRA_DATE)?.let { raw ->
                runCatching { LocalDate.parse(raw) }.onSuccess { date = it }
            }
        }

        title = ui.input(getString(R.string.memory_title_hint), maxLength = Validation.TITLE_MAX)
        note = ui.input(
            getString(R.string.memory_note_hint),
            InputType.TYPE_CLASS_TEXT,
            singleLine = false,
            maxLength = Validation.NOTE_MAX,
        ).apply { minLines = 3 }
        place = ui.input(getString(R.string.memory_place_hint), maxLength = Validation.PLACE_NAME_MAX)
        milestone = ui.input(getString(R.string.memory_milestone_hint), maxLength = Validation.TITLE_MAX)
        photoStrip = ui.horizontal().apply { setPadding(0, ui.dp(6), 0, ui.dp(6)) }
        dateButton = ui.secondaryButton("Date: $date") { }

        // Q-05: in-progress text, date and staged photos survive rotation / process death.
        savedInstanceState?.let { state ->
            title.setText(state.getString(KEY_TITLE) ?: "")
            note.setText(state.getString(KEY_NOTE) ?: "")
            place.setText(state.getString(KEY_PLACE) ?: "")
            milestone.setText(state.getString(KEY_MILESTONE) ?: "")
            state.getString(KEY_CROP_SOURCE)?.takeIf { it.isNotBlank() }?.let { cropSource = it }
            state.getString(KEY_DATE)?.let { raw ->
                runCatching { LocalDate.parse(raw) }.onSuccess { date = it }
            }
            state.getStringArrayList(KEY_PHOTOS)?.let { restored ->
                photos.clear()
                photos.addAll(restored.filterNot { it.isBlank() })
            }
        }
        dateButton.text = "Date: $date"

        dateButton.setOnClickListener {
            DatePickerDialog(
                this,
                { _, year, month, day ->
                    date = LocalDate.of(year, month + 1, day)
                    dateButton.text = "Date: $date"
                },
                date.year, date.monthValue - 1, date.dayOfMonth,
            ).show()
        }

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(24))
            addView(ui.topBar(getString(R.string.memories_add)) { finish() })
            addView(ui.space(8))
            addView(title)
            addView(note)
            addView(place)
            addView(ui.label(getString(R.string.memory_milestone_label)))
            addView(ui.space(6))
            addView(milestone)
            addView(ui.space(6))
            addView(ui.label(getString(R.string.memory_photo)))
            addView(ui.space(6))
            addView(photoStrip)
            addView(ui.secondaryButton(getString(R.string.memory_photo)) { pickPhoto() })
            addView(dateButton)
            addView(ui.space(14))
            // Q-16/fix 4: a rapid double tap inserted the memory twice; one flight at a time.
            addView(ui.submitButton(getString(R.string.memory_save)) { release ->
                val titleError = Validation.title(title.text.toString())
                if (titleError != null) {
                    ui.toast(titleError)
                    release()
                    return@submitButton
                }
                val payload = MemoryDraft(
                    title = title.text.toString().trim(),
                    note = note.text.toString().trim(),
                    place = place.text.toString().trim(),
                    date = date,
                    photoUris = photos.toList(),
                    milestone = milestone.text.toString().trim().takeIf { it.isNotEmpty() },
                )
                runIo {
                    val result = repos.addMemory(
                        title = payload.title,
                        note = payload.note,
                        place = payload.place,
                        date = payload.date,
                        photoUris = payload.photoUris,
                        milestone = payload.milestone,
                    )
                    runOnUi {
                        if (isGone()) return@runOnUi
                        when (result) {
                            is Outcome.Ok -> {
                                saved = true
                                ui.toast(getString(R.string.memory_saved))
                                // v3: refresh both widgets after a journal write.
                                WidgetRefresh.requestAll(this@AddMemoryActivity)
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
        refreshPhotos()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_TITLE, title.text.toString())
        outState.putString(KEY_NOTE, note.text.toString())
        outState.putString(KEY_PLACE, place.text.toString())
        outState.putString(KEY_MILESTONE, milestone.text.toString())
        outState.putString(KEY_DATE, date.toString())
        outState.putString(KEY_CROP_SOURCE, cropSource)
        outState.putStringArrayList(KEY_PHOTOS, ArrayList(photos))
    }

    override fun onDestroy() {
        // Q-09/SEC-07: leaving without saving must not leave staged copies behind.
        if (!saved && isFinishing) {
            val orphans = photos.toList() + listOfNotNull(cropSource)
            if (orphans.isNotEmpty()) {
                runCatching {
                    runIo { orphans.forEach { path -> runCatching { providers.storage.delete(path) } } }
                }
            }
        }
        super.onDestroy()
    }

    private data class MemoryDraft(
        val title: String,
        val note: String,
        val place: String,
        val date: LocalDate,
        val photoUris: List<String>,
        val milestone: String? = null,
    )

    private fun pickPhoto() {
        if (photos.size >= MAX_PHOTOS) {
            ui.toast("Up to six photos per memory.")
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        startActivityForResult(intent, RC_PHOTO)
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
                            // The screen is gone; the copy would be an orphan.
                            runIo { providers.storage.delete(stored.value) }
                            return@runOnUi
                        }
                        // v3/feature set item 4: crop before the photo becomes part of the memory.
                        cropSource = stored.value
                        startActivityForResult(
                            PhotoCropperActivity.intent(
                                this@AddMemoryActivity,
                                stored.value,
                                CropMath.ASPECT_SQUARE,
                            ),
                            PhotoCropperActivity.RC_CROP,
                        )
                    }
                    // Typed provider errors (image_too_large / decode_failed / empty_image).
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

    /** Cropper returned; a cancelled crop drops the staged copy instead of leaving an orphan. */
    private fun onCropResult(resultCode: Int, data: Intent?) {
        val staged = cropSource
        cropSource = null
        val cropped = data?.getStringExtra(PhotoCropperActivity.EXTRA_OUTPUT)
        if (resultCode == Activity.RESULT_OK && !cropped.isNullOrBlank()) {
            photos.add(cropped)
            refreshPhotos()
            staged?.let { path -> runIo { runCatching { providers.storage.delete(path) } } }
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

    private fun refreshPhotos() {
        photoStrip.removeAllViews()
        photos.forEach { path ->
            val image = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(ui.dp(64), ui.dp(64)).apply { marginEnd = ui.dp(8) }
                ui.minTarget(this, 48)
                setOnClickListener {
                    photos.remove(path)
                    runIo { runCatching { providers.storage.delete(path) } }
                    refreshPhotos()
                }
            }
            photoStrip.addView(image)
            // Q-01: a 64 dp strip thumbnail used to decode a 12 MP file on the UI thread.
            runIo {
                val bitmap = ImageDecode.sampled(path, ImageDecode.THUMB_PX)
                runOnUi {
                    if (isGone() || !image.isAttachedToWindow || !photos.contains(path)) {
                        bitmap?.recycle()
                        return@runOnUi
                    }
                    if (bitmap != null) image.setImageBitmap(bitmap)
                }
            }
        }
        if (photos.isNotEmpty()) {
            val hint = ui.text("Tap a photo to remove", 11f, palette.inkFaint).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
            photoStrip.addView(hint)
        }
    }

    private sealed class PhotoRead {
        class Ok(val bytes: ByteArray) : PhotoRead()
        object TooLarge : PhotoRead()
        object Failed : PhotoRead()
    }

    companion object {
        /** Optional ISO date so the memory calendar can open this composer for a specific day. */
        const val EXTRA_DATE = "memory_date"

        private const val RC_PHOTO = 4_201
        private const val MAX_PHOTOS = 6
        private const val MAX_PHOTO_BYTES = 15 * 1024 * 1024

        private const val KEY_TITLE = "memory_title"
        private const val KEY_NOTE = "memory_note"
        private const val KEY_PLACE = "memory_place"
        private const val KEY_MILESTONE = "memory_milestone"
        private const val KEY_DATE = "memory_date"
        private const val KEY_PHOTOS = "memory_photos"
        private const val KEY_CROP_SOURCE = "memory_crop_source"

        /** Opens the composer, optionally pre-dated from the memory calendar. */
        fun intent(context: Context, date: LocalDate? = null): Intent =
            Intent(context, AddMemoryActivity::class.java).apply {
                if (date != null) putExtra(EXTRA_DATE, date.toString())
            }
    }
}



