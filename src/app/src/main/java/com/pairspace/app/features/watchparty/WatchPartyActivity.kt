// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.watchparty

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.core.Validation
import com.pairspace.app.domain.Party
import com.pairspace.app.domain.PartyEvent
import com.pairspace.app.domain.PartyEventKind
import com.pairspace.app.domain.PartyState
import com.pairspace.app.domain.WatchParty
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.features.timers.TickerView
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui
import com.pairspace.app.ui.dpf
import java.util.Locale

/**
 * Watch party (roadmap F3, docs/design/C_UI_NAV.md §2.3).
 *
 * The screen is a local board over the append-only party log: start a night, append play / pause /
 * seek / reaction events through `Repositories.appendPartyEvent`, and read the state back through
 * the pure `WatchParty` engine ([WatchParty.apply] on the write path, [WatchParty.positionAt] for
 * the local playback clock). Nothing is streamed and nothing is decoded: the copy states plainly
 * that LAN synchronisation arrives with pairing.
 *
 * The reaction feed is two columns. Local reactions are stored as `REACTION` events with the raw
 * glyph payload; the "partner" column is **simulated** and stores its glyphs with the
 * [PartyPlayback.PEER_REACTION_PREFIX] marker so a later pairing adapter can map the two actor
 * streams without a schema change.
 *
 * All reads and writes are issued on `App.io` through [runIo]; the view tree is refreshed from the
 * main thread and guarded by a render generation so a slow read cannot paint over a newer one.
 */
class WatchPartyActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var content: LinearLayout

    private val tickers = mutableListOf<TickerView>()
    private var screenResumed = false
    private var renderGeneration = 0

    /** Remembers the opened party so its log survives the end of the night. */
    private var lastPartyId: String? = null

    /** Drafts of the start form, restored after process death (see [onSaveInstanceState]). */
    private var draftTitle: String? = null
    private var draftMedia: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        restoreState(savedInstanceState)

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
            addView(ui.topBar(getString(R.string.watch_title)) { finish() })
            addView(ui.body(getString(R.string.watch_intro)))
            addView(ui.space(10))
            addView(
                Colorful.run { ui.tintedCard(palette.accent3, 12) }.apply {
                    addView(ui.text(getString(R.string.watch_local_note), 12f, palette.inkSoft))
                }
            )
            addView(ui.space(6))
        }
        content = ui.vertical(0)
        page.addView(content)
        setContentView(ui.scroll(page))
        render()
    }

    override fun onResume() {
        super.onResume()
        ScreenCaptureGuard.install(this)
        if (themeChangePending() || isGone()) return
        screenResumed = true
        tickers.forEach { it.start() }
        if (::content.isInitialized) render()
    }

    override fun onPause() {
        screenResumed = false
        tickers.forEach { it.stop() }
        super.onPause()
    }

    override fun onDestroy() {
        screenResumed = false
        tickers.forEach { it.stop() }
        tickers.clear()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PARTY_ID, lastPartyId)
        outState.putString(KEY_DRAFT_TITLE, draftTitle)
        outState.putString(KEY_DRAFT_MEDIA, draftMedia)
    }

    private fun restoreState(state: Bundle?) {
        if (state == null) return
        lastPartyId = state.getString(KEY_PARTY_ID)
        draftTitle = state.getString(KEY_DRAFT_TITLE)
        draftMedia = state.getString(KEY_DRAFT_MEDIA)
    }

    // ------------------------------------------------------------------------ render

    private fun render() {
        val generation = ++renderGeneration
        val remembered = lastPartyId
        runIo {
            val open = runCatching { repos.openWatchParty() }.getOrNull()
            val closed = remembered?.let { id -> runCatching { repos.watchParty(id) }.getOrNull() }
            val shown = open ?: closed
            val log = shown?.let { current ->
                runCatching { repos.partyEvents(current.id, EVENTS_LIMIT) }.getOrDefault(emptyList())
            } ?: emptyList()
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                build(shown, log)
            }
        }
    }

    private fun build(shown: Party?, log: List<PartyEvent>) {
        tickers.forEach { it.stop() }
        tickers.clear()
        content.removeAllViews()
        if (shown == null) {
            content.addView(Colorful.run {
                ui.coloredSection(getString(R.string.watch_section_start), palette.accent3)
            })
            content.addView(ui.empty(getString(R.string.watch_empty)))
            content.addView(startCard(another = false))
        } else {
            lastPartyId = shown.id
            content.addView(Colorful.run { ui.coloredSection(getString(R.string.watch_section_start), palette.accent3) })
            content.addView(heroCard(shown))
            when (shown.state) {
                PartyState.ENDED -> {
                    content.addView(ui.card(16).apply { addView(ui.body(getString(R.string.watch_ended_note))) })
                    content.addView(Colorful.run {
                        ui.coloredSection(getString(R.string.watch_section_timeline), palette.accent3)
                    })
                    content.addView(timelineCard(log))
                    content.addView(Colorful.run {
                        ui.coloredSection(getString(R.string.watch_section_start), palette.accent3)
                    })
                    content.addView(startCard(another = true))
                }
                else -> {
                    content.addView(controlsCard(shown))
                    content.addView(Colorful.run {
                        ui.coloredSection(getString(R.string.watch_section_reactions), palette.accent3)
                    })
                    content.addView(reactionsCard(shown, log))
                    content.addView(Colorful.run {
                        ui.coloredSection(getString(R.string.watch_section_timeline), palette.accent3)
                    })
                    content.addView(timelineCard(log))
                }
            }
        }
        tickers.forEach { if (screenResumed) it.start() else it.stop() }
    }

    private fun heroCard(shown: Party): LinearLayout {
        val card = Colorful.run { ui.gradientCard(palette.heroStart, palette.heroEnd) }
        card.addView(ui.text(shown.title, 22f, palette.onHero, medium = true))
        card.addView(ui.space(3))
        card.addView(
            ui.text(
                getString(
                    R.string.watch_state_note,
                    WatchParty.stateLabel(shown.state),
                    TimeFmt.relative(shown.createdAt, System.currentTimeMillis()),
                ),
                12f,
                palette.onHero,
            )
        )
        if (shown.mediaRef.isNotBlank()) {
            card.addView(ui.space(3))
            card.addView(ui.text(shown.mediaRef, 12f, palette.onHero))
        }
        card.addView(ui.space(12))
        card.addView(ui.text(getString(R.string.watch_live_clock), 11f, palette.onHero))
        card.addView(
            ticker(30f, palette.onHero, light = true).apply {
                bind { PartyPlayback.positionLabel(WatchParty.positionAt(shown, System.currentTimeMillis())) }
            }
        )
        return card
    }

    private fun controlsCard(shown: Party): LinearLayout {
        val card = ui.card(16)
        if (shown.state == PartyState.PLAYING) {
            card.addView(ui.secondaryButton(getString(R.string.watch_action_pause)) { appendPause(shown) })
        } else {
            card.addView(ui.primaryButton(getString(R.string.watch_action_play)) { appendPlay(shown) })
        }
        val seekRow = ui.horizontal().apply {
            addView(ui.chip(getString(R.string.watch_action_seek_back), false) {
                seek(shown, -PartyPlayback.SEEK_STEP_MS)
            })
            addView(ui.chip(getString(R.string.watch_action_seek_forward), false) {
                seek(shown, PartyPlayback.SEEK_STEP_MS)
            })
        }
        card.addView(chooser(seekRow))
        card.addView(ui.ghostButton(getString(R.string.watch_action_finish)) { finishParty(shown) })
        return card
    }

    private fun reactionsCard(shown: Party, log: List<PartyEvent>): LinearLayout {
        val card = ui.card(16)
        card.addView(ui.label(getString(R.string.watch_action_reaction)))
        val localRow = ui.horizontal()
        REACTIONS.forEach { glyph ->
            localRow.addView(ui.chip(glyph, false) { sendReaction(shown, glyph) })
        }
        card.addView(chooser(localRow))
        card.addView(
            ui.secondaryButton(getString(R.string.watch_action_simulate_partner)) {
                simulatePartnerReaction(shown, log)
            }
        )
        card.addView(ui.space(10))
        val feed = ui.horizontal(Gravity.TOP)
        val mine = reactionColumn(
            log = log,
            peer = false,
            header = getString(R.string.watch_reactions_you),
            empty = getString(R.string.watch_reactions_local_empty),
        )
        val theirs = reactionColumn(
            log = log,
            peer = true,
            header = getString(R.string.watch_reactions_partner),
            empty = getString(R.string.watch_reactions_partner_empty),
        )
        feed.addView(mine, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        feed.addView(ui.hgap(10))
        feed.addView(theirs, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(feed)
        return card
    }

    private fun reactionColumn(log: List<PartyEvent>, peer: Boolean, header: String, empty: String): LinearLayout {
        val column = ui.vertical(0).apply {
            gravity = if (peer) Gravity.START else Gravity.END
        }
        column.addView(ui.label(header))
        val glyphs = log
            .filter { it.kind == PartyEventKind.REACTION }
            .filter { PartyPlayback.isPeerReaction(it.payload) == peer }
            .map { PartyPlayback.reactionGlyph(it.payload) }
            .filter { it.isNotBlank() }
            .takeLast(FEED_LIMIT)
        if (glyphs.isEmpty()) {
            column.addView(ui.text(empty, 12f, palette.inkFaint))
        } else {
            glyphs.forEach { glyph -> column.addView(bubble(glyph, peer)) }
        }
        return column
    }

    private fun bubble(glyph: String, peer: Boolean): TextView = ui.text(glyph, 20f, palette.ink).apply {
        gravity = Gravity.CENTER
        setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6))
        background = GradientDrawable().apply {
            cornerRadius = dpf(14f)
            setColor(palette.cardTint)
            setStroke(ui.dp(1), palette.line)
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            bottomMargin = ui.dp(6)
            gravity = if (peer) Gravity.START else Gravity.END
        }
    }

    private fun timelineCard(log: List<PartyEvent>): LinearLayout {
        val card = ui.card(16)
        if (log.isEmpty()) {
            card.addView(ui.body(getString(R.string.watch_events_empty)))
            return card
        }
        val now = System.currentTimeMillis()
        log.takeLast(TIMELINE_LIMIT).forEach { event ->
            val kindText = if (event.kind == PartyEventKind.REACTION) {
                PartyPlayback.reactionGlyph(event.payload).ifBlank { getString(R.string.watch_event_reaction) }
            } else {
                getString(labelFor(event.kind))
            }
            card.addView(
                ui.text(
                    getString(
                        R.string.watch_event_row,
                        kindText,
                        PartyPlayback.positionLabel(event.positionMs),
                        TimeFmt.relative(event.atMs, now),
                    ),
                    13f,
                    palette.inkSoft,
                )
            )
            card.addView(ui.space(5))
        }
        return card
    }

    private fun startCard(another: Boolean): LinearLayout {
        val card = ui.card(16)
        card.addView(ui.label(getString(R.string.watch_title_hint)))
        val titleInput = ui.input(getString(R.string.watch_title_hint), maxLength = Validation.TITLE_MAX)
            .apply { if (!draftTitle.isNullOrBlank()) setText(draftTitle) }
        val mediaInput = ui.input(getString(R.string.watch_media_hint), maxLength = Validation.TITLE_MAX)
            .apply { if (!draftMedia.isNullOrBlank()) setText(draftMedia) }
        titleInput.addTextChangedListener(draftWatcher { draftTitle = it })
        mediaInput.addTextChangedListener(draftWatcher { draftMedia = it })
        card.addView(titleInput)
        card.addView(mediaInput)
        val label = getString(
            if (another) R.string.watch_start_another else R.string.watch_action_start
        )
        card.addView(
            ui.submitButton(label) { release ->
                startParty(titleInput.text.toString(), mediaInput.text.toString(), release)
            }
        )
        return card
    }

    // ------------------------------------------------------------------------ writes

    private fun startParty(title: String, mediaRef: String, release: () -> Unit) {
        runIo {
            val started = runCatching { repos.startWatchParty(title, mediaRef) }
                .getOrElse { Outcome.Err("io", getString(R.string.play_error_save)) }
            when (started) {
                is Outcome.Ok -> {
                    // A CREATE event marks the beginning of the log without changing the state.
                    runCatching {
                        repos.appendPartyEvent(started.value.id, PartyEventKind.CREATE, 0L)
                    }
                    runOnUi {
                        release()
                        if (isGone() || themeChangePending()) return@runOnUi
                        draftTitle = null
                        draftMedia = null
                        ui.toast(getString(R.string.watch_started))
                        render()
                    }
                }
                is Outcome.Err -> runOnUi {
                    release()
                    if (isGone() || themeChangePending()) return@runOnUi
                    ui.toast(started.message)
                }
            }
        }
    }

    private fun appendPlay(shown: Party) {
        append(shown, PartyEventKind.PLAY, currentPosition(shown))
    }

    private fun appendPause(shown: Party) {
        append(shown, PartyEventKind.PAUSE, currentPosition(shown))
    }

    private fun seek(shown: Party, deltaMs: Long) {
        append(shown, PartyEventKind.SEEK, PartyPlayback.seekTarget(currentPosition(shown), deltaMs))
    }

    private fun sendReaction(shown: Party, glyph: String) {
        append(shown, PartyEventKind.REACTION, currentPosition(shown), glyph)
    }

    /**
     * Adds a **simulated** partner reaction. The glyph marker is stored in the event payload, and
     * the choice is derived from the current log length so the same log always produces the same
     * next glyph (no hidden randomness).
     */
    private fun simulatePartnerReaction(shown: Party, log: List<PartyEvent>) {
        val glyph = REACTIONS[log.size % REACTIONS.size]
        append(
            shown,
            PartyEventKind.REACTION,
            currentPosition(shown),
            PartyPlayback.peerPayload(glyph),
        )
    }

    private fun finishParty(shown: Party) {
        runIo {
            runCatching { repos.endWatchParty(shown.id) }
            runOnUi {
                if (isGone() || themeChangePending()) return@runOnUi
                ui.toast(getString(R.string.watch_finished))
                render()
            }
        }
    }

    private fun append(shown: Party, kind: PartyEventKind, positionMs: Long, payload: String = "") {
        runIo {
            val result = runCatching { repos.appendPartyEvent(shown.id, kind, positionMs, payload) }
                .getOrElse { Outcome.Err("io", getString(R.string.play_error_save)) }
            runOnUi {
                if (isGone() || themeChangePending()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> render()
                    is Outcome.Err -> ui.toast(result.message)
                }
            }
        }
    }

    private fun currentPosition(shown: Party): Long =
        WatchParty.positionAt(shown, System.currentTimeMillis())

    // ------------------------------------------------------------------------ helpers

    private fun ticker(sizeSp: Float, color: Int, light: Boolean = false, medium: Boolean = false): TickerView =
        TickerView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color)
            typeface = Typeface.create(
                when {
                    light -> "sans-serif-light"
                    medium -> "sans-serif-medium"
                    else -> "sans-serif"
                },
                Typeface.NORMAL,
            )
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            tickers.add(this)
        }

    private fun chooser(row: LinearLayout): HorizontalScrollView = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        row.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        addView(row)
    }

    private fun draftWatcher(onChanged: (String) -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = onChanged(s?.toString().orEmpty())
    }

    private fun labelFor(kind: PartyEventKind): Int = when (kind) {
        PartyEventKind.CREATE -> R.string.watch_event_create
        PartyEventKind.JOIN -> R.string.watch_event_join
        PartyEventKind.PLAY -> R.string.watch_event_play
        PartyEventKind.PAUSE -> R.string.watch_event_pause
        PartyEventKind.SEEK -> R.string.watch_event_seek
        PartyEventKind.REACTION -> R.string.watch_event_reaction
        PartyEventKind.LEAVE -> R.string.watch_event_leave
        PartyEventKind.END -> R.string.watch_event_end
    }

    private companion object {
        const val KEY_PARTY_ID = "watch_party_id"
        const val KEY_DRAFT_TITLE = "watch_draft_title"
        const val KEY_DRAFT_MEDIA = "watch_draft_media"

        /** Rows fetched from the local log; the visible timeline keeps the most recent ones. */
        const val EVENTS_LIMIT = 200
        const val TIMELINE_LIMIT = 10
        const val FEED_LIMIT = 6

        val REACTIONS = listOf("\u2764\uFE0F", "\uD83D\uDE02", "\uD83E\uDD7A", "\uD83D\uDC40", "\uD83D\uDD25", "\uD83D\uDC4F")
    }
}

