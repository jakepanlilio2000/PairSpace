// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.Journey
import com.pairspace.app.domain.JourneyAnswer
import com.pairspace.app.domain.JourneyState
import com.pairspace.app.domain.JourneyStep
import com.pairspace.app.domain.Journeys
import com.pairspace.app.domain.StepAudience
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pure JVM tests for the conflict-repair engine (roadmap F6) — including the dead end the
 * integration audit found and fixed.
 *
 * Before the fix `Repositories.answerJourneyStep` wrote only the local answer while
 * `advanceJourney` required a partner answer on [StepAudience.EACH] steps: a user could answer
 * every step and never advance, because LAN sync (v7) does not exist yet. [Journeys.isStepAnswered]
 * now owns that gate (one answer for TOGETHER, both for EACH) and
 * `Repositories.answerJourneyPartnerStep` records the local stand-in; the static checks at the end
 * keep that wiring honest.
 */
class JourneysTest {

    private val now = 1_000_000L

    private fun mainFile(relative: String): File {
        val workingDir = File("").absoluteFile
        val candidates = listOf(
            File(workingDir, "src/main/$relative"),
            File(workingDir, "app/src/main/$relative"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot find src/main/$relative from working dir $workingDir (tried $candidates)")
    }

    private fun source(relative: String): String =
        mainFile("java/com/pairspace/app/$relative").readText()

    // ------------------------------------------------------------------- templates

    @Test
    fun `the four templates are stable and never empty`() {
        assertEquals("the engine keeps four repair templates", 4, Journeys.templates.size)
        assertEquals("ids are unique", Journeys.templates.size, Journeys.templates.map { it.id }.toSet().size)
        for (template in Journeys.templates) {
            assertTrue("${template.id} needs steps", template.steps.isNotEmpty())
            assertEquals(
                "${template.id} steps must be indexed 0..n-1",
                (0 until template.steps.size).toList(),
                template.steps.map { it.index },
            )
            assertEquals("${template.id} needs a summary", false, template.summary.isBlank())
            assertEquals(false, template.title.isBlank())
            assertTrue("estimated minutes look sane", template.estimatedMinutes in 1..120)
        }
        assertEquals(
            "storage ids are append-only",
            listOf("repair-listen", "repair-distance", "repair-reset", "repair-gratitude"),
            Journeys.templates.map { it.id },
        )
    }

    @Test
    fun `template lookup is total`() {
        assertEquals("repair-listen", Journeys.template("repair-listen")?.id)
        assertNull("an unknown id is null, never a half template", Journeys.template("does-not-exist"))
        assertEquals(4, Journeys.steps("repair-listen").size)
        assertTrue("an unknown template has no steps", Journeys.steps("nope").isEmpty())
    }

    // ------------------------------------------------------------------- lifecycle

    @Test
    fun `a journey starts at the first step and refuses unknown templates`() {
        val journey = Journeys.start("repair-listen", now, "me")!!
        assertEquals(JourneyState.ACTIVE, journey.state)
        assertEquals(0, journey.stepIndex)
        assertEquals(now, journey.startedAtMs)
        assertEquals("me", journey.initiatorId)
        assertTrue("a fresh journey has an id", journey.id.isNotBlank())
        assertNull("an unknown template never starts", Journeys.start("nope", now, "me"))
        assertNotEquals("each start is a new journey", journey.id, Journeys.start("repair-listen", now, "me")!!.id)
    }

    @Test
    fun `advance refuses without the required answer and enters a cool-down`() {
        val journey = Journeys.start("repair-listen", now, "me")!!
        assertEquals(
            "an unanswered step must not advance",
            journey,
            Journeys.advance(journey, now, answeredSteps = 0),
        )
        val advanced = Journeys.advance(journey, now, answeredSteps = 1)
        assertEquals("exactly one step forward", 1, advanced.stepIndex)
        assertEquals(JourneyState.COOLING, advanced.state)
        assertEquals(now + Journeys.COOL_DOWN_MS, advanced.coolDownUntilMs)
    }

    @Test
    fun `a live cool-down freezes every later transition`() {
        val cooling = Journeys.start("repair-listen", now, "me")!!.copy(
            state = JourneyState.COOLING,
            stepIndex = 1,
            coolDownUntilMs = now + Journeys.COOL_DOWN_MS,
        )
        assertFalse(Journeys.canAdvance(cooling, now))
        assertEquals("a cooling journey cannot advance", cooling, Journeys.advance(cooling, now, answeredSteps = 2))
        assertEquals(
            "the remaining time is exact",
            Journeys.COOL_DOWN_MS,
            Journeys.coolDownRemainingMs(cooling, now),
        )
        assertTrue("after the cool-down the step is allowed", Journeys.canAdvance(cooling, now + Journeys.COOL_DOWN_MS))
        assertEquals("a missing cool-down means zero", 0L, Journeys.coolDownRemainingMs(cooling.copy(coolDownUntilMs = null), now))
        assertEquals("an elapsed cool-down never goes negative", 0L, Journeys.coolDownRemainingMs(cooling, now + 9_999_999L))
    }

    @Test
    fun `the last step finishes the journey and done journeys never move again`() {
        val last = Journey(
            id = "j1",
            templateId = "repair-listen",
            state = JourneyState.COOLING,
            stepIndex = 3,
            coolDownUntilMs = now,
            startedAtMs = 0L,
        )
        val done = Journeys.advance(last, now, answeredSteps = 4)
        assertEquals(JourneyState.DONE, done.state)
        assertEquals("the index stays on the last step", 3, done.stepIndex)
        assertEquals(now, done.completedAtMs)
        assertNull("finishing clears the cool-down", done.coolDownUntilMs)
        assertEquals("a DONE journey can never advance", done, Journeys.advance(done, now + 1, answeredSteps = 99))
        assertFalse(Journeys.canAdvance(done, now + 1))
    }

    @Test
    fun `abandon is total and done is final`() {
        val active = Journeys.start("repair-gratitude", now, "me")!!
        val abandoned = Journeys.abandon(active, now + 5)
        assertEquals(JourneyState.ABANDONED, abandoned.state)
        assertEquals(now + 5, abandoned.completedAtMs)
        assertNull(abandoned.coolDownUntilMs)
        assertFalse(Journeys.canAdvance(abandoned, now + 10))
        assertEquals(
            "abandoning a finished journey is a no-op",
            abandoned.copy(state = JourneyState.DONE),
            Journeys.abandon(abandoned.copy(state = JourneyState.DONE), now + 10),
        )
    }

    // ------------------------------------------------------------- the EACH answer gate

    @Test
    fun `an EACH step advances only after both answers exist`() {
        val each = JourneyStep(0, "What happened", "...", StepAudience.EACH)
        val together = JourneyStep(1, "One thing", "...", StepAudience.TOGETHER)
        val selfOnly = JourneyAnswer("j1", 0, answerSelf = "My side")
        val both = selfOnly.copy(answerPartner = "Their side")
        val partnerOnly = JourneyAnswer("j1", 0, answerPartner = "Their side")

        assertTrue("TOGETHER needs one answer", Journeys.isStepAnswered(together, selfOnly))
        assertFalse("EACH refuses a blank partner answer", Journeys.isStepAnswered(each, selfOnly))
        assertFalse("EACH refuses a missing local answer", Journeys.isStepAnswered(each, partnerOnly))
        assertTrue("EACH advances once both answers exist", Journeys.isStepAnswered(each, both))
        assertFalse("no answer row at all", Journeys.isStepAnswered(each, null))
        assertFalse("blank local text", Journeys.isStepAnswered(together, selfOnly.copy(answerSelf = "   ")))
        assertTrue("a null step is not EACH", Journeys.isStepAnswered(null, selfOnly))
    }

    @Test
    fun `the simulated partner flow is wired end to end`() {
        val repositories = source("data/Repositories.kt")
        assertTrue(
            "the repository must expose a local partner-answer write path",
            repositories.contains("fun answerJourneyPartnerStep(stepIndex: Int)"),
        )
        assertTrue(
            "the local partner answer must land in answerPartner",
            repositories.contains("copy(answerPartner = SIMULATED_PARTNER_ANSWER)"),
        )
        assertTrue(
            "advance must use the shared answer gate",
            repositories.contains("Journeys.isStepAnswered(step, answer)"),
        )
        val screen = source("features/repair/RepairJourneyActivity.kt")
        assertTrue(
            "the repair screen must offer the local partner answer",
            screen.contains("repos.answerJourneyPartnerStep(stepIndex)"),
        )
        assertTrue(
            "the screen must render the button",
            screen.contains("R.string.repair_action_partner_answer"),
        )
    }

    // --------------------------------------------------------------------- display

    @Test
    fun `prompt and progress follow the step index`() {
        val journey = Journeys.start("repair-listen", now, "me")!!
        assertEquals("Pause", Journeys.prompt(journey)?.title)
        assertEquals(0, Journeys.progressPercent(journey))
        assertEquals(25, Journeys.progressPercent(journey.copy(stepIndex = 1)))
        assertEquals(75, Journeys.progressPercent(journey.copy(stepIndex = 3)))
        assertEquals(100, Journeys.progressPercent(journey.copy(state = JourneyState.DONE)))
        assertEquals("an unknown template has no progress", 0, Journeys.progressPercent(journey.copy(templateId = "nope", stepIndex = 3)))
    }

    @Test
    fun `the jar draw is stable for a seed and handles a negative seed`() {
        val texts = listOf("You listen well", "Always kind", "Great laugh")
        val sorted = listOf("Always kind", "Great laugh", "You listen well")
        assertEquals(sorted[0], Journeys.drawAffirmation(texts, 0L))
        assertEquals(sorted[0], Journeys.drawAffirmation(texts, 3L))
        assertEquals(sorted[2], Journeys.drawAffirmation(texts, 2L))
        assertEquals("a deterministic draw with a negative seed", sorted[2], Journeys.drawAffirmation(texts, -1L))
        assertEquals("the same seed always draws the same line", Journeys.drawAffirmation(texts, 42L), Journeys.drawAffirmation(texts, 42L))
        assertNull("an empty jar draws nothing", Journeys.drawAffirmation(emptyList(), 0L))
    }
}
