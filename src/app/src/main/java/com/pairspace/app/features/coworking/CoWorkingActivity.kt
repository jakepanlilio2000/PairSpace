// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.coworking

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.domain.FocusConfig
import com.pairspace.app.domain.FocusDay
import com.pairspace.app.domain.FocusPhase
import com.pairspace.app.domain.FocusSession
import com.pairspace.app.domain.Pomodoro
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.features.timers.TickerView
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Palette
import com.pairspace.app.ui.Palettes
import com.pairspace.app.ui.Ui
import com.pairspace.app.ui.dp
import com.pairspace.app.ui.dpf
import java.util.Locale

/**
 * Co-working room (roadmap F4, docs/design/C_UI_NAV.md §2.3).
 *
 * A quiet shared focus timer. The configuration is the stored `FocusConfig` (work / short break /
 * long break / rounds before a long break / daily goal) and every write goes through
 * `Repositories.saveFocusConfig`, `startFocusSession` and `finishFocusSession`. The countdown is
 * derived from the stored session start and [Pomodoro.remainingMs], so a rotation or a process
 * death needs nothing but the row: no timer state is kept in the activity.
 *
 * The header is drawn by [FocusAmbientView] — canvas shapes and the palette tokens only, no bitmap
 * asset — and doubles as the progress indicator for the running block or today's goal.
 */
class CoWorkingActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var content: LinearLayout

    private val tickers = mutableListOf<TickerView>()
    private var screenResumed = false
    private var renderGeneration = 0

    private var config: FocusConfig = FocusConfig()
    private var sessions: List<FocusSession> = emptyList()
    private var workRoundsToday = 0
    private var streakDays = 0

    /** Phase the start button will open; survives a palette refresh through [onSaveInstanceState]. */
    private var pendingPhase = FocusPhase.WORK

    /** The room note typed for the running block, restored after process death. */
    private var noteDraft: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        restoreState(savedInstanceState)

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
            addView(ui.topBar(getString(R.string.cowork_title)) { finish() })
            addView(ui.body(getString(R.string.cowork_intro)))
            addView(ui.space(12))
        }
        content = ui.vertical(0)
        page.addView(content)
        setContentView(ui.scroll(page))
        render()
    }

    override fun onResume() {
        super.onResume()
        ScreenCaptureGuard.install(this)
        if (themeChangePending() || isGone()) return
        screenResumed = true
        tickers.forEach { it.start() }
        if (::content.isInitialized) render()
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PENDING_PHASE, pendingPhase.name)
        outState.putString(KEY_NOTE_DRAFT, noteDraft)
    }

    private fun restoreState(state: Bundle?) {
        if (state == null) return
        state.getString(KEY_PENDING_PHASE)?.let { raw ->
            pendingPhase = runCatching { FocusPhase.valueOf(raw) }.getOrDefault(FocusPhase.WORK)
        }
        noteDraft = state.getString(KEY_NOTE_DRAFT)
    }

    // ------------------------------------------------------------------------ render

    private fun render() {
        val generation = ++renderGeneration
        runIo {
            val loadedConfig = runCatching { repos.focusConfig() }.getOrDefault(FocusConfig())
            val today = TimeFmt.today()
            val todaySessions = runCatching { repos.focusSessions(today) }.getOrDefault(emptyList())
            val summary = runCatching { repos.focusDay(today) }
                .getOrDefault(FocusDay(today, 0, 0L, loadedConfig.goalRoundsPerDay))
            val streak = runCatching { repos.focusStreak(today) }.getOrDefault(0)
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                config = loadedConfig
                sessions = todaySessions
                workRoundsToday = summary.workRounds
                streakDays = streak
                build(summary, streak)
            }
        }
    }

    private fun build(summary: FocusDay, streak: Int) {
        tickers.forEach { it.stop() }
        tickers.clear()
        content.removeAllViews()

        val running = sessions.lastOrNull { it.endedAtMs == null }
        val ambient = FocusAmbientView(this).apply {
            palette = this@CoWorkingActivity.palette
            progress = running?.let { FocusClock.progress(it.startedAtMs, System.currentTimeMillis(), it.plannedMs) }
                ?: FocusClock.goalProgress(summary.workRounds, summary.goalRounds)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(150))
        }
        content.addView(ambientHeader(ambient, summary, streak, running))

        content.addView(Colorful.run { ui.coloredSection(getString(R.string.cowork_section_active), palette.accent2) })
        content.addView(configCard())
        if (running == null) {
            if (sessions.isEmpty()) content.addView(ui.empty(getString(R.string.cowork_empty)))
            content.addView(idleCard())
        } else {
            content.addView(runningCard(running, ambient))
        }

        content.addView(Colorful.run { ui.coloredSection(getString(R.string.cowork_section_today), palette.accent2) })
        content.addView(summaryCard(summary, streak))
        content.addView(sessionsCard())

        content.addView(Colorful.run { ui.coloredSection(getString(R.string.cowork_section_note), palette.accent2) })
        content.addView(noteCard())

        tickers.forEach { if (screenResumed) it.start() else it.stop() }
    }

    private fun ambientHeader(
        ambient: FocusAmbientView,
        summary: FocusDay,
        streak: Int,
        running: FocusSession?,
    ): FrameLayout {
        val header = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ui.dp(8) }
        }
        header.addView(ambient)
        val column = ui.vertical(0).apply {
            setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(16))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        column.addView(ui.label(getString(R.string.cowork_ambient_kicker)))
        column.addView(ui.space(6))
        if (running != null) {
            column.addView(
                ticker(30f, palette.ink, light = true).apply {
                    bind {
                        val now = System.currentTimeMillis()
                        val remaining = Pomodoro.remainingMs(running.startedAtMs, now, running.plannedMs)
                        ambient.progress = FocusClock.progress(running.startedAtMs, now, running.plannedMs)
                        ambient.invalidate()
                        FocusClock.label(remaining)
                    }
                }
            )
            column.addView(
                ui.text(
                    getString(
                        R.string.cowork_round_of,
                        running.roundIndex.coerceAtLeast(1),
                        phaseLabel(running.phase),
                    ),
                    12f,
                    palette.inkSoft,
                )
            )
        } else {
            column.addView(
                ui.text(
                    getString(R.string.cowork_today_rounds, summary.workRounds, summary.goalRounds),
                    20f,
                    palette.ink,
                    medium = true,
                )
            )
            column.addView(ui.space(3))
            column.addView(
                ui.text(getString(R.string.cowork_today_focus, focusMinutes(summary.focusMs)), 12f, palette.inkSoft)
            )
            column.addView(ui.space(3))
            column.addView(ui.text(streakLabel(streak), 12f, palette.inkSoft))
        }
        header.addView(column)
        return header
    }

    private fun configCard(): LinearLayout {
        val card = ui.card(16)
        card.addView(ui.label(getString(R.string.cowork_config_work)))
        card.addView(
            numberRow(listOf(15, 25, 50), (config.workMs / 60_000L).toInt()) { minutes ->
                updateConfig { it.copy(workMs = minutes * 60_000L) }
            }
        )
        card.addView(ui.label(getString(R.string.cowork_config_short)))
        card.addView(
            numberRow(listOf(5, 10, 15), (config.shortBreakMs / 60_000L).toInt()) { minutes ->
                updateConfig { it.copy(shortBreakMs = minutes * 60_000L) }
            }
        )
        card.addView(ui.label(getString(R.string.cowork_config_long)))
        card.addView(
            numberRow(listOf(15, 25, 30), (config.longBreakMs / 60_000L).toInt()) { minutes ->
                updateConfig { it.copy(longBreakMs = minutes * 60_000L) }
            }
        )
        card.addView(ui.label(getString(R.string.cowork_config_rounds)))
        card.addView(
            roundRow(listOf(3, 4, 5), config.roundsBeforeLong) { rounds ->
                updateConfig { it.copy(roundsBeforeLong = rounds) }
            }
        )
        card.addView(ui.label(getString(R.string.cowork_config_goal)))
        card.addView(
            roundRow(listOf(2, 4, 6), config.goalRoundsPerDay) { rounds ->
                updateConfig { it.copy(goalRoundsPerDay = rounds) }
            }
        )
        return card
    }

    private fun numberRow(options: List<Int>, current: Int, onPick: (Int) -> Unit): HorizontalScrollView =
        chipRow(options.map { value -> value to getString(R.string.cowork_minutes, value) }, current, onPick)

    private fun roundRow(options: List<Int>, current: Int, onPick: (Int) -> Unit): HorizontalScrollView =
        chipRow(options.map { value -> value to getString(R.string.cowork_rounds_value, value) }, current, onPick)

    private fun chipRow(options: List<Pair<Int, String>>, current: Int, onPick: (Int) -> Unit): HorizontalScrollView {
        val row = ui.horizontal()
        options.forEach { (value, label) ->
            row.addView(ui.chip(label, value == current) { onPick(value) })
        }
        return chooser(row)
    }

    private fun idleCard(): LinearLayout {
        val card = ui.card(16)
        val phaseRow = ui.horizontal()
        FocusPhase.entries.forEach { phase ->
            phaseRow.addView(
                ui.chip(phaseLabel(phase), phase == pendingPhase) {
                    pendingPhase = phase
                    render()
                }
            )
        }
        card.addView(phaseRow)
        val lastCompleted = sessions.lastOrNull { it.completed && it.endedAtMs != null }
        lastCompleted?.let { completed ->
            val suggestion = Pomodoro.nextPhase(completed, config).first
            card.addView(ui.space(6))
            card.addView(ui.text(getString(R.string.cowork_suggest, phaseLabel(suggestion)), 12f, palette.inkFaint))
        }
        val startLabel = if (pendingPhase == FocusPhase.WORK) {
            getString(R.string.cowork_action_start)
        } else {
            getString(R.string.cowork_action_start_break)
        }
        card.addView(ui.primaryButton(startLabel) { startBlock() })
        return card
    }

    private fun runningCard(running: FocusSession, ambient: FocusAmbientView): LinearLayout {
        val card = ui.card(18)
        card.addView(ui.text(phaseLabel(running.phase), 17f, palette.ink, medium = true))
        card.addView(ui.space(4))
        card.addView(
            ticker(26f, palette.primary, light = true).apply {
                bind {
                    val now = System.currentTimeMillis()
                    val remaining = Pomodoro.remainingMs(running.startedAtMs, now, running.plannedMs)
                    ambient.progress = FocusClock.progress(running.startedAtMs, now, running.plannedMs)
                    ambient.invalidate()
                    FocusClock.label(remaining)
                }
            }
        )
        card.addView(ui.space(4))
        val hint = ui.text(
            if (Pomodoro.isComplete(running.startedAtMs, System.currentTimeMillis(), running.plannedMs)) {
                getString(R.string.cowork_time_up)
            } else {
                getString(R.string.cowork_running)
            },
            12f,
            palette.inkFaint,
        )
        card.addView(hint)
        card.addView(ui.space(12))
        card.addView(ui.label(getString(R.string.cowork_section_note)))
        val noteInput = ui.input(
            getString(R.string.cowork_note_hint),
            singleLine = false,
            maxLength = Pomodoro.NOTE_MAX,
        ).apply { if (!noteDraft.isNullOrBlank()) setText(noteDraft) }
        noteInput.addTextChangedListener(draftWatcher { noteDraft = it })
        card.addView(noteInput)
        card.addView(ui.text(getString(R.string.cowork_note_attached), 12f, palette.inkFaint))
        card.addView(
            ui.submitButton(getString(R.string.cowork_action_end)) { release ->
                endBlock(running, noteInput.text.toString(), release)
            }
        )
        return card
    }

    private fun summaryCard(summary: FocusDay, streak: Int): LinearLayout {
        val card = ui.card(16)
        card.addView(
            ui.text(
                getString(R.string.cowork_today_rounds, summary.workRounds, summary.goalRounds),
                16f,
                palette.ink,
                medium = true,
            )
        )
        card.addView(ui.space(4))
        card.addView(
            ui.text(getString(R.string.cowork_today_focus, focusMinutes(summary.focusMs)), 13f, palette.inkSoft)
        )
        card.addView(ui.space(4))
        card.addView(ui.text(streakLabel(streak), 13f, palette.inkSoft))
        card.addView(ui.space(4))
        if (summary.done) {
            card.addView(ui.text(getString(R.string.cowork_goal_done), 13f, palette.success, medium = true))
        } else if (summary.goalRounds > 0) {
            val left = (summary.goalRounds - summary.workRounds).coerceAtLeast(0)
            card.addView(
                ui.text(
                    resources.getQuantityString(R.plurals.cowork_goal_left, left, left),
                    13f,
                    palette.inkFaint,
                )
            )
        }
        return card
    }

    private fun sessionsCard(): LinearLayout {
        val card = ui.card(16)
        val recorded = sessions.filter { it.endedAtMs != null }
        if (recorded.isEmpty()) {
            card.addView(ui.body(getString(R.string.cowork_sessions_empty)))
            return card
        }
        recorded.forEach { session ->
            card.addView(
                ui.text(
                    getString(
                        R.string.cowork_session_row,
                        phaseLabel(session.phase),
                        getString(R.string.cowork_minutes, focusMinutes(session.actualMs)),
                        getString(
                            if (session.completed) {
                                R.string.cowork_session_done
                            } else {
                                R.string.cowork_session_stopped
                            }
                        ),
                    ),
                    14f,
                    palette.ink,
                )
            )
            card.addView(ui.space(3))
            card.addView(ui.text(TimeFmt.shortTimestamp(session.startedAtMs), 11f, palette.inkFaint))
            if (session.note.isNotBlank()) {
                card.addView(ui.space(3))
                card.addView(ui.text(session.note, 12f, palette.inkSoft))
            }
            card.addView(ui.space(7))
        }
        return card
    }

    private fun noteCard(): LinearLayout {
        val card = ui.card(16)
        val latest = sessions.lastOrNull { it.note.isNotBlank() }
        card.addView(ui.label(getString(R.string.cowork_note_latest)))
        card.addView(ui.space(4))
        if (latest == null) {
            card.addView(ui.body(getString(R.string.cowork_note_empty)))
        } else {
            card.addView(ui.body(latest.note))
        }
        return card
    }

    // ------------------------------------------------------------------------ writes

    private fun updateConfig(transform: (FocusConfig) -> FocusConfig) {
        val base = config
        runIo {
            val result = runCatching { repos.saveFocusConfig(transform(base)) }
                .getOrElse { Outcome.Err("io", getString(R.string.play_error_save)) }
            runOnUi {
                if (isGone() || themeChangePending()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> {
                        config = result.value
                        render()
                    }
                    is Outcome.Err -> ui.toast(result.message)
                }
            }
        }
    }

    private fun startBlock() {
        val phase = pendingPhase
        val round = if (phase == FocusPhase.WORK) workRoundsToday + 1 else workRoundsToday
        runIo {
            val result = runCatching { repos.startFocusSession(phase, round) }
                .getOrElse { Outcome.Err("io", getString(R.string.play_error_save)) }
            runOnUi {
                if (isGone() || themeChangePending()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> {
                        ui.toast(getString(R.string.cowork_started))
                        render()
                    }
                    is Outcome.Err -> ui.toast(result.message)
                }
            }
        }
    }

    private fun endBlock(running: FocusSession, note: String, release: () -> Unit) {
        runIo {
            val result = runCatching { repos.finishFocusSession(running.id, note = note) }
                .getOrElse { Outcome.Err("io", getString(R.string.play_error_save)) }
            runOnUi {
                release()
                if (isGone() || themeChangePending()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> {
                        pendingPhase = Pomodoro.nextPhase(result.value, config).first
                        noteDraft = null
                        ui.toast(getString(R.string.cowork_ended))
                        render()
                    }
                    is Outcome.Err -> ui.toast(result.message)
                }
            }
        }
    }

    // ------------------------------------------------------------------------ helpers

    private fun ticker(sizeSp: Float, color: Int, light: Boolean = false, medium: Boolean = false): TickerView =
        TickerView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color)
            typeface = Typeface.create(
                when {
                    light -> "sans-serif-light"
                    medium -> "sans-serif-medium"
                    else -> "sans-serif"
                },
                Typeface.NORMAL,
            )
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            tickers.add(this)
        }

    private fun chooser(row: LinearLayout): HorizontalScrollView = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        row.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        addView(row)
    }

    private fun phaseLabel(phase: FocusPhase): String = getString(
        when (phase) {
            FocusPhase.WORK -> R.string.cowork_phase_work
            FocusPhase.SHORT_BREAK -> R.string.cowork_phase_short_break
            FocusPhase.LONG_BREAK -> R.string.cowork_phase_long_break
        }
    )

    private fun focusMinutes(durationMs: Long): Int = (durationMs.coerceAtLeast(0L) / 60_000L).toInt()

    private fun streakLabel(days: Int): String =
        if (days <= 0) {
            getString(R.string.cowork_streak_none)
        } else {
            resources.getQuantityString(R.plurals.cowork_streak, days, days)
        }

    private fun draftWatcher(onChanged: (String) -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = onChanged(s?.toString().orEmpty())
    }

    private companion object {
        const val KEY_PENDING_PHASE = "cowork_pending_phase"
        const val KEY_NOTE_DRAFT = "cowork_note_draft"
    }
}

