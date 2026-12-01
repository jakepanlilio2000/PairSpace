// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.onboarding

import android.app.DatePickerDialog
import android.content.Intent
import android.os.Bundle
import com.pairspace.app.R
import com.pairspace.app.core.Validation
import com.pairspace.app.domain.Gender
import com.pairspace.app.domain.RelationshipType
import com.pairspace.app.features.main.MainActivity
import com.pairspace.app.features.widget.DaysTogetherWidgetProvider
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui
import java.time.LocalDate

class ProfileSetupActivity : BaseActivity() {

    private var gender = Gender.UNSPECIFIED
    private var birthday: LocalDate? = null
    private var relationship = RelationshipType.COUPLE
    private var anniversary: LocalDate = LocalDate.now()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        val ui = Ui(this, palette)
        val user = repos.currentUser()

        // Pre-filled from the account; select-all-on-focus stops mid-string insertions (fix 8).
        val nickname = ui.prefilledInput(
            getString(R.string.profile_nickname),
            user?.nickname ?: "",
            maxLength = Validation.NICKNAME_MAX,
        )
        val bio = ui.prefilledInput(
            getString(R.string.profile_bio),
            user?.bio ?: "",
            inputType = android.text.InputType.TYPE_CLASS_TEXT,
            singleLine = false,
            maxLength = Validation.NOTE_MAX,
        ).apply { minLines = 2 }
        val genderRow = ui.horizontal()
        val relRow = ui.horizontal()
        val birthdayButton = ui.secondaryButton("Birthday: not set") { }
        val anniversaryButton = ui.secondaryButton("Anniversary: $anniversary") { }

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

        fun renderRelationship() {
            relRow.removeAllViews()
            listOf(
                RelationshipType.COUPLE to getString(R.string.profile_relationship_couple),
                RelationshipType.FRIENDS to getString(R.string.profile_relationship_friends),
            ).forEach { (value, label) ->
                relRow.addView(ui.chip(label, relationship == value) {
                    relationship = value
                    renderRelationship()
                })
            }
        }

        renderGender()
        renderRelationship()

        birthdayButton.setOnClickListener {
            pickDate(birthday ?: LocalDate.of(1998, 1, 1)) { picked ->
                birthday = picked
                birthdayButton.text = "Birthday: $picked"
            }
        }
        anniversaryButton.setOnClickListener {
            pickDate(anniversary) { picked ->
                anniversary = picked
                anniversaryButton.text = "Anniversary: $picked"
            }
        }

        val content = ui.vertical(0).apply {
            setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(32))
            addView(ui.topBar(getString(R.string.profile_title)) { finish() })
            addView(ui.space(8))
            addView(ui.body("This stays on this device. It only shapes what the app shows you."))
            addView(ui.space(20))
            addView(ui.label(getString(R.string.profile_nickname)))
            addView(ui.space(6))
            addView(nickname)
            addView(ui.space(12))
            addView(ui.label(getString(R.string.profile_bio)))
            addView(ui.space(6))
            addView(bio)
            addView(ui.space(16))
            addView(ui.label(getString(R.string.profile_gender)))
            addView(ui.space(8))
            addView(genderRow)
            addView(ui.space(16))
            addView(ui.label(getString(R.string.profile_birthday)))
            addView(ui.space(6))
            addView(birthdayButton)
            addView(ui.space(16))
            addView(ui.label(getString(R.string.profile_relationship)))
            addView(ui.space(8))
            addView(relRow)
            addView(ui.space(16))
            addView(ui.label("Anniversary"))
            addView(ui.space(6))
            addView(anniversaryButton)
            addView(ui.space(24))
            addView(ui.primaryButton(getString(R.string.profile_action)) {
                val nameError = Validation.nickname(nickname.text.toString())
                if (nameError != null) {
                    ui.toast(nameError)
                    return@primaryButton
                }
                val current = repos.currentUser()
                val anniversaryValue = anniversary
                val genderValue = gender
                val relationshipValue = relationship
                val birthdayValue = birthday
                val nicknameValue = nickname.text.toString().trim()
                val bioValue = bio.text.toString().trim()
                runIo {
                    if (current != null) {
                        repos.updateProfile(
                            current.copy(
                                nickname = nicknameValue,
                                gender = genderValue,
                                birthday = birthdayValue,
                                bio = bioValue,
                            )
                        )
                    }
                    repos.setAnniversary(anniversaryValue)
                    if (current != null) {
                        // Store the relationship type observed in onboarding.
                        repos.settings.sessionCoupleId?.let { _ ->
                            val couple = repos.currentCouple()
                            if (couple != null) repos.couples.insert(couple.copy(relationshipType = relationshipValue))
                        }
                    }
                    // Q-20: the widget must not wait for the 30-minute system tick.
                    DaysTogetherWidgetProvider.requestUpdate(this@ProfileSetupActivity)
                    runOnUi {
                        if (isGone()) return@runOnUi
                        startActivity(Intent(this@ProfileSetupActivity, BindPartnerActivity::class.java))
                        finish()
                    }
                }
            })
            addView(ui.ghostButton(getString(R.string.bind_skip)) {
                startActivity(Intent(this@ProfileSetupActivity, MainActivity::class.java))
                finishAffinity()
            })
        }
        setContentView(ui.scroll(content))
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
}


