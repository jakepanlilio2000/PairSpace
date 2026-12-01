// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.features.recipes.RecipeDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Contract for the recipe-screen note codec (`features/recipes/RecipeDraft.kt`).
 *
 * Prep minutes and tags have no column in the committed v6 schema; the screen keeps them in the
 * recipe note. These checks pin the round trip and, just as importantly, that a note written
 * before that convention existed is not lost.
 */
class RecipeDraftTest {

    @Test
    fun `empty meta and empty note encode to nothing`() {
        assertEquals("", RecipeDraft.encode())
        assertEquals(RecipeDraft.Meta(), RecipeDraft.decode(""))
    }

    @Test
    fun `prep tags and free note round trip`() {
        val note = RecipeDraft.encode(25, listOf("quick", "vegetarian"), "Serve with bread.")
        assertEquals("Prep 25 min · Tags: quick, vegetarian\nServe with bread.", note)
        assertEquals(
            RecipeDraft.Meta(25, listOf("quick", "vegetarian"), "Serve with bread."),
            RecipeDraft.decode(note),
        )
    }

    @Test
    fun `meta alone and note alone round trip`() {
        assertEquals("Prep 10 min", RecipeDraft.encode(10))
        assertEquals(RecipeDraft.Meta(10, emptyList(), ""), RecipeDraft.decode("Prep 10 min"))
        assertEquals("Tags: date night", RecipeDraft.encode(tags = listOf("date night")))
        assertEquals(
            RecipeDraft.Meta(null, listOf("date night"), ""),
            RecipeDraft.decode("Tags: date night"),
        )
        assertEquals("Just a note", RecipeDraft.encode(freeNote = "Just a note"))
        assertEquals(RecipeDraft.Meta(null, emptyList(), "Just a note"), RecipeDraft.decode("Just a note"))
    }

    @Test
    fun `a note that never carried the prefix is preserved whole`() {
        val legacy = "Grandma wrote this one on a card.\nUse the small pan."
        assertEquals(RecipeDraft.Meta(null, emptyList(), legacy), RecipeDraft.decode(legacy))
    }

    @Test
    fun `decode tolerates a two line meta block`() {
        val decoded = RecipeDraft.decode("Prep 15 min\nTags: soup\n\nKeep it warm.")
        assertEquals(15, decoded.prepMinutes)
        assertEquals(listOf("soup"), decoded.tags)
        assertEquals("Keep it warm.", decoded.freeNote)
    }

    @Test
    fun `tags are trimmed deduped case insensitively and capped`() {
        assertEquals(listOf("quick", "veg"), RecipeDraft.normalizeTags(" quick , QUICK;veg, "))
        assertEquals(RecipeDraft.MAX_TAGS, RecipeDraft.normalizeTags("a,b,c,d,e,f,g,h").size)
        assertEquals(RecipeDraft.TAG_MAX, RecipeDraft.normalizeTags("x".repeat(80)).single().length)
    }

    @Test
    fun `prep minutes reject blanks and non numbers and clamp nothing silently`() {
        assertNull(RecipeDraft.prepMinutes(""))
        assertNull(RecipeDraft.prepMinutes("soon"))
        assertEquals(0, RecipeDraft.prepMinutes("0"))
        assertEquals(RecipeDraft.PREP_MAX, RecipeDraft.prepMinutes(RecipeDraft.PREP_MAX.toString()))
        assertNull(RecipeDraft.prepMinutes((RecipeDraft.PREP_MAX + 1).toString()))
    }

    @Test
    fun `encode caps a stored prep value into the valid range`() {
        val note = RecipeDraft.encode(RecipeDraft.PREP_MAX + 500)
        assertEquals(RecipeDraft.PREP_MAX, RecipeDraft.decode(note).prepMinutes)
    }
}
