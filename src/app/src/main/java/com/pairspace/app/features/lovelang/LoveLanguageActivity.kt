// SPDX-License-Identifier: Apache-2.0

package com.pairspace.app.features.lovelang

import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.domain.LoveTank
import com.pairspace.app.features.beta.BetaStore
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/**
 * Love languages: the ten-question quiz, the scored breakdown, the two love-tank gauges fed by
 * check-ins and compliments, and one rotating weekly goal with completion ticks.
 *
 * Everything is local and simulated: the quiz scores from a fixed question list and both tanks
 * are topped up on this device. The snapshot lives in the shared [BetaStore] JSON store; reads
 * happen on the io executor and a generation guard drops a stale snapshot.
 */
class LoveLanguageActivity : BaseActivity() {

    private enum class Person { ME, PARTNER }

    private lateinit var ui: Ui
    private lateinit var store: BetaStore
    private lateinit var partnerName: String

    private lateinit var heroHost: LinearLayout
    private lateinit var quizHost: LinearLayout
    private lateinit var resultHost: LinearLayout
    private lateinit var tankHost: LinearLayout
    private lateinit var goalHost: LinearLayout

    private var state = LoveLanguageState()
    private var pendingAnswer: Int? = null
    private var renderGeneration = 0
    private var loaded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        store = BetaStore(this)
        partnerName = "Partner"
        if (savedInstanceState != null) {
            val pending = savedInstanceState.getInt(KEY_PENDING, -1)
            pendingAnswer = pending.takeIf { it in 0 until LoveTank.options.size }
        }

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
        }
        page.addView(ui.topBar("Love Languages") { finish() })
        page.addView(ui.space(4))

        heroHost = ui.vertical(0)
        page.addView(heroHost)
        page.addView(ui.space(10))

        quizHost = ui.vertical(0)
        page.addView(quizHost)

        resultHost = ui.vertical(0)
        page.addView(resultHost)

        page.addView(Colorful.run { ui.coloredSection("Love tanks", palette.accent4) })
        tankHost = ui.vertical(0)
        page.addView(tankHost)

        page.addView(Colorful.run { ui.coloredSection("This week's goal", palette.accent2) })
        goalHost = ui.vertical(0)
        page.addView(goalHost)

        setContentView(ui.scroll(page))
        renderStatic()
    }

    override fun onResume() {
        super.onResume()
        if (themeChangePending() || isGone()) return
        // H-2/3c: answers and tank readings are private, so observe screenshots on this screen.
        ScreenCaptureGuard.install(this)
        reload()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_PENDING, pendingAnswer ?: -1)
    }

    // ------------------------------------------------------------------- loading

    private fun reload() {
        val generation = ++renderGeneration
        runIo {
            val stored = runCatching { store.getJson(MODULE, KEY_STATE) }.getOrNull()
            val name = runCatching { repos.currentCouple()?.partner?.nickname }.getOrNull()
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                state = LoveLanguageState.fromJson(stored)
                partnerName = name?.takeIf { it.isNotBlank() } ?: "Partner"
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
    }

    private fun render() {
        renderHero()
        renderQuiz()
        renderResult()
        renderTanks()
        renderGoal()
    }

    private fun renderHero() {
        if (!::heroHost.isInitialized) return
        heroHost.removeAllViews()
        val complete = state.quizComplete
        val hero = Colorful.run { ui.gradientCard(palette.heroStart, palette.heroEnd, radiusDp = 22f) }
        val row = ui.horizontal()
        val copy = ui.vertical(0).apply {
            addView(ui.text(if (complete) "Your main language" else "Ten quick picks", 11f, palette.onHero, medium = true))
            addView(ui.space(4))
            addView(
                ui.text(
                    if (complete) LoveTank.topLanguage(state.answers).title else "Find your love language",
                    23f,
                    palette.onHero,
                    light = true,
                )
            )
            addView(ui.space(6))
            addView(
                ui.text(
                    if (complete) {
                        "A starting point for the conversation, not a verdict. Results are stored on this device."
                    } else {
                        "Two questions per language. Pick the answer that fits best; there is no right one."
                    },
                    12f,
                    palette.onHero,
                )
            )
        }
        row.addView(copy, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val ringColumn = ui.vertical(0).apply { gravity = Gravity.CENTER }
        ringColumn.addView(
            Colorful.run {
                ui.ring(
                    state.answers.size.toFloat() / LoveTank.questions.size,
                    palette.onHero,
                    sizeDp = 64,
                    strokeDp = 6,
                    trackAlpha = 0x4D,
                )
            }
        )
        ringColumn.addView(ui.space(4))
        ringColumn.addView(ui.text("${state.answers.size} of ${LoveTank.questions.size}", 11f, palette.onHero))
        row.addView(ringColumn)
        hero.addView(row)
        heroHost.addView(hero)
    }

    private fun renderQuiz() {
        if (!::quizHost.isInitialized) return
        quizHost.removeAllViews()
        if (state.quizComplete) return
        val index = state.answers.size.coerceIn(0, LoveTank.questions.lastIndex)
        val question = LoveTank.questions[index]
        val card = ui.card(18)
        card.addView(ui.label("Question ${index + 1} of ${LoveTank.questions.size}"))
        card.addView(ui.space(8))
        card.addView(ui.text(question.prompt, 18f, palette.ink, medium = true))
        card.addView(ui.space(12))
        LoveTank.options.forEachIndexed { option, label ->
            card.addView(
                ui.chip(
                    label,
                    selected = pendingAnswer == option,
                ) {
                    pendingAnswer = option
                    renderQuiz()
                }
            )
        }
        card.addView(ui.space(8))
        card.addView(
            ui.primaryButton("Next question") {
                answerCurrent(index)
            }
        )
        quizHost.addView(card)
    }

    private fun renderResult() {
        if (!::resultHost.isInitialized) return
        resultHost.removeAllViews()
        if (!state.quizComplete) return
        val scores = LoveTank.score(state.answers)
        val top = scores.keys.firstOrNull() ?: LoveTank.Language.WORDS
        val card = ui.card(18)
        card.addView(ui.label("Your breakdown"))
        card.addView(ui.space(6))
        card.addView(ui.text(top.title, 19f, palette.ink, medium = true))
        card.addView(ui.space(4))
        card.addView(ui.text(top.summary, 13f, palette.inkSoft))
        card.addView(ui.space(12))
        scores.forEach { (language, score) ->
            val row = ui.horizontal()
            row.addView(
                ui.text(language.title, 14f, palette.ink, medium = language == top),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            row.addView(ui.text("$score / $MAX_SCORE", 12f, palette.inkFaint))
            card.addView(row)
            card.addView(ui.space(5))
            card.addView(progressBar(score.toFloat() / MAX_SCORE, languageColor(language)))
            card.addView(ui.space(9))
        }
        card.addView(
            ui.ghostButton("Retake the quiz") {
                pendingAnswer = null
                state = state.copy(answers = emptyList())
                persist()
                render()
            }
        )
        resultHost.addView(card)
    }

    private fun renderTanks() {
        if (!::tankHost.isInitialized) return
        tankHost.removeAllViews()
        Person.entries.forEach { person -> tankHost.addView(tankCard(person)) }
    }

    private fun tankCard(person: Person): View {
        val fills = state.tanks[person] ?: 0
        val percent = LoveTank.tankPercent(fills, TANK_CAPACITY)
        val level = LoveTank.levelFor(percent)
        val title = if (person == Person.ME) "Your tank" else "$partnerName's tank"
        val accent = if (person == Person.ME) palette.primary else palette.accent2
        val card = ui.card(16)
        val row = ui.horizontal()
        row.addView(
            Colorful.run {
                ui.ring(percent / 100f, accent, sizeDp = 64, strokeDp = 7)
            }
        )
        row.addView(
            ui.vertical(0).apply {
                setPadding(ui.dp(14), 0, 0, 0)
                addView(ui.text(title, 16f, palette.ink, medium = true))
                addView(ui.space(4))
                addView(ui.text("$percent% · ${level.label}", 13f, accent, medium = true))
                addView(ui.space(3))
                addView(ui.text("$fills of $TANK_CAPACITY fills", 12f, palette.inkFaint))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        card.addView(row)
        card.addView(ui.space(10))
        val actions = ui.horizontal()
        actions.addView(
            ui.chip("Check-in +1", selected = false) {
                addFills(person, CHECK_IN_FILLS)
            }
        )
        actions.addView(
            ui.chip("Compliment +$COMPLIMENT_FILLS", selected = false) {
                addFills(person, COMPLIMENT_FILLS)
            }
        )
        card.addView(actions)
        return card
    }

    private fun renderGoal() {
        if (!::goalHost.isInitialized) return
        goalHost.removeAllViews()
        val today = TimeFmt.today()
        val week = LoveTank.weekIndex(today)
        val goal = LoveTank.nextGoal(week)
        val done = week in state.goalsDone

        val card = ui.card(18)
        card.addView(ui.label("Week of ${shortDate(weekStart(today))}"))
        card.addView(ui.space(6))
        card.addView(ui.text(goal.title, 18f, palette.ink, medium = true))
        card.addView(ui.space(4))
        card.addView(ui.body(goal.detail))
        card.addView(ui.space(10))
        card.addView(
            if (done) {
                ui.secondaryButton("Done this week") { toggleGoal(week) }
            } else {
                Colorful.run { ui.gradientButton("Mark this week done") { toggleGoal(week) } }
                    .apply { minimumHeight = ui.dp(48) }
            }
        )
        card.addView(ui.space(10))
        card.addView(ui.label("Recent weeks"))
        for (offset in 0 until GOAL_HISTORY_WEEKS) {
            val bucket = week - offset
            val wasDone = bucket in state.goalsDone
            val row = ui.horizontal()
            row.addView(
                ui.text(weekLabel(offset), 13f, palette.inkSoft),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            row.addView(
                ui.text(
                    if (wasDone) "Done" else "Not done",
                    12f,
                    if (wasDone) palette.success else palette.inkFaint,
                    medium = wasDone,
                )
            )
            row.setPadding(0, ui.dp(4), 0, ui.dp(4))
            card.addView(row)
        }
        goalHost.addView(card)
    }

    // ------------------------------------------------------------------ actions

    private fun answerCurrent(index: Int) {
        if (!loaded) return
        val choice = pendingAnswer
        if (choice == null) {
            ui.toast("Pick the answer that fits best first.")
            return
        }
        if (index != state.answers.size || index !in LoveTank.questions.indices) return
        val answers = state.answers + choice
        state = state.copy(answers = answers)
        pendingAnswer = null
        persist()
        render()
        if (answers.size == LoveTank.questions.size) {
            ui.toast("Quiz complete. Your breakdown is ready.")
        }
    }

    private fun addFills(person: Person, amount: Int) {
        if (!loaded) return
        val current = state.tanks[person] ?: 0
        if (current >= TANK_CAPACITY) {
            ui.toast("That tank is already full.")
            return
        }
        val updated = (current + amount).coerceAtMost(TANK_CAPACITY)
        state = state.copy(tanks = state.tanks + (person to updated))
        persist()
        renderTanks()
    }

    private fun toggleGoal(week: Int) {
        if (!loaded) return
        state = if (week in state.goalsDone) {
            state.copy(goalsDone = state.goalsDone - week)
        } else {
            state.copy(goalsDone = state.goalsDone + week)
        }
        persist()
        renderGoal()
    }

    // ------------------------------------------------------------------ helpers

    private fun languageColor(language: LoveTank.Language): Int = when (language) {
        LoveTank.Language.WORDS -> palette.primary
        LoveTank.Language.TIME -> palette.accent2
        LoveTank.Language.SERVICE -> palette.accent3
        LoveTank.Language.GIFTS -> palette.accent4
        LoveTank.Language.TOUCH -> palette.sky
    }

    /** Rounded track/fill bar drawn from palette tokens, correct in light and dark. */
    private fun progressBar(fraction: Float, color: Int): View {
        val track = palette.surfaceAlt
        return object : View(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), ui.dp(9))
            }

            override fun onDraw(canvas: Canvas) {
                val radius = height / 2f
                paint.color = track
                canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, paint)
                val filled = width * fraction.coerceIn(0f, 1f)
                if (filled > 0f) {
                    paint.color = color
                    canvas.drawRoundRect(0f, 0f, filled, height.toFloat(), radius, radius, paint)
                }
            }
        }
    }

    private fun weekLabel(offset: Int): String = when (offset) {
        0 -> "This week"
        1 -> "Last week"
        else -> "$offset weeks ago"
    }

    /** Monday of [date]'s week; used for the goal caption. */
    private fun weekStart(date: LocalDate): LocalDate =
        date.minusDays((date.dayOfWeek.value - 1).toLong())

    /** "30 Nov" style label; never an epoch-0 date because it comes from a real [LocalDate]. */
    private fun shortDate(date: LocalDate): String =
        "${date.dayOfMonth} ${date.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }}"

    // -------------------------------------------------------------------- state

    private data class LoveLanguageState(
        val answers: List<Int> = emptyList(),
        val tanks: Map<Person, Int> = emptyMap(),
        val goalsDone: Set<Int> = emptySet(),
    ) {
        val quizComplete: Boolean get() = answers.size >= LoveTank.questions.size

        fun toJson(): JSONObject {
            val answersJson = JSONArray()
            answers.take(LoveTank.questions.size).forEach { answersJson.put(it.coerceIn(0, 3)) }
            val tanksJson = JSONObject()
            Person.entries.forEach { person ->
                tanksJson.put(person.name, (tanks[person] ?: 0).coerceIn(0, TANK_CAPACITY))
            }
            val goalsJson = JSONArray()
            goalsDone.sorted().forEach { goalsJson.put(it) }
            return JSONObject()
                .put("answers", answersJson)
                .put("tanks", tanksJson)
                .put("goals", goalsJson)
        }

        companion object {
            /** Defensive parse: damaged values read as a fresh state, never throw. */
            fun fromJson(raw: JSONObject?): LoveLanguageState {
                if (raw == null) return LoveLanguageState()
                return runCatching {
                    val answersJson = raw.optJSONArray("answers") ?: JSONArray()
                    val answers = buildList {
                        for (index in 0 until minOf(answersJson.length(), LoveTank.questions.size)) {
                            add(answersJson.optInt(index, 0).coerceIn(0, 3))
                        }
                    }
                    val tanksJson = raw.optJSONObject("tanks") ?: JSONObject()
                    val tanks = buildMap {
                        Person.entries.forEach { person ->
                            put(person, tanksJson.optInt(person.name, 0).coerceIn(0, TANK_CAPACITY))
                        }
                    }
                    val goalsJson = raw.optJSONArray("goals") ?: JSONArray()
                    val goals = buildSet {
                        for (index in 0 until goalsJson.length()) add(goalsJson.optInt(index, 0))
                    }
                    LoveLanguageState(answers = answers, tanks = tanks, goalsDone = goals)
                }.getOrDefault(LoveLanguageState())
            }
        }
    }

    private companion object {
        /** One JSON snapshot under the `lovelang` module of the shared beta store. */
        const val MODULE = "lovelang"
        const val KEY_STATE = "state"
        const val KEY_PENDING = "pending"

        /** A full tank holds ten drops; a check-in adds one and a compliment adds two. */
        const val TANK_CAPACITY = 10
        const val CHECK_IN_FILLS = 1
        const val COMPLIMENT_FILLS = 2

        /** Two questions per language, each scored 0..3. */
        const val MAX_SCORE = 6
        const val GOAL_HISTORY_WEEKS = 4
    }
}