/**
 * Pure clock formatting for the co-working screen: the `m:ss` countdown label and the 0..1 progress
 * fraction. Both are pinned by the JVM contract test; the elapsed/remaining maths stays in
 * [Pomodoro] so the screen never owns a second timer.
 */
object FocusClock {

    fun label(remainingMs: Long): String {
        val totalSeconds = remainingMs.coerceAtLeast(0L) / 1_000L
        return String.format(Locale.ROOT, "%d:%02d", totalSeconds / 60L, totalSeconds % 60L)
    }

    /** 0 before the start, 1 at or past the planned duration; never outside 0..1. */
    fun progress(startedAtMs: Long, nowMs: Long, plannedMs: Long): Float {
        if (plannedMs <= 0L) return 1f
        return (Pomodoro.elapsedMs(startedAtMs, nowMs).toFloat() / plannedMs.toFloat()).coerceIn(0f, 1f)
    }

    /** Today's goal as 0..1; a zero goal renders an empty ring instead of a division by zero. */
    fun goalProgress(workRounds: Int, goalRounds: Int): Float {
        if (goalRounds <= 0) return 0f
        return (workRounds.coerceAtLeast(0).toFloat() / goalRounds.toFloat()).coerceIn(0f, 1f)
    }
}

/**
 * The quiet ambient header: two soft palette washes, a dot row and a progress ring, all drawn with
 * canvas shapes. No bitmap, no theme attribute and no animation — the ring is repainted by the same
 * 1 Hz ticker that renders the countdown.
 */
