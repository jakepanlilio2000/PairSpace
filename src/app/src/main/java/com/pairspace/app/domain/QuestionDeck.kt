// SPDX-License-Identifier: Apache-2.0

package com.pairspace.app.domain

import java.time.LocalDate

/**
 * The curated question banks behind the daily question deck.
 *
 * Everything here is fixed local data: no network, no model call, nothing generated at runtime.
 * The screen shows one question per day and hides each answer until both partners have written
 * one; this object owns the rules for that (the daily pick, reveal gating and per-deck progress)
 * so they can be tested without an Android device.
 *
 * Question ids are stable: they are the index in [questions], and they are what the screen
 * stores in `BetaStore` (answered ids, history). They must never be renumbered, only appended.
 */
object QuestionDeck {

    /** A curated deck. [title] is the card heading, [hint] the one-line explanation under it. */
    enum class Category(val title: String, val hint: String) {
        LOVE_MAPS("Love Maps", "The small details that make up each other's world"),
        OPEN_ENDED("Open-Ended", "No right answer, just somewhere to start"),
        RITUALS("Rituals of Connection", "Small, repeated ways of choosing each other"),
    }

    /** One fixed question. [id] is stable across releases. */
    data class Question(
        val id: Int,
        val category: Category,
        val text: String,
    )

    /** How much of one deck has been answered. */
    data class Progress(val answered: Int, val total: Int) {
        /** Whole percentage, clamped to 0..100 for a progress bar. */
        val percent: Int get() = if (total <= 0) 0 else (answered * 100 / total).coerceIn(0, 100)

        /** True when every card in the deck has an answer. */
        val complete: Boolean get() = total > 0 && answered >= total

        /** "3 of 6" style caption; never renders a stale count. */
        val label: String get() = "$answered of $total"
    }

    /** Card text per deck, in display order. Append only: ids are derived from this order. */
    private val texts: Map<Category, List<String>> = linkedMapOf(
        Category.LOVE_MAPS to listOf(
            "What is a small thing that made you feel cared for this week?",
            "What does an ordinary, perfect evening look like for you?",
            "Which place from your childhood still feels like home?",
            "What is something you are quietly proud of that you rarely mention?",
            "Who is someone outside us that you call when you need to talk?",
            "What is a song that always puts you in a good mood?",
        ),
        Category.OPEN_ENDED to listOf(
            "What has been on your mind lately that you have not said out loud?",
            "If we had a free weekend and no plans, what would you want to do together?",
            "What do you wish we made more time for?",
            "How have you been feeling about us this month?",
            "What is something you are looking forward to?",
            "When did you last feel truly rested?",
        ),
        Category.RITUALS to listOf(
            "Which small routine of ours would you miss the most?",
            "What is one thing we could do every week to stay close?",
            "How do you like to be greeted after a long day?",
            "What is a ritual from your family you would like us to keep?",
            "When do you feel most like a team with me?",
            "What is a tiny gesture that never fails to reach you?",
        ),
    )

    /** Every question across every deck, ids in bank order starting at zero. */
    val questions: List<Question> = buildList {
        var id = 0
        Category.entries.forEach { category ->
            texts.getValue(category).forEach { text ->
                add(Question(id = id, category = category, text = text))
                id += 1
            }
        }
    }

    /** The questions of one deck, in bank order. */
    fun bank(category: Category): List<Question> = questions.filter { it.category == category }

    /**
     * Deterministic daily pick for [date] over a bank of [size] entries.
     *
     * Uses the local calendar day, not the clock time, so the question changes exactly at
     * midnight and is identical on every launch that day. Consecutive dates walk the bank by
     * one; negative epoch days (pre-1970 test fixtures) are wrapped into range. A non-positive
     * size yields 0 instead of throwing.
     */
    fun dailyIndex(date: LocalDate, size: Int = questions.size): Int {
        if (size <= 0) return 0
        val day = date.toEpochDay() % size.toLong()
        return ((day + size) % size).toInt()
    }

    /** The question shown on [date]; never null because the banks are non-empty. */
    fun dailyQuestion(date: LocalDate): Question = questions[dailyIndex(date)]

    /** True only when both partners wrote something that is not just whitespace. */
    fun canReveal(mine: String?, theirs: String?): Boolean =
        !mine.isNullOrBlank() && !theirs.isNullOrBlank()

    /**
     * The first question that has not been seen yet, or 0 when every card has been seen
     * (the deck starts a fresh round instead of wedging on the last card).
     */
    fun nextUnseen(seen: Set<Int>): Int =
        questions.firstOrNull { it.id !in seen }?.id ?: 0

    /** Answered/total counts for one deck; ids not in that deck are ignored. */
    fun categoryProgress(category: Category, answered: Set<Int>): Progress {
        val deck = bank(category)
        return Progress(answered = deck.count { it.id in answered }, total = deck.size)
    }
}
