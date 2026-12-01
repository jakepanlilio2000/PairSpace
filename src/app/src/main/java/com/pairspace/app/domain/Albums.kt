// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * F7 — shared albums.
 *
 * The on-this-day window is deliberately ±1 day around today's month/day (leap-day handling) and
 * only counts years strictly earlier than today. File bytes live in `filesDir/albums` through
 * `features/media/MediaFiles`; the row only carries the absolute path.
 */
data class Album(
    val id: String,
    val title: String,
    val coverItemId: String? = null,
    val authorId: String = "",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

/**
 * One photo in an album. [caption] is user-authored text (encrypted at rest); [filePath],
 * [takenAtMs] and [takenDay] are plain so the on-this-day/daterange queries can use the column.
 */
data class AlbumItem(
    val id: String,
    val albumId: String,
    val filePath: String,
    val caption: String = "",
    val takenAtMs: Long? = null,
    val takenDay: LocalDate? = null,
    val width: Int = 0,
    val height: Int = 0,
    val createdAt: Long = 0L,
)

object Albums {

    const val MAX_ITEMS_PER_ALBUM = 500
    const val CAPTION_MAX = 200
    const val TITLE_MAX = 80
    const val ON_THIS_DAY_YEARS_BACK = 10
    const val ON_THIS_DAY_WINDOW_DAYS = 1

    /** Trimmed title, or `null` when blank; capped at [TITLE_MAX]. */
    fun normalizeTitle(raw: String): String? =
        raw.trim().take(TITLE_MAX).takeIf { it.isNotEmpty() }

    /** Trimmed caption, or `null` when blank; capped at [CAPTION_MAX]. */
    fun normalizeCaption(raw: String): String? =
        raw.trim().take(CAPTION_MAX).takeIf { it.isNotEmpty() }

    fun itemDay(takenAtMs: Long, zone: ZoneId): LocalDate =
        Instant.ofEpochMilli(takenAtMs.coerceAtLeast(0L)).atZone(zone).toLocalDate()

    /** The candidate dates `today ± windowDays`, oldest first (today included). */
    fun window(today: LocalDate, windowDays: Int = ON_THIS_DAY_WINDOW_DAYS): List<LocalDate> {
        val span = windowDays.coerceAtLeast(0)
        return (-span..span).map { today.plusDays(it.toLong()) }
    }

    /**
     * An item qualifies when its local day shares the month/day of one of `today ± windowDays`,
     * its year is earlier than today's and it is at most [ON_THIS_DAY_YEARS_BACK] years back.
     */
    fun isOnThisDay(
        itemDay: LocalDate?,
        today: LocalDate,
        windowDays: Int = ON_THIS_DAY_WINDOW_DAYS,
    ): Boolean {
        if (itemDay == null) return false
        if (!itemDay.isBefore(today)) return false
        val yearsBack = today.year - itemDay.year
        if (yearsBack !in 1..ON_THIS_DAY_YEARS_BACK) return false
        return window(today, windowDays).any { candidate ->
            candidate.month == itemDay.month && candidate.dayOfMonth == itemDay.dayOfMonth
        }
    }

    /** Every qualifying item, newest first; a null `takenDay` falls back to [takenAtMs]. */
    fun onThisDay(
        items: List<AlbumItem>,
        today: LocalDate,
        zone: ZoneId,
        yearsBack: Int = ON_THIS_DAY_YEARS_BACK,
    ): List<AlbumItem> = items.filter { item ->
        val day = item.takenDay ?: item.takenAtMs?.let { itemDay(it, zone) }
        val years = day?.let { today.year - it.year } ?: 0
        isOnThisDay(day, today) && years in 1..yearsBack
    }.sortedByDescending { it.takenAtMs ?: it.createdAt }

    /** Month buckets, newest month first, each list newest item first. */
    fun bucketByMonth(items: List<AlbumItem>, zone: ZoneId): Map<YearMonth, List<AlbumItem>> =
        items.mapNotNull { item ->
            val day = item.takenDay ?: item.takenAtMs?.let { itemDay(it, zone) } ?: return@mapNotNull null
            YearMonth.from(day) to item
        }
            .groupBy({ it.first }, { it.second })
            .toSortedMap(compareByDescending { it })
            .mapValues { (_, value) -> sortNewest(value) }

    /** The explicit cover when it still exists, else the newest item (never null for a non-empty album). */
    fun coverFor(album: Album, items: List<AlbumItem>): AlbumItem? =
        items.firstOrNull { it.id == album.coverItemId } ?: sortNewest(items).firstOrNull()

    fun sortNewest(items: List<AlbumItem>): List<AlbumItem> =
        items.sortedByDescending { it.takenAtMs ?: it.createdAt }

    fun atCapacity(count: Int): Boolean = count >= MAX_ITEMS_PER_ALBUM
}
