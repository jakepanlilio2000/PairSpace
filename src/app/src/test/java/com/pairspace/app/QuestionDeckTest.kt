// SPDX-License-Identifier: Apache-2.0

package com.pairspace.app

import com.pairspace.app.domain.QuestionDeck
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * Contract for the pure daily-question deck (`domain/QuestionDeck.kt`).
 *
 * Properties pinned here: the daily pick is deterministic per calendar date and walks the bank
 * one step per day; answers of only whitespace count as unanswered for both partners; the
 * "next unseen" helper wraps only when the whole bank has been seen; and per-deck progress
 * counts only that deck's ids.
 */
class QuestionDeckTest {

    // ---------------------------------------------------------------- banks

    @Test
    fun `every deck has a fixed non-empty bank with unique stable ids`() {
        assertEquals("18 curated cards", 18, QuestionDeck.questions.size)
        assertEquals(18, QuestionDeck.questions.map { it.id }.toSet().size)
        assertEquals(
            "ids are the bank order starting at zero",
            (0 until QuestionDeck.questions.size).toList(),
            QuestionDeck.questions.map { it.id },
        )
        QuestionDeck.Category.entries.forEach { category ->
            val deck = QuestionDeck.bank(category)
            assertEquals("${category.title} must hold six cards", 6, deck.size)
            assertTrue("${category.title} cards must all belong to that deck", deck.all { it.category == category })
            assertTrue("${category.title} text must not be blank", deck.all { it.text.isNotBlank() })
        }
    }

    @Test
    fun `decks are disjoint and cover every question`() {
        val ids = QuestionDeck.Category.entries.flatMap { category ->
            QuestionDeck.bank(category).map { it.id }
        }
        assertEquals(QuestionDeck.questions.size, ids.size)
        assertEquals(QuestionDeck.questions.map { it.id }.toSet(), ids.toSet())
        // No card is filed under two decks.
        assertEquals(ids.size, ids.toSet().size)
    }

    // ------------------------------------------------------------- dailyIndex

    @Test
    fun `daily index is deterministic for the same date`() {
        val date = LocalDate.of(2026, 12, 1)
        val first = QuestionDeck.dailyIndex(date, QuestionDeck.questions.size)
        repeat(10) {
            assertEquals(first, QuestionDeck.dailyIndex(date, QuestionDeck.questions.size))
        }
        assertEquals(QuestionDeck.dailyQuestion(date).id, QuestionDeck.dailyIndex(date))
    }

    @Test
    fun `daily index stays inside the bank for a long run of dates`() {
        var date = LocalDate.of(1960, 1, 1)
        repeat(2_000) {
            val index = QuestionDeck.dailyIndex(date, QuestionDeck.questions.size)
            assertTrue("$date produced $index", index in 0 until QuestionDeck.questions.size)
            date = date.plusDays(1)
        }
    }

    @Test
    fun `consecutive dates advance the daily index by exactly one and wrap`() {
        val size = 18
        var date = LocalDate.of(2026, 1, 1)
        repeat(60) {
            val today = QuestionDeck.dailyIndex(date, size)
            val tomorrow = QuestionDeck.dailyIndex(date.plusDays(1), size)
            assertEquals("$date -> $tomorrow", (today + 1) % size, tomorrow)
            date = date.plusDays(1)
        }
    }

    @Test
    fun `daily index covers every slot in one bank sized run of days`() {
        val size = QuestionDeck.questions.size
        val start = LocalDate.of(2026, 3, 1)
        val picks = (0 until size).map { QuestionDeck.dailyIndex(start.plusDays(it.toLong()), size) }
        assertEquals("each slot is used once per cycle", (0 until size).toSet(), picks.toSet())
    }

    @Test
    fun `daily index handles an empty bank and pre-epoch dates without throwing`() {
        assertEquals(0, QuestionDeck.dailyIndex(LocalDate.of(2026, 1, 1), 0))
        assertEquals(0, QuestionDeck.dailyIndex(LocalDate.of(2026, 1, 1), -4))
        // 1969-12-31 is epoch day -1: it must wrap to the last slot, never a negative index.
        assertEquals(17, QuestionDeck.dailyIndex(LocalDate.of(1969, 12, 31), 18))
        // Different dates normally pick different cards.
        assertNotEquals(
            QuestionDeck.dailyIndex(LocalDate.of(2026, 1, 1), 18),
            QuestionDeck.dailyIndex(LocalDate.of(2026, 1, 2), 18),
        )
    }

    // --------------------------------------------------------------- canReveal

