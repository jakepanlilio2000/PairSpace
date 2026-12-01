// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.MealPlan
import com.pairspace.app.domain.MealSlot
import com.pairspace.app.domain.PlanSlot
import com.pairspace.app.domain.Recipe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * Pure JVM tests for the recipes / meal-planner engine (roadmap F1).
 *
 * The grocery diff is the feature users see working: `"2 Onions"` and `"onions"` must match, the
 * order must be stable, and a deleted recipe must never make the diff throw. Week buckets are
 * Monday-based to agree with `LoveTank.weekIndex`.
 */
class MealPlanTest {

    /** Monday 2026-06-15. */
    private val weekStart: LocalDate = LocalDate.of(2026, 6, 15)

    // ------------------------------------------------------------------------ week

    @Test
    fun `week buckets start on Monday`() {
        assertEquals(weekStart, MealPlan.weekStart(LocalDate.of(2026, 6, 15))) // Monday
        assertEquals(weekStart, MealPlan.weekStart(LocalDate.of(2026, 6, 17))) // Wednesday
        assertEquals(weekStart, MealPlan.weekStart(LocalDate.of(2026, 6, 21))) // Sunday
        assertEquals(LocalDate.of(2026, 6, 22), MealPlan.weekStart(LocalDate.of(2026, 6, 22)))
        assertEquals("a Sunday belongs to the week that started six days earlier", LocalDate.of(2026, 6, 8), MealPlan.weekStart(LocalDate.of(2026, 6, 14)))
    }

    @Test
    fun `a day index is clamped into the week instead of throwing`() {
        assertEquals(weekStart, MealPlan.dayDate(weekStart, -5))
        assertEquals(weekStart, MealPlan.dayDate(weekStart, 0))
        assertEquals(weekStart.plusDays(6), MealPlan.dayDate(weekStart, 6))
        assertEquals("an out-of-range index clamps to Sunday", weekStart.plusDays(6), MealPlan.dayDate(weekStart, 99))
        assertEquals(7, MealPlan.DAYS_PER_WEEK)
        assertEquals(21, MealPlan.SLOTS_PER_WEEK)
    }

    @Test
    fun `an empty week has twenty one slots in day then meal order`() {
        val week = MealPlan.emptyWeek(weekStart)
        assertEquals(MealPlan.SLOTS_PER_WEEK, week.size)
        assertEquals("every slot is on the requested week", setOf(weekStart), week.map { it.weekStart }.toSet())
        assertEquals((0 until 7).toList(), week.map { it.dayIndex }.distinct())
        assertEquals(listOf(MealSlot.BREAKFAST, MealSlot.LUNCH, MealSlot.DINNER), week.take(3).map { it.meal })
        assertEquals("a cell starts empty", "", week.first().title)
        assertNull(week.first().recipeId)
        assertEquals(0L, week.first().createdAt)
        assertEquals(MealSlot.DINNER, week[2].meal)
        val found = MealPlan.slotOf(week, 4, MealSlot.LUNCH)
        assertEquals(4, found?.dayIndex)
        assertEquals(MealSlot.LUNCH, found?.meal)
        assertNull("a missing slot is null", MealPlan.slotOf(week, 9, MealSlot.LUNCH))
    }

    // ------------------------------------------------------------- ingredient rules

    @Test
    fun `ingredient normalisation lowercases collapses and strips quantities`() {
        assertEquals("onions", MealPlan.normalizeIngredient("2 Onions"))
        assertEquals("onions", MealPlan.normalizeIngredient("  ONIONS  "))
        assertEquals("cups flour", MealPlan.normalizeIngredient("1 1/2 cups   flour"))
        assertEquals("a unit word after the quantity is not stripped", "tbsp olive oil", MealPlan.normalizeIngredient("3 tbsp olive oil, "))
        assertEquals("salt", MealPlan.normalizeIngredient("salt."))
        assertEquals("sugar", MealPlan.normalizeIngredient("sugar;"))
        assertEquals("tomato", MealPlan.normalizeIngredient("tomato:"))
        assertEquals("a quantity-only value is not an ingredient", null, MealPlan.normalizeIngredient("2"))
        assertNull(MealPlan.normalizeIngredient(""))
        assertNull(MealPlan.normalizeIngredient("   "))
        assertNull(MealPlan.normalizeIngredient("1 1/2"))
    }

    @Test
    fun `ingredient normalisation caps the stored token`() {
        val long = "x".repeat(200)
        assertEquals(MealPlan.INGREDIENT_MAX, MealPlan.normalizeIngredient(long)?.length)
        assertEquals(80, MealPlan.INGREDIENT_MAX)
    }

