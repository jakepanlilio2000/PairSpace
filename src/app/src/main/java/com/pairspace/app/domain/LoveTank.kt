// SPDX-License-Identifier: Apache-2.0

package com.pairspace.app.domain

import java.time.LocalDate

/**
 * The five love languages quiz, the shared "love tank" gauge and the recurring weekly goal.
 *
 * All rules live here as plain Kotlin so the screen tests and the JVM suite agree: answers are a
 * fixed list of ten picks (two questions per language, each scored 0..3), the tank is a bounded
 * percentage, and goals rotate with the calendar week instead of the clock time.
 */
object LoveTank {

    /** The five languages, in the fixed tie-break order used by [score]. */
    enum class Language(val title: String, val summary: String) {
        WORDS("Words of Affirmation", "Encouragement that is spoken or written"),
        TIME("Quality Time", "Undivided attention, phone down"),
        SERVICE("Acts of Service", "Help that makes the day lighter"),
        GIFTS("Receiving Gifts", "Thoughtful tokens, never a price tag"),
        TOUCH("Physical Touch", "Affectionate closeness and warmth"),
    }

    /** One quiz question, always tied to exactly one language. */
    data class Question(
        val language: Language,
        val prompt: String,
        val options: List<String>,
    )

    /** How full a partner's tank reads, once a percentage is known. */
    enum class Level(val label: String, val minPercent: Int) {
        EMPTY("Needs a little care", 0),
        LOW("A gentle top-up", 25),
        WARM("Warm and steady", 50),
        FULL("Running over", 80),
    }

    /** A weekly, repeating goal. [index] is stable so the screen can tick it per week. */
    data class Goal(
        val index: Int,
        val title: String,
        val detail: String,
        val language: Language,
    )

    /** The shared answer scale; the screen renders these as four selectable chips. */
    val options: List<String> = listOf("Not really", "A little", "Quite a bit", "Very much")

    /**
     * Ten questions in a fixed order: two per language, grouped by [Language] declaration order.
     * The answer list is indexed against this order, so it must only ever be appended to.
     */
    val questions: List<Question> = listOf(
        Question(
            Language.WORDS,
            "A heartfelt message from me turns your day around.",
            options,
        ),
        Question(
            Language.WORDS,
            "You remember the small things I said I liked.",
            options,
        ),
        Question(
            Language.TIME,
            "An evening with no plans and no phones sounds like a good night.",
            options,
        ),
        Question(
            Language.TIME,
            "You notice when I am distracted and make room for me.",
            options,
        ),
        Question(
            Language.SERVICE,
            "Me taking one thing off your list means a lot to you.",
            options,
        ),
        Question(
            Language.SERVICE,
            "You notice the small chores I do without being asked.",
            options,
        ),
        Question(
            Language.GIFTS,
            "A small surprise that shows you were thinking of me lands well.",
            options,
        ),
        Question(
            Language.GIFTS,
            "You keep the little things I have given you.",
            options,
        ),
        Question(
            Language.TOUCH,
            "A hug when we meet makes the rest of the day better.",
            options,
        ),
        Question(
            Language.TOUCH,
            "Sitting close together while we talk feels grounding.",
            options,
        ),
    )

    /** Weekly goals, rotated by [nextGoal]. [Language] is the habit the goal feeds. */
    val goals: List<Goal> = listOf(
        Goal(
            index = 0,
            title = "One sentence of appreciation a day",
            detail = "Say one specific thing you appreciate, every day this week. Notes count.",
            language = Language.WORDS,
        ),
        Goal(
            index = 1,
            title = "Twenty phone-free minutes",
            detail = "Put both phones out of reach for twenty minutes together, twice this week.",
            language = Language.TIME,
        ),
        Goal(
            index = 2,
            title = "Take one thing off each other's list",
            detail = "Each of you quietly handles one small task the other was dreading.",
            language = Language.SERVICE,
        ),
        Goal(
            index = 3,
            title = "A tiny, thoughtful token",
            detail = "Bring home or bookmark one small thing that made you think of each other.",
            language = Language.GIFTS,
        ),
        Goal(
            index = 4,
            title = "A real hug hello",
            detail = "Pause for a proper hug every time you meet, and again before bed.",
            language = Language.TOUCH,
        ),
        Goal(
            index = 5,
            title = "Ask one new question",
            detail = "Use a deck card you have not tried and listen without filling the silence.",
            language = Language.WORDS,
        ),
    )

    /**
     * Sums [answers] by language in the fixed question order.
     *
     * The result always contains all five languages and is ordered high score first, with ties
     * broken by [Language] declaration order, so the first entry is a stable "top language".
     * Missing answers count as 0; each answer is clamped to 0..3 so a corrupt stored value can
     * never dominate the result.
     */
    fun score(answers: List<Int>): Map<Language, Int> {
        val totals = LinkedHashMap<Language, Int>()
        Language.entries.forEach { totals[it] = 0 }
        questions.forEachIndexed { index, question ->
            val value = answers.getOrElse(index) { 0 }.coerceIn(0, 3)
            totals[question.language] = totals.getValue(question.language) + value
        }
        return totals.entries
            .sortedWith(compareByDescending<Map.Entry<Language, Int>> { it.value }
                .thenBy { it.key.ordinal })
            .associateTo(LinkedHashMap()) { it.key to it.value }
    }

    /** The highest scoring language; ties resolve to the first in declaration order. */
    fun topLanguage(answers: List<Int>): Language = score(answers).keys.first()

    /**
     * How full the tank is, in percent.
     *
     * A non-positive capacity means "no tank yet" (0%, never a division by zero) and fills are
     * never negative. The multiplication runs in [Long] so a saturated fill count cannot wrap,
     * and the result is clamped to 0..100.
     */
    fun tankPercent(fills: Int, capacity: Int): Int {
        if (capacity <= 0) return 0
        val percent = fills.coerceAtLeast(0).toLong() * 100L / capacity.toLong()
        return percent.coerceIn(0L, 100L).toInt()
    }

    /** The level shown next to the gauge for [percent]; out-of-range input is clamped. */
    fun levelFor(percent: Int): Level {
        val clamped = percent.coerceIn(0, 100)
        return Level.entries.last { clamped >= it.minPercent }
    }

    /**
     * The goal for calendar week [weekIndex].
     *
     * [weekIndex] is any integer (the screen derives it from the date); negative or very large
     * values simply wrap, so the choice is deterministic and never throws.
     */
    fun nextGoal(weekIndex: Int): Goal {
        if (goals.isEmpty()) return Goal(0, "A small kind act", "Choose one small act of care together.", Language.SERVICE)
        val index = ((weekIndex.toLong() % goals.size) + goals.size) % goals.size
        return goals[index.toInt()]
    }

    /** The week bucket for [date]: Monday-based weeks since the epoch, stable across launches. */
    fun weekIndex(date: LocalDate): Int =
        Math.floorDiv(date.toEpochDay() + 3L, 7L).toInt()
}
