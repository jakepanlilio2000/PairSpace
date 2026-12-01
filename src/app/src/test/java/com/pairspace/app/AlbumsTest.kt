// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.Album
import com.pairspace.app.domain.AlbumItem
import com.pairspace.app.domain.Albums
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * Pure JVM tests for shared albums (roadmap F7).
 *
 * On This Day is the rule most likely to regress: the window is `today ± 1 day`, only years
 * strictly earlier (1..10 back) count, and a 29 February must match the 29 February of the
 * candidate window in a leap year — not "day 60 of the year".
 */
class AlbumsTest {

    private val utc: ZoneId = ZoneId.of("UTC")

    private fun item(
        id: String,
        taken: LocalDate?,
        takenAtMs: Long? = null,
        createdAt: Long = 0L,
    ): AlbumItem = AlbumItem(
        id = id,
        albumId = "a1",
        filePath = "/tmp/$id.jpg",
        takenDay = taken,
        takenAtMs = takenAtMs,
        createdAt = createdAt,
    )

    // -------------------------------------------------------------------- text rules

    @Test
    fun `titles and captions are trimmed capped and null when blank`() {
        assertNull(Albums.normalizeTitle(""))
        assertNull(Albums.normalizeTitle("   "))
        assertEquals("Summer", Albums.normalizeTitle("  Summer  "))
        assertEquals(Albums.TITLE_MAX, Albums.normalizeTitle("x".repeat(200))?.length)

        assertNull(Albums.normalizeCaption(" "))
        assertEquals("At the beach", Albums.normalizeCaption("  At the beach  "))
        assertEquals(Albums.CAPTION_MAX, Albums.normalizeCaption("c".repeat(500))?.length)
        assertEquals(80, Albums.TITLE_MAX)
        assertEquals(200, Albums.CAPTION_MAX)
    }

    @Test
    fun `an item day is read in the caller's zone and clamped at the epoch`() {
        assertEquals(LocalDate.of(1970, 1, 1), Albums.itemDay(0L, utc))
        assertEquals("a negative timestamp is clamped", LocalDate.of(1970, 1, 1), Albums.itemDay(-1L, utc))
        // 1970-01-01T23:00Z is already 1970-01-02 in UTC+1.
        val late = 23L * 3_600_000L
        assertEquals(LocalDate.of(1970, 1, 2), Albums.itemDay(late, ZoneId.of("Europe/Berlin")))
    }

    // ---------------------------------------------------------------------- window

    @Test
    fun `the window includes today by default and widens symmetrically`() {
        val today = LocalDate.of(2026, 6, 15)
        assertEquals(listOf(today), Albums.window(today, windowDays = 0))
        assertEquals(listOf(today.minusDays(1), today, today.plusDays(1)), Albums.window(today))
        assertEquals(
            listOf(today.minusDays(2), today.minusDays(1), today, today.plusDays(1), today.plusDays(2)),
            Albums.window(today, windowDays = 2),
        )
        assertEquals("a negative window is today only", listOf(today), Albums.window(today, windowDays = -3))
        assertEquals(1, Albums.ON_THIS_DAY_WINDOW_DAYS)
        assertEquals(10, Albums.ON_THIS_DAY_YEARS_BACK)
    }

    // ------------------------------------------------------------------ on this day

    @Test
    fun `on this day needs an earlier year in the one-day window`() {
        val today = LocalDate.of(2026, 6, 15)
        assertTrue("same month/day one year back", Albums.isOnThisDay(LocalDate.of(2025, 6, 15), today))
        assertTrue("the day before also counts", Albums.isOnThisDay(LocalDate.of(2025, 6, 14), today))
        assertTrue("the day after also counts", Albums.isOnThisDay(LocalDate.of(2025, 6, 16), today))
        assertFalse("two days before is outside the window", Albums.isOnThisDay(LocalDate.of(2025, 6, 13), today))
        assertFalse("today's own date is not a memory", Albums.isOnThisDay(today, today))
        assertFalse("a later date is not a memory", Albums.isOnThisDay(today.plusDays(1), today))
        assertFalse("more than ten years back is ignored", Albums.isOnThisDay(LocalDate.of(2015, 6, 15), today))
        assertTrue("exactly ten years back is allowed", Albums.isOnThisDay(LocalDate.of(2016, 6, 15), today))
        assertFalse("a missing day never matches", Albums.isOnThisDay(null, today))
        assertFalse("year zero is not a memory", Albums.isOnThisDay(LocalDate.of(2026, 6, 14).minusDays(0), today))
    }

