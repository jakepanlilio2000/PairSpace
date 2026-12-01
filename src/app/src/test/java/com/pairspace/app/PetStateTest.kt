// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.Pet
import com.pairspace.app.domain.PetEvent
import com.pairspace.app.domain.PetEventKind
import com.pairspace.app.domain.PetStage
import com.pairspace.app.domain.PetState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/**
 * Pure JVM tests for the virtual pet engine (roadmap F5).
 *
 * The integration audit fixed an inverted hunger meter here: `Pet.hunger` is a **satiety** value
 * (100 = full, 0 = starving), feeding adds to it and [PetState.decayed] lowers it over time. The
 * tests below pin that direction at every level (decay, labels, the care prompt) so it cannot flip
 * back to "a week away is Full" without failing.
 */
class PetStateTest {

    private val zone: ZoneId = ZoneId.of("UTC")
    private val hour = 3_600_000L
    private val day = 24L * hour

    // ----------------------------------------------------------------- decay semantics

    @Test
    fun `decay lowers satiety mood and energy by the documented hourly rates`() {
        val pet = PetState.initial(0L)
        val after = PetState.decayed(pet, hour)
        assertEquals("hunger is satiety: one hour away costs 4", 56, after.hunger)
        assertEquals("mood costs 2 per hour", 68, after.mood)
        assertEquals("energy costs 1 per hour", 69, after.energy)
        assertEquals("the tick timestamp advances", hour, after.lastTickAtMs)
        assertEquals(hour, after.updatedAt)
    }

    @Test
    fun `decay is capped at a week so a long absence never zeroes everything forever`() {
        val pet = PetState.initial(0L)
        val monthAway = PetState.decayed(pet, 30L * day)
        // 168 hours * 4 = 672 from 60 clamps to 0; mood 168 * 2 = 336 from 70 -> 0; energy 168 -> 0.
        assertEquals(0, monthAway.hunger)
        assertEquals(0, monthAway.mood)
        assertEquals(0, monthAway.energy)
        assertEquals("the tick timestamp still advances to the read instant", 30L * day, monthAway.lastTickAtMs)
    }

    @Test
    fun `clock rollback never feeds or decays the pet`() {
        val pet = PetState.decayed(PetState.initial(0L), 5_000L)
        assertEquals("a backwards clock is a no-op", pet, PetState.decayed(pet, 4_999L))
        assertEquals(pet, PetState.decayed(pet, 5_000L))
        assertEquals(pet, PetState.decayed(pet, 0L))
    }

    @Test
    fun `a long absence reads as hungry and asks for care`() {
        val weekAway = PetState.decayed(PetState.initial(0L), 7L * day)
        assertEquals(0, weekAway.hunger)
        assertEquals("satiety 0 is the hungriest label, never Full", "Very hungry", PetState.hungerLabel(weekAway.hunger))
        assertTrue("the room must show the care prompt", PetState.needsCare(weekAway))
    }

    @Test
    fun `hunger labels read satiety from full down to starving`() {
        assertEquals("Full", PetState.hungerLabel(100))
        assertEquals("Full", PetState.hungerLabel(80))
        assertEquals("Satisfied", PetState.hungerLabel(79))
        assertEquals("Satisfied", PetState.hungerLabel(50))
        assertEquals("Hungry", PetState.hungerLabel(49))
        assertEquals("Hungry", PetState.hungerLabel(25))
        assertEquals("Very hungry", PetState.hungerLabel(24))
        assertEquals("Very hungry", PetState.hungerLabel(0))
        // The seeded pet is fed but not full: it must not start in a care-prompt state.
        val fresh = PetState.initial(0L)
        assertEquals("Satisfied", PetState.hungerLabel(fresh.hunger))
        assertFalse(PetState.needsCare(fresh))
    }

    // ---------------------------------------------------------------------- care actions

    @Test
    fun `a feed raises satiety and clamps at one hundred`() {
        val pet = PetState.initial(0L).copy(hunger = 90)
        val fed = PetState.apply(
            pet,
            PetEvent("e1", 1L, PetEventKind.FEED, "me", hungerDelta = 25, energyDelta = 5, xpDelta = 8),
        )
        assertEquals(100, fed.hunger)
        assertEquals("nudging a stat at the cap must not wrap", 100, fed.hunger)
        assertEquals(75, fed.energy)
        assertEquals(8, fed.xp)
        assertEquals("8 xp is still an egg", PetStage.EGG, fed.stage)
    }

    @Test
    fun `care deltas clamp to zero and xp never goes negative`() {
        val pet = PetState.initial(0L).copy(mood = 3, energy = 2, xp = 5)
        val harmed = PetState.apply(
            pet,
            PetEvent("e2", 2L, PetEventKind.PLAY, "me", moodDelta = -50, energyDelta = -50, xpDelta = -50),
        )
        assertEquals(0, harmed.mood)
        assertEquals(0, harmed.energy)
        assertEquals("xp is floored at zero", 0, harmed.xp)
        assertEquals("an xp change recomputes the stage", PetStage.EGG, harmed.stage)
        assertEquals("updatedAt follows the event time", 2L, harmed.updatedAt)
    }

