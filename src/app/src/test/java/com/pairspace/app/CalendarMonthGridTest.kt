// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.Memory
import com.pairspace.app.domain.Story
import com.pairspace.app.features.memories.CalendarGrid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Month-grid contract for the memory calendar (content `G3.4`, `CalendarGrid.kt`).
 *
 * The grid is pure arithmetic on `java.time`, so the correctness properties the screen depends on
 * are pinned here: a whole number of weeks (`size % 7 == 0`), correct month lengths for February
 * in leap/common years and the 30/31-day months, Dec↔Jan rollover, locale-relative leading
 * padding, and one summary per day (memories + the gap-2 story overlay).
 *
 * Pure JVM test — no Android imports.
 */
class CalendarMonthGridTest {

    private fun memoriesOf(vararg entries: Memory): List<Memory> = entries.toList()

    private fun memory(id: String, date: LocalDate, photos: List<String> = emptyList()): Memory =
        Memory(id = id, title = "Memory $id", date = date, authorId = "me", photoUris = photos)

    private fun story(id: String, at: LocalDate, photoUri: String? = null): Story =
        Story(
            id = id,
            text = "Story $id",
            photoUri = photoUri,
            authorId = "me",
            createdAt = at.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
        )

    private fun cells(
        year: Int,
        month: Int,
        firstDayOfWeek: DayOfWeek = DayOfWeek.MONDAY,
        memories: List<Memory> = emptyList(),
        stories: List<Story> = emptyList(),
        zone: ZoneId = ZoneOffset.UTC,
    ) = CalendarGrid.cells(year, month, firstDayOfWeek, memories, stories, zone)

    private fun nonNullDates(cells: List<CalendarGrid.Cell>): List<LocalDate> =
        cells.mapNotNull { it.date }

    // ------------------------------------------------------------------ month lengths

    @Test
    fun `february in a leap year has twenty nine days`() {
        val grid = cells(2028, 2)
        assertEquals(29, nonNullDates(grid).size)
        assertEquals(29, YearMonth.of(2028, 2).lengthOfMonth())
        assertEquals("the grid must be whole weeks", 0, grid.size % 7)
    }

    @Test
    fun `february in a common year has twenty eight days`() {
        assertEquals(28, nonNullDates(cells(2026, 2)).size)
        assertEquals(28, nonNullDates(cells(2100, 2)).size) // 2100 is not a leap year
    }

    @Test
    fun `thirty and thirty one day months keep their length`() {
        for ((month, days) in listOf(1 to 31, 3 to 31, 4 to 30, 5 to 31, 6 to 30, 9 to 30, 11 to 30, 12 to 31)) {
            val grid = cells(2026, month)
            assertEquals("month $month must render $days days", days, nonNullDates(grid).size)
            assertEquals(0, grid.size % 7)
        }
    }

    @Test
    fun `every month of a leap year is a whole number of weeks`() {
        for (month in 1..12) {
            val grid = cells(2028, month)
            assertEquals("2028-$month is not whole weeks", 0, grid.size % 7)
            assertEquals(
                "2028-$month must render every day",
                YearMonth.of(2028, month).lengthOfMonth(),
                nonNullDates(grid).size,
            )
            val dates = nonNullDates(grid)
            assertEquals("the dates must be ascending", dates.sorted(), dates)
            assertEquals("the first date is day one", 1, dates.first().dayOfMonth)
        }
    }

    // --------------------------------------------------------------------- padding

    @Test
    fun `leading padding matches the weekday of the first day`() {
        // 1 Feb 2026 is a Sunday: Monday-first leaves six blanks, Sunday-first none.
        assertEquals(6, CalendarGrid.firstDayIndex(2026, 2, DayOfWeek.MONDAY))
        assertEquals(0, CalendarGrid.firstDayIndex(2026, 2, DayOfWeek.SUNDAY))

        for (firstDay in listOf(DayOfWeek.MONDAY, DayOfWeek.SUNDAY, DayOfWeek.SATURDAY)) {
            val grid = cells(2026, 2, firstDayOfWeek = firstDay)
            val expected = CalendarGrid.firstDayIndex(2026, 2, firstDay)
            for (index in 0 until expected) {
                assertNull("cell $index must be leading padding", grid[index].date)
                assertEquals(0, grid[index].memoryCount)
            }
            assertEquals(LocalDate.of(2026, 2, 1), grid[expected].date)
        }
    }

    @Test
    fun `trailing padding completes the last week`() {
        val grid = cells(2026, 4) // 30 April days; Monday-first starts on a Wednesday.
        assertEquals(0, grid.size % 7)
        val firstDate = grid.indexOfFirst { it.date != null }
        val lastDate = grid.indexOfLast { it.date != null }
        assertEquals(LocalDate.of(2026, 4, 30), grid[lastDate].date)
        for (index in lastDate + 1 until grid.size) {
            assertNull("cell $index must be trailing padding", grid[index].date)
        }
        assertEquals(
            "all grid slots before day one are padding",
            firstDate,
            CalendarGrid.firstDayIndex(2026, 4, DayOfWeek.MONDAY),
        )
    }

