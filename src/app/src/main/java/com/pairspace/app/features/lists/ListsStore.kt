// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.lists

import android.content.Context
import com.pairspace.app.features.beta.BetaStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistence for the shared-lists module. Each list is one JSON array under its own key in
 * [BetaStore]; all calls are small and meant to run on the background executor of
 * [ListsActivity]. Unreadable items are skipped rather than failing the screen.
 */
class ListsStore(context: Context) {

    private val beta = BetaStore(context)

    fun items(listId: String): List<SharedItem> {
        val root = beta.getJson(BetaStore.MODULE_LISTS, listId) ?: return emptyList()
        val items = root.optJSONArray("items") ?: return emptyList()
        val result = ArrayList<SharedItem>(items.length())
        for (position in 0 until items.length()) {
            decode(items.optJSONObject(position))?.let { result.add(it) }
        }
        return result.sortedBy { it.createdAt }
    }

    fun saveItems(listId: String, items: List<SharedItem>) {
        val array = JSONArray()
        for (item in items) array.put(encode(item))
        beta.putJson(BetaStore.MODULE_LISTS, listId, JSONObject().put("items", array))
    }

    private fun encode(item: SharedItem): JSONObject = JSONObject()
        .put("id", item.id)
        .put("title", item.title.take(ListRules.MAX_TITLE))
        .put("checked", item.checked)
        .put("createdAt", item.createdAt)

    private fun decode(json: JSONObject?): SharedItem? {
        if (json == null) return null
        val id = json.optString("id").takeIf { it.isNotBlank() } ?: return null
        val title = ListRules.normalizeTitle(json.optString("title")) ?: return null
        return SharedItem(
            id = id,
            title = title,
            checked = json.optBoolean("checked", false),
            createdAt = json.optLong("createdAt", 0L),
        )
    }

    companion object {
        const val LIST_GROCERY = "grocery"
        const val LIST_PACKING = "packing"
        const val LIST_WATCHLIST = "watchlist"

        /** Fixed list ids in display order. */
        val LIST_IDS = listOf(LIST_GROCERY, LIST_PACKING, LIST_WATCHLIST)

        fun displayName(listId: String): String = when (listId) {
            LIST_GROCERY -> "Grocery"
            LIST_PACKING -> "Packing"
            LIST_WATCHLIST -> "Watchlist"
            else -> "List"
        }

        fun glyph(listId: String): String = when (listId) {
            LIST_GROCERY -> "🥕"
            LIST_PACKING -> "🧳"
            LIST_WATCHLIST -> "🎬"
            else -> "📝"
        }
    }
}
