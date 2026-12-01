// SPDX-License-Identifier: Apache-2.0

package com.pairspace.app.features.decks

import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.domain.QuestionDeck
import com.pairspace.app.features.beta.BetaStore
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/**
 * Daily question deck: one curated prompt per day, answered privately by each partner and
 * revealed only once both answers are in.
 *
 * The partner is local and simulated (there is no network), so both sides are typed on this
 * device: each partner taps "Answer privately", the answer disappears from the screen, and the
 * pair stays hidden until both are stored. Decks, per-deck progress and the reveal history are
 * kept in the shared [BetaStore] JSON store, written on [runIo] and rendered from a snapshot.
 */
class QuestionDeckActivity : BaseActivity() {

    private enum class Person { ME, PARTNER }

    private lateinit var ui: Ui
    private lateinit var store: BetaStore
    private lateinit var partnerName: String

    private lateinit var heroHost: LinearLayout
    private lateinit var dailyHost: LinearLayout
    private lateinit var categoryRow: LinearLayout
    private lateinit var progressHost: LinearLayout
    private lateinit var historyHost: LinearLayout

    private var state = DeckState()
    private var selectedCategory: QuestionDeck.Category? = null
    private var editing: Person? = null
    private var draftMine: String = ""
    private var draftTheirs: String = ""
    private var mineInput: EditText? = null
    private var partnerInput: EditText? = null
    private var renderGeneration = 0
    private var loaded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        store = BetaStore(this)
        partnerName = "Partner"
        if (savedInstanceState != null) {
            draftMine = savedInstanceState.getString(KEY_DRAFT_MINE).orEmpty()
            draftTheirs = savedInstanceState.getString(KEY_DRAFT_THEIRS).orEmpty()
            editing = savedInstanceState.getString(KEY_EDITING)
                ?.let { runCatching { Person.valueOf(it) }.getOrNull() }
            selectedCategory = savedInstanceState.getString(KEY_CATEGORY)
                ?.let { runCatching { QuestionDeck.Category.valueOf(it) }.getOrNull() }
        }

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
        }
        page.addView(ui.topBar("Question Deck") { finish() })
        page.addView(ui.space(4))

        heroHost = ui.vertical(0)
        page.addView(heroHost)
        page.addView(ui.space(10))

        dailyHost = ui.vertical(0)
        page.addView(dailyHost)

        page.addView(Colorful.run { ui.coloredSection("Decks", palette.accent2) })
        val chipsScroller = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        categoryRow = ui.horizontal()
        chipsScroller.addView(categoryRow)
        page.addView(chipsScroller)
        page.addView(ui.space(8))

        progressHost = ui.vertical(0)
        page.addView(progressHost)

        page.addView(Colorful.run { ui.coloredSection("Revealed history", palette.accent3) })
        historyHost = ui.vertical(0)
        page.addView(historyHost)

        setContentView(ui.scroll(page))
        renderStatic()
    }

    override fun onResume() {
        super.onResume()
        if (themeChangePending() || isGone()) return
        // H-2/3c: the private answers are a sensitive surface, so screenshots are observed here.
        ScreenCaptureGuard.install(this)
        reload()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        captureDrafts()
        super.onSaveInstanceState(outState)
        outState.putString(KEY_DRAFT_MINE, draftMine)
        outState.putString(KEY_DRAFT_THEIRS, draftTheirs)
        outState.putString(KEY_EDITING, editing?.name)
        outState.putString(KEY_CATEGORY, selectedCategory?.name)
    }

    // ------------------------------------------------------------------- loading

    /**
     * Reads the stored deck snapshot (and the partner name) off the UI thread, normalises the
     * current question to today's prompt, then paints from memory. A generation guard drops a
     * slow read that a newer resume already replaced.
     */
    private fun reload() {
        val generation = ++renderGeneration
        val today = TimeFmt.today()
        runIo {
            val stored = runCatching { store.getJson(MODULE, KEY_STATE) }.getOrNull()
            val name = runCatching { repos.currentCouple()?.partner?.nickname }.getOrNull()
            val snapshot = DeckState.fromJson(stored, today)
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                partnerName = name?.takeIf { it.isNotBlank() } ?: "Partner"
                val normalised = snapshot.withToday(today)
                state = normalised
                loaded = true
                if (normalised != snapshot) persist()
                render()
            }
        }
    }

    /** Writes the snapshot on the io executor; never called from a database callback. */
    private fun persist() {
        val json = state.toJson()
        runIo { runCatching { store.putJson(MODULE, KEY_STATE, json) } }
    }

    // ------------------------------------------------------------------- render

    private fun renderStatic() {
        renderHero()
        renderCategories()
    }

    private fun render() {
        renderHero()
        renderDaily()
        renderCategories()
        renderProgress()
        renderHistory()
    }

    private fun renderHero() {
        if (!::heroHost.isInitialized) return
        heroHost.removeAllViews()
        val answered = state.answers.count { QuestionDeck.canReveal(it.value.mine, it.value.theirs) }
        val total = QuestionDeck.questions.size
        val hero = Colorful.run { ui.gradientCard(palette.heroStart, palette.heroEnd, radiusDp = 22f) }
        val row = ui.horizontal()
        row.addView(
            ui.vertical(0).apply {
                addView(ui.text("Daily prompt", 11f, palette.onHero, medium = true))
                addView(ui.space(4))
                addView(ui.text(dayLabel(TimeFmt.today()), 24f, palette.onHero, light = true))
                addView(ui.space(6))
                addView(
                    ui.text(
                        "Answer privately, then compare. Both answers stay hidden until you each write one.",
                        12f,
                        palette.onHero,
                    )
                )
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val ringColumn = ui.vertical(0).apply { gravity = Gravity.CENTER }
        ringColumn.addView(
            Colorful.run {
                ui.ring(
                    if (total <= 0) 0f else answered.toFloat() / total,
                    palette.onHero,
                    sizeDp = 64,
                    strokeDp = 6,
                    trackAlpha = 0x4D,
                )
            }
        )
        ringColumn.addView(ui.space(4))
        ringColumn.addView(ui.text("$answered of $total", 11f, palette.onHero))
        row.addView(ringColumn)
        hero.addView(row)
        heroHost.addView(hero)
    }

    private fun renderDaily() {
        if (!::dailyHost.isInitialized) return
        captureDrafts()
        dailyHost.removeAllViews()
        val question = currentQuestion()
        val record = state.answers[question.id]
        val mine = record?.mine.orEmpty()
        val theirs = record?.theirs.orEmpty()
        val revealed = question.id in state.revealed

        val card = ui.card(18)
        card.addView(ui.label(question.category.title))
        card.addView(ui.space(8))
        card.addView(ui.text(question.text, 20f, palette.ink, medium = true))
        card.addView(ui.space(10))

        if (revealed) {
            card.addView(answerBlock("You", mine, palette.primary))
            card.addView(answerBlock(partnerName, theirs, palette.accent2))
            card.addView(
                ui.secondaryButton("Next question") {
                    advanceQuestion()
                }
            )
        } else {
            card.addView(personSection(Person.ME, mine))
            card.addView(ui.divider())
            card.addView(personSection(Person.PARTNER, theirs))
            if (QuestionDeck.canReveal(mine, theirs)) {
                card.addView(ui.space(10))
                card.addView(
                    Colorful.run {
                        ui.gradientButton("Reveal both answers") { reveal(question.id) }
                    }.apply { minimumHeight = ui.dp(48) }
                )
            } else {
                card.addView(ui.space(6))
                card.addView(
                    ui.text(
                        "The reveal unlocks as soon as both answers are in.",
                        12f,
                        palette.inkFaint,
                    )
                )
            }
        }
        dailyHost.addView(card)
    }

    /**
     * One partner's row: an inline private field while answering, a status line once answered,
     * and a 48 dp "Change" target to answer again (never shown after the pair is revealed).
     */
    private fun personSection(person: Person, answer: String): View {
        val answered = answer.isNotBlank()
        val isEditing = editing == person
        val holder = ui.vertical(4)
        val title = if (person == Person.ME) "You" else partnerName
        if (isEditing) {
            holder.addView(ui.label(title))
            val input = ui.input(
                "Write your answer privately",
                singleLine = false,
                maxLength = MAX_ANSWER,
            )
            if (person == Person.ME) {
                mineInput = input
                input.setText(draftMine)
            } else {
                partnerInput = input
                input.setText(draftTheirs)
            }
            holder.addView(input)
            holder.addView(
                ui.secondaryButton("Save private answer") {
                    captureDrafts()
                    submitAnswer(person)
                }
            )
            holder.addView(
                smallAction("Cancel") {
                    editing = null
                    draftMine = ""
                    draftTheirs = ""
                    renderDaily()
                }
            )
        } else {
            val row = ui.horizontal()
            row.addView(
                ui.vertical(0).apply {
                    addView(ui.text(title, 15f, palette.ink, medium = true))
                    addView(ui.space(3))
                    addView(
                        ui.text(
                            if (answered) "Answered privately" else "Not answered yet",
                            12f,
                            if (answered) palette.success else palette.inkFaint,
                        )
                    )
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            if (answered) {
                row.addView(smallAction("Change") {
                    editing = person
                    if (person == Person.ME) draftMine = "" else draftTheirs = ""
                    renderDaily()
                })
            } else {
                row.addView(
                    ui.chip("Answer privately", selected = false) {
                        editing = person
                        if (person == Person.ME) draftMine = "" else draftTheirs = ""
                        renderDaily()
                    }
                )
            }
            holder.addView(row)
        }
        return holder
    }

    private fun answerBlock(who: String, answer: String, accent: Int): View {
        val block = Colorful.run { ui.tintedCard(accent, 14) }
        block.addView(ui.label(who))
        block.addView(ui.space(4))
        block.addView(ui.body(answer.ifBlank { "No answer was stored." }))
        return block
    }

    private fun smallAction(label: String, onClick: () -> Unit): TextView =
        ui.text(label, 13f, palette.primary, medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6))
            ui.minTarget(this, 48)
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun renderCategories() {
        if (!::categoryRow.isInitialized) return
        categoryRow.removeAllViews()
        val answered = answeredIds()
        categoryRow.addView(
            ui.chip("All decks", selectedCategory == null) {
                selectedCategory = null
                renderCategories()
                renderProgress()
            }
        )
        QuestionDeck.Category.entries.forEach { category ->
            val progress = QuestionDeck.categoryProgress(category, answered)
            categoryRow.addView(
                ui.chip("${category.title} ${progress.answered}/${progress.total}", selectedCategory == category) {
                    selectedCategory = if (selectedCategory == category) null else category
                    renderCategories()
                    renderProgress()
                }
            )
        }
    }

    private fun renderProgress() {
        if (!::progressHost.isInitialized) return
        progressHost.removeAllViews()
        val answered = answeredIds()
        QuestionDeck.Category.entries.forEach { category ->
            val progress = QuestionDeck.categoryProgress(category, answered)
            val card = ui.card(14)
            val header = ui.horizontal()
            header.addView(
                ui.text(category.title, 15f, palette.ink, medium = true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            header.addView(ui.text(progress.label, 12f, palette.inkFaint))
            card.addView(header)
            card.addView(ui.space(3))
            card.addView(ui.text(category.hint, 12f, palette.inkFaint))
            card.addView(ui.space(8))
            card.addView(progressBar(progress.percent / 100f, palette.accent2))
            if (progress.complete) {
                card.addView(ui.space(6))
                card.addView(ui.text("This deck is complete. Keep the ritual going.", 12f, palette.success))
            }
            progressHost.addView(card)
        }
    }

    private fun renderHistory() {
        if (!::historyHost.isInitialized) return
        historyHost.removeAllViews()
        val revealed = state.answers.entries
            .filter { it.key in state.revealed }
            .sortedByDescending { it.value.day }
            .take(HISTORY_LIMIT)
        if (revealed.isEmpty()) {
            historyHost.addView(
                ui.card(16).apply {
                    addView(ui.empty("Revealed answers will collect here, one card at a time."))
                    addView(
                        ui.text(
                            "Nothing is shared until both of you have written an answer.",
                            12f,
                            palette.inkFaint,
                        )
                    )
                }
            )
            return
        }
        revealed.forEach { (id, record) ->
            val question = QuestionDeck.questions.getOrNull(id) ?: return@forEach
            val card = ui.card(14)
            card.addView(ui.label(question.category.title))
            card.addView(ui.space(5))
            card.addView(ui.text(question.text, 14f, palette.ink, medium = true))
            card.addView(ui.space(8))
            card.addView(ui.text("You", 11f, palette.primary, medium = true))
            card.addView(ui.body(record.mine))
            card.addView(ui.space(6))
            card.addView(ui.text(partnerName, 11f, palette.accent2, medium = true))
            card.addView(ui.body(record.theirs))
            card.addView(ui.space(6))
            card.addView(ui.text(dayLabel(record.day), 11f, palette.inkFaint))
            historyHost.addView(card)
        }
    }

    // ------------------------------------------------------------------ actions

    private fun currentQuestion(): QuestionDeck.Question {
        val today = TimeFmt.today()
        val stored = state.currentId
        if (state.currentDay == today && stored != null) {
            QuestionDeck.questions.getOrNull(stored)?.let { return it }
        }
        return QuestionDeck.dailyQuestion(today)
    }

    private fun answeredIds(): Set<Int> = state.answers
        .filterValues { QuestionDeck.canReveal(it.mine, it.theirs) }
        .keys

    private fun captureDrafts() {
        if (editing == Person.ME) draftMine = mineInput?.text?.toString().orEmpty()
        if (editing == Person.PARTNER) draftTheirs = partnerInput?.text?.toString().orEmpty()
    }

    private fun submitAnswer(person: Person) {
        if (!loaded) return
        val question = currentQuestion()
        val value = (if (person == Person.ME) draftMine else draftTheirs).trim()
        if (value.isEmpty()) {
            ui.toast("Write something first; the answer is what unlocks the reveal.")
            return
        }
        val existing = state.answers[question.id]
        val updated = when (person) {
            Person.ME -> (existing ?: AnswerRecord(day = TimeFmt.today())).copy(
                mine = value,
                day = TimeFmt.today(),
            )
            Person.PARTNER -> (existing ?: AnswerRecord(day = TimeFmt.today())).copy(
                theirs = value,
                day = TimeFmt.today(),
            )
        }
        state = state.copy(answers = state.answers + (question.id to updated))
        editing = null
        draftMine = ""
        draftTheirs = ""
        persist()
        render()
        if (QuestionDeck.canReveal(updated.mine, updated.theirs)) {
            ui.toast("Both answers are in. Reveal when you are ready.")
        }
    }

    private fun reveal(questionId: Int) {
        val record = state.answers[questionId] ?: return
        if (!QuestionDeck.canReveal(record.mine, record.theirs)) return
        if (questionId in state.revealed) return
        state = state.copy(revealed = state.revealed + questionId)
        persist()
        render()
    }

    private fun advanceQuestion() {
        val seen = buildSet {
            addAll(state.answers.keys)
            addAll(state.revealed)
            add(currentQuestion().id)
        }
        val pool = selectedCategory?.let { QuestionDeck.bank(it) } ?: QuestionDeck.questions
        val next = pool.firstOrNull { it.id !in seen } ?: pool.firstOrNull() ?: return
        state = state.copy(currentId = next.id, currentDay = TimeFmt.today())
        editing = null
        draftMine = ""
        draftTheirs = ""
        persist()
        render()
    }

    // ------------------------------------------------------------------ helpers

    /** Rounded track/fill bar drawn with palette tokens so it is correct in both themes. */
    private fun progressBar(fraction: Float, color: Int): View {
        val track = palette.surfaceAlt
        return object : View(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                setMeasuredDimension(
                    MeasureSpec.getSize(widthMeasureSpec),
                    ui.dp(8),
                )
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

    private fun dayLabel(date: LocalDate): String =
        TimeFmt.humanDay(TimeFmt.startOfDayMs(date))

    // -------------------------------------------------------------------- state

    private data class AnswerRecord(
        val mine: String = "",
        val theirs: String = "",
        val day: LocalDate = LocalDate.now(),
    )

    private data class DeckState(
        val currentId: Int? = null,
        val currentDay: LocalDate? = null,
        val answers: Map<Int, AnswerRecord> = emptyMap(),
        val revealed: Set<Int> = emptySet(),
    ) {
        /** Picks today's prompt when the stored pick belongs to an earlier day. */
        fun withToday(today: LocalDate): DeckState =
            if (currentId != null && currentDay == today) {
                this
            } else {
                copy(
                    currentId = QuestionDeck.dailyQuestion(today).id,
                    currentDay = today,
                )
            }

        fun toJson(): JSONObject {
            val answersJson = JSONObject()
            answers.toSortedMap().forEach { (id, record) ->
                if (id !in QuestionDeck.questions.indices) return@forEach
                answersJson.put(
                    id.toString(),
                    JSONObject()
                        .put("mine", record.mine)
                        .put("theirs", record.theirs)
                        .put("day", TimeFmt.isoDate(record.day)),
                )
            }
            val revealedJson = JSONArray()
            revealed.sorted().filter { it in QuestionDeck.questions.indices }.forEach { revealedJson.put(it) }
            return JSONObject()
                .put("currentId", currentId ?: QuestionDeck.dailyQuestion(TimeFmt.today()).id)
                .put("day", currentDay?.let { TimeFmt.isoDate(it) } ?: TimeFmt.isoDate(TimeFmt.today()))
                .put("answers", answersJson)
                .put("revealed", revealedJson)
        }

        companion object {
            /** Defensive parse: a damaged or partial value reads as an empty deck, never throws. */
            fun fromJson(raw: JSONObject?, today: LocalDate): DeckState {
                if (raw == null) return DeckState()
                return runCatching {
                    val answersJson = raw.optJSONObject("answers") ?: JSONObject()
                    val answers = LinkedHashMap<Int, AnswerRecord>()
                    for (key in answersJson.keys()) {
                        val id = key.toIntOrNull() ?: continue
                        if (id !in QuestionDeck.questions.indices) continue
                        val entry = answersJson.optJSONObject(key) ?: continue
                        answers[id] = AnswerRecord(
                            mine = entry.optString("mine"),
                            theirs = entry.optString("theirs"),
                            day = TimeFmt.parseDateOrNull(entry.optString("day")) ?: today,
                        )
                    }
                    val revealedJson = raw.optJSONArray("revealed") ?: JSONArray()
                    val revealed = buildSet {
                        for (index in 0 until revealedJson.length()) {
                            val id = revealedJson.optInt(index, -1)
                            if (id in QuestionDeck.questions.indices) add(id)
                        }
                    }
                    DeckState(
                        currentId = raw.optInt("currentId", -1)
                            .takeIf { it in QuestionDeck.questions.indices },
                        currentDay = TimeFmt.parseDateOrNull(raw.optString("day")),
                        answers = answers,
                        revealed = revealed,
                    )
                }.getOrDefault(DeckState())
            }
        }
    }

    private companion object {
        /** One JSON snapshot under the `decks` module of the shared beta store. */
        const val MODULE = "decks"
        const val KEY_STATE = "state"
        const val MAX_ANSWER = 500
        const val HISTORY_LIMIT = 6
        const val KEY_DRAFT_MINE = "draft_mine"
        const val KEY_DRAFT_THEIRS = "draft_theirs"
        const val KEY_EDITING = "editing"
        const val KEY_CATEGORY = "category"
    }
}
