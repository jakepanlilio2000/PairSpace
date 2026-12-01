// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.CycleMath
import com.pairspace.app.domain.CyclePhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * Edge coverage for the cycle math (feature item 9, `domain/Cycle.kt`).
 *
 * The contract under test is D_FIXES §4 / the "Documented thresholds" block in `Cycle.kt`:
 *
 * - accepted cycle length is **20..45** (not 21..45, not 28-only);
 * - a missing / future start is never guessed (UNKNOWN / `null`, no negative day);
 * - [CycleMath.dayOfCycle] is 1-based and does **not** wrap, [CycleMath.phase] **does** wrap
 *   (`position = ((day - 1) % cycle) + 1`) so a stale start still yields a defined phase;
 * - phase windows: MENSTRUAL `1..period`, OVULATION a 3-day window centred on
 *   `cycle - 14` (clamped), FOLLICULAR before it, LUTEAL after it;
 * - `nextPeriod` is the first prediction **on or after** today and uses ordinary
 *   `LocalDate` arithmetic (leap days and Dec→Jan roll over correctly);
 * - every function is total: no negative value, no `ArithmeticException`, no unbounded loop.
 *
 * Pure JVM test — `java.time` only, no Robolectric, no Android imports.
 */
class CycleEdgeTest {

    private val start: LocalDate = LocalDate.of(2026, 3, 2)
    private val today: LocalDate = LocalDate.of(2026, 11, 30)

    /** Phase for the `day`-th day of a cycle that begins on [start] (1 = start day). */
    private fun phaseOnDay(day: Int, cycleLength: Int = 28, periodLength: Int = 5): CyclePhase =
        CycleMath.phase(start, cycleLength, periodLength, start.plusDays(day.toLong() - 1))

    /** Phase for [day] days after [lastStart] (day 0 = the start day, i.e. cycle day 1). */
    private fun phaseAfter(
        lastStart: LocalDate?,
        daysAfter: Long,
        cycleLength: Int = 28,
        periodLength: Int = 5,
    ): CyclePhase = CycleMath.phase(lastStart, cycleLength, periodLength, lastStart?.plusDays(daysAfter) ?: start)

    // ------------------------------------------------------------ no data / invalid data

    @Test
    fun `no last start is unknown and never predicted`() {
        assertEquals(CyclePhase.UNKNOWN, CycleMath.phase(null, 28, 5, today))
        assertEquals(CyclePhase.UNKNOWN, CycleMath.phase(null, 20, 1, today))
        assertNull(CycleMath.dayOfCycle(null, today))
        assertNull(CycleMath.nextPeriod(null, 28, today))
        assertNull(CycleMath.daysUntilNextPeriod(null, 28, today))
    }

    @Test
    fun `implausible cycle length yields unknown and no prediction`() {
        for (length in listOf(0, -1, 1, 19, 46, 100, Int.MAX_VALUE, Int.MIN_VALUE)) {
            assertNull("cycle=$length must be rejected", CycleMath.validateCycleLength(length))
            assertEquals("cycle=$length phase", CyclePhase.UNKNOWN, CycleMath.phase(start, length, 5, today))
            assertNull("cycle=$length nextPeriod", CycleMath.nextPeriod(start, length, today))
            assertNull("cycle=$length daysUntil", CycleMath.daysUntilNextPeriod(start, length, today))
        }
    }

    @Test
    fun `cycle length boundaries 20 and 45 are accepted and returned unchanged`() {
        assertEquals(20, CycleMath.validateCycleLength(20))
        assertEquals(45, CycleMath.validateCycleLength(45))
        for (length in listOf(20, 21, 28, 35, 45)) {
            assertEquals(length, CycleMath.validateCycleLength(length))
        }
        assertNull(CycleMath.validateCycleLength(19))
        assertNull(CycleMath.validateCycleLength(46))
    }

    @Test
    fun `period length validation accepts 1 to 15 only`() {
        assertEquals(1, CycleMath.validatePeriodLength(1))
        assertEquals(15, CycleMath.validatePeriodLength(15))
        assertNull(CycleMath.validatePeriodLength(0))
        assertNull(CycleMath.validatePeriodLength(16))
        assertNull(CycleMath.validatePeriodLength(-3))
    }

