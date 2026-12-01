// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.onboarding

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.View
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.Validation
import com.pairspace.app.features.main.MainActivity
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui

class LoginActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        val ui = Ui(this, palette)

        val email = ui.input(
            getString(R.string.login_email),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            maxLength = Validation.EMAIL_MAX,
        )
        val password = ui.input(
            getString(R.string.login_password),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            maxLength = Validation.PASSWORD_MAX,
        )
        val errorView = ui.text("", 13f, palette.primary).apply { visibility = View.GONE }

        val content = ui.vertical(0).apply {
            setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(32))
            addView(ui.topBar(getString(R.string.login_title)) { finish() })
            addView(ui.space(10))
            addView(ui.body("Sign in to the account stored on this device."))
            addView(ui.space(20))
            addView(email)
            addView(password)
            addView(errorView)
            // Q-07: PBKDF2 verification used to block the UI thread on every sign-in.
            // Q-16 double-submit: single flight while the credential check runs.
            addView(ui.submitButton(getString(R.string.login_action)) { release ->
                val validation = Validation.email(email.text.toString()) ?: Validation.password(password.text.toString())
                if (validation != null) {
                    errorView.text = validation
                    errorView.visibility = View.VISIBLE
                    release()
                    return@submitButton
                }
                errorView.visibility = View.GONE
                val emailValue = email.text.toString().trim()
                val passwordValue = password.text.toString()
                runIo {
                    val result = repos.login(emailValue, passwordValue)
                    runOnUi {
                        if (isGone()) return@runOnUi
                        when (result) {
                            is Outcome.Ok -> {
                                startActivity(Intent(this@LoginActivity, MainActivity::class.java))
                                finishAffinity()
                            }
                            is Outcome.Err -> {
                                errorView.text = result.message
                                errorView.visibility = View.VISIBLE
                                release()
                            }
                        }
                    }
                }
            })
            addView(ui.ghostButton(getString(R.string.login_create)) {
                startActivity(Intent(this@LoginActivity, RegisterActivity::class.java))
                finish()
            })
        }
        setContentView(ui.scroll(content))
    }
}


