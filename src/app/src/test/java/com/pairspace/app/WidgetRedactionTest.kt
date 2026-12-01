// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.WidgetLayoutVariant
import com.pairspace.app.domain.WidgetRedaction
import com.pairspace.app.domain.WidgetSizeBucket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for the widget redaction/size-bucket rules (docs/design/C_UI_NAV.md §3.3–§3.4).
 *
 * No Android runtime and no `android.*` imports: the providers pass resolved string resources in,
 * so the contract is testable here. The important invariant: a locked or compact surface never
 * renders user text, and a neutral label never embeds the user text it replaced.
 */
class WidgetRedactionTest {

    private val privateLabel = "Private — open the app"
    private val lockedLabel = "Your space"
    private val fallback = "No update yet"

    // ------------------------------------------------------------------------ forZone

    @Test
    fun `unlocked full surface shows the user text`() {
        assertEquals(
            "an unlocked full widget renders the user text",
            "Pinned: dinner",
            WidgetRedaction.forZone(
                locked = false,
                compact = false,
                userText = "Pinned: dinner",
                fallback = fallback,
                privateLabel = privateLabel,
                lockedLabel = lockedLabel,
            ),
        )
    }

    @Test
    fun `blank or null user text falls back to the static copy`() {
        for (blank in listOf(null, "", "   ")) {
            assertEquals(
                "a missing update must render the static fallback, not an empty zone",
                fallback,
                WidgetRedaction.forZone(false, false, blank, fallback, privateLabel, lockedLabel),
            )
        }
    }

    @Test
    fun `locked surface never shows user text`() {
        val text = "Dear me, the capsule letter"
        val rendered = WidgetRedaction.forZone(true, false, text, fallback, privateLabel, lockedLabel)
        assertEquals("the locked label is the static lockedLabel", lockedLabel, rendered)
        assertFalse("a locked label must never contain the user text", rendered.contains(text))
    }

    @Test
    fun `compact surface never shows user text`() {
        val text = "A pinned secret"
        val rendered = WidgetRedaction.forZone(false, true, text, fallback, privateLabel, lockedLabel)
        assertEquals("compact surfaces use the neutral private label", privateLabel, rendered)
        assertFalse("compact must never paint the user text", rendered.contains(text))
    }

    @Test
    fun `locked wins over compact`() {
        assertEquals(
            "locked is stricter than compact for the same zone",
            lockedLabel,
            WidgetRedaction.forZone(true, true, "user text", fallback, privateLabel, lockedLabel),
        )
    }

    // ------------------------------------------------------------- user text / avatar gates

    @Test
    fun `user text is only visible on the full unlocked surface`() {
        assertTrue(WidgetRedaction.showsUserText(locked = false, compact = false))
        assertFalse(WidgetRedaction.showsUserText(locked = true, compact = false))
        assertFalse(WidgetRedaction.showsUserText(locked = false, compact = true))
        assertFalse(WidgetRedaction.showsUserText(locked = true, compact = true))
    }

    @Test
    fun `the avatar bitmap is only generated on the full unlocked surface`() {
        assertTrue(WidgetRedaction.showsAvatar(locked = false, compact = false))
        assertFalse("locked: the bitmap must not even be decoded", WidgetRedaction.showsAvatar(true, false))
        assertFalse("compact: no avatar in the text-only layout", WidgetRedaction.showsAvatar(false, true))
        assertFalse(WidgetRedaction.showsAvatar(true, true))
        assertTrue("compact layouts stay text-only by design", WidgetRedaction.compactIsTextOnly())
    }

    // ------------------------------------------------------------------- size bucket

    @Test
    fun `missing host options mean the full layout`() {
        assertEquals(
            "an update before the host sends options must keep today's layout",
            WidgetLayoutVariant.FULL,
            WidgetSizeBucket.variantFor(0, 0),
        )
        assertEquals(WidgetLayoutVariant.FULL, WidgetSizeBucket.variantFor(-1, -1))
    }

    @Test
    fun `small in either axis is compact`() {
        assertEquals(WidgetLayoutVariant.COMPACT, WidgetSizeBucket.variantFor(179, 100))
        assertEquals(WidgetLayoutVariant.COMPACT, WidgetSizeBucket.variantFor(250, 99))
        assertEquals(WidgetLayoutVariant.COMPACT, WidgetSizeBucket.variantFor(110, 40))
    }

    @Test
    fun `the full bucket starts at the documented boundary`() {
        assertEquals(WidgetLayoutVariant.FULL, WidgetSizeBucket.variantFor(180, 100))
        assertEquals(WidgetLayoutVariant.FULL, WidgetSizeBucket.variantFor(181, 101))
        assertEquals(WidgetLayoutVariant.FULL, WidgetSizeBucket.variantFor(250, 160))
    }

    @Test
    fun `the compact thresholds are pinned`() {
        assertEquals(180, WidgetSizeBucket.COMPACT_MAX_WIDTH_DP)
        assertEquals(100, WidgetSizeBucket.COMPACT_MAX_HEIGHT_DP)
    }

    // ---------------------------------------------------------------- canvas pixels

    @Test
    fun `the canvas bitmap is never decoded attached or counted while locked`() {
        assertFalse("locked must never decode a canvas bitmap", WidgetRedaction.showsCanvasBitmap(locked = true))
        assertTrue("unlocked may decode", WidgetRedaction.showsCanvasBitmap(locked = false))
    }
}
