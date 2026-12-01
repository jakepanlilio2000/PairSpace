// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.security

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui

/**
 * Full-screen app-lock gate.
 *
 * Shown centrally by [AppLock.installGate] on cold start (or when the app returns after more
 * than [AppLock.RESUME_GRACE_MS] in the background), and declared in the manifest as
 * `.features.security.AppLockActivity` (exported=false). It is never a launcher: the gate is
 * started on top of whatever activity was about to become visible, and finishing it reveals
 * that activity only after a successful authentication.
 *
 * If this activity happens to be the task root (for example the process was restarted straight
 * into the gate), a successful unlock routes to MainActivity/WelcomeActivity.
 */
class AppLockActivity : BaseActivity() {

    private var promptShowing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        val ui = Ui(this, palette)
        val page = ui.vertical(0).apply {
            setPadding(ui.dp(28), ui.dp(0), ui.dp(28), ui.dp(0))
            gravity = Gravity.CENTER
        }
        page.addView(ui.avatar("🔒", 20, 64))
        page.addView(ui.space(18))
        page.addView(
            ui.display("Locked").apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
        )
        page.addView(ui.space(8))
        page.addView(
            ui.body("Unlock with your fingerprint, face or screen lock to see your data.").apply {
                gravity = Gravity.CENTER
            }
        )
        page.addView(ui.space(22))
        page.addView(ui.primaryButton("Unlock") { requestUnlock() })
        setContentView(ui.scroll(page))
        if (!settings.appLockEnabled) {
            // The toggle was switched off while the gate was queued: never trap the user.
            finish()
            return
        }
        if (!AppLock.isAvailable(this)) {
            // The device credential/biometric was removed since the lock was enabled. Turning the
            // lock off is the only non-trapping behaviour; the Settings toggle must be re-armed.
            AppLock.disable(this)
            onUnlocked()
            return
        }
        // Defer the prompt to the next frame so the window is attached first.
        window.decorView.post { requestUnlock() }
    }

    override fun onResume() {
        super.onResume()
        if (themeChangePending()) return
        if (!settings.appLockEnabled) {
            finish()
            return
        }
        if (!AppLock.isUnlockedNow(app) && !promptShowing && !isFinishing) {
            requestUnlock()
        }
    }

    private fun requestUnlock() {
        if (promptShowing || isFinishing) return
        promptShowing = true
        AppLock.prompt(
            activity = this,
            onSuccess = {
                promptShowing = false
                onUnlocked()
            },
            onFailure = {
                promptShowing = false
                onDenied()
            },
        )
    }

    private fun onUnlocked() {
        AppLock.onUnlocked(this)
        if (isTaskRoot) {
            val target = AppLock.destination(this)
            startActivity(
                Intent(this, target).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                }
            )
        }
        finish()
    }

    private fun onDenied() {
        AppLock.onLockScreenDismissed()
        if (isTaskRoot) {
            finishAndRemoveTask()
        } else {
            // Hide the whole task: the gate stays in the back stack, so re-opening the app
            // lands on the lock screen again instead of exposing private content.
            moveTaskToBack(true)
        }
    }

    @Deprecated("Activity.onBackPressed is the only framework hook here; the gate must not close.")
    override fun onBackPressed() {
        onDenied()
    }

    @Deprecated("Framework callback; routes the device-credential result back to AppLock.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == AppLock.CREDENTIAL_REQUEST) {
            AppLock.onCredentialResult(this, resultCode)
            if (resultCode == RESULT_OK) {
                onUnlocked()
            } else {
                promptShowing = false
                onDenied()
            }
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }
}



