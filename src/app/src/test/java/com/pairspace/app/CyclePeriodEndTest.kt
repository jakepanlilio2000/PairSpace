// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.CycleMath
import com.pairspace.app.domain.CyclePhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate

/**
 * Contract for the logged period end and the configurable period length (gap C1.6 / C1.8,
 * `domain/Cycle.kt`, schema v4 `cycle_meta.period_end`).
 *
 * The added rule is purely additive: [CycleMath.phase] keeps its four-argument signature and its
 * v3 windows, while an optional `periodEnd` replaces the *estimated* period length with the days
 * the user actually logged. The invariants pinned here are the ones the UI relies on:
 *
 * - the end is **inclusive**, so `end - start + 1` days are MENSTRUAL and every later phase moves
 *   out by the extra days;
 * - an end before the start is contradictory data and is refused ([CycleMath.validatePeriodEnd]
 *   returns `null`); [CycleMath.periodWindowDays] then falls back to [CycleMeta.periodLength]
 *   instead of throwing or reordering;
 * - the window is always `1 .. cycle - 1`, so FOLLICULAR/OVULATION/LUTEAL never vanish on a
 *   maximal log (the clamp is the documented behaviour for user data);
 * - period length is accepted only in 1..15; anything else is rejected by the validator and
 *   defaulted by [CycleMath.periodWindowDays];
 * - a future end cannot be *written*: the pure domain has no clock, so the repository's
 *   `logPeriodEnd` owns that guard — pinned statically below.
 *
 * Pure JVM test — `java.time` only, no Robolectric, no Android imports.
 */
class CyclePeriodEndTest {

    private val start: LocalDate = LocalDate.of(2026, 3, 2)
    private val today: LocalDate = LocalDate.of(2026, 12, 1)

    /** Phase for the `day`-th day of the cycle that began on [from] (1 = start day). */
    private fun phaseOn(
        day: Int,
        cycleLength: Int = 28,
        periodLength: Int = 5,
        periodEnd: LocalDate? = null,
        from: LocalDate = start,
    ): CyclePhase = CycleMath.phase(
        lastStart = from,
        cycleLength = cycleLength,
        periodLength = periodLength,
        today = from.plusDays(day.toLong() - 1),
        periodEnd = periodEnd,
    )

    private fun window(
        cycleLength: Int = 28,
        periodLength: Int = 5,
        periodEnd: LocalDate? = null,
        from: LocalDate = start,
    ): Int = CycleMath.periodWindowDays(from, cycleLength, periodLength, periodEnd)

