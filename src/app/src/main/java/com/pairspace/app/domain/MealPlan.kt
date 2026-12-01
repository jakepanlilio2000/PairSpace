// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

/**
 * F1 — recipes and the weekly meal planner (Phase 1 data foundation).
 *
 * Pure domain: no `android.*`, no clock reads (callers pass dates/millis) and no database
 * access. The `recipes` / `meal_plans` DAOs own the columns; this file owns the row shapes and
 * every rule (week bucketing, ingredient normalisation and the grocery diff).
 */
enum class MealSlot(val label: String) {
    BREAKFAST("Breakfast"),
    LUNCH("Lunch"),
    DINNER("Dinner");

    companion object {
        /** Storage-safe enum read: an unknown/corrupt name is ignored rather than thrown. */
        fun fromName(raw: String?): MealSlot? = entries.firstOrNull { it.name == raw }
    }
}

/**
 * A saved recipe. [title], [note], [ingredients] and [steps] are user-authored text and are
 * encrypted at rest by `RecipeDao`; [id] and [createdAt] stay plain.
 */
data class Recipe(
    val id: String,
    val title: String,
    val note: String = "",
    val servings: Int = 2,
    val ingredients: List<String> = emptyList(),
    val steps: List<String> = emptyList(),
    val authorId: String = "",
    val createdAt: Long = 0L,
)

/** One cell of the planner. [title] is the free-text meal or the resolved recipe title. */
data class PlanSlot(
    val weekStart: LocalDate,
    val dayIndex: Int,
    val meal: MealSlot,
    val recipeId: String? = null,
    val title: String = "",
    /** Epoch millis the cell was saved (export field; 0 for a never-filled cell). */
    val createdAt: Long = 0L,
)

/** Result of comparing the week's required ingredients with the shared grocery list. */
data class ShoppingDiff(
    val required: List<String>,
    val covered: List<String>,
    val missing: List<String>,
) {
    val isEmpty: Boolean get() = missing.isEmpty()
}

object MealPlan {

    const val DAYS_PER_WEEK = 7
    const val SLOTS_PER_WEEK = 21
    const val MAX_INGREDIENTS = 40
    const val INGREDIENT_MAX = 80
    const val MAX_STEPS = 40
    const val STEP_MAX = 500
    const val NOTE_MAX = 500
    const val TITLE_MAX = 80
    const val SERVINGS_MIN = 1
    const val SERVINGS_MAX = 24

    /** A leading quantity token such as `2` or `1 1/2`, followed by whitespace. */
    private val LEADING_QUANTITY = Regex("""^\d+(\s+\d+/\d+)?\s+""")
    /** A value that is only a quantity (`"2"`, `"1 1/2"`): not an ingredient name. */
    private val QUANTITY_ONLY = Regex("""^\d+(\s+\d+/\d+)?$""")
    private val WHITESPACE = Regex("""\s+""")

    /** Monday-based week bucket (agrees with `LoveTank.weekIndex`). */
    fun weekStart(date: LocalDate): LocalDate =
        date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    /** Calendar date of one planner cell; the index is clamped into the week, never thrown. */
    fun dayDate(weekStart: LocalDate, dayIndex: Int): LocalDate =
        weekStart.plusDays(dayIndex.coerceIn(0, DAYS_PER_WEEK - 1).toLong())

    /** 21 empty slots (7 days x 3 meals), in day then meal order. */
    fun emptyWeek(weekStart: LocalDate): List<PlanSlot> = buildList {
        for (day in 0 until DAYS_PER_WEEK) {
            for (meal in MealSlot.entries) add(PlanSlot(weekStart, day, meal))
        }
    }

    fun slotOf(week: List<PlanSlot>, dayIndex: Int, meal: MealSlot): PlanSlot? =
        week.firstOrNull { it.dayIndex == dayIndex && it.meal == meal }

    /**
     * Normalised ingredient token: lowercase, whitespace collapsed, a leading quantity token
     * stripped and trailing `,`/`.`/`;`/`:` trimmed. `"2 Onions"` and `"onions"` therefore match;
     * blank input (or input that is only a quantity) yields `null`.
     */
    fun normalizeIngredient(raw: String): String? {
        var text = raw.replace(WHITESPACE, " ").trim().lowercase()
        text = text.trimEnd(',', '.', ';', ':')
        // A quantity with no ingredient word (`"2"`, `"1 1/2"`) is not a grocery item; the KDoc
        // promise used to be false for the no-trailing-space form.
        if (QUANTITY_ONLY.matches(text)) return null
        text = text.replace(LEADING_QUANTITY, "").trim()
        text = text.trimEnd(',', '.', ';', ':').trim()
        if (text.isEmpty()) return null
        return text.take(INGREDIENT_MAX).trim().takeIf { it.isNotEmpty() }
    }

    /** Trims/caps every field, normalises and dedupes ingredients, and clamps the servings. */
    fun normalizeRecipe(recipe: Recipe): Recipe = recipe.copy(
        title = recipe.title.trim().take(TITLE_MAX),
        note = recipe.note.trim().take(NOTE_MAX),
        servings = recipe.servings.coerceIn(SERVINGS_MIN, SERVINGS_MAX),
        ingredients = recipe.ingredients
            .mapNotNull { normalizeIngredient(it) }
            .distinct()
            .take(MAX_INGREDIENTS),
        steps = recipe.steps
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { it.take(STEP_MAX) }
            .take(MAX_STEPS),
    )

    /** Compares normalised [required] tokens with the (normalised) [have] tokens. */
    fun diff(required: List<String>, have: List<String>): ShoppingDiff {
        val haveSet = have.mapNotNull { normalizeIngredient(it) }.toSet()
        val requiredTokens = LinkedHashSet<String>()
        required.forEach { raw -> normalizeIngredient(raw)?.let { requiredTokens.add(it) } }
        val ordered = requiredTokens.toList()
        val covered = ordered.filter { it in haveSet }
        val missing = ordered.filter { it !in haveSet }
        return ShoppingDiff(required = ordered, covered = covered, missing = missing)
    }

    /**
     * The grocery diff for a planner week. A slot whose recipe is missing/deleted contributes
     * nothing (never throws); ingredients are collected in recipe order and deduped.
     */
    fun diffForWeek(
        week: List<PlanSlot>,
        recipes: Map<String, Recipe>,
        grocery: List<String>,
    ): ShoppingDiff {
        val required = mutableListOf<String>()
        for (day in 0 until DAYS_PER_WEEK) {
            for (meal in MealSlot.entries) {
                val slot = slotOf(week, day, meal) ?: continue
                val recipeId = slot.recipeId ?: continue
                val recipe = recipes[recipeId] ?: continue
                required.addAll(recipe.ingredients)
            }
        }
        return diff(required, grocery)
    }
}
