// SPDX-License-Identifier: Apache-2.0

package com.pairspace.app

import com.pairspace.app.domain.GameDeck
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * Contract for the pure game-night rules (`domain/GameDeck.kt`).
 *
 * Properties pinned here: every mode/intensity bank is fixed and non-empty, the draw is
 * seed-deterministic, a recent id is never drawn while another card is available, the streak
 * increments on consecutive days and restarts after a gap, and unknown stored labels fall back
 * instead of throwing.
 */
class GameDeckTest {

    private val modes = GameDeck.Mode.entries
    private val intensities = GameDeck.Intensity.entries

    // --------------------------------------------------------------- banks

    @Test
    fun `every mode and intensity has a fixed non-empty bank`() {
        modes.forEach { mode ->
            intensities.forEach { intensity ->
                val bank = GameDeck.bank(mode, intensity)
                assertTrue("${mode.title} / ${intensity.title} bank is empty", bank.size >= 4)
                assertTrue("cards must match their bank", bank.all { it.mode == mode && it.intensity == intensity })
                assertTrue("every card has copy", bank.all { it.prompt.isNotBlank() })
            }
        }
        assertEquals("fixed card count", 33, GameDeck.cards.size)
    }

    @Test
    fun `card ids are unique and stable in bank order`() {
        assertEquals(GameDeck.cards.size, GameDeck.cards.map { it.id }.toSet().size)
        assertEquals((0 until GameDeck.cards.size).toList(), GameDeck.cards.map { it.id })
    }

    @Test
    fun `only truth or dare cards carry a dare`() {
        GameDeck.bank(GameDeck.Mode.TRUTH_DARE, GameDeck.Intensity.MILD).forEach {
            assertTrue("truth-or-dare card ${it.id} needs a dare", !it.dare.isNullOrBlank())
        }
        GameDeck.bank(GameDeck.Mode.TRUTH_DARE, GameDeck.Intensity.SPICY).forEach {
            assertTrue("truth-or-dare card ${it.id} needs a dare", !it.dare.isNullOrBlank())
        }
        modes.filter { it != GameDeck.Mode.TRUTH_DARE }.forEach { mode ->
            intensities.forEach { intensity ->
                assertTrue(
                    "${mode.title} cards never carry a dare",
                    GameDeck.bank(mode, intensity).all { it.dare == null },
                )
            }
        }
    }

    // ------------------------------------------------------------------ draw

    @Test
    fun `draw is deterministic for the same seed`() {
        modes.forEach { mode ->
            intensities.forEach { intensity ->
                val first = GameDeck.draw(mode, intensity, seed = 42, excludingRecent = emptySet())
                repeat(5) {
                    assertEquals(first, GameDeck.draw(mode, intensity, seed = 42, excludingRecent = emptySet()))
                }
            }
        }
        // The same seed picks the same slot in a bank, whatever the mode.
        val sameSlot = GameDeck.draw(GameDeck.Mode.DEEP_TALK, GameDeck.Intensity.MILD, 42, emptySet())
        val otherMode = GameDeck.draw(GameDeck.Mode.WOULD_YOU_RATHER, GameDeck.Intensity.MILD, 42, emptySet())
        assertEquals(sameSlot.id - GameDeck.bank(GameDeck.Mode.DEEP_TALK, GameDeck.Intensity.MILD).first().id,
            otherMode.id - GameDeck.bank(GameDeck.Mode.WOULD_YOU_RATHER, GameDeck.Intensity.MILD).first().id)
    }

    @Test
    fun `draw never immediately repeats a recent card`() {
        modes.forEach { mode ->
            intensities.forEach { intensity ->
                val bank = GameDeck.bank(mode, intensity)
                for (seed in 0 until bank.size * 2) {
                    val first = GameDeck.draw(mode, intensity, seed, emptySet())
                    val second = GameDeck.draw(mode, intensity, seed + 1, setOf(first.id))
                    assertNotEquals(
                        "${mode.title}/${intensity.title} repeated card ${first.id}",
                        first.id,
                        second.id,
                    )
                }
            }
        }
    }

    @Test
    fun `draw only returns cards from the requested bank`() {
        modes.forEach { mode ->
            intensities.forEach { intensity ->
                val ids = GameDeck.bank(mode, intensity).map { it.id }.toSet()
                for (seed in -20..20) {
                    val card = GameDeck.draw(mode, intensity, seed, emptySet())
                    assertEquals(mode, card.mode)
                    assertEquals(intensity, card.intensity)
                    assertTrue("${card.id} is not in ${mode.title}/${intensity.title}", card.id in ids)
                }
            }
        }
    }

    @Test
    fun `a run of seeds can reach every card in the bank`() {
        modes.forEach { mode ->
            intensities.forEach { intensity ->
                val bank = GameDeck.bank(mode, intensity)
                val drawn = (0 until bank.size).map { GameDeck.draw(mode, intensity, it, emptySet()).id }.toSet()
                assertEquals("${mode.title}/${intensity.title} not all cards reachable", bank.map { it.id }.toSet(), drawn)
            }
        }
    }