    @Test
    fun `a future last start is unknown and does not invent a day`() {
        val futureStart = today.plusDays(1)
        assertNull(CycleMath.dayOfCycle(futureStart, today))
        assertEquals(CyclePhase.UNKNOWN, CycleMath.phase(futureStart, 28, 5, today))
        // Documented: with no elapsed days the next start is the future start itself.
        assertEquals(futureStart, CycleMath.nextPeriod(futureStart, 28, today))
        assertEquals(1L, CycleMath.daysUntilNextPeriod(futureStart, 28, today))
    }

    // ------------------------------------------------------------------ 28-day cycle

    @Test
    fun `28 day cycle phase sweep covers every day`() {
        for (day in 1..28) {
            val expected = when {
                day in 1..5 -> CyclePhase.MENSTRUAL
                day in 13..15 -> CyclePhase.OVULATION
                day in 6..12 -> CyclePhase.FOLLICULAR
                else -> CyclePhase.LUTEAL
            }
            assertEquals("day $day of a 28/5 cycle", expected, phaseOnDay(day))
        }
    }

    @Test
    fun `28 day cycle phase boundaries are exact`() {
        assertEquals(CyclePhase.MENSTRUAL, phaseOnDay(1))
        assertEquals(CyclePhase.MENSTRUAL, phaseOnDay(5))
        assertEquals(CyclePhase.FOLLICULAR, phaseOnDay(6))
        assertEquals(CyclePhase.FOLLICULAR, phaseOnDay(12))
        assertEquals(CyclePhase.OVULATION, phaseOnDay(13))
        assertEquals(CyclePhase.OVULATION, phaseOnDay(14))
        assertEquals(CyclePhase.OVULATION, phaseOnDay(15))
        assertEquals(CyclePhase.LUTEAL, phaseOnDay(16))
        assertEquals(CyclePhase.LUTEAL, phaseOnDay(28))
    }

    @Test
    fun `phase wraps after the cycle end while dayOfCycle keeps counting`() {
        assertEquals(28, CycleMath.dayOfCycle(start, start.plusDays(27)))
        assertEquals(29, CycleMath.dayOfCycle(start, start.plusDays(28)))
        // Day 29 is cycle position 1 again => MENSTRUAL, and day 56 is position 28 => LUTEAL.
        assertEquals(CyclePhase.MENSTRUAL, phaseAfter(start, 28L))
        assertEquals(CyclePhase.LUTEAL, phaseAfter(start, 55L))
        assertEquals(CyclePhase.MENSTRUAL, phaseAfter(start, 56L))
    }

    @Test
    fun `stale start months ago still has a defined wrapped phase`() {
        val staleStart = today.minusDays(300)
        assertEquals(301, CycleMath.dayOfCycle(staleStart, today))
        // 301 -> position ((301 - 1) % 28) + 1 = 21 -> LUTEAL on a 28/5 cycle.
        assertEquals(CyclePhase.LUTEAL, CycleMath.phase(staleStart, 28, 5, today))
        assertNotEquals(CyclePhase.UNKNOWN, CycleMath.phase(staleStart, 28, 5, today))
    }

    @Test
    fun `period length zero or oversized falls back to the default five day window`() {
        // 0 is not a plausible period length; the math must not produce an empty MENSTRUAL phase.
        assertEquals(CyclePhase.MENSTRUAL, phaseOnDay(5, periodLength = 0))
        assertEquals(CyclePhase.FOLLICULAR, phaseOnDay(6, periodLength = 0))
        // 99 is bigger than the cycle; clamped back to the default as well.
        assertEquals(CyclePhase.MENSTRUAL, phaseOnDay(5, periodLength = 99))
        assertEquals(CyclePhase.FOLLICULAR, phaseOnDay(6, periodLength = 99))
    }

    // ------------------------------------------------------------- short / long cycles

    @Test
    fun `21 day cycle has no follicular window and ovulates on day 6 to 8`() {
        assertEquals(CyclePhase.MENSTRUAL, phaseOnDay(1, cycleLength = 21))
        assertEquals(CyclePhase.MENSTRUAL, phaseOnDay(5, cycleLength = 21))
        // (21 - 14) = 7, window 6..8: the FOLLICULAR branch is empty by design.
        assertEquals(CyclePhase.OVULATION, phaseOnDay(6, cycleLength = 21))
        assertEquals(CyclePhase.OVULATION, phaseOnDay(7, cycleLength = 21))
        assertEquals(CyclePhase.OVULATION, phaseOnDay(8, cycleLength = 21))
        assertEquals(CyclePhase.LUTEAL, phaseOnDay(9, cycleLength = 21))
        assertEquals(CyclePhase.LUTEAL, phaseOnDay(21, cycleLength = 21))
        // Day 22 wraps to cycle position 1.
        assertEquals(CyclePhase.MENSTRUAL, phaseOnDay(22, cycleLength = 21))
    }

