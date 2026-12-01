// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.onboarding

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import com.pairspace.app.R
import com.pairspace.app.features.backup.BackupActivity
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui

class WelcomeActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        val ui = Ui(this, palette)

        val content = ui.vertical(0).apply {
            setPadding(ui.dp(24), ui.dp(48), ui.dp(24), ui.dp(32))
        }

        // Wordmark: two rings drawn as text-free composition using the launcher identity.
        content.addView(ui.text("◦ ◦", 40f, palette.primary, light = true).apply {
            letterSpacing = 0.15f
        })
        content.addView(ui.space(28))
        content.addView(ui.display(getString(R.string.welcome_title)))
        content.addView(ui.space(14))
        content.addView(ui.body(getString(R.string.welcome_subtitle)))
        content.addView(ui.space(36))

        val featureRow = ui.horizontal(Gravity.TOP)
        listOf("Daily check-in" to "A small signal, once a day.", "Shared places" to "Know when they arrive.", "Keep memories" to "Photos, notes, dates.")
            .forEach { (title, subtitle) ->
                featureRow.addView(
                    ui.vertical(0).apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        addView(ui.label(title))
                        addView(ui.space(6))
                        addView(ui.body(subtitle))
                    },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                )
            }
        content.addView(featureRow)

        content.addView(ui.space(36))
        content.addView(ui.primaryButton(getString(R.string.welcome_begin)) {
            startActivity(Intent(this@WelcomeActivity, RegisterActivity::class.java))
        })
        content.addView(ui.ghostButton(getString(R.string.welcome_have_account)) {
            startActivity(Intent(this@WelcomeActivity, LoginActivity::class.java))
        })
        // v1.1: restore an encrypted backup on a fresh install (SAF open is launched by the screen).
        content.addView(ui.ghostButton("Restore from backup") {
            startActivity(Intent(this@WelcomeActivity, BackupActivity::class.java).apply {
                putExtra(BackupActivity.EXTRA_MODE, BackupActivity.MODE_RESTORE)
            })
        })
        content.addView(ui.space(18))
        content.addView(ui.text(getString(R.string.welcome_privacy_note), 12f, palette.inkFaint))

        setContentView(ui.scroll(content))
    }
}


