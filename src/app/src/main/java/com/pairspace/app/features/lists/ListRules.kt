// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.lists

/** One row of a shared list (grocery, packing or watchlist). */
data class SharedItem(
    val id: String,
    val title: String,
    val checked: Boolean,
    val createdAt: Long = 0L,
)

/**
 * Display-only rules for the shared lists module. Storage is the module's job; these helpers
 * keep the progress copy, ordering and input cleanup identical on every list.
 */
object ListRules {

    /** Input cap for an item title. */
    const val MAX_TITLE = 60

    /** Trims [raw]; returns `null` for a blank title and cuts anything longer than [MAX_TITLE]. */
    fun normalizeTitle(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return if (trimmed.length <= MAX_TITLE) trimmed else trimmed.take(MAX_TITLE)
    }

    /** "3 of 7 done", "0 of 2 done", or "No items yet" for an empty list. */
    fun progressLabel(done: Int, total: Int): String {
        if (total <= 0) return "No items yet"
        val safeDone = done.coerceIn(0, total)
        return "$safeDone of $total done"
    }

    /** Whole percent 0..100; an empty list reads as 0. */
    fun percent(done: Int, total: Int): Int {
        if (total <= 0) return 0
        return (done.coerceIn(0, total) * 100 / total).coerceIn(0, 100)
    }

    /** Unchecked rows first, checked rows last; the stored order is preserved inside each half. */
    fun ordered(items: List<SharedItem>): List<SharedItem> =
        items.filterNot { it.checked } + items.filter { it.checked }

    /** "1 item" / "2 items" / "No items". */
    fun itemCountLabel(count: Int): String = when {
        count <= 0 -> "No items"
        count == 1 -> "1 item"
        else -> "$count items"
    }
}
