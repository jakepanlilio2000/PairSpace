// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.timers

import android.app.DatePickerDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.core.Validation
import com.pairspace.app.domain.Countdown
import com.pairspace.app.domain.Days
import com.pairspace.app.domain.TimerFormat
import com.pairspace.app.features.settings.ProfileActivity
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.features.system.WidgetRefresh
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui
import java.time.LocalDate
import java.util.Locale

/**
 * Relationship timers (v3 content item 5).
 *
 * * a **live count-up** since the anniversary (day count + `HH:MM:SS`, one tick per second);
 * * the **next anniversary** countdown;
 * * CRUD for saved countdowns (`repos.countdowns/saveCountdown/deleteCountdown`).
 *
 * Every label is derived from stored data + the wall clock, so a process death or rotation needs
 * no timer state — only an in-progress add dialog remembers its draft (`onSaveInstanceState`).
 * Tickers are stopped in `onPause`/`onDestroy`, so nothing ticks while the screen is not visible.
 */
class TimersActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var list: LinearLayout
    private val tickers = mutableListOf<TickerView>()

    private var anniversary: LocalDate? = null
    private var renderGeneration = 0

    /**
     * I-H3: whether the screen is currently resumed. `buildContent()` runs from an async render
     * and must not arm the tickers when the activity is already paused (Home press right after a
     * countdown edit used to leave 2–N per-second handlers running in the background).
     */
    private var screenResumed = false

    /** In-progress "add countdown" draft, restored after process death. */
    private var draftLabel: String? = null
    private var draftDate: LocalDate? = null
    private var draftActive = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        // H-2/3c: the relationship timers are a private surface; detect screenshots here too
        // (the helper self-disables below API 34 and on FLAG_SECURE / locked windows).
        ScreenCaptureGuard.install(this)
        if (savedInstanceState != null) {
            draftLabel = savedInstanceState.getString(KEY_DRAFT_LABEL)
            draftDate = TimeFmt.parseDateOrNull(savedInstanceState.getString(KEY_DRAFT_DATE))
            draftActive = savedInstanceState.getBoolean(KEY_DRAFT_ACTIVE, false)
        }

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(24))
            addView(ui.topBar(getString(R.string.timer_title)) { finish() })
            addView(ui.space(4))
        }
        list = ui.vertical(0)
        page.addView(list)
        page.addView(ui.secondaryButton(getString(R.string.timer_add)) { showCountdownDialog(null) })
        page.addView(ui.space(8))
        setContentView(ui.scroll(page))

        render()
        val openAdd = intent.getBooleanExtra(EXTRA_ADD, false)
        val restoreDraft = savedInstanceState != null && draftActive && draftLabel != null
        if (openAdd || restoreDraft) {
            page.post {
                if (isGone() || !::list.isInitialized) return@post
                showCountdownDialog(
                    null,
                    initialLabel = draftLabel.orEmpty(),
                    initialDate = draftDate,
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_DRAFT_ACTIVE, draftActive)
        outState.putString(KEY_DRAFT_LABEL, draftLabel)
        outState.putString(KEY_DRAFT_DATE, draftDate?.toString())
    }

    override fun onResume() {
        super.onResume()
        if (themeChangePending() || isGone()) return
        screenResumed = true
        tickers.forEach { it.start() }
        if (::list.isInitialized) render()
    }

    override fun onPause() {
        screenResumed = false
        tickers.forEach { it.stop() }
        super.onPause()
    }

    override fun onDestroy() {
        screenResumed = false
        tickers.forEach { it.stop() }
        tickers.clear()
        super.onDestroy()
    }

    // -------------------------------------------------------------------- render

    private fun render() {
        val generation = ++renderGeneration
        runIo {
            val couple = runCatching { repos.currentCouple() }.getOrNull()
            val countdowns = runCatching { repos.countdowns() }.getOrDefault(emptyList())
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                anniversary = couple?.anniversary
                buildContent(couple?.partner?.nickname, countdowns)
            }
        }
    }

    private fun buildContent(partnerName: String?, countdowns: List<Countdown>) {
        tickers.forEach { it.stop() }
        tickers.clear()
        list.removeAllViews()

        // Zone 1 — time together, ticking every second.
        val togetherCard = ui.card(18)
        togetherCard.addView(ui.label(getString(R.string.timer_together)))
        togetherCard.addView(ui.space(8))
        val anniversaryDate = anniversary
        if (anniversaryDate == null) {
            togetherCard.addView(ui.body(getString(R.string.timer_no_anniversary)))
            togetherCard.addView(ui.secondaryButton(getString(R.string.settings_edit_profile)) {
                startActivity(Intent(this, ProfileActivity::class.java))
            })
        } else {
            val startMs = TimeFmt.startOfDayMs(anniversaryDate)
            val big = ticker(30f, palette.primary, light = true).apply {
                bind { countUpClock(startMs, System.currentTimeMillis()) }
            }
            togetherCard.addView(big)
            togetherCard.addView(ui.space(2))
            val sub = ticker(13f, palette.inkSoft).apply {
                bind { TimerFormat.humanDuration(TimerFormat.countUp(startMs, System.currentTimeMillis())) }
            }
            togetherCard.addView(sub)
            togetherCard.addView(ui.space(6))
            togetherCard.addView(
                ui.body(getString(R.string.home_since, Days.formatSince(anniversaryDate)) +
                    partnerName?.let { " · $it" }.orEmpty())
            )
        }
        list.addView(togetherCard)

        // Zone 2 — next anniversary countdown.
        if (anniversaryDate != null) {
            val next = Days.nextAnniversary(anniversaryDate, LocalDate.now())
            val targetMs = TimeFmt.startOfDayMs(next)
            val nextCard = ui.card(18)
            nextCard.addView(ui.label(getString(R.string.timer_next_anniversary)))
            nextCard.addView(ui.space(6))
            nextCard.addView(
                ticker(20f, palette.ink, medium = true).apply {
                    bind {
                        val remaining = targetMs - System.currentTimeMillis()
                        if (remaining <= 0L) getString(R.string.timer_arrived)
                        else "${TimerFormat.humanCountdown(targetMs, System.currentTimeMillis())} ${getString(R.string.timer_to_go)}"
                    }
                }
            )
            nextCard.addView(ui.space(4))
            nextCard.addView(ui.text(TimeFmt.humanDay(targetMs), 12f, palette.inkFaint))
            list.addView(nextCard)
        }

        // Zone 3 — saved countdowns (live), each editable and deletable.
        list.addView(ui.sectionLabel(getString(R.string.timer_countdowns)))
        if (countdowns.isEmpty()) {
            list.addView(ui.card(16).apply { addView(ui.body(getString(R.string.timer_empty))) })
        } else {
            countdowns.forEach { countdown -> list.addView(countdownRow(countdown)) }
        }
        // I-H3: exactly one loop per ticker, and only while the screen is actually resumed.
        // TickerView.start() additionally refuses to arm when the view is not shown/attached.
        tickers.forEach { if (screenResumed) it.start() else it.stop() }
    }

    private fun countdownRow(countdown: Countdown): View {
        val targetMs = countdown.targetAtStartOfDayMs()
        val card = ui.card(16)
        val row = ui.horizontal(Gravity.CENTER_VERTICAL)
        val column = ui.vertical(0)
        column.addView(ui.text(countdown.label, 17f, palette.ink, medium = true))
        column.addView(ui.space(3))
        column.addView(ui.text(TimeFmt.humanDay(targetMs), 12f, palette.inkFaint))
        column.addView(ui.space(4))
        column.addView(
            ticker(14f, palette.primaryDark, medium = true).apply {
                bind {
                    val remaining = targetMs - System.currentTimeMillis()
                    if (remaining <= 0L) getString(R.string.timer_arrived)
                    else TimerFormat.humanCountdown(targetMs, System.currentTimeMillis())
                }
            }
        )
        row.addView(column, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(
            ui.text(getString(R.string.delete), 13f, palette.inkFaint, medium = true).apply {
                gravity = Gravity.CENTER
                setPadding(ui.dp(10), ui.dp(8), ui.dp(4), ui.dp(8))
                ui.minTarget(this, 48)
                isClickable = true
                setOnClickListener {
                    ui.confirm(
                        getString(R.string.delete),
                        getString(R.string.timer_delete_confirm),
                        getString(R.string.delete),
                    ) {
                        deleteCountdown(countdown)
                    }
                }
            }
        )
        card.addView(row)
        card.isClickable = true
        card.setOnClickListener { showCountdownDialog(countdown) }
        return card
    }

    private fun ticker(sizeSp: Float, color: Int, medium: Boolean = false, light: Boolean = false): TickerView =
        TickerView(this).apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color)
            typeface = android.graphics.Typeface.create(
                when {
                    light -> "sans-serif-light"
                    medium -> "sans-serif-medium"
                    else -> "sans-serif"
                },
                android.graphics.Typeface.NORMAL,
            )
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            tickers.add(this)
        }

    /** "12 days 04:31:07" — seconds kept visible so the ticker reads as live. */
    private fun countUpClock(startMs: Long, nowMs: Long): CharSequence {
        val parts = TimerFormat.countUp(startMs, nowMs)
        return String.format(
            Locale.ROOT,
            "%s %02d:%02d:%02d",
            TimerFormat.dayCountLabel(parts.days),
            parts.hours,
            parts.minutes,
            parts.seconds,
        )
    }

    // -------------------------------------------------------------------- writes

    private fun showCountdownDialog(
        existing: Countdown?,
        initialLabel: String? = null,
        initialDate: LocalDate? = null,
    ) {
        val labelInput = ui.input(
            getString(R.string.timer_label_hint),
            maxLength = Validation.TITLE_MAX,
        ).apply { setText(initialLabel ?: existing?.label ?: "") }
        var picked: LocalDate = initialDate ?: existing?.targetDate ?: LocalDate.now().plusDays(1)
        val dateButton = ui.secondaryButton(getString(R.string.timer_date_value, picked)) { }
        draftLabel = labelInput.text.toString()
        draftDate = picked
        draftActive = true
        labelInput.addTextChangedListener(simpleWatcher { draftLabel = it })
        dateButton.setOnClickListener {
            DatePickerDialog(
                this,
                { _, year, month, day ->
                    picked = LocalDate.of(year, month + 1, day)
                    draftDate = picked
                    dateButton.text = getString(R.string.timer_date_value, picked)
                },
                picked.year,
                picked.monthValue - 1,
                picked.dayOfMonth,
            ).show()
        }
        val column = ui.vertical(0).apply {
            setPadding(ui.dp(4), ui.dp(8), ui.dp(4), 0)
            addView(ui.label(getString(R.string.timer_label_hint)))
            addView(ui.space(6))
            addView(labelInput)
            addView(ui.space(6))
            addView(dateButton)
        }
        ui.confirmWithView(
            title = getString(if (existing == null) R.string.timer_add else R.string.timer_edit),
            content = column,
            positive = getString(R.string.save),
            onConfirm = {
                val label = labelInput.text.toString().trim()
                val date = picked
                draftActive = false
                draftLabel = null
                draftDate = null
                runIo {
                    val result = repos.saveCountdown(label, date, existing?.id)
                    runOnUi {
                        if (isGone()) return@runOnUi
                        when (result) {
                            is Outcome.Ok -> {
                                ui.toast(getString(R.string.memory_saved))
                                WidgetRefresh.requestAll(this)
                                render()
                            }
                            is Outcome.Err -> ui.toast(result.message)
                        }
                    }
                }
            },
            validate = {
                if (labelInput.text.toString().isBlank()) {
                    ui.toast(getString(R.string.timer_label_hint))
                    false
                } else {
                    true
                }
            },
        )
    }

    private fun deleteCountdown(countdown: Countdown) {
        runIo {
            runCatching { repos.deleteCountdown(countdown.id) }
            runOnUi {
                if (isGone()) return@runOnUi
                WidgetRefresh.requestAll(this)
                render()
            }
        }
    }

    private fun simpleWatcher(onChanged: (String) -> Unit): android.text.TextWatcher =
        object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) = onChanged(s?.toString().orEmpty())
        }

    companion object {
        /** Opens the screen and immediately shows the quick-add dialog (Home timer card). */
        const val EXTRA_ADD = "timer_add"

        private const val KEY_DRAFT_ACTIVE = "timer_draft_active"
        private const val KEY_DRAFT_LABEL = "timer_draft_label"
        private const val KEY_DRAFT_DATE = "timer_draft_date"

        fun intent(context: Context, add: Boolean = false): Intent =
            Intent(context, TimersActivity::class.java).apply {
                if (add) putExtra(EXTRA_ADD, true)
            }
    }
}



