// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.core.TimeFmt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * Regression cover for audit D-11 / D-29 and defect #3 ("Last seen 20787d ago").
 *
 * `TimeFmt` reads `ZoneId.systemDefault()`, so every fixture below is derived from the
 * local zone instead of hard-coded UTC millis. The relative() cases never depend on the
 * zone at all: they are pure delta arithmetic.
 */
class TimeFmtTest {

    private val zone: ZoneId = ZoneId.systemDefault()

    /** Noon today, so no fixture can accidentally land on a DST boundary at midnight. */
    private val now: Long = at(TimeFmt.today(), 12, 0)

    private fun at(date: LocalDate, hour: Int, minute: Int): Long =
        date.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun monthShort(date: LocalDate): String =
        date.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }

    private fun olderLabel(date: LocalDate): String =
        "${date.dayOfMonth} ${monthShort(date)} ${date.year}"

    // ---------------------------------------------------------------- relative

    @Test
    fun `relative under one minute is just now`() {
        assertEquals("just now", TimeFmt.relative(now, now))
        assertEquals("just now", TimeFmt.relative(now - 1, now))
        assertEquals("just now", TimeFmt.relative(now - 59_999, now))
    }

    @Test
    fun `relative minute boundary is exact`() {
        assertEquals("1m ago", TimeFmt.relative(now - 60_000, now))
        assertEquals("1m ago", TimeFmt.relative(now - 119_999, now))
        assertEquals("2m ago", TimeFmt.relative(now - 120_000, now))
    }

    @Test
    fun `relative 59 minutes does not roll into hours`() {
        assertEquals("58m ago", TimeFmt.relative(now - 3_539_999, now))
        assertEquals("59m ago", TimeFmt.relative(now - 3_540_000, now))
        assertEquals("59m ago", TimeFmt.relative(now - 3_599_999, now))
    }

    @Test
    fun `relative 60 minutes is one hour`() {
        assertEquals("1h ago", TimeFmt.relative(now - 3_600_000, now))
        assertEquals("2h ago", TimeFmt.relative(now - 7_200_000, now))
    }

    @Test
    fun `relative 23 hours stays in hours and 24 hours is one day`() {
        assertEquals("23h ago", TimeFmt.relative(now - 86_399_999, now))
        assertEquals("1d ago", TimeFmt.relative(now - 86_400_000, now))
        assertEquals("2d ago", TimeFmt.relative(now - 2 * 86_400_000L, now))
        assertEquals("1d ago", TimeFmt.relative(now - 47 * 3_600_000L, now))
    }

    @Test
    fun `relative future delta is clamped to just now`() {
        assertEquals("just now", TimeFmt.relative(now + 5_000, now))
        assertEquals("just now", TimeFmt.relative(now + 86_400_000L, now))
    }

    /**
     * Audit defect #3: an unset `lastSeenMs` (0) rendered as "20787d ago".
     * This test pins the pure function's arithmetic; the UI must guard the 0 sentinel.
     */
    @Test
    fun `relative epoch zero reproduces the documented 20787 days symptom`() {
        val twentyThousandDays = 86_400_000L * 20_787
        assertEquals("20787d ago", TimeFmt.relative(0, twentyThousandDays))
    }

    // ---------------------------------------------------------------- humanDay

    @Test
    fun `human day names today and yesterday`() {
        val today = TimeFmt.today()
        assertEquals("Today", TimeFmt.humanDay(TimeFmt.startOfDayMs(today)))
        assertEquals("Yesterday", TimeFmt.humanDay(TimeFmt.startOfDayMs(today.minusDays(1))))
    }

    @Test
    fun `human day older than yesterday prints the calendar date`() {
        val older = TimeFmt.today().minusDays(2)
        val label = TimeFmt.humanDay(TimeFmt.startOfDayMs(older))
        assertEquals(olderLabel(older), label)
        assertTrue("single-digit day must not be zero padded, was $label", !label.startsWith("0"))
    }

    @Test
    fun `human day epoch zero prints the 1970 date instead of today`() {
        // The epoch-0 sentinel renders as 1 Jan 1970 in Asia/Singapore; assert the real
        // formatted value for whatever zone the JVM runs in.
        val epochDate = TimeFmt.toDate(0)
        assertEquals(olderLabel(epochDate), TimeFmt.humanDay(0))
        assertEquals(1970, epochDate.year)
    }

    // ----------------------------------------------------------- shortTimestamp

    @Test
    fun `short timestamp for today prints hours and minutes only`() {
        val today = TimeFmt.today()
        assertEquals("14:32", TimeFmt.shortTimestamp(at(today, 14, 32)))
        assertEquals("09:05", TimeFmt.shortTimestamp(at(today, 9, 5)))
    }

    @Test
    fun `short timestamp within a week prints weekday and time`() {
        val sixDaysAgo = TimeFmt.today().minusDays(6)
        val weekday = sixDaysAgo.dayOfWeek.name.take(3).lowercase().replaceFirstChar { it.uppercase() }
        assertEquals("$weekday 14:32", TimeFmt.shortTimestamp(at(sixDaysAgo, 14, 32)))
    }

    @Test
    fun `short timestamp seven days ago uses the date branch`() {
        val sevenDaysAgo = TimeFmt.today().minusDays(7)
        val label = TimeFmt.shortTimestamp(at(sevenDaysAgo, 14, 32))
        assertEquals("${sevenDaysAgo.dayOfMonth} ${monthShort(sevenDaysAgo)}", label)
        assertFalse("date branch must not print a time, was $label", label.contains(":"))
    }

    // -------------------------------------------------------------- date maths

    @Test
    fun `iso date formats yyyy-MM-dd`() {
        assertEquals("2024-02-10", TimeFmt.isoDate(LocalDate.of(2024, 2, 10)))
        assertEquals("2026-11-30", TimeFmt.isoDate(LocalDate.of(2026, 11, 30)))
    }

    @Test
    fun `parse date accepts iso dates only`() {
        assertEquals(LocalDate.of(2024, 2, 10), TimeFmt.parseDateOrNull("2024-02-10"))
        assertEquals(LocalDate.of(2024, 2, 29), TimeFmt.parseDateOrNull("2024-02-29"))
    }

    @Test
    fun `parse date rejects blank and junk input`() {
        assertNull(TimeFmt.parseDateOrNull(null))
        assertNull(TimeFmt.parseDateOrNull(""))
        assertNull(TimeFmt.parseDateOrNull("   "))
        assertNull(TimeFmt.parseDateOrNull("2024-13-01"))
        assertNull(TimeFmt.parseDateOrNull("2024-02-30"))
        assertNull(TimeFmt.parseDateOrNull("10/02/2024"))
        assertNull(TimeFmt.parseDateOrNull("2024-2-1T00:00"))
    }

    @Test
    fun `start of day and to date round trip`() {
        val dates = listOf(
            LocalDate.of(2024, 2, 10),
            LocalDate.of(2024, 2, 29),
            LocalDate.of(1970, 1, 1),
            LocalDate.of(2026, 12, 31),
        )
        for (date in dates) {
            val millis = TimeFmt.startOfDayMs(date)
            assertEquals("round trip failed for $date", date, TimeFmt.toDate(millis))
            assertTrue("startOfDayMs must not be after the following midnight for $date",
                millis < TimeFmt.startOfDayMs(date.plusDays(1)))
        }
    }

    @Test
    fun `today matches the local calendar date`() {
        assertEquals(LocalDate.now(zone), TimeFmt.today())
    }
}


