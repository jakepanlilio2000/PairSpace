// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.LockCard
import com.pairspace.app.domain.LockCardKind
import com.pairspace.app.domain.LockPrefs
import com.pairspace.app.domain.LockScreen
import com.pairspace.app.domain.LockVisibility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for the lock-screen redaction engine (roadmap S2).
 *
 * The absolute rule: the lock surface may show a fixed label from code, a count and a date — never a
 * value that came out of `FieldCipher.decrypt`. `DEFAULT_MASK` hides every kind until the user opts
 * one in, and two bits per kind hold the visibility in one Int.
 */
class LockScreenTest {

    private val sensitive = "Unreadable ciphertext is never the input here, but this is user prose"

    private fun cards(): List<LockCard> = LockCardKind.entries.map { kind ->
        LockCard(kind, LockScreen.label(kind), sensitive)
    }

    // -------------------------------------------------------------------- defaults

    @Test
    fun `the default mask hides every kind`() {
        val prefs = LockPrefs()
        assertEquals(0, prefs.mask)
        assertEquals(0, LockScreen.DEFAULT_MASK)
        for (kind in LockCardKind.entries) {
            assertEquals("$kind defaults to hidden", LockVisibility.HIDDEN, LockScreen.visibilityOf(kind, prefs))
        }
        assertEquals("seven kinds fit the two-bit layout", 7, LockScreen.KIND_COUNT)
        assertEquals(LockCardKind.entries.size, LockScreen.KIND_COUNT)
    }

    @Test
    fun `labels and placeholders are fixed and never derived from user data`() {
        assertEquals(listOf("Pinned", "Song of the day", "Watch party", "Our pet", "Time capsule", "Shared album", "Repair journey"), LockCardKind.entries.map { LockScreen.label(it) })
        assertEquals(7, LockCardKind.entries.map { LockScreen.placeholder(it) }.toSet().size)
        for (kind in LockCardKind.entries) {
            val label = LockScreen.label(kind)
            val placeholder = LockScreen.placeholder(kind)
            assertTrue("$kind label is not blank", label.isNotBlank())
            assertTrue("$kind placeholder is not blank", placeholder.isNotBlank())
            assertNotEquals("$kind label and placeholder differ", label, placeholder)
            assertFalse("$kind label must not be user prose", label.contains("prose"))
            assertFalse("$kind placeholder must not be user prose", placeholder.contains("prose"))
        }
    }

    // ----------------------------------------------------------------- visibility

    @Test
    fun `visibility round-trips for every kind and state`() {
        for (kind in LockCardKind.entries) {
            for (visibility in LockVisibility.entries) {
                val prefs = LockScreen.withVisibility(LockPrefs(), kind, visibility)
                assertEquals("$kind -> $visibility", visibility, LockScreen.visibilityOf(kind, prefs))
            }
        }
    }

    @Test
    fun `setting one kind does not disturb another`() {
        var prefs = LockPrefs()
        prefs = LockScreen.withVisibility(prefs, LockCardKind.PINNED, LockVisibility.FULL)
        prefs = LockScreen.withVisibility(prefs, LockCardKind.PET, LockVisibility.TITLES_ONLY)
        assertEquals(LockVisibility.FULL, LockScreen.visibilityOf(LockCardKind.PINNED, prefs))
        assertEquals(LockVisibility.TITLES_ONLY, LockScreen.visibilityOf(LockCardKind.PET, prefs))
        assertEquals(LockVisibility.HIDDEN, LockScreen.visibilityOf(LockCardKind.CAPSULE, prefs))
        assertEquals(LockVisibility.HIDDEN, LockScreen.visibilityOf(LockCardKind.SONG, prefs))
        // Overwriting a kind replaces its bits instead of stacking them.
        prefs = LockScreen.withVisibility(prefs, LockCardKind.PINNED, LockVisibility.HIDDEN)
        assertEquals(LockVisibility.HIDDEN, LockScreen.visibilityOf(LockCardKind.PINNED, prefs))
        assertEquals(LockVisibility.TITLES_ONLY, LockScreen.visibilityOf(LockCardKind.PET, prefs))
    }

    // ------------------------------------------------------------------- projection

    @Test
    fun `a hidden card shows only the fixed placeholder`() {
        val projected = LockScreen.project(cards(), LockPrefs())
        assertEquals(LockCardKind.entries.size, projected.size)
        for (card in projected) {
            assertEquals(LockScreen.label(card.kind), card.label)
            assertEquals(LockScreen.placeholder(card.kind), card.body)
            assertFalse("a hidden card carries no sensitive text", card.hasSensitiveText)
            assertTrue("a projected card is safe", LockScreen.isSafe(card))
            assertNotEquals("the user prose must not survive redaction", sensitive, card.body)
        }
    }

    @Test
    fun `titles-only blanks the body and full sanitizes it`() {
        var prefs = LockPrefs()
        prefs = LockScreen.withVisibility(prefs, LockCardKind.SONG, LockVisibility.TITLES_ONLY)
        prefs = LockScreen.withVisibility(prefs, LockCardKind.PINNED, LockVisibility.FULL)
        val projected = LockScreen.project(cards(), prefs)
        val song = projected.first { it.kind == LockCardKind.SONG }
        assertEquals("", song.body)
        assertFalse(song.hasSensitiveText)
        assertTrue(LockScreen.isSafe(song))

        val pinned = projected.first { it.kind == LockCardKind.PINNED }
        assertTrue("a full card may show the sanitized prose", pinned.body.isNotBlank())
        assertTrue("a full card is not marked safe", !LockScreen.isSafe(pinned))
        assertNotEquals("a full card has a body", "", pinned.body)
    }

    @Test
    fun `a blank full body is not marked sensitive`() {
        val prefs = LockScreen.withVisibility(LockPrefs(), LockCardKind.PET, LockVisibility.FULL)
        val card = LockScreen.project(listOf(LockCard(LockCardKind.PET, "Our pet", "   ")), prefs).single()
        assertEquals("", card.body)
        assertFalse(card.hasSensitiveText)
        assertTrue(LockScreen.isSafe(card))
    }

    @Test
    fun `sanitise collapses whitespace trims and caps`() {
        assertEquals("one line", LockScreen.sanitize("one\n\n line\t "))
        assertEquals("a b", LockScreen.sanitize("  a   b  "))
        assertEquals("", LockScreen.sanitize("   "))
        assertEquals(LockScreen.BODY_MAX, LockScreen.sanitize("x".repeat(500)).length)
        assertEquals(90, LockScreen.BODY_MAX)
    }

    @Test
    fun `isSafe rejects a public card that still carries prose`() {
        val leaky = LockCard(LockCardKind.PINNED, "Pinned", "dinner at eight")
        assertFalse(LockScreen.isSafe(leaky))
        assertTrue(LockScreen.isSafe(leaky.copy(hasSensitiveText = false)))
        assertTrue(LockScreen.isSafe(leaky.copy(body = "")))
        assertTrue(LockScreen.isSafe(leaky.copy(body = LockScreen.placeholder(LockCardKind.PINNED))))
    }

    @Test
    fun `projection preserves the card order and never invents a card`() {
        val projected = LockScreen.project(cards(), LockPrefs())
        assertEquals(LockCardKind.entries, projected.map { it.kind })
        assertTrue(LockScreen.project(emptyList(), LockPrefs()).isEmpty())
    }
}
