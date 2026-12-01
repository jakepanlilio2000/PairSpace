// SPDX-License-Identifier: Apache-2.0

package com.pairspace.app

import com.pairspace.app.domain.LoveTank
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * Contract for the pure love-language rules (`domain/LoveTank.kt`).
 *
 * Properties pinned here: the quiz always yields all five language scores ordered high to low
 * with a deterministic tie-break; the tank gauge never divides by zero, never overflows and
 * clamps to 0..100; levels and weekly goals are stable for any input.
 */
class LoveTankTest {

    private fun answers(vararg values: Int): List<Int> = values.toList()

    // ----------------------------------------------------------------- quiz shape

    @Test
    fun `questions cover two per language in declaration order`() {
        assertEquals("ten questions", 10, LoveTank.questions.size)
        LoveTank.Language.entries.forEach { language ->
            assertEquals(
                "${language.title} must have two questions",
                2,
                LoveTank.questions.count { it.language == language },
            )
        }
        // Index 0,1 -> WORDS, 2,3 -> TIME, and so on: the answer index depends on this order.
        assertEquals(
            LoveTank.Language.WORDS to LoveTank.Language.TIME,
            LoveTank.questions[0].language to LoveTank.questions[2].language,
        )
        assertTrue("every prompt is a real sentence", LoveTank.questions.all { it.prompt.endsWith(".") })
        assertTrue("every question offers the shared scale", LoveTank.questions.all { it.options == LoveTank.options })
    }

    @Test
    fun `the answer scale and weekly goals are fixed and non-empty`() {
        assertEquals(listOf("Not really", "A little", "Quite a bit", "Very much"), LoveTank.options)
        assertTrue("at least five goals", LoveTank.goals.size >= 5)
        assertEquals(
            "goal indices are stable",
            (0 until LoveTank.goals.size).toList(),
            LoveTank.goals.map { it.index },
        )
        assertTrue("every goal has copy", LoveTank.goals.all { it.title.isNotBlank() && it.detail.isNotBlank() })
    }

    // ------------------------------------------------------------------- score

    @Test
    fun `score always returns all five languages`() {
        val empty = LoveTank.score(emptyList())
        assertEquals(LoveTank.Language.entries.toSet(), empty.keys)
        assertEquals(5, empty.size)
        assertTrue("no answers means all zero", empty.values.all { it == 0 })
    }

    @Test
    fun `score sums answers per language in question order`() {
        // Answers 1 and 2 belong to WORDS, 3 and 4 to TIME; the rest are zero. Each pick is
        // clamped to the 0..3 scale, so the 4 contributes 3.
        val result = LoveTank.score(answers(1, 2, 3, 4))
        assertEquals(3, result.getValue(LoveTank.Language.WORDS))
        assertEquals(6, result.getValue(LoveTank.Language.TIME))
        assertEquals(0, result.getValue(LoveTank.Language.SERVICE))
        assertEquals(0, result.getValue(LoveTank.Language.GIFTS))
        assertEquals(0, result.getValue(LoveTank.Language.TOUCH))
    }

    @Test
    fun `score orders results high to low`() {
        // TOUCH (indices 8,9) strongest, GIFTS next, then nothing else.
        val result = LoveTank.score(answers(0, 0, 0, 0, 0, 0, 2, 2, 3, 3))
        val keys = result.keys.toList()
        assertEquals(
            listOf(
                LoveTank.Language.TOUCH,
                LoveTank.Language.GIFTS,
                LoveTank.Language.WORDS,
                LoveTank.Language.TIME,
                LoveTank.Language.SERVICE,
            ),
            keys,
        )
        assertEquals(LoveTank.Language.TOUCH, LoveTank.topLanguage(answers(0, 0, 0, 0, 0, 0, 2, 2, 3, 3)))
    }

    @Test
    fun `score breaks ties by declaration order`() {
        // Perfectly even answers: every language scores 2, so order is the enum order.
        val even = LoveTank.score(answers(1, 1, 1, 1, 1, 1, 1, 1, 1, 1))
        assertEquals(
            listOf(
                LoveTank.Language.WORDS,
                LoveTank.Language.TIME,
                LoveTank.Language.SERVICE,
                LoveTank.Language.GIFTS,
                LoveTank.Language.TOUCH,
            ),
            even.keys.toList(),
        )
        assertTrue("all tied at two", even.values.all { it == 2 })

        // TIME and SERVICE tie at four: TIME wins because it is declared first.
        val tie = LoveTank.score(answers(0, 0, 2, 2, 2, 2, 0, 0, 0, 0))
        assertEquals(LoveTank.Language.TIME, LoveTank.topLanguage(answers(0, 0, 2, 2, 2, 2, 0, 0, 0, 0)))
        assertEquals(LoveTank.Language.TIME, tie.keys.toList()[0])
        assertEquals(LoveTank.Language.SERVICE, tie.keys.toList()[1])
    }

    @Test
    fun `score treats missing answers as zero`() {
        val short = LoveTank.score(answers(3))
        assertEquals(3, short.getValue(LoveTank.Language.WORDS))
        assertEquals(0, short.getValue(LoveTank.Language.TIME))
        // Extra answers are ignored, never counted twice.
        val long = LoveTank.score(answers(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3, 3))
        assertEquals(0, long.getValue(LoveTank.Language.TOUCH))
    }

