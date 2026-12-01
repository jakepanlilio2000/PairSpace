// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.song

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.Song
import com.pairspace.app.domain.SongOfDay
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.TextStyle
import java.util.Locale

/**
 * F9 — song of the day.
 *
 * One row per calendar day (`songs.date UNIQUE`): `Repositories.setSongOfDay` updates today's
 * row instead of adding a second one, so the Home card reads the same row through
 * `Repositories.songOfDay()` at any time. The streak is `SongOfDay.streak`, which forgives a
 * missing today and starts at yesterday so a streak is not lost before the user has had a
 * chance to pick today's song.
 */
class SongOfTheDayActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var todayHost: LinearLayout
    private lateinit var historyHost: LinearLayout

    private lateinit var titleInput: EditText
    private lateinit var artistInput: EditText
    private lateinit var noteInput: EditText
    private lateinit var linkInput: EditText

    private var todaySong: Song? = null
    private var history: List<Song> = emptyList()
    private var renderGeneration = 0
    private var formPrefilled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
        }
        page.addView(ui.topBar(getString(R.string.rm_song_title)) { finish() })
        page.addView(ui.text(getString(R.string.rm_song_subtitle), 13f, palette.inkSoft))
        page.addView(ui.space(8))
        todayHost = ui.vertical(0)
        page.addView(todayHost)
        page.addView(Colorful.run { ui.coloredSection(getString(R.string.rm_song_section_pick), palette.accent3) })
        page.addView(buildForm())
        historyHost = ui.vertical(0)
        page.addView(historyHost)
        setContentView(ui.scroll(page))
        restoreDraft(savedInstanceState)
        render()
    }

    override fun onResume() {
        super.onResume()
        ScreenCaptureGuard.install(this)
        if (themeChangePending() || isGone()) return
        reload()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_TITLE, titleInput.text.toString())
        outState.putString(KEY_ARTIST, artistInput.text.toString())
        outState.putString(KEY_NOTE, noteInput.text.toString())
        outState.putString(KEY_LINK, linkInput.text.toString())
    }

    // --------------------------------------------------------------------- form

    private fun buildForm(): LinearLayout {
        val card = ui.card(16)
        titleInput = ui.input(getString(R.string.rm_song_title_hint), maxLength = SongOfDay.TITLE_MAX)
        card.addView(titleInput)
        artistInput = ui.input(getString(R.string.rm_song_artist_hint), maxLength = SongOfDay.ARTIST_MAX)
        card.addView(artistInput)
        noteInput = ui.input(getString(R.string.rm_song_note_hint), maxLength = SongOfDay.NOTE_MAX)
        card.addView(noteInput)
        linkInput = ui.input(getString(R.string.rm_song_link_hint), maxLength = SongOfDay.MEDIA_REF_MAX)
        card.addView(linkInput)
        card.addView(ui.space(4))
        card.addView(ui.submitButton(getString(R.string.rm_song_action_pin)) { release -> pin(release) })
        return card
    }

    private fun restoreDraft(state: Bundle?) {
        if (state == null) return
        titleInput.setText(state.getString(KEY_TITLE) ?: "")
        artistInput.setText(state.getString(KEY_ARTIST) ?: "")
        noteInput.setText(state.getString(KEY_NOTE) ?: "")
        linkInput.setText(state.getString(KEY_LINK) ?: "")
        formPrefilled = true
    }

    private fun pin(release: () -> Unit) {
        val title = titleInput.text.toString()
        SongOfDay.validateTitle(title)?.let { message ->
            ui.toast(message)
            release()
            return
        }
        val artist = artistInput.text.toString()
        val note = noteInput.text.toString()
        val link = linkInput.text.toString()
        runIo {
            val result = runCatching { repos.setSongOfDay(title, artist, note, link) }
            runOnUi {
                if (isGone()) return@runOnUi
                result.onSuccess { outcome ->
                    when (outcome) {
                        is Outcome.Ok -> {
                            ui.toast(getString(R.string.rm_song_pinned))
                            reload()
                        }
                        is Outcome.Err -> ui.toast(outcome.message)
                    }
                    release()
                }.onFailure {
                    ui.toast(getString(R.string.rm_song_save_failed))
                    release()
                }
            }
        }
    }

    // ------------------------------------------------------------------- loading

    private fun reload() {
        val generation = ++renderGeneration
        runIo {
            val song = runCatching { repos.songOfDay() }.getOrNull()
            val recent = runCatching { repos.recentSongs() }.getOrDefault(emptyList())
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                todaySong = song
                history = recent
                if (!formPrefilled) prefillForm(song)
                render()
            }
        }
    }

    /** Fills the composer from today's row once, so "Swap" starts from the current pick. */
    private fun prefillForm(song: Song?) {
        if (song == null) return
        formPrefilled = true
        titleInput.setText(song.title)
        artistInput.setText(song.artist)
        noteInput.setText(song.note)
        linkInput.setText(song.mediaRef)
    }

    // -------------------------------------------------------------------- render

    private fun render() {
        if (!::todayHost.isInitialized) return
        renderToday()
        renderHistory()
    }

    private fun renderToday() {
        todayHost.removeAllViews()
        val song = todaySong
        if (song == null) {
            todayHost.addView(ui.empty(getString(R.string.rm_song_empty)))
            todayHost.addView(
                ui.primaryButton(getString(R.string.rm_song_action_pick)) {
                    titleInput.requestFocus()
                    ui.toast(getString(R.string.rm_song_action_pick))
                }
            )
            return
        }
        val card = Colorful.run { ui.gradientCard(palette.heroStart, palette.heroEnd) }
        card.addView(ui.text(getString(R.string.rm_song_section_today), 11f, palette.onHero, medium = true))
        card.addView(ui.space(6))
        card.addView(ui.text(song.title, 26f, palette.onHero, light = true))
        if (song.artist.isNotBlank()) {
            card.addView(ui.text(song.artist, 14f, palette.onHero))
        }
        if (song.note.isNotBlank()) {
            card.addView(ui.space(6))
            card.addView(ui.text(song.note, 13f, palette.onHero))
        }
        if (song.mediaRef.isNotBlank()) {
            card.addView(ui.space(6))
            card.addView(ui.text(song.mediaRef, 12f, palette.onHero).apply { maxLines = 1 })
        }
        todayHost.addView(card)
        todayHost.addView(
            ui.secondaryButton(getString(R.string.rm_song_action_swap)) {
                prefillForm(song)
                titleInput.requestFocus()
            }
        )
    }

    private fun renderHistory() {
        historyHost.removeAllViews()
        historyHost.addView(Colorful.run { ui.coloredSection(getString(R.string.rm_song_section_history), palette.accent3) })
        val today = LocalDate.now()
        val streak = SongOfDay.streak(history, today)
        if (history.isEmpty()) {
            historyHost.addView(ui.empty(getString(R.string.rm_song_history_empty)))
            return
        }
        val stats = ui.horizontal(Gravity.CENTER_VERTICAL)
        if (streak > 0) {
            stats.addView(Colorful.run { ui.statPill(streak.toString(), streakLabel(streak), palette.accent3) })
            stats.addView(ui.hgap(8))
        }
        stats.addView(Colorful.run { ui.statPill(history.size.toString(), getString(R.string.rm_song_saved_label), palette.accent2) })
        historyHost.addView(stats)
        historyHost.addView(ui.space(8))

        val earlier = history.filter { it.date != today }
        if (earlier.isEmpty()) {
            historyHost.addView(ui.empty(getString(R.string.rm_song_history_empty)))
            return
        }
        val byMonth = earlier.groupBy { YearMonth.from(it.date) }
            .toSortedMap(compareByDescending { it })
        for ((month, songs) in byMonth) {
            historyHost.addView(ui.sectionLabel(monthLabel(month)))
            for (song in songs) historyHost.addView(historyRow(song))
        }
    }

    private fun historyRow(song: Song): LinearLayout {
        val card = ui.card(14)
        val row = ui.horizontal(Gravity.CENTER_VERTICAL)
        row.addView(Colorful.run { ui.tintedIcon("\u266A", palette.accent3, 36) })
        val column = ui.vertical(0).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        column.addView(ui.text("${shortDate(song.date)}  ·  ${SongOfDay.subtitle(song)}", 14f, palette.ink, medium = true))
        if (song.note.isNotBlank()) {
            column.addView(ui.text(song.note, 12f, palette.inkSoft).apply { maxLines = 2 })
        }
        if (song.mediaRef.isNotBlank()) {
            column.addView(ui.text(song.mediaRef, 11f, palette.inkFaint).apply { maxLines = 1 })
        }
        row.addView(column)
        val remove = ui.text("\u2715", 16f, palette.inkFaint).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(8), 0, 0, 0)
            ui.minTarget(this)
            contentDescription = getString(R.string.rm_song_delete)
            isClickable = true
            setOnClickListener { confirmDelete(song) }
        }
        row.addView(remove)
        card.addView(row)
        return card
    }

    private fun confirmDelete(song: Song) {
        ui.confirm(
            getString(R.string.rm_song_delete_title),
            getString(R.string.rm_song_delete_message),
            getString(R.string.delete),
        ) {
            runIo {
                runCatching { repos.deleteSong(song.id) }
                runOnUi {
                    if (isGone()) return@runOnUi
                    ui.toast(getString(R.string.rm_song_deleted))
                    reload()
                }
            }
        }
    }

    // ------------------------------------------------------------------- helpers

    private fun streakLabel(streak: Int): String = when (streak) {
        1 -> getString(R.string.rm_song_streak_one)
        else -> getString(R.string.rm_song_streak_many)
    }

    private fun monthLabel(month: YearMonth): String =
        month.month.getDisplayName(TextStyle.FULL, Locale.getDefault()) + " " + month.year

    private fun shortDate(date: LocalDate): String =
        "${date.dayOfMonth} ${date.month.getDisplayName(TextStyle.SHORT, Locale.getDefault())}"

    private companion object {
        const val KEY_TITLE = "song_draft_title"
        const val KEY_ARTIST = "song_draft_artist"
        const val KEY_NOTE = "song_draft_note"
        const val KEY_LINK = "song_draft_link"
    }
}