    @Test
    fun `20 day minimum cycle ovulates on day 6 and 7`() {
        // (20 - 14) = 6, clamped to period + 1 = 6, window 5..7 but day 5 is MENSTRUAL.
        assertEquals(CyclePhase.MENSTRUAL, phaseOnDay(5, cycleLength = 20))
        assertEquals(CyclePhase.OVULATION, phaseOnDay(6, cycleLength = 20))
        assertEquals(CyclePhase.OVULATION, phaseOnDay(7, cycleLength = 20))
        assertEquals(CyclePhase.LUTEAL, phaseOnDay(8, cycleLength = 20))
        assertEquals(CyclePhase.LUTEAL, phaseOnDay(20, cycleLength = 20))
    }

    @Test
    fun `35 day cycle windows shift with the cycle length`() {
        assertEquals(CyclePhase.MENSTRUAL, phaseOnDay(5, cycleLength = 35))
        assertEquals(CyclePhase.FOLLICULAR, phaseOnDay(6, cycleLength = 35))
        assertEquals(CyclePhase.FOLLICULAR, phaseOnDay(19, cycleLength = 35))
        assertEquals(CyclePhase.OVULATION, phaseOnDay(20, cycleLength = 35))
        assertEquals(CyclePhase.OVULATION, phaseOnDay(21, cycleLength = 35))
        assertEquals(CyclePhase.OVULATION, phaseOnDay(22, cycleLength = 35))
        assertEquals(CyclePhase.LUTEAL, phaseOnDay(23, cycleLength = 35))
        assertEquals(CyclePhase.LUTEAL, phaseOnDay(35, cycleLength = 35))
        assertEquals(CyclePhase.MENSTRUAL, phaseOnDay(36, cycleLength = 35))
    }

    @Test
    fun `45 day maximum cycle windows shift with the cycle length`() {
        assertEquals(CyclePhase.MENSTRUAL, phaseOnDay(5, cycleLength = 45))
        assertEquals(CyclePhase.FOLLICULAR, phaseOnDay(6, cycleLength = 45))
        assertEquals(CyclePhase.FOLLICULAR, phaseOnDay(29, cycleLength = 45))
        assertEquals(CyclePhase.OVULATION, phaseOnDay(30, cycleLength = 45))
        assertEquals(CyclePhase.OVULATION, phaseOnDay(31, cycleLength = 45))
        assertEquals(CyclePhase.OVULATION, phaseOnDay(32, cycleLength = 45))
        assertEquals(CyclePhase.LUTEAL, phaseOnDay(33, cycleLength = 45))
        assertEquals(CyclePhase.LUTEAL, phaseOnDay(45, cycleLength = 45))
        assertEquals(CyclePhase.MENSTRUAL, phaseOnDay(46, cycleLength = 45))
    }

    // --------------------------------------------------------------- next period dates

    @Test
    fun `next period is due today when the last start is one cycle ago`() {
        val lastStart = today.minusDays(28)
        assertEquals(today, CycleMath.nextPeriod(lastStart, 28, today))
        assertEquals(0L, CycleMath.daysUntilNextPeriod(lastStart, 28, today))
        assertEquals(CyclePhase.MENSTRUAL, CycleMath.phase(lastStart, 28, 5, today))
        assertEquals(29, CycleMath.dayOfCycle(lastStart, today))
    }

    @Test
    fun `next period rolls to the following cycle when one day late`() {
        val lastStart = today.minusDays(29)
        assertEquals(today.plusDays(27), CycleMath.nextPeriod(lastStart, 28, today))
        assertEquals(27L, CycleMath.daysUntilNextPeriod(lastStart, 28, today))
    }

    @Test
    fun `period starting today predicts the next start one cycle later`() {
        assertEquals(today.plusDays(28), CycleMath.nextPeriod(today, 28, today))
        assertEquals(28L, CycleMath.daysUntilNextPeriod(today, 28, today))
        assertEquals(CyclePhase.MENSTRUAL, CycleMath.phase(today, 28, 5, today))
        assertEquals(1, CycleMath.dayOfCycle(today, today))
    }