    // --------------------------------------------------------------- recipe rules

    @Test
    fun `recipe normalisation trims caps dedupes and clamps`() {
        val recipe = Recipe(
            id = "r1",
            title = "  Friday pasta  ",
            note = "  note  ",
            servings = 0,
            ingredients = listOf("2 Onions", "onions", "", "  ", "Tomato"),
            steps = listOf("  Boil  ", "", "   ", "Serve"),
            authorId = "me",
            createdAt = 5L,
        )
        val normalized = MealPlan.normalizeRecipe(recipe)
        assertEquals("Friday pasta", normalized.title)
        assertEquals("note", normalized.note)
        assertEquals("servings clamp up to one", 1, normalized.servings)
        assertEquals(listOf("onions", "tomato"), normalized.ingredients)
        assertEquals("blank steps are dropped and the rest trimmed", listOf("Boil", "Serve"), normalized.steps)
        assertEquals("ids are never rewritten", "r1", normalized.id)
        assertEquals(5L, normalized.createdAt)
        assertEquals("me", normalized.authorId)
        assertEquals("24 is the cap", 24, MealPlan.normalizeRecipe(recipe.copy(servings = 99)).servings)
    }

    @Test
    fun `recipe normalisation caps every free-text field`() {
        val recipe = Recipe(
            id = "r1",
            title = "t".repeat(200),
            note = "n".repeat(900),
            ingredients = (0 until 60).map { "ingredient $it" },
            steps = (0 until 60).map { "s".repeat(900) },
        )
        val normalized = MealPlan.normalizeRecipe(recipe)
        assertEquals(MealPlan.TITLE_MAX, normalized.title.length)
        assertEquals(MealPlan.NOTE_MAX, normalized.note.length)
        assertEquals("ingredients cap at 40", MealPlan.MAX_INGREDIENTS, normalized.ingredients.size)
        assertEquals("steps cap at 40", MealPlan.MAX_STEPS, normalized.steps.size)
        assertTrue("each step caps at 500", normalized.steps.all { it.length <= MealPlan.STEP_MAX })
    }

    // -------------------------------------------------------------------- diff

    @Test
    fun `the grocery diff matches normalised tokens and keeps order`() {
        val diff = MealPlan.diff(
            required = listOf("2 Onions", "Tomatoes", "onions", "Garlic"),
            have = listOf("onions", " 1 garlic ", "basil"),
        )
        assertEquals("required is deduped and order-preserving", listOf("onions", "tomatoes", "garlic"), diff.required)
        assertEquals(listOf("onions", "garlic"), diff.covered)
        assertEquals(listOf("tomatoes"), diff.missing)
        assertEquals(false, diff.isEmpty)
        assertTrue(MealPlan.diff(listOf("salt"), listOf("2 Salt")).isEmpty)
        assertTrue("an empty plan has nothing missing", MealPlan.diff(emptyList(), emptyList()).isEmpty)
    }

    @Test
    fun `the weekly diff collects recipe ingredients and ignores deleted recipes`() {
        val week = MealPlan.emptyWeek(weekStart).toMutableList()
        week[0] = PlanSlot(weekStart, 0, MealSlot.BREAKFAST, recipeId = "pasta")
        week[1] = PlanSlot(weekStart, 0, MealSlot.LUNCH, recipeId = "salad")
        week[2] = PlanSlot(weekStart, 0, MealSlot.DINNER, recipeId = "gone")
        week[3] = PlanSlot(weekStart, 1, MealSlot.BREAKFAST, recipeId = "pasta")
        week[4] = PlanSlot(weekStart, 1, MealSlot.LUNCH, title = "leftovers")
        val recipes = mapOf(
            "pasta" to Recipe("pasta", "Pasta", ingredients = listOf("2 Onions", "Tomatoes")),
            "salad" to Recipe("salad", "Salad", ingredients = listOf("Lettuce", "Tomatoes")),
        )
        val diff = MealPlan.diffForWeek(week, recipes, grocery = listOf("onions"))
        assertEquals("a repeated recipe contributes its ingredients once", listOf("onions", "tomatoes", "lettuce"), diff.required)
        assertEquals(listOf("onions"), diff.covered)
        assertEquals(listOf("tomatoes", "lettuce"), diff.missing)
        assertEquals("a free-text slot contributes nothing", false, diff.required.contains("leftovers"))
        assertEquals("a missing recipe is ignored, not thrown", false, diff.required.contains("gone"))
    }
}