/**
 * Pure playback arithmetic for the watch party screen.
 *
 * Free of Android types on purpose: the JVM contract test pins the seek clamp and the clock label,
 * and the screen itself never re-implements the engine's position maths.
 */
object PartyPlayback {

    const val SEEK_STEP_MS = 10_000L

    /** Payload marker for a reaction that belongs to the simulated partner column. */
    const val PEER_REACTION_PREFIX = "peer|"

    /** A seek is clamped to the engine's maximum position, never negative. */
    fun seekTarget(positionMs: Long, deltaMs: Long): Long =
        (positionMs.coerceAtLeast(0L) + deltaMs).coerceIn(0L, WatchParty.MAX_POSITION_MS)

    fun isPeerReaction(payload: String): Boolean = payload.startsWith(PEER_REACTION_PREFIX)

    fun peerPayload(glyph: String): String = PEER_REACTION_PREFIX + glyph

    fun reactionGlyph(payload: String): String =
        if (isPeerReaction(payload)) payload.removePrefix(PEER_REACTION_PREFIX) else payload

    /** `m:ss` below one hour, `h:mm:ss` above it; negatives render as `0:00`. */
    fun positionLabel(positionMs: Long): String {
        val totalSeconds = positionMs.coerceAtLeast(0L) / 1_000L
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.ROOT, "%d:%02d", minutes, seconds)
        }
    }
}
