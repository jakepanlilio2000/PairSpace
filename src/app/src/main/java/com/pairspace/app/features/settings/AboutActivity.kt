// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.settings

import android.os.Bundle
import com.pairspace.app.BuildConfig
import com.pairspace.app.R
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui

class AboutActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        val ui = Ui(this, palette)
        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
            addView(ui.topBar(getString(R.string.about_title)) { finish() })
            addView(ui.space(16))
            addView(ui.display("PairSpace"))
            addView(ui.space(10))
            addView(ui.text(getString(R.string.about_version, BuildConfig.VERSION_NAME), 12f, palette.inkFaint))
            addView(ui.space(20))
            addView(ui.card(18).apply {
                addView(ui.body(getString(R.string.about_body)))
            })
            addView(ui.card(18).apply {
                addView(ui.label("What is included"))
                addView(ui.space(8))
                listOf(
                    "Local accounts and sessions",
                    "Partner invite codes (local demo partner)",
                    "Chat with stored history",
                    "Shared places, place alerts and history",
                    "Memories with photos",
                    "24-hour stories with reactions",
                    "Daily check-ins and streaks",
                    "Configurable backend, map and weather providers",
                ).forEach {
                    addView(ui.text("◦  $it", 14f, palette.inkSoft).apply {
                        setPadding(0, ui.dp(4), 0, 0)
                    })
                }
            })
            addView(ui.card(18).apply {
                addView(ui.label("What is excluded"))
                addView(ui.space(8))
                listOf(
                    "Advertising SDKs and ad placements",
                    "Subscriptions, VIP tiers and in-app purchases",
                    "Firebase, FCM, Crashlytics and Remote Config",
                    "Adjust and ThinkingData analytics",
                    
                ).forEach {
                    addView(ui.text("◦  $it", 14f, palette.inkSoft).apply {
                        setPadding(0, ui.dp(4), 0, 0)
                    })
                }
            })
            addView(ui.space(10))
            addView(ui.text(getString(R.string.about_analysis), 11f, palette.inkFaint))
        }
        setContentView(ui.scroll(page))
    }
}



