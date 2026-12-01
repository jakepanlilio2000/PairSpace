// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.onboarding

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.View
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.Validation
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui

class RegisterActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        val ui = Ui(this, palette)

        val email = ui.input(
            getString(R.string.register_email),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            maxLength = Validation.EMAIL_MAX,
        )
        val password = ui.input(
            getString(R.string.register_password),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            maxLength = Validation.PASSWORD_MAX,
        )
        val confirm = ui.input(
            getString(R.string.register_password_confirm),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            maxLength = Validation.PASSWORD_MAX,
        )
        val errorView = ui.text("", 13f, palette.primary).apply { visibility = View.GONE }

        val content = ui.vertical(0).apply {
            setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(32))
            addView(ui.topBar(getString(R.string.register_title)) { finish() })
            addView(ui.space(10))
            addView(ui.body("No verification email, no third-party sign-in. Your account lives on this device."))
            addView(ui.space(20))
            addView(email)
            addView(password)
            addView(confirm)
            addView(errorView)
            // Q-07: 120k-iteration PBKDF2 + the SQLite insert used to run on the UI thread.
            // Q-16 double-submit: the button is single-flight while the account is created.
            addView(ui.submitButton(getString(R.string.register_action)) { release ->
                val emailError = Validation.email(email.text.toString())
                val passwordError = Validation.password(password.text.toString())
                val confirmError = Validation.confirmPassword(password.text.toString(), confirm.text.toString())
                val message = emailError ?: passwordError ?: confirmError
                if (message != null) {
                    errorView.text = message
                    errorView.visibility = View.VISIBLE
                    release()
                    return@submitButton
                }
                errorView.visibility = View.GONE
                val emailValue = email.text.toString().trim()
                val passwordValue = password.text.toString()
                runIo {
                    val result = repos.register(emailValue, passwordValue, emailValue.substringBefore('@'))
                    runOnUi {
                        if (isGone()) return@runOnUi
                        when (result) {
                            is Outcome.Ok -> {
                                startActivity(Intent(this@RegisterActivity, ProfileSetupActivity::class.java))
                                finish()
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
            addView(ui.ghostButton(getString(R.string.welcome_have_account)) {
                startActivity(Intent(this@RegisterActivity, LoginActivity::class.java))
                finish()
            })
        }
        setContentView(ui.scroll(content))
    }
}