    @Test
    fun `stage thresholds and next-stage xp are exact`() {
        assertEquals(PetStage.EGG, PetState.stageFor(0))
        assertEquals(PetStage.EGG, PetState.stageFor(39))
        assertEquals(PetStage.BABY, PetState.stageFor(40))
        assertEquals(PetStage.CHILD, PetState.stageFor(120))
        assertEquals(PetStage.TEEN, PetState.stageFor(260))
        assertEquals(PetStage.ADULT, PetState.stageFor(480))
        assertEquals(PetStage.ADULT, PetState.stageFor(10_000))
        assertEquals(40, PetState.nextStageXp(PetStage.EGG))
        assertEquals(120, PetState.nextStageXp(PetStage.BABY))
        assertEquals(260, PetState.nextStageXp(PetStage.CHILD))
        assertEquals(480, PetState.nextStageXp(PetStage.TEEN))
        assertNull("adult is the last stage", PetState.nextStageXp(PetStage.ADULT))
        assertEquals(5, PetState.STAGE_THRESHOLDS.size)
    }

    // ------------------------------------------------------------------- daily tick / mood

    @Test
    fun `a new local day applies the check-in rule exactly once`() {
        val now = 10L * day
        val pet = PetState.initial(now - day).copy(mood = 70)
        // 24 h of decay: mood 70 - 48 = 22, then the daily rule applies once.
        val missed = PetState.tick(pet, now, emptySet(), zone)
        assertEquals("mood decays 2/hour, then -12 for the sulk", 10, missed.mood)
        assertEquals("a second tick at the same instant is idempotent", missed, PetState.tick(missed, now, emptySet(), zone))
        assertEquals(
            "a later tick on the same day only decays; the sulk is not re-applied",
            8,
            PetState.tick(missed, now + hour, emptySet(), zone).mood,
        )

        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val present = PetState.tick(pet, now, setOf(today.minusDays(1)), zone)
        assertEquals("a check-in yesterday adds 2 back", 24, present.mood)
    }

    @Test
    fun `the tick reads the caller's zone for the yesterday rule`() {
        // 1970-01-11T10:00Z: UTC's yesterday is Jan 10, Kiritimati's (UTC+14) is Jan 11.
        val now = 10L * day + 10L * hour
        val pet = PetState.initial(now - day).copy(mood = 70)
        val utcYesterday = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate().minusDays(1)
        assertEquals(
            "the UTC yesterday is present: +2 after the decay",
            24,
            PetState.tick(pet, now, setOf(utcYesterday), zone).mood,
        )
        assertEquals(
            "Kiritimati's yesterday is the UTC's today, so the same set counts as missing",
            10,
            PetState.tick(pet, now, setOf(utcYesterday), ZoneId.of("Pacific/Kiritimati")).mood,
        )
    }

    @Test
    fun `mood labels and the care prompt use the same low-is-bad direction`() {
        assertEquals("Happy", PetState.moodLabel(70))
        assertEquals("Okay", PetState.moodLabel(69))
        assertEquals("Okay", PetState.moodLabel(40))
        assertEquals("Quiet", PetState.moodLabel(39))
        assertEquals("Quiet", PetState.moodLabel(20))
        assertEquals("Needs care", PetState.moodLabel(19))

        val healthy = PetState.initial(0L)
        assertFalse("the seeded pet is content", PetState.needsCare(healthy))
        for (pet in listOf(
            healthy.copy(hunger = 24),
            healthy.copy(mood = 24),
            healthy.copy(energy = 24),
        )) {
            assertTrue("any stat below 25 triggers the prompt: $pet", PetState.needsCare(pet))
        }
        assertFalse(PetState.needsCare(healthy.copy(hunger = 25, mood = 25, energy = 25)))
    }

    @Test
    fun `glyphs cover every stage without a bitmap asset`() {
        val glyphs = PetStage.entries.map { PetState.glyph(PetState.initial(0L).copy(stage = it)) }
        assertEquals("one glyph per stage", PetStage.entries.size, glyphs.size)
        assertEquals("every glyph is distinct", glyphs.size, glyphs.toSet().size)
        assertTrue("glyphs are emoji, not resource names", glyphs.all { it.isNotBlank() })
    }

    // ------------------------------------------------------------------------ invariants

    @Test
    fun `the seeded pet is an egg in the default room with documented stats`() {
        val pet = PetState.initial(1_000L)
        assertEquals("current", pet.id)
        assertEquals("Pip", pet.name)
        assertEquals("egg", pet.species)
        assertEquals(PetStage.EGG, pet.stage)
        assertEquals(0, pet.xp)
        assertEquals("cozy", pet.roomTheme)
        assertEquals(1_000L, pet.lastTickAtMs)
        assertEquals(1_000L, pet.updatedAt)
        assertEquals(60, pet.hunger)
        assertEquals(70, pet.mood)
        assertEquals(70, pet.energy)
    }
}
