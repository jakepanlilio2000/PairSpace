// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.capsules

import android.app.Activity
import android.app.DatePickerDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.Capsule
import com.pairspace.app.domain.CapsuleLock
import com.pairspace.app.domain.CapsuleMediaKind
import com.pairspace.app.domain.CapsuleState
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.ImageDecode
import com.pairspace.app.ui.Ui
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * F8 — time capsules.
 *
 * The locked-until gate is owned by `CapsuleLock.canOpen` and `Repositories.openCapsule`: the
 * sealed list comes from `Repositories.capsuleList`, whose DAO projection never selects the
 * `letter` column, and a letter is only fetched through `openCapsule` after the engine allows
 * it. Opening is write-once (`opened_at`), the UI never shows a sealed letter, and a device
 * clock moved backwards fails the engine's instant gate.
 *
 * This is a promise, not DRM — the copy on screen says so, because a person with root or a
 * database browser can read the row. The app itself offers no bypass.
 */
class TimeCapsuleActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var listHost: LinearLayout

    private lateinit var titleInput: EditText
    private lateinit var letterInput: EditText
    private lateinit var dateButton: TextView
    private lateinit var photoButton: TextView
    private lateinit var photoRow: LinearLayout

    private var draftDate: LocalDate = LocalDate.now().plusDays(DEFAULT_LOCK_DAYS)
    private var draftPhotoPath: String? = null
    private var draftTitleText: String? = null
    private var draftLetterText: String? = null
    private var capsules: List<Capsule> = emptyList()
    private val revealed = mutableMapOf<String, Capsule>()
    private var renderGeneration = 0

    private val zone: ZoneId get() = ZoneId.systemDefault()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        restoreDraft(savedInstanceState)

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
        }
        page.addView(ui.topBar(getString(R.string.rm_capsule_title)) { finish() })
        page.addView(ui.text(getString(R.string.rm_capsule_subtitle), 13f, palette.inkSoft))
        page.addView(ui.space(10))
        page.addView(buildComposeCard())
        listHost = ui.vertical(0)
        page.addView(listHost)
        setContentView(ui.scroll(page))

        updateDateButton()
        updatePhotoRow()
        render()
    }

    override fun onResume() {
        super.onResume()
        // A capsule letter is private prose: observe screenshots of this screen (API 34+).
        ScreenCaptureGuard.install(this)
        if (themeChangePending() || isGone()) return
        reload()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_TITLE, titleInput.text.toString())
        outState.putString(KEY_LETTER, letterInput.text.toString())
        outState.putString(KEY_DATE, draftDate.toString())
        outState.putString(KEY_PHOTO, draftPhotoPath)
    }

    override fun onDestroy() {
        if (isFinishing) deleteDraftPhoto()
        super.onDestroy()
    }

    // --------------------------------------------------------------------- compose

    private fun buildComposeCard(): LinearLayout {
        val card = ui.card(16)
        card.addView(ui.label(getString(R.string.rm_capsule_section_write)))
        titleInput = ui.input(getString(R.string.rm_capsule_title_hint), maxLength = CapsuleLock.TITLE_MAX).apply {
            if (!draftTitleText.isNullOrBlank()) setText(draftTitleText)
        }
        card.addView(titleInput)
        letterInput = ui.input(
            getString(R.string.rm_capsule_letter_hint),
            singleLine = false,
            maxLength = CapsuleLock.LETTER_MAX,
        ).apply {
            minLines = 5
            if (!draftLetterText.isNullOrBlank()) setText(draftLetterText)
        }
        card.addView(letterInput)

        card.addView(ui.space(4))
        photoRow = ui.vertical(0)
        card.addView(photoRow)
        photoButton = ui.secondaryButton(getString(R.string.rm_capsule_attach_photo)) { pickPhoto() }
        card.addView(photoButton)

        dateButton = ui.secondaryButton("") { showDatePicker() }
        card.addView(dateButton)
        card.addView(ui.space(6))
        card.addView(ui.submitButton(getString(R.string.rm_capsule_seal)) { release -> seal(release) })
        card.addView(
            ui.text(getString(R.string.rm_capsule_promise_note), 11f, palette.inkFaint).apply {
                setPadding(0, ui.dp(8), 0, 0)
            }
        )
        return card
    }

    private fun restoreDraft(state: Bundle?) {
        if (state == null) return
        draftTitleText = state.getString(KEY_TITLE)
        draftLetterText = state.getString(KEY_LETTER)
        state.getString(KEY_DATE)?.let { raw ->
            runCatching { LocalDate.parse(raw) }.onSuccess { draftDate = it }
        }
        val photo = state.getString(KEY_PHOTO)?.takeIf { it.isNotBlank() }
        if (photo != null && File(photo).exists()) draftPhotoPath = photo
    }

    private fun showDatePicker() {
        val initial = draftDate
        val today = LocalDate.now()
        val dialog = DatePickerDialog(
            this,
            { _, year, month, day ->
                val picked = LocalDate.of(year, month + 1, day)
                val validated = CapsuleLock.validateUnlockDate(today, picked)
                if (validated == null) {
                    ui.toast(getString(R.string.rm_capsule_bad_date))
                } else {
                    draftDate = validated
                    updateDateButton()
                }
            },
            initial.year,
            initial.monthValue - 1,
            initial.dayOfMonth,
        )
        dialog.datePicker.minDate = CapsuleLock.unlockInstantMs(today.plusDays(CapsuleLock.MIN_LOCK_DAYS), zone)
        dialog.show()
    }

    private fun updateDateButton() {
        if (::dateButton.isInitialized) {
            dateButton.text = getString(R.string.rm_capsule_unlock_on, dateLabel(draftDate))
        }
    }

    private fun pickPhoto() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        startActivityForResult(intent, RC_CAPSULE_PHOTO)
    }

    @Deprecated("Framework result API keeps this app free of AndroidX dependencies")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != RC_CAPSULE_PHOTO || resultCode != Activity.RESULT_OK) return
        val uri: Uri = data?.data ?: return
        runIo {
            when (val read = readBounded(uri, MAX_PHOTO_BYTES)) {
                is PhotoRead.Ok -> {
                    val target = File(cacheDir, "capsule_draft_${System.currentTimeMillis()}.jpg")
                    val written = runCatching { target.writeBytes(read.bytes) }.isSuccess
                    runOnUi {
                        if (isGone()) return@runOnUi
                        if (written) {
                            deleteDraftPhoto()
                            draftPhotoPath = target.absolutePath
                            updatePhotoRow()
                        } else {
                            ui.toast(getString(R.string.rm_capsule_photo_failed))
                        }
                    }
                }
                PhotoRead.TooLarge -> runOnUi {
                    if (!isGone()) ui.toast(getString(R.string.rm_capsule_photo_too_large))
                }
                PhotoRead.Failed -> runOnUi {
                    if (!isGone()) ui.toast(getString(R.string.rm_capsule_photo_failed))
                }
            }
        }
    }

    private fun updatePhotoRow() {
        if (!::photoRow.isInitialized) return
        photoRow.removeAllViews()
        val path = draftPhotoPath
        if (path == null) {
            photoRow.visibility = View.GONE
            return
        }
        photoRow.visibility = View.VISIBLE
        val thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(palette.surfaceAlt)
            layoutParams = LinearLayout.LayoutParams(ui.dp(56), ui.dp(56)).apply {
                rightMargin = ui.dp(12)
            }
            contentDescription = getString(R.string.rm_capsule_photo_attached)
        }
        photoRow.addView(thumb)
        photoRow.addView(
            ui.text(getString(R.string.rm_capsule_photo_attached), 13f, palette.inkSoft).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        val remove = ui.ghostButton(getString(R.string.rm_capsule_remove_photo)) {
            deleteDraftPhoto()
            draftPhotoPath = null
            updatePhotoRow()
        }
        remove.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        photoRow.addView(remove)
        runIo {
            val bitmap = ImageDecode.sampled(path, ImageDecode.THUMB_PX)
            runOnUi {
                if (isGone() || draftPhotoPath != path) return@runOnUi
                if (bitmap != null) thumb.setImageBitmap(bitmap)
            }
        }
    }

    private fun seal(release: () -> Unit) {
        val title = titleInput.text.toString()
        val letter = letterInput.text.toString()
        val today = LocalDate.now()
        if (CapsuleLock.validateUnlockDate(today, draftDate) == null) {
            ui.toast(getString(R.string.rm_capsule_bad_date))
            release()
            return
        }
        if (title.isBlank()) {
            ui.toast(getString(R.string.rm_capsule_title_required))
            release()
            return
        }
        val photoPath = draftPhotoPath
        val unlockDate = draftDate
        runIo {
            val media = photoPath?.let { path -> readFileBounded(File(path), MAX_PHOTO_BYTES) }
            if (photoPath != null && media == null) {
                runOnUi {
                    if (!isGone()) ui.toast(getString(R.string.rm_capsule_photo_failed))
                    release()
                }
                return@runIo
            }
            val result = runCatching {
                repos.sealCapsule(
                    title = title,
                    letter = letter,
                    unlockDate = unlockDate,
                    media = media,
                    mediaKind = if (media != null) CapsuleMediaKind.PHOTO else CapsuleMediaKind.NONE,
                )
            }
            runOnUi {
                if (isGone()) return@runOnUi
                result.onSuccess { outcome ->
                    when (outcome) {
                        is Outcome.Ok -> {
                            titleInput.setText("")
                            letterInput.setText("")
                            deleteDraftPhoto()
                            draftPhotoPath = null
                            updatePhotoRow()
                            ui.toast(getString(R.string.rm_capsule_sealed))
                            reload()
                        }
                        is Outcome.Err -> ui.toast(outcome.message)
                    }
                    release()
                }.onFailure {
                    ui.toast(getString(R.string.rm_capsule_failed))
                    release()
                }
            }
        }
    }

    // --------------------------------------------------------------------- list

    private fun reload() {
        val generation = ++renderGeneration
        runIo {
            val loaded = runCatching { repos.capsuleList() }.getOrDefault(emptyList())
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                capsules = loaded
                // Drop any cached letters for rows that no longer exist.
                revealed.keys.retainAll(loaded.map { it.id }.toSet())
                render()
            }
        }
    }

    private fun render() {
        if (!::listHost.isInitialized) return
        listHost.removeAllViews()
        val today = LocalDate.now()
        val nowMs = System.currentTimeMillis()
        val sealed = capsules.filter { CapsuleLock.state(it, today, nowMs, zone) == CapsuleState.SEALED }
        val due = capsules.filter { CapsuleLock.state(it, today, nowMs, zone) == CapsuleState.DUE }
        val opened = capsules.filter { CapsuleLock.state(it, today, nowMs, zone) == CapsuleState.OPENED }

        listHost.addView(Colorful.run { ui.coloredSection(getString(R.string.rm_capsule_section_sealed), palette.accent4) })
        if (capsules.isEmpty()) {
            listHost.addView(ui.empty(getString(R.string.rm_capsule_empty)))
        }
        sealed.forEach { listHost.addView(sealedCard(it, today)) }
        due.forEach { listHost.addView(dueCard(it, today)) }

        if (opened.isNotEmpty()) {
            listHost.addView(Colorful.run { ui.coloredSection(getString(R.string.rm_capsule_section_open), palette.success) })
            opened.forEach { listHost.addView(openedCard(it)) }
        }
    }

    private fun sealedCard(capsule: Capsule, today: LocalDate): LinearLayout {
        val card = Colorful.run { ui.tintedCard(palette.accent4) }
        val header = ui.horizontal(Gravity.CENTER_VERTICAL)
        header.addView(Colorful.run { ui.tintedIcon("\uD83D\uDD12", palette.accent4) })
        header.addView(titleColumn(capsule, getString(R.string.rm_capsule_opens_on, dateLabel(capsule.unlockDate))))
        card.addView(header)
        card.addView(ui.text(daysRemainingLabel(capsule, today), 13f, palette.primaryDark))
        if (capsule.mediaKind != CapsuleMediaKind.NONE) {
            card.addView(ui.text(getString(R.string.rm_capsule_has_photo), 12f, palette.inkSoft))
        }
        card.addView(ui.ghostButton(getString(R.string.rm_capsule_delete)) { confirmDelete(capsule) })
        return card
    }

    private fun dueCard(capsule: Capsule, today: LocalDate): LinearLayout {
        val card = ui.card(16)
        val header = ui.horizontal(Gravity.CENTER_VERTICAL)
        header.addView(Colorful.run { ui.tintedIcon("\uD83D\uDD13", palette.success) })
        header.addView(titleColumn(capsule, daysRemainingLabel(capsule, today)))
        card.addView(header)
        card.addView(
            ui.primaryButton(getString(R.string.rm_capsule_action_open)) { open(capsule) }
        )
        card.addView(ui.ghostButton(getString(R.string.rm_capsule_delete)) { confirmDelete(capsule) })
        return card
    }

    private fun openedCard(capsule: Capsule): LinearLayout {
        val card = ui.card(16)
        val header = ui.horizontal(Gravity.CENTER_VERTICAL)
        header.addView(Colorful.run { ui.tintedIcon("\uD83D\uDCEC", palette.success) })
        header.addView(titleColumn(capsule, getString(R.string.rm_capsule_opened_on, openedLabel(capsule))))
        card.addView(header)
        val full = revealed[capsule.id]
        if (full == null) {
            card.addView(ui.secondaryButton(getString(R.string.rm_capsule_read_letter)) { open(capsule) })
        } else {
            card.addView(ui.space(6))
            card.addView(
                ui.body(full.letter.ifBlank { getString(R.string.rm_capsule_empty_letter) }).apply {
                    setTextIsSelectable(true)
                }
            )
            if (full.mediaKind == CapsuleMediaKind.PHOTO && !full.mediaPath.isNullOrBlank()) {
                card.addView(ui.space(8))
                val photo = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    adjustViewBounds = true
                    setBackgroundColor(palette.surfaceAlt)
                    contentDescription = getString(R.string.rm_capsule_photo_attached)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ui.dp(180),
                    )
                }
                card.addView(photo)
                runIo {
                    val bitmap = ImageDecode.sampled(full.mediaPath, ImageDecode.DETAIL_PX)
                    runOnUi {
                        if (!isGone() && bitmap != null && photo.isAttachedToWindow) {
                            photo.setImageBitmap(bitmap)
                        }
                    }
                }
            }
        }
        card.addView(ui.ghostButton(getString(R.string.rm_capsule_delete)) { confirmDelete(capsule) })
        return card
    }

    private fun titleColumn(capsule: Capsule, subtitle: String): LinearLayout =
        ui.vertical(0).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(ui.text(capsule.title, 16f, palette.ink, medium = true).apply { maxLines = 2 })
            addView(ui.text(subtitle, 12f, palette.inkSoft).apply { setPadding(0, ui.dp(3), 0, 0) })
        }

    private fun daysRemainingLabel(capsule: Capsule, today: LocalDate): String {
        val days = CapsuleLock.daysRemaining(capsule, today)
        return when (days) {
            0L -> getString(R.string.rm_capsule_opens_today)
            1L -> getString(R.string.rm_capsule_day_left)
            else -> getString(R.string.rm_capsule_days_left, days)
        }
    }

    private fun open(capsule: Capsule) {
        runIo {
            val outcome = runCatching { repos.openCapsule(capsule.id) }.getOrNull()
            runOnUi {
                if (isGone()) return@runOnUi
                when (outcome) {
                    is Outcome.Ok -> {
                        revealed[outcome.value.id] = outcome.value
                        render()
                    }
                    is Outcome.Err -> ui.toast(outcome.message)
                    null -> ui.toast(getString(R.string.rm_capsule_failed))
                }
            }
        }
    }

    private fun confirmDelete(capsule: Capsule) {
        ui.confirm(
            getString(R.string.rm_capsule_delete_title),
            getString(R.string.rm_capsule_delete_message),
            getString(R.string.delete),
        ) {
            runIo {
                runCatching { repos.deleteCapsule(capsule.id) }
                runOnUi {
                    if (isGone()) return@runOnUi
                    revealed.remove(capsule.id)
                    ui.toast(getString(R.string.rm_capsule_deleted))
                    reload()
                }
            }
        }
    }

    // --------------------------------------------------------------------- helpers

    private fun openedLabel(capsule: Capsule): String {
        val opened = capsule.openedAtMs ?: return getString(R.string.rm_capsule_not_sealed)
        val day = runCatching { java.time.Instant.ofEpochMilli(opened).atZone(zone).toLocalDate() }.getOrNull()
            ?: return getString(R.string.rm_capsule_not_sealed)
        return dateLabel(day)
    }

    private fun dateLabel(date: LocalDate): String =
        "${date.dayOfMonth} ${date.month.name.take(3).lowercase(Locale.ROOT).replaceFirstChar { it.uppercase(Locale.ROOT) }} ${date.year}"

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

    private fun readFileBounded(file: File, limitBytes: Int): ByteArray? = runCatching {
        if (!file.exists()) return null
        val length = file.length()
        if (length <= 0L || length > limitBytes) return null
        file.readBytes()
    }.getOrNull()

    private fun deleteDraftPhoto() {
        val path = draftPhotoPath ?: return
        draftPhotoPath = null
        runCatching { File(path).delete() }
    }

    private sealed class PhotoRead {
        class Ok(val bytes: ByteArray) : PhotoRead()
        object TooLarge : PhotoRead()
        object Failed : PhotoRead()
    }

    private companion object {
        const val RC_CAPSULE_PHOTO = 4_402
        const val MAX_PHOTO_BYTES = 15 * 1024 * 1024
        const val DEFAULT_LOCK_DAYS = 30L

        const val KEY_TITLE = "capsules_draft_title"
        const val KEY_LETTER = "capsules_draft_body"
        const val KEY_DATE = "capsules_open_date"
        const val KEY_PHOTO = "capsules_draft_photo"
    }
}