    @Test
    fun `canReveal needs both answers`() {
        assertTrue(QuestionDeck.canReveal("A quiet evening with you.", "A walk by the river."))
        assertFalse("only mine is answered", QuestionDeck.canReveal("A quiet evening.", null))
        assertFalse("only theirs is answered", QuestionDeck.canReveal(null, "A walk by the river."))
        assertFalse(QuestionDeck.canReveal(null, null))
    }

    @Test
    fun `canReveal treats empty and whitespace answers as unanswered`() {
        assertFalse(QuestionDeck.canReveal("", "A walk by the river."))
        assertFalse(QuestionDeck.canReveal("A quiet evening.", ""))
        assertFalse(QuestionDeck.canReveal("   ", "\t\n"))
        assertFalse(QuestionDeck.canReveal("", ""))
        assertFalse(QuestionDeck.canReveal("   ", "A walk by the river."))
        assertFalse(QuestionDeck.canReveal("A quiet evening.", "  \n "))
    }

    @Test
    fun `canReveal accepts answers surrounded by whitespace`() {
        assertTrue(QuestionDeck.canReveal("  A quiet evening.  ", "\nA walk by the river.\t"))
        assertTrue(QuestionDeck.canReveal("ok", "ok"))
    }

    // --------------------------------------------------------------- nextUnseen

    @Test
    fun `next unseen returns the first card not in the seen set`() {
        assertEquals(0, QuestionDeck.nextUnseen(emptySet()))
        assertEquals(0, QuestionDeck.nextUnseen(setOf(1, 2)))
        assertEquals(2, QuestionDeck.nextUnseen(setOf(0, 1)))
        assertEquals(5, QuestionDeck.nextUnseen(setOf(0, 1, 2, 3, 4)))
        // Ids outside the bank are ignored rather than shifting the result.
        assertEquals(1, QuestionDeck.nextUnseen(setOf(0, 99, -3)))
    }

    @Test
    fun `next unseen wraps to the start once the whole deck is seen`() {
        val allSeen = QuestionDeck.questions.map { it.id }.toSet()
        assertEquals(0, QuestionDeck.nextUnseen(allSeen))
        assertEquals(0, QuestionDeck.nextUnseen(allSeen + setOf(99, -1)))
        // One card missing after a full round is found again.
        val missingOne = allSeen - 7
        assertEquals(7, QuestionDeck.nextUnseen(missingOne))
    }

    // ------------------------------------------------------------ categoryProgress

    @Test
    fun `category progress counts only that deck ids`() {
        val loveMaps = QuestionDeck.bank(QuestionDeck.Category.LOVE_MAPS)
        val firstTwo = loveMaps.take(2).map { it.id }.toSet()
        val progress = QuestionDeck.categoryProgress(QuestionDeck.Category.LOVE_MAPS, firstTwo)
        assertEquals(2, progress.answered)
        assertEquals(loveMaps.size, progress.total)
        assertEquals(33, progress.percent)
        assertFalse(progress.complete)
        assertEquals("2 of 6", progress.label)

        // Ids from another deck are not counted into this one.
        val openEnded = QuestionDeck.bank(QuestionDeck.Category.OPEN_ENDED).first().id
        val cross = QuestionDeck.categoryProgress(QuestionDeck.Category.LOVE_MAPS, firstTwo + openEnded)
        assertEquals(2, cross.answered)
    }

    @Test
    fun `category progress clamps and exposes completion`() {
        val rituals = QuestionDeck.bank(QuestionDeck.Category.RITUALS)
        val complete = QuestionDeck.categoryProgress(
            QuestionDeck.Category.RITUALS,
            rituals.map { it.id }.toSet(),
        )
        assertTrue(complete.complete)
        assertEquals(100, complete.percent)
        assertEquals(rituals.size, complete.answered)

        val empty = QuestionDeck.categoryProgress(QuestionDeck.Category.RITUALS, emptySet())
        assertFalse(empty.complete)
        assertEquals(0, empty.percent)
        assertEquals("0 of 6", empty.label)

        // Unknown ids (including negatives) never inflate the count.
        val junk = QuestionDeck.categoryProgress(QuestionDeck.Category.RITUALS, setOf(-1, 999))
        assertEquals(0, junk.answered)
    }

    @Test
    fun `progress percent never divides by a zero total`() {
        val progress = QuestionDeck.Progress(answered = 4, total = 0)
        assertEquals(0, progress.percent)
        assertFalse(progress.complete)
        assertEquals("4 of 0", progress.label)
        // More answers than cards clamps the bar rather than overflowing it.
        assertEquals(100, QuestionDeck.Progress(answered = 9, total = 6).percent)
    }
}
