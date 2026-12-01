// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.FocusConfig
import com.pairspace.app.domain.FocusDay
import com.pairspace.app.domain.FocusPhase
import com.pairspace.app.domain.FocusSession
import com.pairspace.app.domain.Pomodoro
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * Pure JVM tests for the co-working / pomodoro engine (roadmap F4).
 *
 * The screen depends on three rules that are easy to break silently: a corrupt config can never
 * produce a zero-length timer, a break always returns to WORK, and the daily streak forgives a day
 * that has not ended yet. Every boundary is pinned.
 */
class PomodoroTest {

    private val zone: ZoneId = ZoneId.of("UTC")
    private val minute = 60_000L
    private val config = FocusConfig()

    // --------------------------------------------------------------------- config

    @Test
    fun `normalisation clamps every phase into the supported window`() {
        val broken = Pomodoro.normalizeConfig(
            FocusConfig(
                workMs = 0L,
                shortBreakMs = 1L,
                longBreakMs = 100L * 60L * minute,
                roundsBeforeLong = 0,
                goalRoundsPerDay = -1,
            ),
        )
        assertEquals("a zero-length focus block becomes one minute", Pomodoro.MIN_PHASE_MS, broken.workMs)
        assertEquals(Pomodoro.MIN_PHASE_MS, broken.shortBreakMs)
        assertEquals(Pomodoro.MAX_PHASE_MS, broken.longBreakMs)
        assertEquals("at least one round before a long break", 1, broken.roundsBeforeLong)
        assertEquals("a negative goal means no goal", 0, broken.goalRoundsPerDay)
        assertEquals(90L * minute, Pomodoro.MAX_PHASE_MS)
        assertEquals(60_000L, Pomodoro.MIN_PHASE_MS)
    }

    @Test
    fun `normalisation caps the round count and the daily goal`() {
        val broken = Pomodoro.normalizeConfig(
            FocusConfig(roundsBeforeLong = 99, goalRoundsPerDay = 999),
        )
        assertEquals(8, broken.roundsBeforeLong)
        assertEquals(48, broken.goalRoundsPerDay)
        assertEquals(Pomodoro.MAX_ROUNDS_BEFORE_LONG, broken.roundsBeforeLong)
    }

    @Test
    fun `planned milliseconds come from the normalised config`() {
        assertEquals(25L * minute, Pomodoro.plannedMs(FocusPhase.WORK, config))
        assertEquals(5L * minute, Pomodoro.plannedMs(FocusPhase.SHORT_BREAK, config))
        assertEquals(15L * minute, Pomodoro.plannedMs(FocusPhase.LONG_BREAK, config))
        val broken = FocusConfig(workMs = 0L)
        assertEquals("a corrupt config still yields the one-minute floor", Pomodoro.MIN_PHASE_MS, Pomodoro.plannedMs(FocusPhase.WORK, broken))
    }

    // ---------------------------------------------------------------------- phases

    @Test
    fun `a long break lands every fourth completed round and a short break otherwise`() {
        for (round in 1..12) {
            val phase = Pomodoro.phaseAfter(FocusPhase.WORK, round, config)
            if (round % 4 == 0) {
                assertEquals("round $round is a long break", FocusPhase.LONG_BREAK, phase)
            } else {
                assertEquals("round $round is a short break", FocusPhase.SHORT_BREAK, phase)
            }
        }
        assertEquals("a zero/negative count is treated as the first round", FocusPhase.SHORT_BREAK, Pomodoro.phaseAfter(FocusPhase.WORK, 0, config))
    }

    @Test
    fun `a break always returns to work`() {
        assertEquals(FocusPhase.WORK, Pomodoro.phaseAfter(FocusPhase.SHORT_BREAK, 4, config))
        assertEquals(FocusPhase.WORK, Pomodoro.phaseAfter(FocusPhase.LONG_BREAK, 4, config))
    }

    @Test
    fun `next phase increments the round only after a work block`() {
        val work = FocusSession("s1", FocusPhase.WORK, 0L, plannedMs = 25L * minute, roundIndex = 3)
        assertEquals(FocusPhase.LONG_BREAK to 4, Pomodoro.nextPhase(work, config))
        val work2 = work.copy(roundIndex = 0)
        assertEquals(FocusPhase.SHORT_BREAK to 1, Pomodoro.nextPhase(work2, config))
        val shortBreak = FocusSession("s2", FocusPhase.SHORT_BREAK, 0L, plannedMs = 5L * minute, roundIndex = 4)
        assertEquals("a break does not add a round", FocusPhase.WORK to 4, Pomodoro.nextPhase(shortBreak, config))
    }

