// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.Gift
import com.pairspace.app.domain.GiftState
import com.pairspace.app.domain.GiftVault
import com.pairspace.app.domain.GiftVisibility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * Pure JVM tests for the gift vault (roadmap F2).
 *
 * The privacy contract is the point of this class: a PRIVATE gift is encrypted at rest, hidden
 * from the partner-facing surface **and** excluded from everything the pairing sync layer may send.
 * The tests pin both exclusion paths so a future refactor cannot leak one.
 */
class GiftVaultTest {

    private fun gift(
        id: String,
        visibility: GiftVisibility = GiftVisibility.SHARED,
        state: GiftState = GiftState.IDEA,
        forDate: LocalDate? = null,
        createdAt: Long = 0L,
    ): Gift = Gift(
        id = id,
        title = "Idea $id",
        visibility = visibility,
        state = state,
        forDate = forDate,
        createdAt = createdAt,
    )

    // ------------------------------------------------------------------- private rule

    @Test
    fun `a private gift is excluded from both partner and sync surfaces`() {
        val shared = gift("shared")
        val private = gift("private", visibility = GiftVisibility.PRIVATE)
        assertTrue(GiftVault.visibleToPartner(shared))
        assertFalse(GiftVault.visibleToPartner(private))
        assertTrue(GiftVault.isSyncable(shared))
        assertFalse(GiftVault.isSyncable(private))
        assertEquals(listOf("shared"), GiftVault.partnerFacing(listOf(shared, private)).map { it.id })
        assertEquals(listOf("shared"), GiftVault.syncable(listOf(private, shared)).map { it.id })
        assertTrue(GiftVault.partnerFacing(emptyList()).isEmpty())
        assertTrue(GiftVault.syncable(emptyList()).isEmpty())
        assertEquals("every private gift is filtered, not just the first", emptyList<Gift>(), GiftVault.syncable(listOf(private, private.copy(id = "p2"))))
    }

    @Test
    fun `visibility notes never claim a private gift is shared`() {
        assertEquals("Visible to both of you", GiftVault.visibilityNote(GiftVisibility.SHARED))
        assertEquals("Only on this device", GiftVault.visibilityNote(GiftVisibility.PRIVATE))
    }

    // ------------------------------------------------------------------- validation

    @Test
    fun `validation rejects a blank or overlong title`() {
        assertNull("a usable title passes", GiftVault.validateTitle("Cozy hoodie"))
        assertEquals("Give the gift idea a name.", GiftVault.validateTitle(""))
        assertEquals("Give the gift idea a name.", GiftVault.validateTitle("   "))
        assertEquals("Keep the name under 80 characters.", GiftVault.validateTitle("x".repeat(81)))
        assertNull("exactly 80 characters is allowed", GiftVault.validateTitle("x".repeat(80)))
        assertEquals(80, GiftVault.TITLE_MAX)
    }

    @Test
    fun `normalisation trims and caps every free-text field without touching id or state`() {
        val gift = Gift(
            id = "g1",
            title = "  " + "t".repeat(120) + "  ",
            note = "  n  ",
            url = "  https://example.test/gift  ",
            priceLabel = "  $40  ",
            occasion = "  birthday  ",
            visibility = GiftVisibility.PRIVATE,
            state = GiftState.BOUGHT,
            authorId = "me",
            createdAt = 4L,
            updatedAt = 5L,
        )
        val normalized = GiftVault.normalize(gift)
        assertEquals(GiftVault.TITLE_MAX, normalized.title.length)
        assertEquals("n", normalized.note)
        assertEquals("https://example.test/gift", normalized.url)
        assertEquals("$40", normalized.priceLabel)
        assertEquals("birthday", normalized.occasion)
        assertEquals("id is stable", "g1", normalized.id)
        assertEquals("visibility is never rewritten", GiftVisibility.PRIVATE, normalized.visibility)
        assertEquals(GiftState.BOUGHT, normalized.state)
        assertEquals(4L, normalized.createdAt)
        assertEquals(5L, normalized.updatedAt)
        assertEquals("me", normalized.authorId)
    }

    @Test
    fun `normalisation caps the note the url and the price`() {
        val normalized = GiftVault.normalize(
            Gift(
                id = "g1",
                title = "x",
                note = "n".repeat(900),
                url = "u".repeat(4_000),
                priceLabel = "p".repeat(50),
                occasion = "o".repeat(200),
            ),
        )
        assertEquals(GiftVault.NOTE_MAX, normalized.note.length)
        assertEquals(GiftVault.URL_MAX, normalized.url.length)
        assertEquals(GiftVault.PRICE_MAX, normalized.priceLabel.length)
        assertEquals("the occasion reuses the title cap", GiftVault.TITLE_MAX, normalized.occasion.length)
    }

    // ---------------------------------------------------------------------- upcoming

    @Test
    fun `upcoming includes the window soonest first and ignores undated gifts`() {
        val today = LocalDate.of(2026, 6, 15)
        val list = listOf(
            gift("late", forDate = today.plusDays(40), createdAt = 1L),
            gift("undated", forDate = null, createdAt = 2L),
            gift("today", forDate = today, createdAt = 3L),
            gift("tomorrow", forDate = today.plusDays(1), createdAt = 4L),
            gift("past", forDate = today.minusDays(1), createdAt = 5L),
        )
        val upcoming = GiftVault.upcoming(list, today, withinDays = 45)
        assertEquals(listOf("today", "tomorrow", "late"), upcoming.map { it.id })

        assertEquals("the default window is 45 days", listOf("today", "tomorrow"), GiftVault.upcoming(list, today, withinDays = 1).map { it.id })
        assertEquals("a negative window is treated as today only", listOf("today"), GiftVault.upcoming(list, today, withinDays = -5).map { it.id })
        assertEquals("the same date is ordered by createdAt", listOf("a", "b"), GiftVault.upcoming(
            listOf(
                gift("b", forDate = today, createdAt = 2L),
                gift("a", forDate = today, createdAt = 1L),
            ),
            today,
            withinDays = 0,
        ).map { it.id })
    }

    @Test
    fun `state labels cover every state exactly once`() {
        assertEquals(listOf("Idea", "Bought", "Wrapped", "Given"), GiftState.entries.map { GiftVault.stateLabel(it) })
        assertEquals(GiftState.entries.size, GiftState.entries.map { GiftVault.stateLabel(it) }.toSet().size)
    }
}
