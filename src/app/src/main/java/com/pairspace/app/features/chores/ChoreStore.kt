// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.chores

import android.content.Context
import com.pairspace.app.features.beta.BetaStore
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/** Which side of the couple a chore belongs to. */
enum class ChoreScope { MINE, YOURS, OURS }

/**
 * One shared chore. [lastDoneWeek] is the Monday-based week index of the last completion (or
 * `null` when never completed); the weekly owner is derived from the chore id and the current
 * week index by `ChoreRotation`, so it is never stored.
 */
data class Chore(
    val id: String,
    val title: String,
    val scope: ChoreScope,
    val dueDate: LocalDate?,
    val lastDoneWeek: Long?,
    val createdAt: Long,
)

/**
 * Persistence for the chores module: a JSON array in [BetaStore]. All calls are small and are
 * meant to run on the background executor of [ChoresActivity].
 */
class ChoreStore(context: Context) {

    private val beta = BetaStore(context)

    fun chores(): List<Chore> {
        val root = beta.getJson(BetaStore.MODULE_CHORES, KEY_CHORES) ?: return emptyList()
        val items = root.optJSONArray("items") ?: return emptyList()
        val result = ArrayList<Chore>(items.length())
        for (position in 0 until items.length()) {
            decode(items.optJSONObject(position))?.let { result.add(it) }
        }
        return result.sortedWith(compareByDescending<Chore> { it.createdAt }.thenBy { it.id })
    }

    fun add(chore: Chore) {
        save(chores() + chore)
    }

    fun delete(choreId: String) {
        save(chores().filterNot { it.id == choreId })
    }

    /** Marks [choreId] complete in [weekIndex], or clears the completion when `null`. */
    fun setCompletion(choreId: String, weekIndex: Long?) {
        save(
            chores().map { chore ->
                if (chore.id == choreId) chore.copy(lastDoneWeek = weekIndex) else chore
            },
        )
    }

    private fun save(chores: List<Chore>) {
        val items = JSONArray()
        for (chore in chores) items.put(encode(chore))
        beta.putJson(BetaStore.MODULE_CHORES, KEY_CHORES, JSONObject().put("items", items))
    }

    private fun encode(chore: Chore): JSONObject = JSONObject()
        .put("id", chore.id)
        .put("title", chore.title)
        .put("scope", chore.scope.name)
        .put("dueDate", chore.dueDate?.toString() ?: JSONObject.NULL)
        .put("lastDoneWeek", chore.lastDoneWeek ?: JSONObject.NULL)
        .put("createdAt", chore.createdAt)

    private fun decode(json: JSONObject?): Chore? {
        if (json == null) return null
        val id = json.optString("id").takeIf { it.isNotBlank() } ?: return null
        val title = json.optString("title").ifBlank { return null }
        val scope = runCatching { ChoreScope.valueOf(json.optString("scope")) }
            .getOrDefault(ChoreScope.OURS)
        val dueDate = if (json.isNull("dueDate")) {
            null
        } else {
            runCatching { LocalDate.parse(json.optString("dueDate")) }.getOrNull()
        }
        val lastDoneWeek = if (json.isNull("lastDoneWeek")) null else json.optLong("lastDoneWeek")
        return Chore(
            id = id,
            title = title,
            scope = scope,
            dueDate = dueDate,
            lastDoneWeek = lastDoneWeek,
            createdAt = json.optLong("createdAt", 0L),
        )
    }

    companion object {
        private const val KEY_CHORES = "chores"
    }
}