    // --------------------------------------------------------------------- timing

    @Test
    fun `elapsed remaining and completion clamp against a backwards clock`() {
        assertEquals(0L, Pomodoro.elapsedMs(1_000L, 500L))
        assertEquals(0L, Pomodoro.elapsedMs(1_000L, 1_000L))
        assertEquals(2_000L, Pomodoro.elapsedMs(1_000L, 3_000L))

        assertEquals(
            "a backwards clock yields zero elapsed, so the full plan is still remaining",
            5_000L,
            Pomodoro.remainingMs(10_000L, 5_000L, 5_000L),
        )
        assertEquals(2_000L, Pomodoro.remainingMs(1_000L, 4_000L, 5_000L))
        assertEquals(0L, Pomodoro.remainingMs(0L, 9_999L, 5_000L))
        assertEquals("a negative plan is treated as zero", 0L, Pomodoro.remainingMs(0L, 0L, -5L))

        assertFalse(Pomodoro.isComplete(0L, 0L, 0L))
        assertFalse(Pomodoro.isComplete(0L, 999L, 1_000L))
        assertTrue(Pomodoro.isComplete(0L, 1_000L, 1_000L))
        assertTrue(Pomodoro.isComplete(0L, 10_000L, 1_000L))
    }

    @Test
    fun `the day of an instant is read in the caller's zone and never before the epoch`() {
        assertEquals(LocalDate.of(1970, 1, 1), Pomodoro.dayOf(0L, zone))
        assertEquals("a negative epoch is clamped", LocalDate.of(1970, 1, 1), Pomodoro.dayOf(-1L, zone))
        val late = 23L * 60L * minute // 23:00 UTC
        assertEquals(LocalDate.of(1970, 1, 1), Pomodoro.dayOf(late, zone))
        assertEquals("UTC+2 rolls over to the next day", LocalDate.of(1970, 1, 2), Pomodoro.dayOf(late, ZoneId.of("Europe/Berlin")))
    }

    // ------------------------------------------------------------------ daily summary

    @Test
    fun `summary counts only completed work sessions that started today`() {
        val midnight = 0L
        val sessions = listOf(
            FocusSession("a", FocusPhase.WORK, midnight, plannedMs = 25L * minute, actualMs = 25L * minute, completed = true),
            FocusSession("b", FocusPhase.WORK, 2L * 60L * minute, plannedMs = 25L * minute, actualMs = 10L * minute, completed = true),
            FocusSession("c", FocusPhase.WORK, 3L * 60L * minute, plannedMs = 25L * minute, actualMs = 99L * minute, completed = false),
            FocusSession("d", FocusPhase.SHORT_BREAK, 4L * 60L * minute, plannedMs = 5L * minute, actualMs = 5L * minute, completed = true),
            FocusSession("e", FocusPhase.WORK, 24L * 60L * minute, plannedMs = 25L * minute, actualMs = 25L * minute, completed = true),
        )
        val day = Pomodoro.summarise(sessions, LocalDate.of(1970, 1, 1), config, zone)
        assertEquals(LocalDate.of(1970, 1, 1), day.date)
        assertEquals("two completed work rounds today", 2, day.workRounds)
        assertEquals("an incomplete work block contributes no focus time", 35L * minute, day.focusMs)
        assertEquals("the goal comes from the normalised config", 4, day.goalRounds)
        assertFalse("two of four rounds is not done", day.done)
        assertTrue((day.copy(workRounds = 4)).done)
        assertFalse("a zero goal can never be done", FocusDay(day.date, 10, 10L * minute, 0).done)
    }

    // ------------------------------------------------------------------------ streak

    @Test
    fun `the streak walks consecutive qualifying days and forgives today`() {
        val today = LocalDate.of(2026, 6, 15)
        val three = setOf(today, today.minusDays(1), today.minusDays(2))
        assertEquals(3, Pomodoro.streak(three, today, goalRounds = 1))
        assertEquals(
            "a broken chain stops at the gap",
            2,
            Pomodoro.streak(setOf(today, today.minusDays(1), today.minusDays(3)), today, 1),
        )
        assertEquals(
            "today not being done yet does not cost the streak",
            3,
            Pomodoro.streak(setOf(today.minusDays(1), today.minusDays(2), today.minusDays(3)), today, 1),
        )
        assertEquals("no qualifying days", 0, Pomodoro.streak(emptySet(), today, 1))
        assertEquals("a goal of zero disables the streak entirely", 0, Pomodoro.streak(three, today, 0))
        assertEquals("a single day counts as one", 1, Pomodoro.streak(setOf(today), today, 1))
    }
}
