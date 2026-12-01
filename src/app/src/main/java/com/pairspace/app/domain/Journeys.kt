// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

/**
 * F6 — conflict-repair journeys and the affirmation jar.
 *
 * The four templates are a fixed, append-only list so a stored `template_id` never becomes
 * unreadable after an app update. Every transition is total: an unknown template, a missing
 * answer or a live cool-down returns the input unchanged instead of throwing or skipping a step.
 */
enum class JourneyState { ACTIVE, COOLING, DONE, ABANDONED }

/** `EACH` steps need both answers before the journey advances; `TOGETHER` steps need one. */
enum class StepAudience { TOGETHER, EACH }

data class JourneyStep(
    val index: Int,
    val title: String,
    val prompt: String,
    val audience: StepAudience,
)

data class JourneyTemplate(
    val id: String,
    val title: String,
    val summary: String,
    val steps: List<JourneyStep>,
    val estimatedMinutes: Int,
)

data class Journey(
    val id: String,
    val templateId: String,
    val state: JourneyState = JourneyState.ACTIVE,
    val stepIndex: Int = 0,
    val coolDownUntilMs: Long? = null,
    val startedAtMs: Long = 0L,
    val completedAtMs: Long? = null,
    val initiatorId: String = "",
)

data class JourneyAnswer(
    val journeyId: String,
    val stepIndex: Int,
    val answerSelf: String = "",
    val answerPartner: String = "",
    /** Epoch millis the step was completed, `null` while still open (export field). */
    val completedAtMs: Long? = null,
)

/** One line in the affirmation jar; [text] is user-authored prose (encrypted at rest). */
data class Affirmation(
    val id: String,
    val text: String,
    val authorId: String = "",
    val createdAt: Long = 0L,
)

object Journeys {

    const val COOL_DOWN_MS = 20L * 60_000L
    const val ANSWER_MAX = 600

    private fun step(index: Int, title: String, prompt: String, audience: StepAudience) =
        JourneyStep(index, title, prompt, audience)

    /**
     * Four fixed templates. Ids are stable storage keys; the list is append-only (never reorder
     * or remove an entry, or a stored journey loses its prompt).
     */
    val templates: List<JourneyTemplate> = listOf(
        JourneyTemplate(
            id = "repair-listen",
            title = "Listen first",
            summary = "Slow the moment down and hear each other before solving anything.",
            estimatedMinutes = 20,
            steps = listOf(
                step(0, "Pause", "Put the moment down for a little while. Nothing has to be solved yet.", StepAudience.TOGETHER),
                step(1, "What happened", "Describe what each of you noticed, without blaming.", StepAudience.EACH),
                step(2, "What it felt like", "Name the feeling underneath, in a sentence.", StepAudience.EACH),
                step(3, "One thing to try", "Agree on one small thing that would help next time.", StepAudience.TOGETHER),
            ),
        ),
        JourneyTemplate(
            id = "repair-distance",
            title = "Close the distance",
            summary = "Reconnect after a busy stretch when you both felt far apart.",
            estimatedMinutes = 15,
            steps = listOf(
                step(0, "Check in", "Say where you have been, at a feeling level rather than a list.", StepAudience.EACH),
                step(1, "What I missed", "Share one thing you missed about each other.", StepAudience.EACH),
                step(2, "One small plan", "Pick one thing you will do together this week.", StepAudience.TOGETHER),
            ),
        ),
        JourneyTemplate(
            id = "repair-reset",
            title = "Weekly reset",
            summary = "A short ritual to clear the week and start the next one level.",
            estimatedMinutes = 10,
            steps = listOf(
                step(0, "Leave it", "Name one thing from the week you are leaving behind.", StepAudience.EACH),
                step(1, "Keep it", "Name one thing you want to keep doing.", StepAudience.EACH),
                step(2, "Choose it", "Choose the tone for the next week together.", StepAudience.TOGETHER),
            ),
        ),
        JourneyTemplate(
            id = "repair-gratitude",
            title = "Say the good part",
            summary = "End a hard day by naming what still works between you.",
            estimatedMinutes = 8,
            steps = listOf(
                step(0, "One thank you", "Thank each other for one specific thing.", StepAudience.EACH),
                step(1, "One memory", "Bring back one good moment from this week.", StepAudience.EACH),
                step(2, "One wish", "Say one wish for tomorrow, out loud.", StepAudience.TOGETHER),
            ),
        ),
    )