    @Test
    fun `the weekday header starts at the requested first day`() {
        for (firstDay in DayOfWeek.values()) {
            val order = CalendarGrid.weekdayOrder(firstDay)
            assertEquals(7, order.size)
            assertEquals(firstDay, order.first())
            assertEquals("the seven columns are distinct", 7, order.toSet().size)
            assertEquals("the last column is the day before", firstDay.minus(1), order.last())
        }
    }

    // ------------------------------------------------------------------- month shift

    @Test
    fun `december plus one wraps to january of the next year`() {
        assertEquals(2027 to 1, CalendarGrid.shiftMonth(2026, 12, 1))
        assertEquals(2025 to 12, CalendarGrid.shiftMonth(2026, 1, -1))
        assertEquals(2028 to 1, CalendarGrid.shiftMonth(2026, 1, 24))
        assertEquals(2026 to 6, CalendarGrid.shiftMonth(2026, 1, 5))
    }

    @Test
    fun `the month range is half open and the epoch range matches local midnight`() {
        assertEquals(
            LocalDate.of(2026, 12, 1) to LocalDate.of(2027, 1, 1),
            CalendarGrid.monthRange(2026, 12),
        )
        val (from, until) = CalendarGrid.monthRangeMs(2028, 2, ZoneOffset.UTC)
        assertEquals(LocalDate.of(2028, 2, 1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), from)
        assertEquals(LocalDate.of(2028, 3, 1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), until)
        assertEquals("the range is half open", 29 * 24L * 60L * 60L * 1000L, until - from)
    }

    @Test
    fun `a story timestamp maps to its calendar day in the requested zone`() {
        val eveningUtc = LocalDate.of(2026, 2, 12).atTime(18, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
        assertEquals(LocalDate.of(2026, 2, 12), CalendarGrid.dateOf(eveningUtc, ZoneOffset.UTC))
        // 18:00 UTC is already 03:00 on 13 February in Tokyo (+09:00).
        assertEquals(
            LocalDate.of(2026, 2, 13),
            CalendarGrid.dateOf(eveningUtc, ZoneId.of("Asia/Tokyo")),
        )
    }

    // ------------------------------------------------------------------- cell payload

    @Test
    fun `memory count and photo flag land on the right day`() {
        val grid = cells(
            2026,
            2,
            memories = memoriesOf(
                memory("a", LocalDate.of(2026, 2, 10)),
                memory("b", LocalDate.of(2026, 2, 10), photos = listOf("/photos/b.jpg")),
                memory("c", LocalDate.of(2026, 2, 28)),
                memory("other-month", LocalDate.of(2026, 3, 2), photos = listOf("/photos/x.jpg")),
            ),
        )
        val tenth = grid.first { it.date == LocalDate.of(2026, 2, 10) }
        assertEquals(2, tenth.memoryCount)
        assertTrue("one of the two entries has a photo", tenth.hasPhoto)

        val last = grid.first { it.date == LocalDate.of(2026, 2, 28) }
        assertEquals(1, last.memoryCount)
        assertFalse(last.hasPhoto)

        assertEquals(
            "entries from another month must be ignored",
            0,
            grid.filter { it.date != null }.sumOf { it.memoryCount } - 3,
        )
    }

    @Test
    fun `stories are bucketed onto their calendar day`() {
        val grid = cells(
            2026,
            2,
            stories = listOf(
                story("s1", LocalDate.of(2026, 2, 12)),
                story("s2", LocalDate.of(2026, 2, 12), photoUri = "/photos/s2.jpg"),
                story("s3", LocalDate.of(2026, 2, 13)),
            ),
        )
        val twelfth = grid.first { it.date == LocalDate.of(2026, 2, 12) }
        assertEquals(2, twelfth.storyCount)
        assertTrue(twelfth.storyHasPhoto)
        assertEquals("memory and story indicators stay separate", 0, twelfth.memoryCount)

        val thirteenth = grid.first { it.date == LocalDate.of(2026, 2, 13) }
        assertEquals(1, thirteenth.storyCount)
        assertFalse(thirteenth.storyHasPhoto)
    }

    @Test
    fun `has entries reflects memories and stories but not padding`() {
        assertFalse("an empty month has no entries", CalendarGrid.hasEntries(cells(2026, 2)))
        assertTrue(
            "a memory alone marks the month",
            CalendarGrid.hasEntries(cells(2026, 2, memories = memoriesOf(memory("m", LocalDate.of(2026, 2, 3))))),
        )
        assertTrue(
            "a story alone marks the month too",
            CalendarGrid.hasEntries(cells(2026, 2, stories = listOf(story("s", LocalDate.of(2026, 2, 3))))),
        )
    }
}



