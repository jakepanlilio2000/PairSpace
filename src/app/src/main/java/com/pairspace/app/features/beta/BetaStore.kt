// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.beta

import android.content.Context
import org.json.JSONObject

/**
 * Private JSON scratch storage for the offline beta modules (money, chores, shared lists).
 *
 * Every value is one JSON object stored as a string under `"<module>.<key>"` in an
 * app-private preferences file. A module can therefore own as many records as it needs
 * without a schema change, while the whole store still stays inside the app sandbox and
 * can be exported or wiped as one unit. Reads are defensive: a missing or unreadable
 * value reads as `null`, so a damaged entry never crashes a screen.
 *
 * All calls do small synchronous preference edits and are meant to be used from the
 * background executor of the calling screen.
 */
class BetaStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Stores [value] as the JSON text for [module]/[key]. */
    fun putJson(module: String, key: String, value: JSONObject) {
        prefs.edit().putString(slot(module, key), value.toString()).apply()
    }

    /** Reads the JSON object for [module]/[key], or `null` when nothing usable is stored. */
    fun getJson(module: String, key: String): JSONObject? {
        val raw = prefs.getString(slot(module, key), null) ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    /** Every `key -> JSON` pair stored for [module], in stored-key order. */
    fun all(module: String): Map<String, JSONObject> {
        val prefix = module + SEPARATOR
        val result = LinkedHashMap<String, JSONObject>()
        for (entry in prefs.all) {
            val storedKey = entry.key
            if (!storedKey.startsWith(prefix)) continue
            val raw = entry.value as? String ?: continue
            val parsed = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            result[storedKey.removePrefix(prefix)] = parsed
        }
        return result
    }

    /** Removes one [module]/[key] value. */
    fun remove(module: String, key: String) {
        prefs.edit().remove(slot(module, key)).apply()
    }

    /** Removes every key that belongs to [module]. */
    fun clearModule(module: String) {
        val prefix = module + SEPARATOR
        val editor = prefs.edit()
        for (storedKey in prefs.all.keys) {
            if (storedKey.startsWith(prefix)) editor.remove(storedKey)
        }
        editor.apply()
    }

    /**
     * Everything this store holds, grouped as `module -> key -> JSONObject`.
     * Additive helper for the user-facing data export; the caller decides where to attach it.
     */
    fun exportAll(): JSONObject {
        val grouped = sortedMapOf<String, MutableMap<String, JSONObject>>()
        for (entry in prefs.all) {
            val raw = entry.value as? String ?: continue
            val parts = entry.key.split(SEPARATOR, limit = 2)
            if (parts.size < 2 || parts[0].isEmpty()) continue
            val module = parts[0]
            val key = parts[1]
            val parsed = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            grouped.getOrPut(module) { sortedMapOf() }[key] = parsed
        }
        val root = JSONObject()
        for ((module, values) in grouped) {
            val body = JSONObject()
            for ((key, value) in values) body.put(key, value)
            root.put(module, body)
        }
        return root
    }

    /** Removes the whole store; additive helper for the full local-data wipe. */
    fun clearAll() {
        prefs.edit().clear().apply()
    }

    /**
     * Restores a backup's `pairspace_beta` snapshot (`G §1.9`): the store is cleared first, then
     * only `JSONObject` values are written, capped at 512 keys / 256 KiB so a hostile archive
     * cannot bloat the preferences file.
     */
    fun importAll(json: org.json.JSONObject): Int {
        prefs.edit().clear().apply()
        var written = 0
        var bytes = 0
        for (module in json.keys()) {
            val body = json.optJSONObject(module) ?: continue
            for (key in body.keys()) {
                if (written >= MAX_IMPORT_KEYS) return written
                val value = body.optJSONObject(key) ?: continue
                val serialized = value.toString()
                bytes += serialized.length
                if (bytes > MAX_IMPORT_BYTES) return written
                prefs.edit().putString(slot(module, key), serialized).apply()
                written++
            }
        }
        return written
    }

    private fun slot(module: String, key: String): String = module + SEPARATOR + key

    companion object {
        /** The single private preferences file for every beta module. */
        const val PREFS_NAME = "pairspace_beta"

        const val MODULE_MONEY = "money"
        const val MODULE_CHORES = "chores"
        const val MODULE_LISTS = "lists"

        private const val SEPARATOR = "."

        /** Caps for [importAll]: 512 keys / 256 KiB serialised (G §1.9). */
        private const val MAX_IMPORT_KEYS = 512
        private const val MAX_IMPORT_BYTES = 256 * 1024
    }
}
