// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.cycle

import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Switch
import com.pairspace.app.domain.CycleMath
import com.pairspace.app.domain.CycleMeta
import com.pairspace.app.domain.CyclePhase
import com.pairspace.app.features.notify.CycleReminders
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui
import java.time.LocalDate

/**
 * Partner-facing cycle care view (feature item 9).
 *
 * Shows a phase label and a warm, non-medical care tip — never dates, flow intensity or notes.
 * "Pause sharing" is the privacy control: when it is on, this screen shows no phase at all and
 * the stored cycle data is not exposed to the partner route.
 */
class CycleCareActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var content: LinearLayout
    private var meta = CycleMeta()
    private var pauseSwitch: Switch? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        buildPage()
        refresh()
    }

    override fun onResume() {
        super.onResume()
        // D2: window flags are settled now (BaseActivity applies the app-lock FLAG_SECURE in its
        // own onResume); installing here is live when the lock is off and skipped when it is on.
        ScreenCaptureGuard.install(this)
        if (::content.isInitialized && !themeChangePending() && !isFinishing) refresh()
    }

    private fun buildPage() {
        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
        }
        page.addView(ui.topBar("Cycle care") { finish() })
        page.addView(ui.space(6))
        content = ui.vertical(0)
        page.addView(content)

        page.addView(ui.sectionLabel("Sharing"))
        val sharingCard = ui.card(6)
        val row = ui.horizontal(Gravity.CENTER_VERTICAL)
        row.addView(
            ui.vertical(0).apply {
                addView(ui.text("Pause sharing", 16f, palette.ink, medium = true))
                addView(ui.text("Your partner sees no phase while paused", 12f, palette.inkFaint))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        pauseSwitch = Switch(this).apply {
            setOnCheckedChangeListener { _, checked -> setPaused(checked) }
        }
        row.addView(pauseSwitch)
        sharingCard.addView(row)
        page.addView(sharingCard)
        page.addView(ui.space(10))
        page.addView(
            ui.text(
                "Estimates only — this is not medical advice or contraception.",
                11f,
                palette.inkFaint,
            )
        )
        setContentView(ui.scroll(page))
    }

    private fun refresh() {
        runIo {
            val loaded = runCatching { repos.cycleMeta() }.getOrDefault(CycleMeta())
            val phase = CycleMath.phase(
                loaded.lastStart,
                loaded.cycleLength,
                loaded.periodLength,
                LocalDate.now(),
                loaded.periodEnd,
            )
            runOnUi {
                if (isGone()) return@runOnUi
                meta = loaded
                pauseSwitch?.isChecked = loaded.sharingPaused
                render(loaded, phase)
            }
        }
    }

    private fun render(value: CycleMeta, phase: CyclePhase) {
        content.removeAllViews()
        if (value.sharingPaused) {
            val card = ui.card(20)
            card.addView(ui.headline("Sharing paused"))
            card.addView(ui.space(8))
            card.addView(ui.body(CycleMath.sharingPausedNote(true)))
            card.addView(ui.space(12))
            card.addView(ui.secondaryButton("Resume sharing") { setPaused(false) })
            content.addView(card)
            return
        }
        val card = ui.card(20)
        card.addView(ui.label("Today's phase"))
        card.addView(ui.space(4))
        card.addView(ui.display(CycleMath.phaseLabel(phase)))
        card.addView(ui.space(12))
        card.addView(ui.body(CycleMath.careTip(phase)))
        content.addView(card)

        val privacyCard = ui.card(16)
        privacyCard.addView(ui.text("What gets shared", 15f, palette.ink, medium = true))
        privacyCard.addView(ui.space(6))
        privacyCard.addView(
            ui.body(
                "A phase label and this tip only. Dates, flow intensity and notes stay on " +
                    "the device where they were logged."
            )
        )
        content.addView(privacyCard)
    }

    private fun setPaused(paused: Boolean) {
        val current = meta
        if (current.sharingPaused == paused) return
        runIo {
            val saved = runCatching { repos.setCycleSharingPaused(paused) }.getOrNull()
            // Gap C1.7: the reminder respects the pause, so re-apply the alarm preference now
            // (off the main thread — scheduling reads the stored cycle meta).
            runCatching { CycleReminders.sync(this) }
            runOnUi {
                if (isGone()) return@runOnUi
                saved?.let { meta = it }
                ui.toast(CycleMath.sharingPausedNote(paused))
                refresh()
            }
        }
    }
}