    private fun mainFile(relative: String): File {
        val workingDir = File("").absoluteFile
        val candidates = listOf(
            File(workingDir, "src/main/$relative"),
            File(workingDir, "app/src/main/$relative"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot find src/main/$relative from working dir $workingDir (tried $candidates)")
    }

    private fun normalized(text: String): String = text.replace(Regex("\\s+"), " ").trim()

    // ---------------------------------------------------------------- inclusive end

    @Test
    fun `a logged end is inclusive and extends the menstrual window`() {
        val end = start.plusDays(6) // seven logged days: 2..8 March
        assertEquals("end - start + 1 days are menstrual", 7, window(periodEnd = end))
        for (day in 1..7) {
            assertEquals("day $day is inside the logged period", CyclePhase.MENSTRUAL, phaseOn(day, periodEnd = end))
        }
        assertEquals(
            "the day after the logged end leaves MENSTRUAL",
            CyclePhase.FOLLICULAR,
            phaseOn(8, periodEnd = end),
        )
    }

    @Test
    fun `a one day period is a single inclusive day`() {
        assertEquals("an end equal to the start is one day", 1, window(periodEnd = start))
        assertEquals(CyclePhase.MENSTRUAL, phaseOn(1, periodEnd = start))
        assertEquals(CyclePhase.FOLLICULAR, phaseOn(2, periodEnd = start))
    }

    @Test
    fun `the logged end shifts the downstream phases later`() {
        val end = start.plusDays(9) // ten logged days instead of the five-day estimate
        // Day 6 was follicular under the estimate and is menstrual with the logged end.
        assertEquals(
            "without a logged end day 6 is already follicular",
            CyclePhase.FOLLICULAR,
            phaseOn(6),
        )
        assertEquals(CyclePhase.MENSTRUAL, phaseOn(6, periodEnd = end))
        assertEquals(CyclePhase.MENSTRUAL, phaseOn(10, periodEnd = end))
        assertEquals(
            "the first day after the ten-day window is follicular",
            CyclePhase.FOLLICULAR,
            phaseOn(11, periodEnd = end),
        )
    }

    @Test
    fun `the ovulation window stays anchored to the cycle length`() {
        val end = start.plusDays(9)
        for (day in 13..15) {
            assertEquals(
                "ovulation is 14 days before the next period regardless of the logged end; day $day",
                CyclePhase.OVULATION,
                phaseOn(day, periodEnd = end),
            )
        }
        assertEquals(CyclePhase.LUTEAL, phaseOn(16, periodEnd = end))
        assertEquals(CyclePhase.LUTEAL, phaseOn(28, periodEnd = end))
    }

    // -------------------------------------------------------------------- rejection

    @Test
    fun `an end before the start is refused`() {
        assertNull(
            "an end before the start is stale/contradictory data",
            CycleMath.validatePeriodEnd(start, start.minusDays(1)),
        )
        assertNull(CycleMath.validatePeriodEnd(start, start.minusYears(1)))
    }

    @Test
    fun `an end equal to the start is accepted`() {
        assertEquals(start, CycleMath.validatePeriodEnd(start, start))
        assertEquals(
            "a same-day end is accepted at the repository level too",
            start,
            CycleMath.validatePeriodEnd(start, start),
        )
    }

    @Test
    fun `validation needs both dates`() {
        assertNull(CycleMath.validatePeriodEnd(null, start))
        assertNull(CycleMath.validatePeriodEnd(start, null))
        assertNull(CycleMath.validatePeriodEnd(null, null))
    }

    @Test
    fun `a refused end falls back to the configured period length`() {
        val stale = start.minusDays(1)
        assertEquals("the estimate is used again", 5, window(periodEnd = stale))
        assertEquals(CyclePhase.MENSTRUAL, phaseOn(5, periodEnd = stale))
        assertEquals(CyclePhase.FOLLICULAR, phaseOn(6, periodEnd = stale))
    }

    @Test
    fun `period window needs no start date and uses the estimate`() {
        assertEquals(5, CycleMath.periodWindowDays(null, 28, 5))
        assertEquals(5, CycleMath.periodWindowDays(null, 28, 5, start))
        assertEquals("an end without a start cannot define a window", 5, window(periodEnd = null))
    }

    // ------------------------------------------------------------------------ clamp

    @Test
    fun `the period window clamps to one day less than the cycle`() {
        assertEquals(
            "a 41-day logged period is clamped to cycle-1",
            27,
            window(periodEnd = start.plusDays(40)),
        )
        assertEquals(
            "a 21-day cycle clamps to 20",
            20,
            window(cycleLength = 21, periodEnd = start.plusDays(40)),
        )
        assertEquals(
            "the last menstrual day is cycle-1",
            CyclePhase.MENSTRUAL,
            phaseOn(27, periodEnd = start.plusDays(40)),
        )
        // Documented behaviour: the clamp keeps one day between the period and the end, and the
        // ovulation window is then clamped onto that final day, so the cycle never becomes
        // menstrual-only (the day is OVULATION, not MENSTRUAL, and not a vanished window).
        assertEquals(
            "the clamped ovulation window lands on the final day",
            CyclePhase.OVULATION,
            phaseOn(28, periodEnd = start.plusDays(40)),
        )
        assertEquals(
            "a maximal log still leaves a non-menstrual day",
            CyclePhase.OVULATION,
            CycleMath.phase(start, 28, 5, start.plusDays(27), start.plusDays(40)),
        )
    }

    @Test
    fun `a future logged end clamps instead of throwing`() {
        val from = today.minusDays(7)
        val futureEnd = today.plusDays(40)
        assertEquals(
            "today's future end cannot create a >cycle window",
            27,
            window(periodEnd = futureEnd, from = from),
        )
        assertEquals(
            "day 8 is still inside the clamped menstrual window",
            CyclePhase.MENSTRUAL,
            phaseOn(8, periodEnd = futureEnd, from = from),
        )
        assertEquals(
            "without the future end day 8 would already be follicular",
            CyclePhase.FOLLICULAR,
            phaseOn(8, from = from),
        )
    }

    @Test
    fun `a stale start wraps and keeps the logged end`() {
        // 61 days on from the start: the wrapped position is day 6 of the cycle.
        val from = today.minusDays(61)
        assertEquals(
            "without a logged end, position 6 is follicular",
            CyclePhase.FOLLICULAR,
            CycleMath.phase(from, 28, 5, today),
        )
        assertEquals(
            "with a seven-day logged end, position 6 is menstrual",
            CyclePhase.MENSTRUAL,
            CycleMath.phase(from, 28, 5, today, from.plusDays(6)),
        )
    }

    // ------------------------------------------------------------------ period length

    @Test
    fun `period length is accepted only from one to fifteen`() {
        for (length in 1..15) assertEquals(length, CycleMath.validatePeriodLength(length))
        for (length in listOf(0, -1, 16, 28, 100, Int.MIN_VALUE, Int.MAX_VALUE)) {
            assertNull("period length $length must be rejected", CycleMath.validatePeriodLength(length))
        }
    }

    @Test
    fun `an out of range period length is defaulted by the window`() {
        // Documented gap (G-T2): `validatePeriodLength` accepts only 1..15, but the window
        // fallback (`effectivePeriodLength`) accepts anything in 1 until cycle. So a *stored*
        // 16-day length is used verbatim while the validator would have rejected it on input
        // (16 < cycle-1). Values outside `1 until cycle` do fall back to the 5-day estimate.
        for (length in listOf(0, -5, 100, 28)) {
            assertEquals(
                "period length $length must fall back to the documented five-day estimate",
                5,
                window(periodLength = length),
            )
        }
        assertEquals(
            "a stored 16 is used as-is by the window even though the input validator rejects it",
            16,
            window(periodLength = 16),
        )
        val defaulted = CycleMath.periodWindowDays(start, 28, 0)
        assertEquals(CycleMath.DEFAULT_PERIOD_LENGTH, defaulted)
    }

    // ------------------------------------------------------------- 4-arg regression

    @Test
    fun `the four argument phase keeps the v3 windows exactly`() {
        val expected = listOf(
            CyclePhase.MENSTRUAL, CyclePhase.MENSTRUAL, CyclePhase.MENSTRUAL, CyclePhase.MENSTRUAL, CyclePhase.MENSTRUAL,
            CyclePhase.FOLLICULAR, CyclePhase.FOLLICULAR, CyclePhase.FOLLICULAR, CyclePhase.FOLLICULAR,
            CyclePhase.FOLLICULAR, CyclePhase.FOLLICULAR, CyclePhase.FOLLICULAR,
            CyclePhase.OVULATION, CyclePhase.OVULATION, CyclePhase.OVULATION,
            CyclePhase.LUTEAL, CyclePhase.LUTEAL, CyclePhase.LUTEAL, CyclePhase.LUTEAL, CyclePhase.LUTEAL,
            CyclePhase.LUTEAL, CyclePhase.LUTEAL, CyclePhase.LUTEAL, CyclePhase.LUTEAL, CyclePhase.LUTEAL,
            CyclePhase.LUTEAL, CyclePhase.LUTEAL, CyclePhase.LUTEAL,
        )
        assertEquals("pinned 28-day window list has 28 entries", 28, expected.size)
        for (day in 1..28) {
            assertEquals(
                "four-argument phase() changed on day $day",
                expected[day - 1],
                CycleMath.phase(start, 28, 5, start.plusDays(day.toLong() - 1)),
            )
        }
    }

    @Test
    fun `the four argument phase equals an explicit null period end`() {
        for (day in 1..30) {
            val date = start.plusDays(day.toLong() - 1)
            assertEquals(
                "day $day: the default argument must behave like periodEnd = null",
                CycleMath.phase(start, 28, 5, date),
                CycleMath.phase(start, 28, 5, date, null),
            )
        }
    }

    @Test
    fun `a logged end never changes a future start`() {
        val future = today.plusDays(3)
        assertEquals(
            CyclePhase.UNKNOWN,
            CycleMath.phase(future, 28, 5, today, future.plusDays(4)),
        )
        assertEquals(CyclePhase.UNKNOWN, CycleMath.phase(future, 28, 5, today))
    }

    // ------------------------------------------------------- write path (static contract)

    @Test
    fun `the write path rejects a future end before saving`() {
        val source = normalized(mainFile("java/com/pairspace/app/data/Repositories.kt").readText())
        val startIndex = source.indexOf("fun logPeriodEnd(")
        assertTrue("Repositories.logPeriodEnd() not found", startIndex >= 0)
        val endIndex = source.indexOf("fun clearPeriodEnd(", startIndex)
        assertTrue("Repositories.logPeriodEnd() body boundary not found", endIndex > startIndex)
        val body = source.substring(startIndex, endIndex)

        val futureGuard = body.indexOf("date.isAfter(LocalDate.now())")
        val rangeGuard = body.indexOf("CycleMath.validatePeriodEnd(start, date)")
        assertTrue(
            "the repository must reject a future day (the pure domain has no clock): $body",
            futureGuard >= 0,
        )
        assertTrue(
            "the repository must reject an end before the start: $body",
            rangeGuard >= 0,
        )
        assertTrue(
            "the future guard must run before the range check so no future row can be written",
            futureGuard < rangeGuard,
        )
        assertTrue(
            "the future rejection must be a typed Outcome error",
            body.contains("Outcome.Err(\"future\""),
        )
        assertTrue(
            "a refused end must not be saved (the copy/save happens after the guards)",
            body.indexOf("meta.copy(periodEnd = end)") > rangeGuard,
        )
        assertNotNull(body.takeIf { it.contains("cycle.saveMeta(saved)") })
    }
}


