// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.TimerFormat
import com.pairspace.app.domain.TimerParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Edge coverage for the timer formatting (feature item 8, `domain/Timers.kt`).
 *
 * Contract pinned here (D_FIXES §5 / the header of `Timers.kt`):
 *
 * - `countUp` / `countdown` decompose into days/hours/minutes/seconds with no negative part;
 * - a missing/epoch-zero/past target clamps to zero parts instead of rendering "since 1970";
 * - human labels use **at most two units**, singular only for exactly 1 ("1 second",
 *   "2 seconds", "1 day", "2 days"), and durations over a year stay in days (no month drift);
 * - `dayCountLabel(0) == "0 days"`, `(1) == "1 day"`, `(2) == "2 days"`, negatives clamp.
 *
 * Every fixture starts from a positive epoch millisecond value because both helpers treat a
 * non-positive `nowMs` as "no clock" and return zero parts.
 */
class TimerFormatTest {

    /** 2026-11-30T12:00:00+08:00 — any positive, DST-free instant works for delta arithmetic. */
    private val now = 1_796_020_800_000L

    private fun countUpBy(deltaMs: Long): TimerParts = TimerFormat.countUp(now, now + deltaMs)

    private fun countdownBy(deltaMs: Long): TimerParts = TimerFormat.countdown(now + deltaMs, now)

    private fun humanCountdownBy(deltaMs: Long): String = TimerFormat.humanCountdown(now + deltaMs, now)

    // ------------------------------------------------------------------------ countUp

    @Test
    fun `count up at the same instant is zero`() {
        assertEquals(TimerParts.ZERO, TimerFormat.countUp(now, now))
        assertTrue(TimerFormat.countUp(now, now).isZero)
    }

    @Test
    fun `count up one second and fifty nine seconds`() {
        assertEquals(TimerParts(0L, 0, 0, 1), countUpBy(1_000))
        assertEquals(TimerParts(0L, 0, 0, 59), countUpBy(59_000))
        assertEquals("sub-second remainders must truncate", TimerParts(0L, 0, 0, 59), countUpBy(59_999))
    }

    @Test
    fun `count up sixty seconds is one minute`() {
        assertEquals(TimerParts(0L, 0, 1, 0), countUpBy(60_000))
        assertEquals(TimerParts(0L, 0, 1, 1), countUpBy(61_000))
        assertEquals(TimerParts(0L, 0, 59, 59), countUpBy(3_599_999))
    }

    @Test
    fun `count up one hour`() {
        assertEquals(TimerParts(0L, 1, 0, 0), countUpBy(3_600_000))
        assertEquals(TimerParts(0L, 1, 1, 0), countUpBy(3_660_000))
        assertEquals(TimerParts(0L, 2, 0, 0), countUpBy(7_200_000))
    }

    @Test
    fun `count up 23 hours 59 minutes 59 seconds stays under one day`() {
        val parts = countUpBy(86_399_999)
        assertEquals(0L, parts.days)
        assertEquals(23, parts.hours)
        assertEquals(59, parts.minutes)
        assertEquals(59, parts.seconds)
    }

    @Test
    fun `count up one day and change`() {
        assertEquals(TimerParts(1L, 0, 0, 0), countUpBy(86_400_000))
        assertEquals(TimerParts(1L, 1, 1, 1), countUpBy(86_400_000 + 3_600_000 + 60_000 + 1_000))
        assertEquals(TimerParts(2L, 0, 0, 0), countUpBy(2 * 86_400_000L))
    }

    @Test
    fun `count up 400 days uses days not months`() {
        val parts = countUpBy(400 * 86_400_000L)
        assertEquals(400L, parts.days)
        assertEquals(0, parts.hours)
        assertEquals(0, parts.minutes)
        assertEquals(0, parts.seconds)
        assertEquals("400 days", TimerFormat.humanDuration(parts))
    }