    @Test
    fun `score clamps corrupt answers into the zero to three range`() {
        val wild = LoveTank.score(answers(99, -5, 4, 0, 0, 0, 0, 0, 0, 0))
        assertEquals("3 + 0 after clamping", 3, wild.getValue(LoveTank.Language.WORDS))
        assertEquals("4 clamps to 3", 3, wild.getValue(LoveTank.Language.TIME))
        assertTrue("no score leaves 0..6", wild.values.all { it in 0..6 })
    }

    // --------------------------------------------------------------- tankPercent

    @Test
    fun `tank percent reports a bounded percentage`() {
        assertEquals(0, LoveTank.tankPercent(0, 10))
        assertEquals(50, LoveTank.tankPercent(5, 10))
        assertEquals(66, LoveTank.tankPercent(2, 3))
        assertEquals(100, LoveTank.tankPercent(10, 10))
        assertEquals("extra fills never exceed a full tank", 100, LoveTank.tankPercent(3, 2))
    }

    @Test
    fun `tank percent returns zero for a non-positive capacity`() {
        assertEquals(0, LoveTank.tankPercent(0, 0))
        assertEquals(0, LoveTank.tankPercent(5, 0))
        assertEquals(0, LoveTank.tankPercent(5, -10))
        assertEquals(0, LoveTank.tankPercent(Int.MAX_VALUE, 0))
    }

    @Test
    fun `tank percent clamps negative fills and saturated values`() {
        assertEquals(0, LoveTank.tankPercent(-1, 10))
        assertEquals(0, LoveTank.tankPercent(Int.MIN_VALUE, 100))
        // Int.MAX_VALUE * 100 would overflow an Int: the Long arithmetic keeps this at 100.
        assertEquals(100, LoveTank.tankPercent(Int.MAX_VALUE, 1))
        assertEquals(100, LoveTank.tankPercent(Int.MAX_VALUE, Int.MAX_VALUE))
        assertTrue(
            "every combination stays 0..100",
            listOf(0, 1, 5, 10, 100).all { capacity ->
                listOf(Int.MIN_VALUE, -1, 0, 1, 7, Int.MAX_VALUE).all { fills ->
                    LoveTank.tankPercent(fills, capacity) in 0..100
                }
            },
        )
    }

    // ------------------------------------------------------------------ levelFor

    @Test
    fun `level for maps the boundaries`() {
        assertEquals(LoveTank.Level.EMPTY, LoveTank.levelFor(0))
        assertEquals(LoveTank.Level.EMPTY, LoveTank.levelFor(24))
        assertEquals(LoveTank.Level.LOW, LoveTank.levelFor(25))
        assertEquals(LoveTank.Level.LOW, LoveTank.levelFor(49))
        assertEquals(LoveTank.Level.WARM, LoveTank.levelFor(50))
        assertEquals(LoveTank.Level.WARM, LoveTank.levelFor(79))
        assertEquals(LoveTank.Level.FULL, LoveTank.levelFor(80))
        assertEquals(LoveTank.Level.FULL, LoveTank.levelFor(100))
    }

    @Test
    fun `level for clamps values outside zero to one hundred`() {
        assertEquals(LoveTank.Level.EMPTY, LoveTank.levelFor(-1))
        assertEquals(LoveTank.Level.EMPTY, LoveTank.levelFor(Int.MIN_VALUE))
        assertEquals(LoveTank.Level.FULL, LoveTank.levelFor(101))
        assertEquals(LoveTank.Level.FULL, LoveTank.levelFor(Int.MAX_VALUE))
        assertTrue("every level has a label", LoveTank.Level.entries.all { it.label.isNotBlank() })
        assertFalse("the empty level is not full", LoveTank.levelFor(0) == LoveTank.Level.FULL)
    }

    // ------------------------------------------------------------------- goals

    @Test
    fun `weekly goals rotate deterministically and wrap for any index`() {
        val size = LoveTank.goals.size
        assertEquals(LoveTank.goals[0], LoveTank.nextGoal(0))
        assertEquals(LoveTank.goals[1], LoveTank.nextGoal(1))
        assertEquals(LoveTank.goals[0], LoveTank.nextGoal(size))
        assertEquals(LoveTank.goals[size - 1], LoveTank.nextGoal(-1))
        assertEquals(LoveTank.nextGoal(-1), LoveTank.nextGoal(-1))
        // No week index can throw, including the extremes.
        LoveTank.nextGoal(Int.MIN_VALUE)
        LoveTank.nextGoal(Int.MAX_VALUE)
    }

    @Test
    fun `week index groups Monday through Sunday and advances on Monday`() {
        val monday = LocalDate.of(2026, 11, 30)
        val sunday = LocalDate.of(2026, 12, 6)
        val nextMonday = LocalDate.of(2026, 12, 7)
        assertEquals("same week bucket", LoveTank.weekIndex(monday), LoveTank.weekIndex(sunday))
        assertEquals(LoveTank.weekIndex(monday) + 1, LoveTank.weekIndex(nextMonday))
        assertEquals("consecutive weekdays share a bucket", LoveTank.weekIndex(monday), LoveTank.weekIndex(monday.plusDays(3)))
    }

    @Test
    fun `empty answer lists and goals are safe`() {
        assertEquals(LoveTank.Language.WORDS, LoveTank.topLanguage(emptyList()))
        assertEquals(0, LoveTank.tankPercent(0, 1))
        // The fallback goal must still be usable copy if the goal list is ever emptied.
        val fallback = LoveTank.nextGoal(0)
        assertTrue(fallback.title.isNotBlank())
        assertFalse(fallback.detail.isBlank())
    }
}