    @Test
    fun `next period crosses the year boundary`() {
        val lastStart = LocalDate.of(2026, 12, 20)
        assertEquals(LocalDate.of(2027, 1, 17), CycleMath.nextPeriod(lastStart, 28, LocalDate.of(2026, 12, 21)))
        assertEquals(LocalDate.of(2027, 1, 17), CycleMath.nextPeriod(lastStart, 28, LocalDate.of(2026, 12, 20)))
        // Calendar year end is a plain LocalDate rollover, not a 365-day assumption.
        val newYearsEve = LocalDate.of(2026, 12, 31)
        assertEquals(
            LocalDate.of(2027, 1, 28),
            CycleMath.nextPeriod(LocalDate.of(2026, 12, 31), 28, newYearsEve.plusDays(1)),
        )
    }

    @Test
    fun `next period and day of cycle handle february 29`() {
        val leapDay = LocalDate.of(2024, 2, 29)
        assertEquals(LocalDate.of(2024, 3, 28), CycleMath.nextPeriod(leapDay, 28, leapDay))
        assertEquals(LocalDate.of(2024, 3, 28), CycleMath.nextPeriod(leapDay, 28, LocalDate.of(2024, 3, 1)))
        // 2024-02-29 -> 2024-03-29 is 29 elapsed days => cycle day 30. `dayOfCycle` keeps
        // counting (30) while `phase` wraps to cycle position 2, i.e. still MENSTRUAL.
        assertEquals(30, CycleMath.dayOfCycle(leapDay, LocalDate.of(2024, 3, 29)))
        assertEquals(
            CyclePhase.MENSTRUAL,
            CycleMath.phase(leapDay, 28, 5, LocalDate.of(2024, 3, 29)),
        )
    }

    @Test
    fun `a long gap stays in the future and never overflows`() {
        val staleStart = today.minusDays(400)
        val next = CycleMath.nextPeriod(staleStart, 28, today)
        assertEquals(today.plusDays(20), next)
        assertEquals(20L, CycleMath.daysUntilNextPeriod(staleStart, 28, today))
        assertTrue("next period must not be in the past: $next", next!!.isAfter(today))
    }

    @Test
    fun `extreme dates are rejected instead of overflowing`() {
        // More than Int.MAX_VALUE days of history: dayOfCycle refuses rather than wrapping.
        assertNull(CycleMath.dayOfCycle(LocalDate.MIN, today))
        assertEquals(CyclePhase.UNKNOWN, CycleMath.phase(LocalDate.MIN, 28, 5, today))
        // Year 1 is well inside Int range and must be a positive day count.
        val ancient = CycleMath.dayOfCycle(LocalDate.of(1900, 1, 1), today)
        assertTrue("ancient day count must be positive, was $ancient", (ancient ?: 0) > 0)
    }

    @Test
    fun `days until next period is never negative`() {
        for (daysAgo in 0L..60L) {
            val lastStart = today.minusDays(daysAgo)
            val daysUntil = CycleMath.daysUntilNextPeriod(lastStart, 28, today)
            assertTrue("daysAgo=$daysAgo produced $daysUntil", daysUntil != null && daysUntil >= 0L)
            assertTrue("daysAgo=$daysAgo produced $daysUntil", daysUntil!! in 0L..28L)
        }
    }

    // -------------------------------------------------------------------- presentation

    @Test
    fun `phase labels and care tips are non-empty for every phase`() {
        val phases = CyclePhase.values().toList()
        val labels = phases.map { CycleMath.phaseLabel(it) }
        assertEquals("one label per phase", phases.size, labels.size)
        assertEquals("labels must be unique", labels.size, labels.toSet().size)
        for ((phase, label) in phases.zip(labels)) {
            assertTrue("empty label for $phase", label.isNotBlank())
            assertTrue("empty care tip for $phase", CycleMath.careTip(phase).isNotBlank())
        }
        assertEquals("Not enough data", CycleMath.phaseLabel(CyclePhase.UNKNOWN))
    }

    @Test
    fun `sharing pause note differs between paused and shared`() {
        val paused = CycleMath.sharingPausedNote(true)
        val shared = CycleMath.sharingPausedNote(false)
        assertTrue(paused.isNotBlank())
        assertTrue(shared.isNotBlank())
        assertNotEquals(paused, shared)
        assertTrue("paused copy must say data stays local: $paused", paused.contains("device"))
        assertTrue("shared copy must say what the partner sees: $shared", shared.contains("partner"))
    }
}



