// SPDX-License-Identifier: Apache-2.0

package com.pairspace.app.features.games

import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.domain.GameDeck
import com.pairspace.app.features.beta.BetaStore
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Game night: Truth or Dare, Would You Rather, Deep Talk and a flirtatious Spicy deck, with a
 * mild/spicy selector and a daily play streak.
 *
 * All banks are fixed local copy (PG-13; spicy means flirtatious, never explicit). The draw is
 * seeded from the day and skips recently seen cards, so a session does not repeat itself. State
 * lives in the shared [BetaStore] JSON store, written on [runIo] and read into a snapshot.
 */
class GameNightActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var store: BetaStore

    private lateinit var heroHost: LinearLayout
    private lateinit var modeRow: LinearLayout
    private lateinit var intensityRow: LinearLayout
    private lateinit var cardHost: LinearLayout

    private var state = GameState()
    private var restored: GameState? = null
    private var renderGeneration = 0
    private var loaded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        store = BetaStore(this)
        if (savedInstanceState != null) {
            restored = GameState(
                mode = GameDeck.modeFor(savedInstanceState.getString(KEY_MODE)),
                intensityLevel = savedInstanceState.getInt(KEY_INTENSITY, 0),
                streak = savedInstanceState.getInt(KEY_STREAK, 0).coerceAtLeast(0),
                lastDay = TimeFmt.parseDateOrNull(savedInstanceState.getString(KEY_LAST_DAY)),
                currentCardId = savedInstanceState.getInt(KEY_CARD, -1)
                    .takeIf { it in GameDeck.cards.indices },
            )
        }

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
        }
        page.addView(ui.topBar("Game Night") { finish() })
        page.addView(ui.space(4))

        heroHost = ui.vertical(0)
        page.addView(heroHost)
        page.addView(ui.space(10))

        page.addView(Colorful.run { ui.coloredSection("Mode", palette.accent2) })
        val modeScroller = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        modeRow = ui.horizontal()
        modeScroller.addView(modeRow)
        page.addView(modeScroller)
        page.addView(ui.space(6))

        page.addView(ui.label("Intensity"))
        intensityRow = ui.horizontal()
        page.addView(intensityRow)
        page.addView(
            ui.text(
                "Spicy is flirtatious, always considerate.",
                11f,
                palette.inkFaint,
            )
        )
        page.addView(ui.space(8))

        cardHost = ui.vertical(0)
        page.addView(cardHost)

        page.addView(ui.space(6))
        page.addView(
            ui.text(
                "Cards are playful, inclusive and PG-13. Spicy means flirtatious, never explicit. " +
                    "Everything stays on this device.",
                12f,
                palette.inkFaint,
            )
        )

        setContentView(ui.scroll(page))
        renderStatic()
    }

    override fun onResume() {
        super.onResume()
        if (themeChangePending() || isGone()) return
        // H-2/3c: the cards and the streak are a private surface, so observe screenshots here.
        ScreenCaptureGuard.install(this)
        reload()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_MODE, state.mode.name)
        outState.putInt(KEY_INTENSITY, state.intensityLevel)
        outState.putInt(KEY_STREAK, state.streak)
        outState.putString(KEY_LAST_DAY, state.lastDay?.let { TimeFmt.isoDate(it) })
        outState.putInt(KEY_CARD, state.currentCardId ?: -1)
    }

    // ------------------------------------------------------------------- loading

    private fun reload() {
        val generation = ++renderGeneration
        runIo {
            val stored = runCatching { store.getJson(MODULE, KEY_STATE) }.getOrNull()
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                state = if (stored == null) restored ?: GameState() else GameState.fromJson(stored)
                loaded = true
                render()
            }
        }
    }

    private fun persist() {
        val json = state.toJson()
        runIo { runCatching { store.putJson(MODULE, KEY_STATE, json) } }
    }

    // ------------------------------------------------------------------- render

    private fun renderStatic() {
        renderHero()
        renderModes()
        renderIntensity()
        renderCard()
    }

    private fun render() {
        renderHero()
        renderModes()
        renderIntensity()
        renderCard()
    }

    private fun renderHero() {
        if (!::heroHost.isInitialized) return
        heroHost.removeAllViews()
        val today = TimeFmt.today()
        val playedToday = state.lastDay == today
        val streak = state.streak
        val hero = Colorful.run { ui.gradientCard(palette.heroStart, palette.heroEnd, radiusDp = 22f) }
        val row = ui.horizontal()
        row.addView(
            ui.vertical(0).apply {
                addView(ui.text("Streak", 11f, palette.onHero, medium = true))
                addView(ui.space(2))
                addView(
                    ui.text(
                        when {
                            streak <= 0 -> "No streak yet"
                            streak == 1 -> "1-day streak"
                            else -> "$streak-day streak"
                        },
                        26f,
                        palette.onHero,
                        light = true,
                    )
                )
                addView(ui.space(6))
                addView(
                    ui.text(
                        when {
                            playedToday -> "Played today. Come back tomorrow to keep the streak alive."
                            streak > 0 -> "Play a card today to grow the streak."
                            else -> "Play one card a day, just the two of you."
                        },
                        12f,
                        palette.onHero,
                    )
                )
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        row.addView(
            ui.vertical(0).apply {
                gravity = Gravity.CENTER
                addView(ui.text("Last played", 10f, palette.onHero))
                addView(ui.space(3))
                addView(
                    ui.text(
                        if (state.lastDay == null) "—" else lastPlayedLabel(today),
                        12f,
                        palette.onHero,
                        medium = true,
                    )
                )
            }
        )
        hero.addView(row)
        heroHost.addView(hero)
    }

    private fun renderModes() {
        if (!::modeRow.isInitialized) return
        modeRow.removeAllViews()
        GameDeck.Mode.entries.forEach { mode ->
            modeRow.addView(
                ui.chip(mode.title, selected = state.mode == mode) {
                    state = state.copy(mode = mode)
                    persist()
                    renderModes()
                    renderCard()
                }
            )
        }
    }

    private fun renderIntensity() {
        if (!::intensityRow.isInitialized) return
        intensityRow.removeAllViews()
        val current = state.intensity
        GameDeck.Intensity.entries.forEachIndexed { level, intensity ->
            intensityRow.addView(
                ui.chip(intensity.title, selected = current == intensity) {
                    state = state.copy(intensityLevel = level)
                    persist()
                    renderIntensity()
                }
            )
        }
    }

    private fun renderCard() {
        if (!::cardHost.isInitialized) return
        cardHost.removeAllViews()
        val card = state.currentCardId?.let { id -> GameDeck.cards.getOrNull(id) }
        if (card == null) {
            val empty = ui.card(20)
            empty.addView(ui.empty("No card on the table yet."))
            empty.addView(
                ui.text(
                    "Pick a mode, choose mild or spicy, then draw. The deck skips the cards you have just seen.",
                    12f,
                    palette.inkFaint,
                )
            )
            empty.addView(
                Colorful.run {
                    ui.gradientButton("Draw a card") { drawCard() }
                }.apply { minimumHeight = ui.dp(48) }
            )
            cardHost.addView(empty)
            return
        }

        val accent = modeColor(card.mode)
        val shown = Colorful.run { ui.tintedCard(accent, 18) }
        shown.addView(ui.label("${card.mode.title} · ${card.intensity.title}"))
        shown.addView(ui.space(8))
        shown.addView(ui.text(card.prompt, 19f, palette.ink, medium = true))
        val dare = card.dare
        if (dare != null) {
            shown.addView(ui.divider())
            shown.addView(ui.label("Dare"))
            shown.addView(ui.space(3))
            shown.addView(ui.body(dare))
        }
        cardHost.addView(shown)
        cardHost.addView(
            Colorful.run {
                ui.gradientButton("Another card") { drawCard() }
            }.apply { minimumHeight = ui.dp(48) }
        )
    }

    // ------------------------------------------------------------------ actions

    private fun drawCard() {
        if (!loaded) return
        val today = TimeFmt.today()
        val recent = state.recent.toSet()
        val seed = (today.toEpochDay() * 31L + recent.size).toInt()
        val card = GameDeck.draw(
            mode = state.mode,
            intensity = GameDeck.intensityFor(state.intensityLevel),
            seed = seed,
            excludingRecent = recent,
        )
        val previousStreak = state.streak
        val streak = GameDeck.streakAfter(state.lastDay, today, state.streak)
        val recentIds = (listOf(card.id) + state.recent).distinct().take(RECENT_LIMIT)
        state = state.copy(
            streak = streak,
            lastDay = today,
            currentCardId = card.id,
            recent = recentIds,
        )
        persist()
        render()
        when {
            streak > previousStreak && streak > 1 -> ui.toast("$streak-day streak. Keep it going.")
            streak == 1 && previousStreak == 0 -> ui.toast("Streak started.")
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun modeColor(mode: GameDeck.Mode): Int = when (mode) {
        GameDeck.Mode.TRUTH_DARE -> palette.primary
        GameDeck.Mode.WOULD_YOU_RATHER -> palette.accent2
        GameDeck.Mode.DEEP_TALK -> palette.accent3
        GameDeck.Mode.SPICY -> palette.accent4
    }

    private fun lastPlayedLabel(today: LocalDate): String {
        val last = state.lastDay ?: return "never"
        return when (val days = ChronoUnit.DAYS.between(last, today)) {
            0L -> "today"
            1L -> "yesterday"
            in Long.MIN_VALUE..-1L -> "today"
            else -> "$days days ago"
        }
    }

    // -------------------------------------------------------------------- state

    private data class GameState(
        val mode: GameDeck.Mode = GameDeck.Mode.TRUTH_DARE,
        val intensityLevel: Int = 0,
        val streak: Int = 0,
        val lastDay: LocalDate? = null,
        val recent: List<Int> = emptyList(),
        val currentCardId: Int? = null,
    ) {
        val intensity: GameDeck.Intensity get() = GameDeck.intensityFor(intensityLevel)

        fun toJson(): JSONObject {
            val recentJson = JSONArray()
            recent.filter { it in GameDeck.cards.indices }.take(RECENT_LIMIT).forEach { recentJson.put(it) }
            return JSONObject()
                .put("mode", mode.name)
                .put("intensity", intensityLevel)
                .put("streak", streak.coerceAtLeast(0))
                .put("lastDay", lastDay?.let { TimeFmt.isoDate(it) })
                .put("recent", recentJson)
                .put("card", currentCardId ?: -1)
        }

        companion object {
            /** Defensive parse: unknown modes fall back and damaged values read as fresh state. */
            fun fromJson(raw: JSONObject?): GameState {
                if (raw == null) return GameState()
                return runCatching {
                    val recentJson = raw.optJSONArray("recent") ?: JSONArray()
                    val recent = buildList {
                        for (index in 0 until recentJson.length()) {
                            val id = recentJson.optInt(index, -1)
                            if (id in GameDeck.cards.indices) add(id)
                        }
                    }
                    GameState(
                        mode = GameDeck.modeFor(raw.optString("mode")),
                        intensityLevel = if (GameDeck.intensityFor(raw.optInt("intensity", 0)) ==
                            GameDeck.Intensity.SPICY
                        ) 1 else 0,
                        streak = raw.optInt("streak", 0).coerceAtLeast(0),
                        lastDay = TimeFmt.parseDateOrNull(raw.optString("lastDay")),
                        recent = recent.distinct().take(RECENT_LIMIT),
                        currentCardId = raw.optInt("card", -1).takeIf { it in GameDeck.cards.indices },
                    )
                }.getOrDefault(GameState())
            }
        }
    }

    private companion object {
        /** One JSON snapshot under the `games` module of the shared beta store. */
        const val MODULE = "games"
        const val KEY_STATE = "state"

        /** How many recently drawn cards are skipped by the next draw. */
        const val RECENT_LIMIT = 6

        const val KEY_MODE = "mode"
        const val KEY_INTENSITY = "intensity"
        const val KEY_STREAK = "streak"
        const val KEY_LAST_DAY = "last_day"
        const val KEY_CARD = "card"
    }
}