    fun template(id: String): JourneyTemplate? = templates.firstOrNull { it.id == id }

    fun steps(templateId: String): List<JourneyStep> = template(templateId)?.steps.orEmpty()

    /** `null` for an unknown template id — never a half-initialised journey. */
    fun start(templateId: String, atMs: Long, initiatorId: String): Journey? {
        if (template(templateId) == null) return null
        return Journey(
            id = java.util.UUID.randomUUID().toString(),
            templateId = templateId,
            state = JourneyState.ACTIVE,
            stepIndex = 0,
            startedAtMs = atMs,
            initiatorId = initiatorId,
        )
    }

    /** True once the cool-down (if any) has elapsed; DONE/ABANDONED never advance. */
    fun canAdvance(journey: Journey, nowMs: Long): Boolean {
        if (journey.state == JourneyState.DONE || journey.state == JourneyState.ABANDONED) return false
        val until = journey.coolDownUntilMs ?: return true
        return nowMs >= until
    }

    /**
     * The answer gate for one step. A `TOGETHER` step completes on this device's answer alone; an
     * `EACH` step needs both. Kept pure (and used by `Repositories.advanceJourney`) so the rule the
     * repair screen depends on is testable without an Android database.
     */
    fun isStepAnswered(step: JourneyStep?, answer: JourneyAnswer?): Boolean {
        if (answer == null) return false
        if (answer.answerSelf.isBlank()) return false
        return step?.audience != StepAudience.EACH || answer.answerPartner.isNotBlank()
    }

    fun coolDownRemainingMs(journey: Journey, nowMs: Long): Long =
        ((journey.coolDownUntilMs ?: nowMs) - nowMs).coerceAtLeast(0L)

    /**
     * Advances exactly one step and enters a cool-down. Returns the input unchanged when the
     * template is unknown, the cool-down is live, the required answers are missing, or the
     * journey is finished/abandoned.
     */
    fun advance(journey: Journey, nowMs: Long, answeredSteps: Int): Journey {
        if (!canAdvance(journey, nowMs)) return journey
        val steps = steps(journey.templateId)
        if (steps.isEmpty()) return journey
        if (answeredSteps <= journey.stepIndex) return journey
        val next = journey.stepIndex + 1
        if (next >= steps.size) {
            return journey.copy(
                state = JourneyState.DONE,
                stepIndex = steps.size - 1,
                coolDownUntilMs = null,
                completedAtMs = nowMs,
            )
        }
        return journey.copy(
            state = JourneyState.COOLING,
            stepIndex = next,
            coolDownUntilMs = nowMs + COOL_DOWN_MS,
        )
    }

    fun abandon(journey: Journey, nowMs: Long): Journey =
        if (journey.state == JourneyState.DONE) journey
        else journey.copy(state = JourneyState.ABANDONED, completedAtMs = nowMs, coolDownUntilMs = null)

    fun prompt(journey: Journey): JourneyStep? = steps(journey.templateId).getOrNull(journey.stepIndex)

    /** 0 at the first step, 100 once DONE. */
    fun progressPercent(journey: Journey): Int {
        if (journey.state == JourneyState.DONE) return 100
        val size = steps(journey.templateId).size
        if (size <= 0) return 0
        return (journey.stepIndex.coerceIn(0, size) * 100 / size)
    }

    /** Stable for a seed (including a negative one); `null` for an empty jar. */
    fun drawAffirmation(texts: List<String>, seed: Long): String? {
        if (texts.isEmpty()) return null
        val ordered = texts.sorted()
        val index = (((seed % ordered.size) + ordered.size) % ordered.size).toInt()
        return ordered[index]
    }
}
