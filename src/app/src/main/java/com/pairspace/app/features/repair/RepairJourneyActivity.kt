// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.repair

import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.LinearLayout
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.Journey
import com.pairspace.app.domain.JourneyAnswer
import com.pairspace.app.domain.JourneyState
import com.pairspace.app.domain.JourneyTemplate
import com.pairspace.app.domain.Journeys
import com.pairspace.app.domain.StepAudience
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.features.timers.TickerView
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui
import java.util.Locale

/**
 * Conflict-repair journeys and the jar of compliments (roadmap F6, docs/design/C_UI_NAV.md §2.4).
 *
 * The screens are the highest-sensitivity surface in the app, so the rules are deliberately narrow:
 * copy never quotes the disagreement, the capture callback hides the preview, and every answer goes
 * through `Repositories.answerJourneyStep` (the repository owns the pure `Journeys` engine call).
 *
 * The cool-down is not UI policy: `Journeys.advance` puts the journey into `JourneyState.COOLING`
 * and sets `coolDownUntilMs`, and [Journeys.coolDownRemainingMs] drives the visible countdown. While
 * that value is above zero no advance action is offered at all, and the write path would refuse one
 * anyway.
 *
 * Phase-one honesty: a step that needs both answers (`StepAudience.EACH`) cannot receive the real
 * partner answer until pairing lands (v7). The screen records a clearly-labelled local stand-in
 * through `Repositories.answerJourneyPartnerStep` so the step still completes instead of becoming a
 * dead end, while the local answer, the cool-down and the step gate all still apply.
 */
class RepairJourneyActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var content: LinearLayout

    private val tickers = mutableListOf<TickerView>()
    private var screenResumed = false
    private var renderGeneration = 0

    /** Draft of the open step answer, restored after process death. */
    private var draftAnswer: String? = null

    /** Draft of the jar line, restored after process death. */
    private var draftAffirmation: String? = null

    /** The last drawn compliment; hidden permanently after a screenshot on this instance. */
    private var drawn: String? = null
    private var previewHidden = false

    /** Set when the last action finished a journey, so the done card shows once. */
    private var justCompleted = false

    /** One automatic refresh when a live cool-down runs out; guarded per cool-down instant. */
    private var refreshedCoolDownFor: Long? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        restoreState(savedInstanceState)

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
            addView(ui.topBar(getString(R.string.repair_title)) { finish() })
            addView(ui.body(getString(R.string.repair_intro)))
            addView(ui.space(8))
            addView(
                Colorful.run { ui.tintedCard(palette.accent2, 12) }.apply {
                    addView(ui.text(getString(R.string.repair_private_note), 12f, palette.inkSoft))
                }
            )
            addView(ui.space(6))
        }
        content = ui.vertical(0)
        page.addView(content)
        setContentView(ui.scroll(page))
        render()
    }

    override fun onResume() {
        super.onResume()
        // A screenshot of this screen hides the preview until the next deliberate draw.
        ScreenCaptureGuard.install(this) { hideJourneyPreview() }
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
        outState.putString(KEY_DRAFT_ANSWER, draftAnswer)
        outState.putString(KEY_DRAFT_AFFIRMATION, draftAffirmation)
        outState.putString(KEY_DRAWN, drawn)
        outState.putBoolean(KEY_PREVIEW_HIDDEN, previewHidden)
        outState.putBoolean(KEY_JUST_COMPLETED, justCompleted)
    }

    private fun restoreState(state: Bundle?) {
        if (state == null) return
        draftAnswer = state.getString(KEY_DRAFT_ANSWER)
        draftAffirmation = state.getString(KEY_DRAFT_AFFIRMATION)
        drawn = state.getString(KEY_DRAWN)
        previewHidden = state.getBoolean(KEY_PREVIEW_HIDDEN, false)
        justCompleted = state.getBoolean(KEY_JUST_COMPLETED, false)
    }

    // ------------------------------------------------------------------------ render

    private fun render() {
        val generation = ++renderGeneration
        runIo {
            val active = runCatching { repos.activeJourney() }.getOrNull()
            val available = runCatching { repos.journeyTemplates() }.getOrDefault(emptyList())
            val saved = active?.let { current ->
                runCatching { repos.journeyAnswers(current.id) }.getOrDefault(emptyList())
            } ?: emptyList()
            // A non-empty jar is the only question this screen needs before a deliberate draw.
            val jarHasNotes = runCatching { repos.drawAffirmation(0L) }.getOrNull() != null
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                build(active, available, saved, jarHasNotes)
            }
        }
    }

    private fun build(
        active: Journey?,
        available: List<JourneyTemplate>,
        saved: List<JourneyAnswer>,
        jarHasNotes: Boolean,
    ) {
        tickers.forEach { it.stop() }
        tickers.clear()
        content.removeAllViews()

        if (active == null) {
            if (justCompleted) content.addView(completedCard())
            content.addView(ui.empty(getString(R.string.repair_empty)))
            buildTemplatePicker(available)
        } else {
            buildActiveJourney(active, saved)
        }
        content.addView(Colorful.run {
            ui.coloredSection(getString(R.string.repair_section_jar), palette.accent4)
        })
        content.addView(jarCard(jarHasNotes))

        tickers.forEach { if (screenResumed) it.start() else it.stop() }
    }

    private fun buildActiveJourney(active: Journey, saved: List<JourneyAnswer>) {
        val template = Journeys.template(active.templateId)
        content.addView(Colorful.run {
            ui.coloredSection(getString(R.string.repair_section_active), palette.accent2)
        })
        content.addView(journeyCard(active, template))
        content.addView(Colorful.run {
            ui.coloredSection(getString(R.string.repair_section_steps), palette.accent2)
        })
        content.addView(stepsCard(active, template, saved))
        content.addView(currentStepCard(active, template, saved))
    }

    private fun journeyCard(active: Journey, template: JourneyTemplate?): LinearLayout {
        val card = ui.card(18)
        val top = ui.horizontal()
        val progress = Journeys.progressPercent(active)
        top.addView(
            Colorful.run { ui.ring(progress / 100f, palette.accent2, sizeDp = 72, strokeDp = 7) },
            LinearLayout.LayoutParams(ui.dp(72), ui.dp(72)),
        )
        top.addView(ui.hgap(14))
        top.addView(
            ui.vertical(0).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(ui.text(template?.title ?: active.templateId, 19f, palette.ink, medium = true))
                addView(ui.space(3))
                if (template != null) addView(ui.body(template.summary))
                addView(ui.space(4))
                addView(ui.text(getString(R.string.repair_progress, progress), 12f, palette.inkFaint))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        card.addView(top)
        card.addView(ui.space(8))
        card.addView(
            ui.ghostButton(getString(R.string.repair_action_abandon)) {
                ui.confirm(
                    getString(R.string.repair_abandon_title),
                    getString(R.string.repair_abandon_body),
                    getString(R.string.repair_abandon_positive),
                ) { abandon() }
            }
        )
        return card
    }

    private fun stepsCard(
        active: Journey,
        template: JourneyTemplate?,
        saved: List<JourneyAnswer>,
    ): LinearLayout {
        val card = ui.card(16)
        val steps = template?.steps.orEmpty()
        if (steps.isEmpty()) {
            card.addView(ui.body(getString(R.string.play_error_load)))
            return card
        }
        steps.forEach { step ->
            val answer = saved.firstOrNull { it.stepIndex == step.index }
            val answered = !answer?.answerSelf.isNullOrBlank()
            val current = step.index == active.stepIndex
            val marker = if (answered) "\u2713" else if (current) "\u2022" else "\u25CB"
            val color = when {
                answered -> palette.success
                current -> palette.primary
                else -> palette.inkFaint
            }
            val row = ui.horizontal()
            row.addView(ui.text(marker, 16f, color, medium = true))
            row.addView(ui.hgap(10))
            row.addView(
                ui.text(
                    getString(R.string.repair_step_row, step.index + 1, step.title, audienceLabel(step.audience)),
                    14f,
                    if (current) palette.ink else palette.inkSoft,
                    medium = current,
                ),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            val status = when {
                answered -> getString(R.string.repair_step_answered)
                current -> getString(R.string.repair_step_open)
                else -> ""
            }
            if (status.isNotEmpty()) row.addView(ui.text(status, 11f, color))
            card.addView(row)
            card.addView(ui.space(7))
        }
        return card
    }

    private fun currentStepCard(
        active: Journey,
        template: JourneyTemplate?,
        saved: List<JourneyAnswer>,
    ): LinearLayout {
        val card = ui.card(18)
        val step = template?.steps?.getOrNull(active.stepIndex)
        val answer = saved.firstOrNull { it.stepIndex == active.stepIndex }
        if (step == null) {
            card.addView(ui.body(getString(R.string.repair_ready)))
            return card
        }
        card.addView(ui.label(getString(R.string.repair_step_current)))
        card.addView(ui.text(step.title, 18f, palette.ink, medium = true))
        card.addView(ui.space(4))
        card.addView(ui.body(step.prompt))
        card.addView(ui.space(6))
        card.addView(ui.text(audienceLabel(step.audience), 12f, palette.inkFaint))

        val partnerAnswered = !answer?.answerPartner.isNullOrBlank()
        val eachNeedsPartner = step.audience == StepAudience.EACH && !partnerAnswered
        if (eachNeedsPartner) {
            card.addView(ui.space(6))
            card.addView(ui.text(getString(R.string.repair_audience_note), 12f, palette.inkSoft))
            // LAN sync is v7; until then the other answer is recorded locally so an EACH step can
            // still complete. The engine and repository keep the cool-down and step gates.
            card.addView(
                ui.secondaryButton(getString(R.string.repair_action_partner_answer)) {
                    recordPartnerAnswer(active, step.index)
                }
            )
        }

        card.addView(ui.space(10))
        card.addView(ui.label(getString(R.string.repair_answer_hint)))
        val input = ui.input(
            getString(R.string.repair_answer_hint),
            singleLine = false,
            maxLength = Journeys.ANSWER_MAX,
        ).apply {
            setText(draftAnswer ?: answer?.answerSelf.orEmpty())
        }
        input.addTextChangedListener(draftWatcher { draftAnswer = it })
        card.addView(input)
        card.addView(
            ui.submitButton(getString(R.string.repair_action_save_answer)) { release ->
                saveAnswer(active, step.index, input.text.toString(), release)
            }
        )

        val now = System.currentTimeMillis()
        val remaining = Journeys.coolDownRemainingMs(active, now)
        card.addView(ui.space(8))
        if (remaining > 0L) {
            card.addView(ui.text(getString(R.string.repair_cooling_title), 15f, palette.sky, medium = true))
            card.addView(ui.space(2))
            card.addView(
                ticker(22f, palette.ink, light = true).apply {
                    bind {
                        val left = Journeys.coolDownRemainingMs(active, System.currentTimeMillis())
                        if (left <= 0L) refreshAfterCoolDown(active)
                        getString(R.string.repair_cooling_left, RepairTimer.label(left))
                    }
                }
            )
            card.addView(ui.text(getString(R.string.repair_cooling_body), 12f, palette.inkFaint))
        } else {
            if (active.coolDownUntilMs != null) {
                card.addView(ui.text(getString(R.string.repair_ready), 13f, palette.success, medium = true))
                card.addView(ui.space(4))
            }
            val answered = !answer?.answerSelf.isNullOrBlank()
            if (!answered) {
                card.addView(ui.text(getString(R.string.repair_answer_first), 12f, palette.inkFaint))
            } else if (eachNeedsPartner) {
                card.addView(ui.text(getString(R.string.repair_audience_note), 12f, palette.inkFaint))
            } else {
                // The engine starts a fresh cool-down whenever a step is advanced, so the action
                // reads "Continue" only after a previous cool-down has already run out.
                val label = if (active.coolDownUntilMs == null) {
                    R.string.repair_action_pause
                } else {
                    R.string.repair_action_continue
                }
                card.addView(ui.secondaryButton(getString(label)) { advance(active) })
            }
        }
        return card
    }

    private fun completedCard(): LinearLayout {
        val card = Colorful.run { ui.tintedCard(palette.success, 18) }
        card.addView(ui.text(getString(R.string.repair_completed_title), 19f, palette.success, medium = true))
        card.addView(ui.space(4))
        card.addView(ui.body(getString(R.string.repair_completed_body)))
        return card
    }

    private fun buildTemplatePicker(available: List<JourneyTemplate>) {
        content.addView(Colorful.run {
            ui.coloredSection(getString(R.string.repair_section_templates), palette.accent2)
        })
        content.addView(
            ui.card(16).apply { addView(ui.body(getString(R.string.repair_pairing_note))) }
        )
        RepairGroups.Group.entries.forEach { group ->
            val inGroup = available.filter { RepairGroups.groupOf(it.id) == group }
            if (inGroup.isEmpty()) return@forEach
            content.addView(Colorful.run { ui.coloredSection(groupLabel(group), palette.accent2) })
            inGroup.forEach { template ->
                content.addView(
                    ui.card(8).apply {
                        addView(ui.row(template.title, template.summary) { startJourney(template.id) })
                        addView(
                            ui.text(
                                getString(
                                    R.string.repair_template_meta,
                                    template.steps.size,
                                    template.estimatedMinutes,
                                ),
                                11f,
                                palette.inkFaint,
                            ),
                            LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ).apply { leftMargin = ui.dp(18); bottomMargin = ui.dp(8) },
                        )
                    }
                )
            }
        }
    }

    private fun jarCard(jarHasNotes: Boolean): LinearLayout {
        val card = ui.card(16)
        if (!jarHasNotes) {
            card.addView(ui.text(getString(R.string.repair_jar_empty), 13f, palette.inkFaint))
            card.addView(ui.space(6))
        }
        card.addView(ui.label(getString(R.string.repair_jar_hint)))
        val input = ui.input(
            getString(R.string.repair_jar_hint),
            singleLine = false,
            maxLength = Journeys.ANSWER_MAX,
        ).apply { if (!draftAffirmation.isNullOrBlank()) setText(draftAffirmation) }
        input.addTextChangedListener(draftWatcher { draftAffirmation = it })
        card.addView(input)
        card.addView(
            ui.submitButton(getString(R.string.repair_jar_action_add)) { release ->
                addAffirmation(input.text.toString(), release)
            }
        )
        card.addView(ui.secondaryButton(getString(R.string.repair_jar_action_draw)) { drawAffirmation() })
        val drawnText = drawn
        if (previewHidden) {
            card.addView(ui.space(6))
            card.addView(ui.text(getString(R.string.repair_jar_hidden), 12f, palette.inkSoft))
        } else if (!drawnText.isNullOrBlank()) {
            card.addView(ui.space(8))
            card.addView(
                ui.card(14).apply {
                    addView(ui.label(getString(R.string.repair_jar_drawn)))
                    addView(ui.space(4))
                    addView(ui.body(drawnText))
                }
            )
        }
        card.addView(ui.space(6))
        card.addView(ui.text(getString(R.string.repair_jar_note), 11f, palette.inkFaint))
        return card
    }

    // ------------------------------------------------------------------------ writes

    private fun saveAnswer(active: Journey, stepIndex: Int, text: String, release: () -> Unit) {
        runIo {
            val result = runCatching { repos.answerJourneyStep(stepIndex, text) }
                .getOrElse { Outcome.Err("io", getString(R.string.play_error_save)) }
            runOnUi {
                release()
                if (isGone() || themeChangePending()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> {
                        draftAnswer = null
                        ui.toast(getString(R.string.repair_answer_saved))
                        render()
                    }
                    is Outcome.Err -> ui.toast(result.message)
                }
            }
        }
    }

    /**
     * Records the local stand-in for the other phone's answer on an EACH step. LAN sync (v7) will
     * replace this with the real answer; until then the alternative is the dead end the integration
     * audit found (answer everything, never advance). The answer itself is stored encrypted by the
     * DAO, and no copy claims it is the partner's own words.
     */
    private fun recordPartnerAnswer(active: Journey, stepIndex: Int) {
        runIo {
            val result = runCatching { repos.answerJourneyPartnerStep(stepIndex) }
                .getOrElse { Outcome.Err("io", getString(R.string.play_error_save)) }
            runOnUi {
                if (isGone() || themeChangePending()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> {
                        ui.toast(getString(R.string.repair_partner_saved))
                        render()
                    }
                    is Outcome.Err -> ui.toast(result.message)
                }
            }
        }
    }

    private fun advance(active: Journey) {        runIo {
            val result = runCatching { repos.advanceJourney() }
                .getOrElse { Outcome.Err("io", getString(R.string.play_error_save)) }
            runOnUi {
                if (isGone() || themeChangePending()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> {
                        draftAnswer = null
                        refreshedCoolDownFor = null
                        if (result.value.state == JourneyState.DONE) {
                            justCompleted = true
                            ui.toast(getString(R.string.repair_done_toast))
                        } else {
                            ui.toast(getString(R.string.repair_advanced))
                        }
                        render()
                    }
                    is Outcome.Err -> ui.toast(result.message)
                }
            }
        }
    }

    private fun abandon() {
        runIo {
            val result = runCatching { repos.abandonJourney() }
                .getOrElse { Outcome.Err("io", getString(R.string.play_error_save)) }
            runOnUi {
                if (isGone() || themeChangePending()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> {
                        justCompleted = false
                        draftAnswer = null
                        render()
                    }
                    is Outcome.Err -> ui.toast(result.message)
                }
            }
        }
    }

    private fun startJourney(templateId: String) {
        runIo {
            val result = runCatching { repos.startJourney(templateId) }
                .getOrElse { Outcome.Err("io", getString(R.string.play_error_save)) }
            runOnUi {
                if (isGone() || themeChangePending()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> {
                        justCompleted = false
                        draftAnswer = null
                        ui.toast(getString(R.string.repair_started))
                        render()
                    }
                    is Outcome.Err -> ui.toast(result.message)
                }
            }
        }
    }

    private fun addAffirmation(text: String, release: () -> Unit) {
        runIo {
            val result = runCatching { repos.addAffirmation(text) }
                .getOrElse { Outcome.Err("io", getString(R.string.play_error_save)) }
            runOnUi {
                release()
                if (isGone() || themeChangePending()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> {
                        draftAffirmation = null
                        ui.toast(getString(R.string.repair_jar_added))
                        render()
                    }
                    is Outcome.Err -> ui.toast(result.message)
                }
            }
        }
    }

    private fun drawAffirmation() {
        runIo {
            val result = runCatching { repos.drawAffirmation() }
            runOnUi {
                if (isGone() || themeChangePending()) return@runOnUi
                val text = result.getOrNull()
                if (text.isNullOrBlank()) {
                    ui.toast(getString(R.string.repair_jar_empty))
                } else {
                    drawn = text
                    previewHidden = false
                    render()
                }
            }
        }
    }

    /**
     * Called once per live cool-down when the ticker reaches zero. It only drops the countdown
     * card; the engine still owns the refusal, so no step can advance before its time.
     */
    private fun refreshAfterCoolDown(active: Journey) {
        val until = active.coolDownUntilMs ?: return
        if (refreshedCoolDownFor == until) return
        refreshedCoolDownFor = until
        if (isGone() || themeChangePending()) return
        content.post { if (!isGone() && !themeChangePending()) render() }
    }

    private fun hideJourneyPreview() {
        previewHidden = true
        drawn = null
        if (::content.isInitialized && !isGone() && !themeChangePending()) render()
    }

    // ------------------------------------------------------------------------ helpers

    private fun ticker(sizeSp: Float, color: Int, light: Boolean = false): TickerView =
        TickerView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color)
            typeface = Typeface.create(
                if (light) "sans-serif-light" else "sans-serif",
                Typeface.NORMAL,
            )
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            tickers.add(this)
        }

    private fun audienceLabel(audience: StepAudience): String = getString(
        when (audience) {
            StepAudience.TOGETHER -> R.string.repair_audience_together
            StepAudience.EACH -> R.string.repair_audience_each
        }
    )

    private fun groupLabel(group: RepairGroups.Group): String = getString(
        when (group) {
            RepairGroups.Group.COMMUNICATION -> R.string.repair_group_communication
            RepairGroups.Group.TRUST -> R.string.repair_group_trust
            RepairGroups.Group.EMOTIONAL -> R.string.repair_group_emotional
        }
    )

    private fun draftWatcher(onChanged: (String) -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = onChanged(s?.toString().orEmpty())
    }

    private companion object {
        const val KEY_DRAFT_ANSWER = "repair_draft_answer"
        const val KEY_DRAFT_AFFIRMATION = "repair_draft_affirmation"
        const val KEY_DRAWN = "repair_drawn"
        const val KEY_PREVIEW_HIDDEN = "repair_preview_hidden"
        const val KEY_JUST_COMPLETED = "repair_just_completed"
    }
}

/**
 * Presentation grouping for the template picker (communication / trust / emotional repair).
 *
 * The engine's template ids are append-only storage keys and this mapping is deliberately a total
 * function: an id added later without a group falls back to emotional repair instead of vanishing
 * from the picker. Pinned by the JVM contract test against `Journeys.templates`.
 */
object RepairGroups {

    enum class Group { COMMUNICATION, TRUST, EMOTIONAL }

    fun groupOf(templateId: String): Group = when (templateId) {
        "repair-listen", "repair-reset" -> Group.COMMUNICATION
        "repair-distance" -> Group.TRUST
        else -> Group.EMOTIONAL
    }
}

/** `m:ss` label for the cool-down countdown; rounded up so a fresh 20:00 cooldown reads 20:00. */
object RepairTimer {

    fun label(remainingMs: Long): String {
        val totalSeconds = (remainingMs.coerceAtLeast(0L) + 999L) / 1_000L
        return String.format(Locale.ROOT, "%d:%02d", totalSeconds / 60L, totalSeconds % 60L)
    }
}