private class FocusAmbientView(context: Context) : View(context) {

    var palette: Palette = Palettes.light
    var progress: Float = 0f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = View.MeasureSpec.getSize(widthMeasureSpec)
        val measured = width.takeIf { it > 0 } ?: context.dp(320)
        setMeasuredDimension(measured, context.dp(150))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val radius = context.dp(24).toFloat()
        paint.style = Paint.Style.FILL
        paint.color = palette.cardTint
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, radius, radius, paint)

        paint.color = wash(palette.sky, 0x2A)
        canvas.drawCircle(w * 0.86f, h * 1.02f, h * 0.78f, paint)
        paint.color = wash(palette.accent2, 0x1E)
        canvas.drawCircle(w * 0.64f, h * 0.12f, h * 0.55f, paint)

        paint.color = wash(palette.accent4, 0x55)
        val dot = context.dpf(2.6f)
        var x = w * 0.08f
        while (x < w * 0.5f) {
            canvas.drawCircle(x, h * 0.86f, dot, paint)
            x += context.dpf(18f)
        }

        val stroke = context.dpf(7f)
        val ringRadius = minOf(h * 0.26f, w * 0.16f)
        val cx = w - ringRadius - context.dpf(20f)
        val cy = h * 0.52f
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = stroke
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = wash(palette.sky, 0x3A)
        canvas.drawCircle(cx, cy, ringRadius, paint)
        paint.color = palette.primary
        rect.set(cx - ringRadius, cy - ringRadius, cx + ringRadius, cy + ringRadius)
        canvas.drawArc(rect, -90f, 360f * progress.coerceIn(0f, 1f), false, paint)
    }

    private fun wash(token: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(token), Color.green(token), Color.blue(token))
}