    @Test
    fun `a leap day matches the leap window but not a non-leap one`() {
        val leapToday = LocalDate.of(2028, 3, 1) // 2028 is a leap year: Feb 29 exists in the window
        assertTrue(
            "2024-02-29 is On This Day on 2028-03-01",
            Albums.isOnThisDay(LocalDate.of(2024, 2, 29), leapToday),
        )
        val plainToday = LocalDate.of(2026, 3, 1) // no Feb 29 in 2026
        assertFalse(
            "without a leap day in the window the 29th does not match",
            Albums.isOnThisDay(LocalDate.of(2024, 2, 29), plainToday),
        )
        assertTrue(
            "a 29 February can be On This Day on 29 February",
            Albums.isOnThisDay(LocalDate.of(2024, 2, 29), LocalDate.of(2028, 2, 29)),
        )
        assertFalse("March 1 is not February 29", Albums.isOnThisDay(LocalDate.of(2024, 2, 29), LocalDate.of(2026, 3, 1)))
    }

    @Test
    fun `the on-this-day list falls back to the timestamp and sorts newest first`() {
        val today = LocalDate.of(2026, 6, 15)
        val items = listOf(
            item("timestamp-only", taken = null, takenAtMs = 1_700_000_000_000L), // 2023-11-14, not matching
            item("older", taken = LocalDate.of(2024, 6, 15), takenAtMs = 100L),
            item("newer", taken = LocalDate.of(2025, 6, 14), takenAtMs = 200L),
            item("same-year", taken = LocalDate.of(2026, 6, 15), takenAtMs = 300L),
        )
        val result = Albums.onThisDay(items, today, utc, yearsBack = 10)
        assertEquals(listOf("newer", "older"), result.map { it.id })
        assertEquals(
            "a one-year window keeps only the one-year item",
            listOf("newer"),
            Albums.onThisDay(items, today, utc, yearsBack = 1).map { it.id },
        )
    }

    // ------------------------------------------------------------------ month buckets

    @Test
    fun `month buckets are newest month first and newest item first`() {
        val items = listOf(
            item("jan", taken = LocalDate.of(2025, 1, 5), takenAtMs = 10L),
            item("jun-old", taken = LocalDate.of(2025, 6, 1), takenAtMs = 20L),
            item("jun-new", taken = LocalDate.of(2025, 6, 20), takenAtMs = 30L),
            item("undated", taken = null, takenAtMs = null),
        )
        val buckets = Albums.bucketByMonth(items, utc)
        assertEquals(
            listOf(YearMonth.of(2025, 6), YearMonth.of(2025, 1)),
            buckets.keys.toList(),
        )
        assertEquals(listOf("jun-new", "jun-old"), buckets.getValue(YearMonth.of(2025, 6)).map { it.id })
        assertEquals(listOf("jan"), buckets.getValue(YearMonth.of(2025, 1)).map { it.id })
        assertTrue("an item with no date is not bucketed", buckets.values.flatten().none { it.id == "undated" })
    }

    // ------------------------------------------------------------------------ cover

    @Test
    fun `the cover is the explicit item when it exists and the newest otherwise`() {
        val items = listOf(
            item("old", taken = LocalDate.of(2025, 1, 1), takenAtMs = 1L),
            item("new", taken = LocalDate.of(2025, 2, 1), takenAtMs = 2L),
        )
        val album = Album("a1", "Album", coverItemId = "old")
        assertEquals("old", Albums.coverFor(album, items)?.id)
        assertEquals("new", Albums.coverFor(album.copy(coverItemId = "gone"), items)?.id)
        assertNull("an empty album has no cover", Albums.coverFor(album, emptyList()))
        assertEquals("sortNewest orders by taken time", listOf("new", "old"), Albums.sortNewest(items).map { it.id })
    }

    @Test
    fun `capacity is pinned at five hundred items`() {
        assertEquals(500, Albums.MAX_ITEMS_PER_ALBUM)
        assertFalse(Albums.atCapacity(499))
        assertTrue(Albums.atCapacity(500))
        assertTrue(Albums.atCapacity(900))
    }
}
