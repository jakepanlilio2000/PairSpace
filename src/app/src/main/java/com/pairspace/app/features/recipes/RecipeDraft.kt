// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.recipes

/**
 * Prep minutes and tags are presentation fields of the recipe screen; the committed v6 schema
 * (`recipes` table and `Recipe`) has no columns for them and is not changed here. They are kept
 * at the head of [Recipe.note][com.pairspace.app.domain.Recipe.note] as one legible line —
 * `"Prep 25 min · Tags: quick, vegetarian"` — followed by the free note, so:
 *
 *  * the JSON export stays human-readable (no private side table, no preferences key);
 *  * `MealPlan.normalizeRecipe` caps the whole note as usual;
 *  * a note without that prefix (an older row, or a row typed in an earlier build) decodes to an
 *    empty meta with the whole text preserved as the free note — nothing is lost.
 *
 * Pure Kotlin: no `android.*`, so the round trip is unit-tested on the JVM.
 */
object RecipeDraft {

    const val PREP_MAX = 24 * 60
    const val TAG_MAX = 24
    const val MAX_TAGS = 6

    private const val META_JOIN = " · "
    private const val NOTE_JOIN = "\n"
    private val PREP = Regex("""^Prep\s+(\d{1,4})\s+min$""", RegexOption.IGNORE_CASE)
    private val TAGS = Regex("""^Tags:\s*(.*)$""", RegexOption.IGNORE_CASE)

    /** Decoded presentation fields of a recipe note. */
    data class Meta(
        val prepMinutes: Int? = null,
        val tags: List<String> = emptyList(),
        val freeNote: String = "",
    )

    /**
     * A whole number of minutes in `0..PREP_MAX`, or `null` when the text is blank or not a
     * number. Callers that validate a form must check blankness separately.
     */
    fun prepMinutes(raw: String): Int? {
        val value = raw.trim().toIntOrNull() ?: return null
        return value.takeIf { it in 0..PREP_MAX }
    }

    /** Comma/semicolon separated tags, trimmed, deduped case-insensitively and capped. */
    fun normalizeTags(raw: String): List<String> {
        val seen = LinkedHashSet<String>()
        for (part in raw.split(',', ';')) {
            val tag = part.trim().take(TAG_MAX)
            if (tag.isEmpty()) continue
            val duplicate = seen.any { it.equals(tag, ignoreCase = true) }
            if (!duplicate) seen.add(tag)
            if (seen.size >= MAX_TAGS) break
        }
        return seen.toList()
    }

    fun normalizeTags(tags: List<String>): List<String> = normalizeTags(tags.joinToString(", "))

    /** The note column for [prepMinutes], [tags] and [freeNote]; blank parts are omitted. */
    fun encode(
        prepMinutes: Int? = null,
        tags: List<String> = emptyList(),
        freeNote: String = "",
    ): String {
        val cleanTags = normalizeTags(tags)
        val meta = buildList {
            prepMinutes?.let { add("Prep ${it.coerceIn(0, PREP_MAX)} min") }
            if (cleanTags.isNotEmpty()) add("Tags: " + cleanTags.joinToString(", "))
        }.joinToString(META_JOIN)
        val note = freeNote.trim()
        return when {
            meta.isEmpty() -> note
            note.isEmpty() -> meta
            else -> meta + NOTE_JOIN + note
        }
    }

    /** Tolerant inverse of [encode]; never throws on a hand-edited or legacy note. */
    fun decode(note: String): Meta {
        val text = note.trim()
        if (text.isEmpty()) return Meta()
        val lines = text.split('\n')
        var prep: Int? = null
        var tags: List<String> = emptyList()
        var index = 0
        var sawMeta = false
        while (index < lines.size) {
            val line = lines[index].trim()
            if (line.isEmpty()) {
                index++
                continue
            }
            val parsed = parseMetaLine(line) ?: break
            sawMeta = true
            parsed.prepMinutes?.let { prep = it }
            if (parsed.tags.isNotEmpty()) tags = parsed.tags
            index++
        }
        if (!sawMeta) return Meta(freeNote = text)
        val freeNote = lines.drop(index).joinToString("\n").trim()
        return Meta(prepMinutes = prep, tags = tags, freeNote = freeNote)
    }

    private fun parseMetaLine(line: String): Meta? {
        val pieces = line.split(META_JOIN).map { it.trim() }.filter { it.isNotEmpty() }
        if (pieces.isEmpty()) return null
        var prep: Int? = null
        var tags: List<String> = emptyList()
        for (piece in pieces) {
            val prepMatch = PREP.matchEntire(piece)
            if (prepMatch != null) {
                prep = prepMatch.groupValues[1].toIntOrNull()
                continue
            }
            val tagsMatch = TAGS.matchEntire(piece)
            if (tagsMatch != null) {
                tags = normalizeTags(tagsMatch.groupValues[1])
                continue
            }
            // Not the canonical meta line: treat the whole note as free text.
            return null
        }
        return if (prep == null && tags.isEmpty()) null else Meta(prep, tags)
    }
}
