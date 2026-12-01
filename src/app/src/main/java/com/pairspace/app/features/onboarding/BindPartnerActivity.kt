// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.onboarding

import android.content.Intent
import android.os.Bundle
import android.view.View
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.Validation
import com.pairspace.app.features.main.MainActivity
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui

class BindPartnerActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        val ui = Ui(this, palette)
        val couple = repos.currentCouple()
        val partner = couple?.partner

        val code = ui.input(getString(R.string.bind_enter_code), maxLength = Validation.INVITE_CODE_LENGTH)
        val error = ui.text("", 13f, palette.primary).apply { visibility = View.GONE }

        val content = ui.vertical(0).apply {
            setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(32))
            addView(ui.topBar(getString(R.string.bind_title)) { finish() })
            addView(ui.space(8))
            addView(ui.body(getString(R.string.bind_subtitle)))
            addView(ui.space(24))

            val codeCard = ui.card(20)
            codeCard.addView(ui.label(getString(R.string.bind_your_code)))
            codeCard.addView(ui.space(8))
            codeCard.addView(ui.text(couple?.inviteCode ?: "——————", 34f, palette.primary, light = true).apply {
                letterSpacing = 0.24f
                gravity = android.view.Gravity.CENTER
            })
            codeCard.addView(ui.space(6))
            codeCard.addView(ui.body("Share this code with your person. Codes are six characters and never leave this device in local mode."))
            addView(codeCard)

            if (partner != null) {
                val connected = ui.card(16)
                connected.addView(ui.label("Connected"))
                connected.addView(ui.space(6))
                connected.addView(ui.text(partner.nickname, 18f, palette.ink, medium = true))
                connected.addView(ui.space(4))
                connected.addView(ui.body(getString(R.string.bind_demo_note)))
                addView(connected)
            } else {
                addView(ui.label(getString(R.string.bind_enter_your_partner_code)))
                addView(ui.space(6))
                addView(code)
                addView(error)
                // Fix 4: a rapid double tap could bind twice; one flight at a time.
                addView(ui.submitButton(getString(R.string.bind_action)) { release ->
                    val validation = Validation.inviteCode(code.text.toString())
                    if (validation != null) {
                        error.text = validation
                        error.visibility = View.VISIBLE
                        release()
                        return@submitButton
                    }
                    val codeValue = code.text.toString()
                    runIo {
                        val result = repos.bindPartner(codeValue)
                        runOnUi {
                            if (isGone()) return@runOnUi
                            when (result) {
                                is Outcome.Ok -> {
                                    error.visibility = View.GONE
                                    ui.toast(getString(R.string.bind_success))
                                    startActivity(Intent(this@BindPartnerActivity, MainActivity::class.java))
                                    finishAffinity()
                                }
                                is Outcome.Err -> {
                                    error.text = result.message
                                    error.visibility = View.VISIBLE
                                    release()
                                }
                            }
                        }
                    }
                })
            }

            addView(ui.space(12))
            addView(ui.ghostButton(if (partner != null) getString(R.string.done) else getString(R.string.bind_skip)) {
                startActivity(Intent(this@BindPartnerActivity, MainActivity::class.java))
                finishAffinity()
            })
            addView(ui.space(16))
            addView(ui.text(getString(R.string.bind_demo_note), 11f, palette.inkFaint))
        }
        setContentView(ui.scroll(content))
    }
}