    @Test
    fun `draw falls back to the full bank when every card is recent`() {
        modes.forEach { mode ->
            intensities.forEach { intensity ->
                val everything = GameDeck.bank(mode, intensity).map { it.id }.toSet()
                val card = GameDeck.draw(mode, intensity, seed = 3, excludingRecent = everything)
                assertTrue("fallback must stay in the bank", card.mode == mode && card.intensity == intensity)
            }
        }
        // Ids from other banks in the exclusion set are harmless.
        val card = GameDeck.draw(GameDeck.Mode.DEEP_TALK, GameDeck.Intensity.MILD, 7, setOf(-5, 9_999))
        assertEquals(GameDeck.Mode.DEEP_TALK, card.mode)
    }

    // --------------------------------------------------------------- lookups

    @Test
    fun `mode for parses names and titles case insensitively`() {
        assertEquals(GameDeck.Mode.DEEP_TALK, GameDeck.modeFor("DEEP_TALK"))
        assertEquals(GameDeck.Mode.DEEP_TALK, GameDeck.modeFor("deep talk"))
        assertEquals(GameDeck.Mode.DEEP_TALK, GameDeck.modeFor("  Deep Talk  "))
        assertEquals(GameDeck.Mode.SPICY, GameDeck.modeFor("spicy"))
        assertEquals(GameDeck.Mode.WOULD_YOU_RATHER, GameDeck.modeFor("Would You Rather"))
        assertEquals(GameDeck.Mode.TRUTH_DARE, GameDeck.modeFor("TRUTH_DARE"))
    }

    @Test
    fun `mode for falls back for blank and unknown labels`() {
        assertEquals(GameDeck.Mode.TRUTH_DARE, GameDeck.modeFor(null))
        assertEquals(GameDeck.Mode.TRUTH_DARE, GameDeck.modeFor(""))
        assertEquals(GameDeck.Mode.TRUTH_DARE, GameDeck.modeFor("   "))
        assertEquals(GameDeck.Mode.TRUTH_DARE, GameDeck.modeFor("not a real mode"))
        // Every mode round-trips through its stored name.
        modes.forEach { mode ->
            assertEquals(mode, GameDeck.modeFor(mode.name))
        }
    }

    @Test
    fun `intensity for maps the selector position and clamps`() {
        assertEquals(GameDeck.Intensity.MILD, GameDeck.intensityFor(0))
        assertEquals(GameDeck.Intensity.MILD, GameDeck.intensityFor(-1))
        assertEquals(GameDeck.Intensity.MILD, GameDeck.intensityFor(Int.MIN_VALUE))
        assertEquals(GameDeck.Intensity.SPICY, GameDeck.intensityFor(1))
        assertEquals(GameDeck.Intensity.SPICY, GameDeck.intensityFor(2))
        assertEquals(GameDeck.Intensity.SPICY, GameDeck.intensityFor(Int.MAX_VALUE))
        assertTrue(GameDeck.Intensity.entries.all { it.title.isNotBlank() })
    }

    // ---------------------------------------------------------------- streak

    @Test
    fun `no previous play starts the streak`() {
        val today = LocalDate.of(2026, 12, 1)
        assertEquals(1, GameDeck.streakAfter(null, today, 0))
        assertEquals(1, GameDeck.streakAfter(null, today, 7))
    }

    @Test
    fun `same day keeps the streak unchanged`() {
        val day = LocalDate.of(2026, 12, 1)
        assertEquals(5, GameDeck.streakAfter(day, day, 5))
        assertEquals(1, GameDeck.streakAfter(day, day, 0))
        assertEquals(1, GameDeck.streakAfter(day, day, -3))
        assertEquals(5, GameDeck.streakAfter(day, day.plusDays(0), 5))
    }

    @Test
    fun `consecutive days increment the streak`() {
        val yesterday = LocalDate.of(2026, 11, 30)
        val today = LocalDate.of(2026, 12, 1)
        assertEquals(4, GameDeck.streakAfter(yesterday, today, 3))
        assertEquals(2, GameDeck.streakAfter(yesterday, today, 1))
        assertEquals(1, GameDeck.streakAfter(yesterday, today, 0))
        assertEquals(1, GameDeck.streakAfter(yesterday, today, -2))
    }

    @Test
    fun `a gap breaks the streak back to one`() {
        val today = LocalDate.of(2026, 12, 1)
        assertEquals(1, GameDeck.streakAfter(today.minusDays(2), today, 9))
        assertEquals(1, GameDeck.streakAfter(today.minusDays(7), today, 3))
        assertEquals(1, GameDeck.streakAfter(today.minusYears(1), today, 100))
    }

    @Test
    fun `a stored day ahead of the clock restarts safely`() {
        // A time-zone change can move the wall clock before the stored play day; the streak
        // must restart instead of running negative or skipping a day.
        val today = LocalDate.of(2026, 12, 1)
        assertEquals(1, GameDeck.streakAfter(today.plusDays(1), today, 6))
        assertEquals(1, GameDeck.streakAfter(today.plusDays(30), today, 6))
    }

    @Test
    fun `spicy banks stay flirtatious and considerate`() {
        // "Spicy" is never explicit: every card is a question or a harmless dare, and no card
        // asks for anything that needs privacy beyond the couple.
        val spicy = GameDeck.bank(GameDeck.Mode.SPICY, GameDeck.Intensity.SPICY)
        assertTrue(spicy.isNotEmpty())
        spicy.forEach { card ->
            assertTrue("spicy card ${card.id} needs copy", card.prompt.length >= 10)
            assertNull("spicy cards have no dare", card.dare)
        }
    }
}
