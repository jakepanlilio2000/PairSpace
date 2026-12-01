// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.features.lists.ListRules
import com.pairspace.app.features.lists.SharedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Contract for the shared-lists presentation rules (`features/lists/ListRules.kt`): the
 * progress copy, the clipped percent, the checked-last ordering and the title cleanup.
 */
class SharedListsTest {

    private fun item(id: String, checked: Boolean) =
        SharedItem(id = id, title = "Item $id", checked = checked, createdAt = 0L)

    @Test
    fun `progress label always reads done total`() {
        assertEquals("No items yet", ListRules.progressLabel(0, 0))
        assertEquals("0 of 4 done", ListRules.progressLabel(0, 4))
        assertEquals("3 of 7 done", ListRules.progressLabel(3, 7))
        assertEquals("7 of 7 done", ListRules.progressLabel(7, 7))
        assertEquals("counts are clamped to the list size", "4 of 4 done", ListRules.progressLabel(9, 4))
        assertEquals("No items", ListRules.itemCountLabel(0))
        assertEquals("1 item", ListRules.itemCountLabel(1))
        assertEquals("2 items", ListRules.itemCountLabel(2))
    }

    @Test
    fun `percent stays inside zero and one hundred`() {
        assertEquals(0, ListRules.percent(0, 0))
        assertEquals(0, ListRules.percent(2, 0))
        assertEquals(42, ListRules.percent(3, 7))
        assertEquals(100, ListRules.percent(7, 7))
        assertEquals(0, ListRules.percent(-1, 5))
        assertEquals(100, ListRules.percent(9, 5))
    }

    @Test
    fun `checked items move last without reshuffling each half`() {
        val items = listOf(
            item("a", checked = false),
            item("b", checked = true),
            item("c", checked = false),
            item("d", checked = true),
        )
        assertEquals(listOf("a", "c", "b", "d"), ListRules.ordered(items).map { it.id })
        assertEquals(items.size, ListRules.ordered(items).size)
        assertEquals(emptyList<SharedItem>(), ListRules.ordered(emptyList()))
    }

    @Test
    fun `title cleanup trims limits and rejects blanks`() {
        assertEquals("Milk", ListRules.normalizeTitle("  Milk  "))
        assertEquals("socks", ListRules.normalizeTitle("socks"))
        assertNull(ListRules.normalizeTitle(""))
        assertNull(ListRules.normalizeTitle("     "))
        val long = "x".repeat(ListRules.MAX_TITLE + 20)
        assertEquals(ListRules.MAX_TITLE, ListRules.normalizeTitle(long)?.length)
        val exact = "y".repeat(ListRules.MAX_TITLE)
        assertEquals(exact, ListRules.normalizeTitle(exact))
    }
}
