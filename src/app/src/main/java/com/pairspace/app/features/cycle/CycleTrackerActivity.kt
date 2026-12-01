// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.cycle

import android.app.DatePickerDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.domain.CycleDayEntry
import com.pairspace.app.domain.CycleMath
import com.pairspace.app.domain.CycleMeta
import com.pairspace.app.domain.CycleSymptoms
import com.pairspace.app.domain.FlowIntensity
import com.pairspace.app.features.notify.CycleReminders
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui
import java.time.LocalDate
import java.time.ZoneId

/**
 * Cycle tracker (feature item 9). Private screen: logs flow intensity, symptoms and
 * notes, shows the current phase and the predicted next period, and edits the cycle length.
 *
 * All database work runs on [com.pairspace.app.App]'s io executor; the UI thread only
 * builds/refreshes views. Sweep-to-refresh: [refresh] re-reads the stored values, so a second
 * device change (or the partner-facing care view) is never stale.
 */
class CycleTrackerActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var page: LinearLayout
    private lateinit var phaseCard: LinearLayout
    private lateinit var dateLabel: TextView
    private lateinit var flowRow: LinearLayout
    private lateinit var symptomRow: LinearLayout
    private lateinit var notesInput: EditText
    private lateinit var lengthInput: EditText
    private lateinit var lastStartLabel: TextView
    private lateinit var sharingChip: TextView

    /** D2: period-length stepper (− / value / +) and the "Period ended" block. */
    private lateinit var periodLengthLabel: TextView
    private lateinit var periodMinus: TextView
    private lateinit var periodPlus: TextView
    private lateinit var periodEndContainer: LinearLayout

    private var meta = CycleMeta()
    private var selectedDate: LocalDate = LocalDate.now()
    private var flow: FlowIntensity = FlowIntensity.NONE
    private val symptoms = linkedSetOf<String>()
    private var settingsLoaded = false
    private var saving = false

    /**
     * I-M10: the unsaved log (date/flow/symptoms/notes) survives a configuration change. It is
     * re-applied once, after the first stored-entry load, so `applyEntry()` cannot clobber it.
     */
    private var restoredDraft: RestoredDraft? = null

    private data class RestoredDraft(
        val date: LocalDate,
        val flow: FlowIntensity,
        val symptoms: Set<String>,
        val notes: String,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        // D2: the capture guard moved to onResume — installing before the app-lock window flags
        // are settled registered a callback on an already-uncapturable window (dead registration).
        buildPage()
        restoreDraft(savedInstanceState)
        refresh()
    }

    /** I-M10: restores the draft fields saved by [onSaveInstanceState]; no-op on a fresh open. */
    private fun restoreDraft(state: Bundle?) {
        if (state == null) return
        val date = TimeFmt.parseDateOrNull(state.getString(KEY_DATE)) ?: selectedDate
        val restoredFlow = runCatching { FlowIntensity.valueOf(state.getString(KEY_FLOW) ?: "") }
            .getOrDefault(FlowIntensity.NONE)
        val restoredSymptoms = state.getStringArrayList(KEY_SYMPTOMS).orEmpty().toSet()
        val notes = state.getString(KEY_NOTES).orEmpty()
        selectedDate = date
        restoredDraft = RestoredDraft(date, restoredFlow, restoredSymptoms, notes)
        flow = restoredFlow
        symptoms.clear()
        symptoms.addAll(restoredSymptoms)
        if (notes.isNotEmpty()) notesInput.setText(notes)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_DATE, selectedDate.toString())
        outState.putString(KEY_FLOW, flow.name)
        outState.putStringArrayList(KEY_SYMPTOMS, ArrayList(symptoms))
        outState.putString(KEY_NOTES, notesInput.text?.toString().orEmpty())
    }

    override fun onResume() {
        super.onResume()
        // D2: window flags are settled (BaseActivity applies the app-lock FLAG_SECURE in its own
        // onResume), so the guard is live with the lock off and skipped when the window is
        // already secure. install() is idempotent.
        ScreenCaptureGuard.install(this)
        // Returning from the care view may have changed the sharing toggle; re-read quietly.
        if (settingsLoaded && !themeChangePending() && !isFinishing) refresh()
    }

    // ------------------------------------------------------------------- layout

    private fun buildPage() {
        page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
        }
        page.addView(ui.topBar("Cycle") { finish() })
        page.addView(ui.space(6))

        phaseCard = ui.card(18)
        page.addView(phaseCard)

        page.addView(ui.sectionLabel("Log this day"))
        val logCard = ui.card(16)
        dateLabel = ui.text("", 15f, palette.ink, medium = true)
        logCard.addView(dateLabel)
        logCard.addView(ui.space(6))
        logCard.addView(ui.row("Change day", "Tap to pick another date") { pickDate() })
        logCard.addView(ui.divider())
        logCard.addView(ui.label("Flow"))
        logCard.addView(ui.space(6))
        flowRow = ui.horizontal(gravity = Gravity.CENTER_VERTICAL)
        logCard.addView(flowRow)
        logCard.addView(ui.space(10))
        logCard.addView(ui.label("Symptoms"))
        logCard.addView(ui.space(6))
        symptomRow = ui.horizontal(gravity = Gravity.CENTER_VERTICAL)
        logCard.addView(symptomRow)
        logCard.addView(ui.space(10))
        notesInput = ui.input("Notes (optional)", InputType.TYPE_CLASS_TEXT, singleLine = false)
        logCard.addView(notesInput)
        logCard.addView(
            ui.primaryButton("Save day") {
                saveDay()
            }
        )
        page.addView(logCard)

        page.addView(ui.sectionLabel("Cycle settings"))
        val settingsCard = ui.card(16)
        lastStartLabel = ui.text("", 14f, palette.inkSoft)
        settingsCard.addView(lastStartLabel)
        settingsCard.addView(ui.space(10))
        settingsCard.addView(ui.label("Cycle length (20–45 days)"))
        lengthInput = ui.numericInput("28", null, maxLength = 2)
        settingsCard.addView(lengthInput)
        settingsCard.addView(
            ui.secondaryButton("Save cycle length") {
                saveCycleLength()
            }
        )
        settingsCard.addView(ui.divider())
        // D2: period length used to be a fixed 5-day constant no user could reach. This stepper
        // persists 1..15 days and re-renders the phase (which is derived from the menstrual
        // window) immediately.
        settingsCard.addView(ui.label("Period length (1–15 days)"))
        val periodRow = ui.horizontal(gravity = Gravity.CENTER_VERTICAL)
        periodMinus = ui.chip("−", false) { stepPeriodLength(-1) }
        periodRow.addView(periodMinus)
        periodLengthLabel = ui.text("", 16f, palette.ink, medium = true).apply {
            gravity = Gravity.CENTER
        }
        periodRow.addView(
            periodLengthLabel,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        periodPlus = ui.chip("+", false) { stepPeriodLength(1) }
        periodRow.addView(periodPlus)
        settingsCard.addView(periodRow)
        settingsCard.addView(ui.divider())
        // D2: period end is a first-class event now. Shows "Period ended <date>" once recorded;
        // the phase card then follows the real period instead of the calendar estimate.
        periodEndContainer = ui.vertical(0)
        settingsCard.addView(periodEndContainer)
        settingsCard.addView(
            ui.ghostButton("My period started today") {
                markCycleStartToday()
            }
        )
        settingsCard.addView(ui.divider())
        val sharingRow = ui.horizontal(gravity = Gravity.CENTER_VERTICAL)
        sharingRow.addView(
            ui.text("Pause sharing with partner", 15f, palette.ink),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        sharingChip = ui.chip("Off", false) { toggleSharing() }
        sharingRow.addView(sharingChip)
        settingsCard.addView(sharingRow)
        page.addView(settingsCard)

        page.addView(ui.sectionLabel("Partner view"))
        page.addView(
            ui.card(4).apply {
                addView(ui.row("Care view", "Tips for your partner, phase label only") {
                    startActivity(Intent(this@CycleTrackerActivity, CycleCareActivity::class.java))
                })
            }
        )
        page.addView(ui.space(10))
        page.addView(
            ui.text(
                "This data stays in this app on this device. It is never uploaded, and the " +
                    "partner care view only ever shows a phase label.",
                11f,
                palette.inkFaint,
            )
        )
        setContentView(ui.scroll(page))
    }

    // --------------------------------------------------------------------- data

    private fun refresh() {
        runIo {
            val loadedMeta = runCatching { repos.cycleMeta() }.getOrDefault(CycleMeta())
            val entry = runCatching {
                repos.cycleDaysBetween(selectedDate, selectedDate).firstOrNull()
            }.getOrNull()
            runOnUi {
                if (isGone()) return@runOnUi
                meta = loadedMeta
                applyEntry(entry)
                renderPhase()
                renderChips()
                renderPeriodLength()
                renderPeriodEnd()
                dateLabel.text = labelFor(selectedDate)
                lastStartLabel.text = lastStartText(loadedMeta)
                if (!settingsLoaded) {
                    lengthInput.setText(loadedMeta.cycleLength.toString())
                    settingsLoaded = true
                }
                renderSharing()
            }
        }
    }

    private fun applyEntry(entry: CycleDayEntry?) {
        val draft = restoredDraft
        if (draft != null) {
            // I-M10: a rotated/restored screen keeps the values the user was editing.
            restoredDraft = null
            selectedDate = draft.date
            flow = draft.flow
            symptoms.clear()
            symptoms.addAll(draft.symptoms)
            notesInput.setText(draft.notes)
            return
        }
        flow = entry?.flow ?: FlowIntensity.NONE
        symptoms.clear()
        entry?.symptoms?.let { symptoms.addAll(it) }
        // Only overwrite the notes field while it is not being edited.
        if (!notesInput.hasFocus()) notesInput.setText(entry?.notes ?: "")
    }

    private fun renderPhase() {
        phaseCard.removeAllViews()
        val phase = CycleMath.phase(
            meta.lastStart,
            meta.cycleLength,
            meta.periodLength,
            LocalDate.now(),
            meta.periodEnd,
        )
        val day = CycleMath.dayOfCycle(meta.lastStart, LocalDate.now())
        phaseCard.addView(ui.headline(CycleMath.phaseLabel(phase)))
        if (day != null) {
            phaseCard.addView(ui.space(4))
            phaseCard.addView(ui.text("Day $day of ${meta.cycleLength}", 13f, palette.inkSoft))
        }
        val end = meta.periodEnd
        if (end != null) {
            phaseCard.addView(ui.space(4))
            phaseCard.addView(ui.text("Period ended ${labelFor(end)}", 13f, palette.inkSoft))
        }
        val next = CycleMath.nextPeriod(meta.lastStart, meta.cycleLength, LocalDate.now())
        phaseCard.addView(ui.space(10))
        phaseCard.addView(
            if (next == null) {
                ui.body("Add a start date to see a prediction. Nothing is guessed.")
            } else {
                val days = CycleMath.daysUntilNextPeriod(meta.lastStart, meta.cycleLength, LocalDate.now())
                val whenText = when (days) {
                    null -> "Predicted next period: no estimate"
                    0L -> "Predicted next period: today"
                    1L -> "Predicted next period: tomorrow"
                    else -> "Predicted next period: in $days days (${labelFor(next)})"
                }
                ui.body(whenText)
            }
        )
        phaseCard.addView(ui.space(6))
        phaseCard.addView(
            ui.text("Predictions are estimates, not medical advice.", 11f, palette.inkFaint)
        )
    }

    private fun renderChips() {
        flowRow.removeAllViews()
        FlowIntensity.values().forEach { value ->
            flowRow.addView(ui.chip(flowLabel(value), flow == value) {
                flow = value
                renderChips()
            })
        }
        symptomRow.removeAllViews()
        CycleSymptoms.ALL.forEach { symptom ->
            symptomRow.addView(ui.chip(symptom, symptom in symptoms) {
                if (!symptoms.add(symptom)) symptoms.remove(symptom)
                renderChips()
            })
        }
    }

    private fun renderSharing() {
        sharingChip.text = if (meta.sharingPaused) "Paused" else "Sharing"
    }

    /** D2: the stepper value and its end-of-range affordance. */
    private fun renderPeriodLength() {
        val days = meta.periodLength
        periodLengthLabel.text = if (days == 1) "1 day" else "$days days"
        periodMinus.alpha = if (days > CycleMath.MIN_PERIOD_LENGTH) 1f else DISABLED_ALPHA
        periodPlus.alpha = if (days < CycleMath.MAX_PERIOD_LENGTH) 1f else DISABLED_ALPHA
    }

    /**
     * D2: "Period ended" row. Rebuilt on every save so the subtitle always reflects the stored
     * date; "Clear" restores the period-length estimate.
     */
    private fun renderPeriodEnd() {
        periodEndContainer.removeAllViews()
        val end = meta.periodEnd
        if (end == null) {
            periodEndContainer.addView(
                ui.row("Period ended", "Not recorded yet — tap to set") { pickPeriodEnd() }
            )
        } else {
            periodEndContainer.addView(
                ui.row("Period ended", labelFor(end)) { pickPeriodEnd() }
            )
            periodEndContainer.addView(
                ui.ghostButton("Clear period end") { clearPeriodEnd() }
            )
        }
    }

    private fun pickDate() {
        val current = selectedDate
        DatePickerDialog(
            this,
            { _, year, month, day ->
                selectedDate = LocalDate.of(year, month + 1, day)
                refresh()
            },
            current.year,
            current.monthValue - 1,
            current.dayOfMonth,
        ).show()
    }

    // ------------------------------------------------------------------- writes

    private fun saveDay() {
        if (saving) return
        saving = true
        val date = selectedDate
        val selectedFlow = flow
        val selectedSymptoms = symptoms.toList()
        val notes = notesInput.text?.toString().orEmpty()
        runIo {
            val result = runCatching { repos.logCycleDay(date, selectedFlow, selectedSymptoms, notes) }
            // Gap C1.7: a first logged start / a moved prediction re-arms the reminder.
            if (result.getOrNull() is Outcome.Ok) syncReminders()
            runOnUi {
                saving = false
                if (isGone()) return@runOnUi
                when (val outcome = result.getOrNull()) {
                    is Outcome.Err -> ui.toast(outcome.message)
                    is Outcome.Ok -> {
                        ui.toast("Saved")
                        refresh()
                    }
                    null -> ui.toast("Could not save that day.")
                }
            }
        }
    }

    private fun saveCycleLength() {
        val parsed = lengthInput.text?.toString()?.trim()?.toIntOrNull()
        val validated = parsed?.let { CycleMath.validateCycleLength(it) }
        if (validated == null) {
            ui.toast(
                "Use a cycle length between ${CycleMath.MIN_CYCLE_LENGTH} and " +
                    "${CycleMath.MAX_CYCLE_LENGTH} days."
            )
            return
        }
        val updated = meta.copy(cycleLength = validated)
        runIo {
            val result = runCatching { repos.saveCycleMeta(updated) }
            if (result.getOrNull() is Outcome.Ok) syncReminders()
            runOnUi {
                if (isGone()) return@runOnUi
                when (val outcome = result.getOrNull()) {
                    is Outcome.Err -> ui.toast(outcome.message)
                    is Outcome.Ok -> {
                        meta = outcome.value
                        ui.toast("Cycle length updated")
                        renderPhase()
                    }
                    null -> ui.toast("Could not save the cycle length.")
                }
            }
        }
    }

    /**
     * D2: one tap on the stepper. The value is clamped to the pure domain range and persisted
     * immediately (no "save" button), then the phase card is re-rendered from the new meta.
     */
    private fun stepPeriodLength(delta: Int) {
        if (saving) return
        val next = (meta.periodLength + delta)
            .coerceIn(CycleMath.MIN_PERIOD_LENGTH, CycleMath.MAX_PERIOD_LENGTH)
        if (next == meta.periodLength) return
        savePeriodLength(next)
    }

    private fun savePeriodLength(value: Int) {
        val validated = CycleMath.validatePeriodLength(value) ?: return
        if (saving) return
        saving = true
        runIo {
            val result = runCatching { repos.saveCycleMeta(meta.copy(periodLength = validated)) }
            runOnUi {
                saving = false
                if (isGone()) return@runOnUi
                when (val outcome = result.getOrNull()) {
                    is Outcome.Err -> ui.toast(outcome.message)
                    is Outcome.Ok -> {
                        meta = outcome.value
                        renderPeriodLength()
                        renderPhase()
                    }
                    null -> ui.toast("Could not save the period length.")
                }
            }
        }
    }

    /**
     * D2: date picker for the inclusive period end. Bounded by the last start (a period cannot
     * end before it began) and by today (no future logging); the repository validates the same
     * rule on the write path.
     */
    private fun pickPeriodEnd() {
        val start = meta.lastStart
        if (start == null) {
            ui.toast("Log a period start first.")
            return
        }
        val estimate = start.plusDays((CycleMath.DEFAULT_PERIOD_LENGTH - 1).toLong())
        val initial = meta.periodEnd ?: if (estimate.isAfter(LocalDate.now())) LocalDate.now() else estimate
        val dialog = DatePickerDialog(
            this,
            { _, year, month, day -> savePeriodEnd(LocalDate.of(year, month + 1, day)) },
            initial.year,
            initial.monthValue - 1,
            initial.dayOfMonth,
        )
        runCatching {
            dialog.datePicker.maxDate = System.currentTimeMillis()
            dialog.datePicker.minDate =
                start.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }
        dialog.show()
    }

    private fun savePeriodEnd(date: LocalDate) {
        if (saving) return
        saving = true
        runIo {
            val result = runCatching { repos.logPeriodEnd(date) }
            runOnUi {
                saving = false
                if (isGone()) return@runOnUi
                when (val outcome = result.getOrNull()) {
                    is Outcome.Err -> ui.toast(outcome.message)
                    is Outcome.Ok -> {
                        meta = outcome.value
                        ui.toast("Period end recorded")
                        renderPeriodEnd()
                        renderPhase()
                    }
                    null -> ui.toast("Could not save the period end.")
                }
            }
        }
    }

    private fun clearPeriodEnd() {
        if (saving) return
        saving = true
        runIo {
            val cleared = runCatching { repos.clearPeriodEnd() }.getOrNull()
            runOnUi {
                saving = false
                if (isGone()) return@runOnUi
                if (cleared == null) {
                    ui.toast("Could not clear the period end.")
                    return@runOnUi
                }
                meta = cleared
                ui.toast("Period end cleared")
                renderPeriodEnd()
                renderPhase()
            }
        }
    }

    /**
     * I-M6: "My period started today" used to move `last_start` but persist no day entry, so the
     * immediate refresh reverted the Flow chips to None and the implied MEDIUM flow was lost.
     * It now (a) shows MEDIUM straight away and (b) persists exactly that MEDIUM day entry —
     * `logCycleDay` moves `last_start` forward as part of the same write.
     */
    private fun markCycleStartToday() {
        if (saving) return
        saving = true
        val today = LocalDate.now()
        selectedDate = today
        flow = FlowIntensity.MEDIUM
        renderChips()
        dateLabel.text = labelFor(today)
        val todaySymptoms = symptoms.toList()
        val todayNotes = notesInput.text?.toString().orEmpty()
        runIo {
            val logged = runCatching {
                repos.logCycleDay(today, FlowIntensity.MEDIUM, todaySymptoms, todayNotes)
            }
            // Gap C1.7: this is the write that first makes a prediction possible.
            if (logged.getOrNull() is Outcome.Ok) syncReminders()
            runOnUi {
                saving = false
                if (isGone()) return@runOnUi
                when (val outcome = logged.getOrNull()) {
                    is Outcome.Ok -> {
                        ui.toast("Cycle start recorded")
                        refresh()
                    }
                    is Outcome.Err -> ui.toast(outcome.message)
                    null -> ui.toast("Could not record the cycle start.")
                }
            }
        }
    }

    private fun toggleSharing() {
        val paused = !meta.sharingPaused
        runIo {
            val updated = runCatching { repos.setCycleSharingPaused(paused) }.getOrNull()
            // Paused sharing suppresses the reminder's content; keep the alarm state honest.
            syncReminders()
            runOnUi {
                if (isGone()) return@runOnUi
                updated?.let { meta = it }
                renderSharing()
                ui.toast(CycleMath.sharingPausedNote(meta.sharingPaused))
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Gap C1.7: re-applies the local reminder alarm after a cycle write (the reminder needs a
     * start date and follows the stored prediction). MUST run on the io executor ([runIo]) —
     * it reads the database through `CycleReminders.schedule`.
     */
    private fun syncReminders() {
        runCatching { CycleReminders.sync(this) }
    }

    private fun flowLabel(value: FlowIntensity): String = when (value) {
        FlowIntensity.NONE -> "None"
        FlowIntensity.LIGHT -> "Light"
        FlowIntensity.MEDIUM -> "Medium"
        FlowIntensity.HEAVY -> "Heavy"
    }

    private fun lastStartText(value: CycleMeta): String {
        val start = value.lastStart ?: return "No start date yet"
        val day = CycleMath.dayOfCycle(start, LocalDate.now())
        return if (day == null) "Last period start: ${labelFor(start)}" else "Last period start: ${labelFor(start)} (day $day)"
    }

    private fun labelFor(date: LocalDate): String =
        "${date.dayOfMonth} ${date.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }} ${date.year}"

    private companion object {
        // I-M10: unsaved log state saved across a configuration change / process recreation.
        const val KEY_DATE = "cycle_selected_date"
        const val KEY_FLOW = "cycle_selected_flow"
        const val KEY_SYMPTOMS = "cycle_selected_symptoms"
        const val KEY_NOTES = "cycle_selected_notes"

        /** D2: dimmed (not hidden) stepper end, so the row never reflows at the range limits. */
        const val DISABLED_ALPHA = 0.35f
    }
}