    @Test
    fun `count up invalid or negative inputs clamp to zero`() {
        assertEquals(TimerParts.ZERO, TimerFormat.countUp(-1L, now))
        assertEquals(TimerParts.ZERO, TimerFormat.countUp(0L, 0L))
        assertEquals(TimerParts.ZERO, TimerFormat.countUp(now, 0L))
        // now before from is a clock skew, not "-1 days".
        assertEquals(TimerParts.ZERO, TimerFormat.countUp(now + 10_000, now))
    }

    // ---------------------------------------------------------------------- countdown

    @Test
    fun `countdown of a due or past target is zero`() {
        assertEquals(TimerParts.ZERO, TimerFormat.countdown(now, now))
        assertEquals(TimerParts.ZERO, TimerFormat.countdown(now - 1, now))
        assertEquals(TimerParts.ZERO, TimerFormat.countdown(now - 86_400_000L, now))
        assertEquals(TimerParts.ZERO, TimerFormat.countdown(0L, now))
        assertEquals(TimerParts.ZERO, TimerFormat.countdown(-5L, now))
        assertEquals(TimerParts.ZERO, TimerFormat.countdown(now + 5_000, 0L))
    }

    @Test
    fun `countdown decomposition is exact`() {
        val delta = 2 * 86_400_000L + 3 * 3_600_000L + 4 * 60_000L + 5_000L
        assertEquals(TimerParts(2L, 3, 4, 5), countdownBy(delta))
    }

    @Test
    fun `countdown fifty nine seconds and one minute boundary`() {
        assertEquals(TimerParts(0L, 0, 0, 59), countdownBy(59_000))
        assertEquals(TimerParts(0L, 0, 1, 0), countdownBy(60_000))
        assertEquals(TimerParts(0L, 0, 1, 1), countdownBy(61_000))
    }

    @Test
    fun `countdown near 24 hours stays under one day`() {
        val parts = countdownBy(86_399_999)
        assertEquals(0L, parts.days)
        assertEquals(23, parts.hours)
        assertEquals(59, parts.minutes)
        assertEquals(59, parts.seconds)
    }

    // ------------------------------------------------------------------ human countdown

    @Test
    fun `human countdown singular and plural seconds`() {
        assertEquals("1 second", humanCountdownBy(1_000))
        assertEquals("2 seconds", humanCountdownBy(2_000))
        assertEquals("59 seconds", humanCountdownBy(59_000))
        assertEquals("0 seconds", humanCountdownBy(0))
    }

    @Test
    fun `human countdown singular and plural minutes and hours`() {
        assertEquals("1 minute", humanCountdownBy(60_000))
        assertEquals("2 minutes", humanCountdownBy(120_000))
        assertEquals("1 minute 1 second", humanCountdownBy(61_000))
        assertEquals("1 hour", humanCountdownBy(3_600_000))
        assertEquals("2 hours", humanCountdownBy(7_200_000))
        assertEquals("2 hours 2 minutes", humanCountdownBy(7_320_000))
    }

    @Test
    fun `human countdown day labels`() {
        assertEquals("1 day", humanCountdownBy(86_400_000))
        assertEquals("2 days", humanCountdownBy(2 * 86_400_000L))
        assertEquals("2 days 3 hours", humanCountdownBy(2 * 86_400_000L + 3 * 3_600_000L))
        assertEquals("1 day 1 hour", humanCountdownBy(86_400_000 + 3_600_000))
    }

    @Test
    fun `human countdown prints at most two units`() {
        // 59 minutes 59 seconds: two units, no hours.
        assertEquals("59 minutes 59 seconds", humanCountdownBy(3_599_000))
        // 23:59:59 -> the seconds are dropped from the label, never three units.
        assertEquals("23 hours 59 minutes", humanCountdownBy(86_399_000))
        val label = humanCountdownBy(2 * 86_400_000L + 3 * 3_600_000L + 4 * 60_000L + 5_000L)
        assertEquals("2 days 3 hours", label)
        assertFalse("label must not print seconds when days are shown: $label", label.contains("second"))
    }

