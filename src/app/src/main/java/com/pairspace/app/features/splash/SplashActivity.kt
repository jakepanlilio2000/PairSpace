// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.splash

import android.content.Intent
import android.os.Bundle
import com.pairspace.app.features.main.MainActivity
import com.pairspace.app.features.onboarding.WelcomeActivity
import com.pairspace.app.ui.BaseActivity

class SplashActivity : BaseActivity() {

    /**
     * The splash keeps the branded window background from the manifest theme; the palette
     * theme would replace it with a flat cream/ink window.
     */
    override val usePalettePlatformTheme: Boolean get() = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        // Q-07: the process's first database open now happens off the UI thread, and the
        // artificial 550 ms delay is gone (Q-42).
        runIo {
            val signedIn = runCatching { repos.currentUser() != null }.getOrDefault(false)
            runOnUi {
                if (isGone()) return@runOnUi
                val target = if (signedIn) MainActivity::class.java else WelcomeActivity::class.java
                startActivity(Intent(this, target))
                finish()
            }
        }
    }
}


