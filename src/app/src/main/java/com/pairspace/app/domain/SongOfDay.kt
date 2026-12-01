// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import java.time.LocalDate

/**
 * F9 — song of the day.
 *
 * One row per local calendar date is enforced by the `songs.date UNIQUE` column; setting a day
 * again is an update, never a second row. [title], [artist], [note] and [mediaRef] are
 * user-authored text and are encrypted at rest; [date] stays plain so the range query works.
 */
data class Song(
    val id: String,
    val date: LocalDate,
    val title: String,
    val artist: String = "",
    val note: String = "",
    val mediaRef: String = "",
    val authorId: String = "",
    val createdAt: Long = 0L,
)

object SongOfDay {

    const val TITLE_MAX = 60
    const val ARTIST_MAX = 60
    const val NOTE_MAX = 200
    const val MEDIA_REF_MAX = 2_048

    fun normalize(song: Song): Song = song.copy(
        title = song.title.trim().take(TITLE_MAX),
        artist = song.artist.trim().take(ARTIST_MAX),
        note = song.note.trim().take(NOTE_MAX),
        mediaRef = song.mediaRef.trim().take(MEDIA_REF_MAX),
    )

    fun validateTitle(raw: String): String? = when {
        raw.isBlank() -> "Pick a song first."
        raw.trim().length > TITLE_MAX -> "Keep the title under $TITLE_MAX characters."
        else -> null
    }

    fun byDate(songs: List<Song>, date: LocalDate): Song? = songs.firstOrNull { it.date == date }

    /** Last-wins when a (corrupt) duplicate date is present, so the map is one entry per day. */
    fun indexByDate(songs: List<Song>): Map<LocalDate, Song> =
        songs.associateBy { it.date }

    /**
     * Consecutive days ending today. A missing today is forgiven (the streak starts at yesterday
     * so it is not lost before the user has had a chance to pick a song); a future song never
     * counts and the first gap stops the walk.
     */
    fun streak(songs: List<Song>, today: LocalDate): Int {
        val days = songs.map { it.date }.filter { !it.isAfter(today) }.toSet()
        var day = if (today in days) today else today.minusDays(1)
        var count = 0
        while (day in days) {
            count++
            day = day.minusDays(1)
        }
        return count
    }

    /** "Artist — Title", or just the title when the artist is blank. */
    fun subtitle(song: Song): String {
        val artist = song.artist.trim()
        return if (artist.isEmpty()) song.title.trim() else "$artist — ${song.title.trim()}"
    }

    /** The stored title/artist are user data; the lock surface must use [privateSubtitle] instead. */
    fun privateSubtitle(): String = "A song is saved for today"
}
