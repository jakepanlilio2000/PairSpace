// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.Capsule
import com.pairspace.app.domain.CapsuleLock
import com.pairspace.app.domain.CapsuleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * Pure JVM tests for the time-capsule lock (roadmap F8).
 *
 * The promise is "date-first, instant-second": the local unlock date is the authority and the
 * cached instant can only make an unlock late, never early. Leap days and two timezones are
 * covered because that is where a naive `ms / 86_400_000` implementation breaks.
 */
class CapsuleLockTest {

    private val singapore: ZoneId = ZoneId.of("Asia/Singapore")
    private val utc: ZoneId = ZoneId.of("UTC")

    private fun capsule(
        unlockDate: LocalDate,
        createdAt: Long = 0L,
        openedAtMs: Long? = null,
    ): Capsule = Capsule(
        id = "c1",
        title = "For us",
        letter = "A private letter",
        unlockDate = unlockDate,
        unlockAtMs = CapsuleLock.unlockInstantMs(unlockDate, singapore),
        unlockZone = singapore.id,
        createdAt = createdAt,
        openedAtMs = openedAtMs,
    )

    // ------------------------------------------------------------------- instants

    @Test
    fun `the unlock instant is the start of that local date`() {
        val date = LocalDate.of(2026, 1, 1)
        assertEquals(date.atStartOfDay(singapore).toInstant().toEpochMilli(), CapsuleLock.unlockInstantMs(date, singapore))
        assertEquals(
            "the same date unlocks 8 hours later in UTC than in UTC+8",
            8L * 3_600_000L,
            CapsuleLock.unlockInstantMs(date, utc) - CapsuleLock.unlockInstantMs(date, singapore),
        )
        assertEquals(
            "two zones disagree about the same wall date",
            false,
            CapsuleLock.unlockInstantMs(date, utc) == CapsuleLock.unlockInstantMs(date, singapore),
        )
    }

    @Test
    fun `a leap day unlocks on its own date and not a day earlier`() {
        val leap = LocalDate.of(2028, 2, 29)
        val capsule = capsule(leap)
        val instant = CapsuleLock.unlockInstantMs(leap, singapore)
        assertFalse("the day before is still sealed", CapsuleLock.canOpen(capsule, LocalDate.of(2028, 2, 28), instant, singapore))
        assertFalse(
            "on the unlock date but before the instant it is still sealed",
            CapsuleLock.canOpen(capsule, leap, instant - 1L, singapore),
        )
        assertTrue("the leap day itself opens at its first instant", CapsuleLock.canOpen(capsule, leap, instant, singapore))
        assertEquals(1L, CapsuleLock.daysRemaining(capsule, LocalDate.of(2028, 2, 28)))
        // The validation window accepts a one-day lock onto a leap day and rejects a same-day one.
        assertEquals(leap, CapsuleLock.validateUnlockDate(LocalDate.of(2028, 2, 28), leap))
        assertNull(CapsuleLock.validateUnlockDate(leap, leap))
    }

    // ---------------------------------------------------------------------- gates

    @Test
    fun `canOpen requires the date the instant and the creation time`() {
        val date = LocalDate.of(2026, 6, 1)
        val instant = CapsuleLock.unlockInstantMs(date, singapore)
        val capsule = capsule(date, createdAt = 1_000L)
        assertFalse("before the date", CapsuleLock.canOpen(capsule, LocalDate.of(2026, 5, 31), instant, singapore))
        assertFalse("on the date but before the instant", CapsuleLock.canOpen(capsule, date, instant - 1, singapore))
        assertTrue("date + instant + created", CapsuleLock.canOpen(capsule, date, instant, singapore))
        assertTrue("an already opened capsule stays readable", CapsuleLock.canOpen(capsule.copy(openedAtMs = 5L), LocalDate.of(2026, 1, 1), 0L, singapore))

        // Isolate the clock-rollback rule: the date has arrived and the instant has passed, but the
        // device clock is still before the capsule was created.
        val early = capsule(LocalDate.of(1970, 1, 2), createdAt = 100_000_000L)
        assertFalse(
            "a clock rolled back before creation never opens the capsule",
            CapsuleLock.canOpen(early, LocalDate.of(1970, 1, 2), 90_000_000L, utc),
        )
    }

    @Test
    fun `state reports sealed due and opened`() {
        val date = LocalDate.of(2026, 6, 1)
        val instant = CapsuleLock.unlockInstantMs(date, singapore)
        val sealed = capsule(date)
        assertEquals(CapsuleState.SEALED, CapsuleLock.state(sealed, LocalDate.of(2026, 5, 31), instant, singapore))
        assertEquals(CapsuleState.DUE, CapsuleLock.state(sealed, date, instant, singapore))
        assertEquals(
            CapsuleState.OPENED,
            CapsuleLock.state(sealed.copy(openedAtMs = 1L), date, instant + 10, singapore),
        )
    }

    @Test
    fun `days remaining is a calendar difference and never negative`() {
        val date = LocalDate.of(2026, 6, 10)
        val capsule = capsule(date)
        assertEquals(10L, CapsuleLock.daysRemaining(capsule, LocalDate.of(2026, 5, 31)))
        assertEquals(0L, CapsuleLock.daysRemaining(capsule, date))
        assertEquals("an overdue capsule reports zero, not minus", 0L, CapsuleLock.daysRemaining(capsule, LocalDate.of(2026, 7, 1)))
        assertEquals(1L, CapsuleLock.daysRemaining(capsule, date.minusDays(1)))
    }

    // ------------------------------------------------------------------ validation

    @Test
    fun `the lock window is one day to ten years`() {
        val created = LocalDate.of(2026, 6, 15)
        assertNull("same-day is not a capsule", CapsuleLock.validateUnlockDate(created, created))
        assertNull("the past is refused", CapsuleLock.validateUnlockDate(created, created.minusDays(1)))
        assertEquals(created.plusDays(1), CapsuleLock.validateUnlockDate(created, created.plusDays(1)))
        assertEquals(created.plusDays(3_650), CapsuleLock.validateUnlockDate(created, created.plusDays(3_650)))
        assertNull("longer than ten years is refused", CapsuleLock.validateUnlockDate(created, created.plusDays(3_651)))
        assertEquals(1L, CapsuleLock.MIN_LOCK_DAYS)
        assertEquals(3_650L, CapsuleLock.MAX_LOCK_DAYS)
    }

    @Test
    fun `normalisation recomputes the cached instant and never moves the date`() {
        val date = LocalDate.of(2026, 6, 1)
        val broken = capsule(date).copy(unlockAtMs = 123L)
        val normalized = CapsuleLock.normalize(broken, utc)
        assertEquals("the date is authoritative", date, normalized.unlockDate)
        assertEquals(CapsuleLock.unlockInstantMs(date, utc), normalized.unlockAtMs)
        assertEquals("the cached value was wrong", false, normalized.unlockAtMs == 123L)
    }

    @Test
    fun `the sealed preview carries the title and date but never the letter`() {
        val date = LocalDate.of(2026, 6, 1)
        val preview = CapsuleLock.sealedPreview(capsule(date))
        assertEquals("For us", preview.first)
        assertEquals(date, preview.second)
        assertFalse("a sealed read must not include the letter", preview.first.contains("private letter"))
        assertFalse(preview.second.toString().contains("private"))
        assertEquals("the preview is exactly the title and date", "For us" to date, preview)
    }
}