    @Test
    fun `human countdown past target is zero seconds not a negative`() {
        assertEquals("0 seconds", TimerFormat.humanCountdown(now - 1, now))
        assertEquals("0 seconds", TimerFormat.humanCountdown(now, now))
        assertFalse(TimerFormat.humanCountdown(now - 1, now).contains("-"))
    }

    @Test
    fun `human countdown epoch zero target is zero not fifty years`() {
        // Defect-3 class regression: a 0 sentinel must not render as ~20 000 days.
        assertEquals("0 seconds", TimerFormat.humanCountdown(0L, now))
    }

    @Test
    fun `human countdown 400 day anniversary`() {
        val delta = 400 * 86_400_000L
        assertEquals("400 days", humanCountdownBy(delta))
        // No month/year unit exists on purpose: one year later + 400 days still counts days.
        assertEquals(400L, TimerFormat.countdown(now + delta, now).days)
    }

    // ------------------------------------------------------------- duration / day labels

    @Test
    fun `human duration formats zero and single units`() {
        assertEquals("0 seconds", TimerFormat.humanDuration(TimerParts.ZERO))
        assertEquals("1 second", TimerFormat.humanDuration(TimerParts(0L, 0, 0, 1)))
        assertEquals("1 minute", TimerFormat.humanDuration(TimerParts(0L, 0, 1, 0)))
        assertEquals("1 hour", TimerFormat.humanDuration(TimerParts(0L, 1, 0, 0)))
        assertEquals("1 day", TimerFormat.humanDuration(TimerParts(1L, 0, 0, 0)))
        assertEquals("59 minutes 59 seconds", TimerFormat.humanDuration(TimerParts(0L, 0, 59, 59)))
        assertEquals("23 hours 59 minutes", TimerFormat.humanDuration(TimerParts(0L, 23, 59, 59)))
        assertEquals("1 day 1 hour", TimerFormat.humanDuration(TimerParts(1L, 1, 0, 0)))
    }

    @Test
    fun `human duration clamps out of range parts`() {
        // A caller-built parts value with hour=99 must not print "99 hours".
        assertEquals("3 days 23 hours", TimerFormat.humanDuration(TimerParts(3L, 99, 0, 0)))
        assertEquals("0 seconds", TimerFormat.humanDuration(TimerParts(-5L, 0, 0, 0)))
    }

    @Test
    fun `day count label singular plural and zero`() {
        assertEquals("0 days", TimerFormat.dayCountLabel(0))
        assertEquals("1 day", TimerFormat.dayCountLabel(1))
        assertEquals("2 days", TimerFormat.dayCountLabel(2))
        assertEquals("400 days", TimerFormat.dayCountLabel(400))
    }

    @Test
    fun `day count label clamps negatives to zero`() {
        assertEquals("0 days", TimerFormat.dayCountLabel(-1))
        assertEquals("0 days", TimerFormat.dayCountLabel(-400))
        assertEquals("0 days", TimerFormat.dayCountLabel(Long.MIN_VALUE))
    }

    @Test
    fun `seconds label is singular only for one`() {
        assertEquals("0 seconds", TimerFormat.secondsLabel(0))
        assertEquals("1 second", TimerFormat.secondsLabel(1))
        assertEquals("2 seconds", TimerFormat.secondsLabel(2))
        assertEquals("0 seconds", TimerFormat.secondsLabel(-3))
    }

    @Test
    fun `timer parts total seconds and zero flag`() {
        assertEquals(0L, TimerParts.ZERO.totalSeconds)
        assertTrue(TimerParts.ZERO.isZero)
        assertEquals(86_400L, TimerParts(1L, 0, 0, 0).totalSeconds)
        assertEquals(172_799L, TimerParts(1L, 23, 59, 59).totalSeconds)
        assertEquals(59L, TimerParts(0L, 0, 0, 59).totalSeconds)
        assertFalse(TimerParts(0L, 0, 0, 1).isZero)
        assertFalse(TimerParts(1L, 0, 0, 0).isZero)
        assertEquals("a negative days value contributes no seconds",
            3_661L, TimerParts(-1L, 1, 1, 1).totalSeconds)
    }
}



