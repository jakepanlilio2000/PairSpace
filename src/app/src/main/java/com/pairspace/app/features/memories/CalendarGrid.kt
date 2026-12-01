// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.memories

import com.pairspace.app.domain.Memory
import com.pairspace.app.domain.Story
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * Pure month-grid maths for [MemoryCalendarActivity]. Android-free (JVM-testable) per the
 * content-feature set audit (B_content §3.3, `G3.4`).
 *
 * The grid is 7 columns, always a whole number of weeks: leading/trailing `null` dates pad the
 * first/last row. [cells] is driven by the already-loaded [Memory]/[Story] lists, so the screen
 * performs exactly one query per month instead of one per cell.
 *
 * Gap-2 B (G-B1/G-B2): stories now feed the same grid. A story has a `createdAt` epoch (not a
 * `LocalDate`), so the epoch→date mapping lives here, in one place, and both the month query
 * range ([monthRangeMs]) and the bucketing use the same [ZoneId].
 */
object CalendarGrid {

    /**
     * One grid slot: a date (null for padding) plus its journal summary.
     *
     * [hasPhoto]/[storyHasPhoto] keep the memory photo thumbnail and the story indicator distinct,
     * so a day that holds both can render both without a second scan.
     */
    data class Cell(
        val date: LocalDate?,
        val memoryCount: Int,
        val hasPhoto: Boolean,
        val storyCount: Int = 0,
        val storyHasPhoto: Boolean = false,
    )

    /** `[first day of month, first day of next month)` — the half-open range. */
    fun monthRange(year: Int, month: Int): Pair<LocalDate, LocalDate> {
        val start = YearMonth.of(year, month).atDay(1)
        return start to start.plusMonths(1)
    }

    /**
     * The same half-open month range as epoch milliseconds, for the stories query
     * (`created_at` is an epoch). DST-safe: both bounds are converted from local midnight.
     */
    fun monthRangeMs(
        year: Int,
        month: Int,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Pair<Long, Long> {
        val (start, end) = monthRange(year, month)
        return start.atStartOfDay(zone).toInstant().toEpochMilli() to
            end.atStartOfDay(zone).toInstant().toEpochMilli()
    }

    /** The calendar day of a story timestamp in [zone] (the single epoch→day mapping). */
    fun dateOf(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDate =
        Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate()

    /** Month arithmetic that wraps 1..12 (December + 1 → January of the next year). */
    fun shiftMonth(year: Int, month: Int, delta: Int): Pair<Int, Int> {
        val shifted = YearMonth.of(year, month).plusMonths(delta.toLong())
        return shifted.year to shifted.monthValue
    }

    /** Number of padding cells before day 1 for the requested first day of week. */
    fun firstDayIndex(year: Int, month: Int, firstDayOfWeek: DayOfWeek): Int {
        val first = YearMonth.of(year, month).atDay(1)
        return ((first.dayOfWeek.value - firstDayOfWeek.value) + 7) % 7
    }

    /** The seven weekday columns in display order (locale aware via the caller). */
    fun weekdayOrder(firstDayOfWeek: DayOfWeek): List<DayOfWeek> =
        (0..6).map { firstDayOfWeek.plus(it.toLong()) }

    /**
     * Builds the padded month grid. [memories] and [stories] may contain other months (or any
     * order); entries outside the requested month are ignored, so callers can pass one cached
     * month-bounded list. Story days are bucketed with [dateOf] (zone-aware, DST-safe).
     */
    fun cells(
        year: Int,
        month: Int,
        firstDayOfWeek: DayOfWeek,
        memories: List<Memory>,
        stories: List<Story> = emptyList(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<Cell> {
        val (start, end) = monthRange(year, month)
        val memoriesByDate = memories
            .filter { !it.date.isBefore(start) && it.date.isBefore(end) }
            .groupBy { it.date }
        val storiesByDate = stories
            .filter { it.createdAt > 0L }
            .groupBy { dateOf(it.createdAt, zone) }
        val result = mutableListOf<Cell>()
        repeat(firstDayIndex(year, month, firstDayOfWeek)) {
            result.add(Cell(null, 0, false))
        }
        for (day in 1..start.lengthOfMonth()) {
            val date = start.withDayOfMonth(day)
            val entries = memoriesByDate[date].orEmpty()
            val dayStories = storiesByDate[date].orEmpty()
            result.add(
                Cell(
                    date = date,
                    memoryCount = entries.size,
                    hasPhoto = entries.any { it.photoUris.isNotEmpty() },
                    storyCount = dayStories.size,
                    storyHasPhoto = dayStories.any { !it.photoUri.isNullOrBlank() },
                )
            )
        }
        while (result.size % 7 != 0) result.add(Cell(null, 0, false))
        return result
    }

    /** True when the month has at least one memory or story (month-level empty state). */
    fun hasEntries(cells: List<Cell>): Boolean =
        cells.any { it.date != null && (it.memoryCount > 0 || it.storyCount > 0) }
}



