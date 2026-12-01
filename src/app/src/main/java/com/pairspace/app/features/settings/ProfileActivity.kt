// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.settings

import android.app.Activity
import android.app.DatePickerDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.widget.LinearLayout
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.Validation
import com.pairspace.app.domain.Gender
import com.pairspace.app.features.cropper.CropMath
import com.pairspace.app.features.cropper.PhotoCropperActivity
import com.pairspace.app.features.widget.DaysTogetherWidgetProvider
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui
import java.io.ByteArrayOutputStream
import java.time.LocalDate

/**
 * "About you" editor.
 *
 * Gap-2 B item G-B7: the avatar is no longer monogram-only. "Change photo" opens the system image
 * picker, the picked bytes are copied into app-private storage, the existing offline 1:1 cropper
 * ([PhotoCropperActivity]) shapes the square, and the result is persisted as `users.avatar_uri`
 * (DB v5) with the previous avatar file deleted. Rendering goes through
 * [Ui.avatarImage], which falls back to the pastel monogram when no photo exists.
 */
class ProfileActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var avatarSlot: LinearLayout
    private lateinit var userNickname: String
    private var avatarHue: Int = 12

    private var gender: Gender = Gender.UNSPECIFIED
    private var birthday: LocalDate? = null
    private var anniversary: LocalDate? = null

    /** Current `/files/store/photos/…` path of the avatar, or null for the monogram. */
    private var avatarUri: String? = null

    /** Copy saved for the cropper; deleted on cancel so no orphan image is left behind. */
    private var cropSource: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        val user = repos.currentUser() ?: run { finish(); return }
        val couple = repos.currentCouple()
        userNickname = user.nickname
        avatarHue = user.avatarHue
        avatarUri = user.avatarUri
        gender = user.gender
        birthday = user.birthday
        anniversary = couple?.anniversary

        savedInstanceState?.let { state ->
            state.getString(KEY_AVATAR_URI)?.let { avatarUri = it }
            state.getString(KEY_CROP_SOURCE)?.takeIf { it.isNotBlank() }?.let { cropSource = it }
        }

        // Fix 8: pre-filled fields select all on focus, so typing replaces rather than inserts.
        val nickname = ui.prefilledInput(
            getString(R.string.profile_nickname),
            user.nickname,
            maxLength = Validation.NICKNAME_MAX,
        )
        val bio = ui.prefilledInput(
            getString(R.string.profile_bio),
            user.bio,
            inputType = InputType.TYPE_CLASS_TEXT,
            singleLine = false,
            maxLength = Validation.NOTE_MAX,
        ).apply { minLines = 2 }
        val genderRow = ui.horizontal()
        val birthdayButton = ui.secondaryButton("Birthday: ${birthday ?: "not set"}") { }
        val anniversaryButton = ui.secondaryButton("Anniversary: ${anniversary ?: "not set"}") { }

        fun renderGender() {
            genderRow.removeAllViews()
            listOf(
                Gender.FEMALE to getString(R.string.profile_gender_female),
                Gender.MALE to getString(R.string.profile_gender_male),
                Gender.UNSPECIFIED to getString(R.string.profile_gender_other),
            ).forEach { (value, label) ->
                genderRow.addView(ui.chip(label, gender == value) {
                    gender = value
                    renderGender()
                })
            }
        }
        renderGender()

        // Q-46: one listener each (the old code registered two and the first was dead) and the
        // label is refreshed from the same callback.
        birthdayButton.setOnClickListener {
            pickDate(birthday ?: LocalDate.of(1998, 1, 1)) { picked ->
                birthday = picked
                birthdayButton.text = "Birthday: $picked"
            }
        }
        anniversaryButton.setOnClickListener {
            pickDate(anniversary ?: LocalDate.now()) { picked ->
                anniversary = picked
                anniversaryButton.text = "Anniversary: $picked"
            }
        }

        avatarSlot = ui.vertical(0).apply { gravity = Gravity.CENTER_HORIZONTAL }
        renderAvatar()

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
            addView(ui.topBar(getString(R.string.settings_edit_profile)) { finish() })
            addView(ui.space(12))
            addView(avatarSlot)
            addView(ui.space(4))
            addView(ui.ghostButton(getString(R.string.profile_change_photo)) { pickAvatar() })
            addView(ui.space(8))
            addView(ui.label(getString(R.string.profile_nickname)))
            addView(ui.space(6))
            addView(nickname)
            addView(ui.label(getString(R.string.profile_bio)))
            addView(ui.space(6))
            addView(bio)
            addView(ui.label(getString(R.string.profile_gender)))
            addView(ui.space(8))
            addView(genderRow)
            addView(ui.space(16))
            addView(birthdayButton)
            addView(anniversaryButton)
            addView(ui.space(18))
            addView(ui.primaryButton(getString(R.string.save)) {
                val nameError = Validation.nickname(nickname.text.toString())
                if (nameError != null) {
                    ui.toast(nameError)
                    return@primaryButton
                }
                val nicknameValue = nickname.text.toString().trim()
                val bioValue = bio.text.toString().trim()
                val genderValue = gender
                val birthdayValue = birthday
                val anniversaryValue = anniversary
                val avatarValue = avatarUri
                runIo {
                    repos.updateProfile(
                        user.copy(
                            nickname = nicknameValue,
                            bio = bioValue,
                            gender = genderValue,
                            birthday = birthdayValue,
                            avatarUri = avatarValue,
                        )
                    )
                    repos.setAnniversary(anniversaryValue)
                    // Q-20: refresh the home-screen widget right away.
                    DaysTogetherWidgetProvider.requestUpdate(this@ProfileActivity)
                    runOnUi {
                        if (isGone()) return@runOnUi
                        ui.toast(getString(R.string.profile_saved))
                        finish()
                    }
                }
            })
        }
        setContentView(ui.scroll(page))
    }

    // -------------------------------------------------------------------- avatar

    private fun renderAvatar() {
        avatarSlot.removeAllViews()
        val avatar = ui.avatarImage(avatarUri, userNickname, avatarHue, 72)
        (avatar.layoutParams as? LinearLayout.LayoutParams)?.marginEnd = 0
        avatar.contentDescription = getString(R.string.profile_change_photo)
        avatar.isClickable = true
        avatar.setOnClickListener { pickAvatar() }
        avatarSlot.addView(avatar)
    }

    private fun pickAvatar() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        startActivityForResult(intent, RC_AVATAR)
    }

    @Deprecated("Framework result API keeps this app free of AndroidX dependencies")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PhotoCropperActivity.RC_CROP) {
            onCropResult(resultCode, data)
            return
        }
        if (requestCode != RC_AVATAR || resultCode != Activity.RESULT_OK) return
        val uri: Uri = data?.data ?: return
        runIo {
            when (val read = readBounded(uri, MAX_AVATAR_BYTES)) {
                is AvatarRead.Ok -> when (val stored = providers.storage.saveImage(read.bytes)) {
                    is Outcome.Ok -> runOnUi {
                        if (isGone()) {
                            runIo { runCatching { providers.storage.delete(stored.value) } }
                            return@runOnUi
                        }
                        // Reuse the existing intent contract: 1:1 square, app-private source.
                        cropSource = stored.value
                        startActivityForResult(
                            PhotoCropperActivity.intent(
                                this@ProfileActivity,
                                stored.value,
                                CropMath.ASPECT_SQUARE,
                            ),
                            PhotoCropperActivity.RC_CROP,
                        )
                    }
                    is Outcome.Err -> runOnUi { if (!isGone()) ui.toast(stored.message) }
                }
                AvatarRead.TooLarge -> runOnUi {
                    if (!isGone()) ui.toast(getString(R.string.profile_photo_too_large))
                }
                AvatarRead.Failed -> runOnUi {
                    if (!isGone()) ui.toast(getString(R.string.profile_photo_unreadable))
                }
            }
        }
    }

    /** Cropper returned; a cancelled crop drops the staged copy instead of leaving an orphan. */
    private fun onCropResult(resultCode: Int, data: Intent?) {
        val staged = cropSource
        cropSource = null
        val cropped = data?.getStringExtra(PhotoCropperActivity.EXTRA_OUTPUT)
        if (resultCode != Activity.RESULT_OK || cropped.isNullOrBlank()) {
            staged?.let { path -> runIo { runCatching { providers.storage.delete(path) } } }
            if (!isGone()) ui.toast(getString(R.string.crop_failed))
            return
        }
        val previous = avatarUri
        avatarUri = cropped
        renderAvatar()
        // Persist right away: the avatar is not part of the text form, so an immediate write
        // cannot orphan the cropped file when the user backs out without pressing Save.
        runIo {
            staged?.takeIf { it != cropped }?.let { path ->
                runCatching { providers.storage.delete(path) }
            }
            val current = repos.currentUser()
            if (current == null) {
                runOnUi { if (!isGone()) ui.toast(getString(R.string.profile_photo_failed)) }
                return@runIo
            }
            val result = repos.updateProfile(current.copy(avatarUri = cropped))
            if (result is Outcome.Ok) {
                // SEC-07: replacing the avatar must not leave the previous image on disk.
                previous?.takeIf { it != cropped }?.let { path ->
                    runCatching { providers.storage.delete(path) }
                }
                runOnUi { if (!isGone()) ui.toast(getString(R.string.profile_photo_saved)) }
            } else {
                runOnUi { if (!isGone()) ui.toast(getString(R.string.profile_photo_failed)) }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_AVATAR_URI, avatarUri)
        outState.putString(KEY_CROP_SOURCE, cropSource)
    }

    override fun onDestroy() {
        // Q-09/SEC-07: a staged copy must not survive the screen being finished.
        if (isFinishing) {
            val orphan = cropSource
            if (orphan != null) {
                runCatching { runIo { runCatching { providers.storage.delete(orphan) } } }
            }
        }
        super.onDestroy()
    }

    /** Q-09: bounded stream copy — never `readBytes()` an unbounded content stream. */
    private fun readBounded(uri: Uri, limitBytes: Int): AvatarRead = try {
        val stream = contentResolver.openInputStream(uri) ?: return AvatarRead.Failed
        stream.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > limitBytes) return AvatarRead.TooLarge
                output.write(buffer, 0, read)
            }
            if (total == 0) AvatarRead.Failed else AvatarRead.Ok(output.toByteArray())
        }
    } catch (e: Exception) {
        AvatarRead.Failed
    }

    private sealed class AvatarRead {
        class Ok(val bytes: ByteArray) : AvatarRead()
        object TooLarge : AvatarRead()
        object Failed : AvatarRead()
    }

    private fun pickDate(initial: LocalDate, onPicked: (LocalDate) -> Unit) {
        DatePickerDialog(
            this,
            { _, year, month, day -> onPicked(LocalDate.of(year, month + 1, day)) },
            initial.year,
            initial.monthValue - 1,
            initial.dayOfMonth,
        ).show()
    }

    private companion object {
        const val RC_AVATAR = 4_203
        const val MAX_AVATAR_BYTES = 12 * 1024 * 1024
        const val KEY_AVATAR_URI = "profile_state_avatar_uri"
        const val KEY_CROP_SOURCE = "profile_state_crop_source"
    }
}


