// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.recipes

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.pairspace.app.R
import com.pairspace.app.core.Ids
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.domain.MealPlan
import com.pairspace.app.domain.MealSlot
import com.pairspace.app.domain.PlanSlot
import com.pairspace.app.domain.Recipe
import com.pairspace.app.domain.ShoppingDiff
import com.pairspace.app.features.lists.ListsActivity
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui
import java.time.LocalDate
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Recipes and the weekly meal planner.
 *
 * One scrolling page in three sections:
 *
 *  * **This week** — seven days x breakfast/lunch/dinner chips rendered from
 *    [MealPlan.emptyWeek]/[MealPlan.slotOf]. Week buckets, dates and ingredient normalisation all
 *    come from [MealPlan]; the screen only formats them. A chip opens the slot editor, which saves
 *    a recipe reference or a free-text meal name through `repos.setPlanSlot` and clears the cell
 *    through `repos.clearPlanSlot`.
 *  * **Saved recipes** — create/edit/delete through `repos.saveRecipe`/`repos.deleteRecipe`, with a
 *    tag filter. Prep minutes and tags have no column in the committed v6 schema, so [RecipeDraft]
 *    keeps them at the head of the recipe note (export-friendly, lossless for older rows).
 *  * **Shopping bridge** — `repos.groceryDiff` fills the preview and `repos.addMissingToGrocery`
 *    writes the missing ingredients into the existing shared grocery list. The user sees the diff,
 *    confirms it, and then gets the resulting count back.
 *
 * Every repository call runs on the shared `App.instance.io` executor through [runIo]; drafts and
 * the visible week survive a rotation through [onSaveInstanceState]. The screen is private, so
 * [ScreenCaptureGuard.install] runs in [onResume].
 */
class RecipesActivity : BaseActivity() {

    private lateinit var ui: Ui

    private lateinit var pageScroll: ScrollView
    private lateinit var weekLabel: TextView
    private lateinit var weekGrid: LinearLayout
    private lateinit var tagScroller: HorizontalScrollView
    private lateinit var tagRow: LinearLayout
    private lateinit var recipeList: LinearLayout
    private lateinit var shoppingCard: LinearLayout

    private var weekStart: LocalDate = MealPlan.weekStart(TimeFmt.today())
    private var tagFilter: String? = null
    private var recipeShown: Int = PAGE_SIZE
    private var renderGeneration = 0
    private var savedScroll = 0

    private var weekSnapshot: List<PlanSlot> = emptyList()
    private var recipeSnapshot: List<Recipe> = emptyList()
    private var diffSnapshot: ShoppingDiff? = null

    // Editor lifecycle: a rotation with the recipe form open puts it back on screen.
    private var editorOpen = false
    private var editorExistingId: String? = null
    private var pendingEditorRestore = false
    private var openDialog: AlertDialog? = null
    private var editorTitleView: EditText? = null
    private var editorPrepView: EditText? = null
    private var editorTagsView: EditText? = null
    private var editorIngredientsView: EditText? = null
    private var editorStepsView: EditText? = null
    private var editorNoteView: EditText? = null
    private var draftTitle: String? = null
    private var draftPrep: String? = null
    private var draftTags: String? = null
    private var draftIngredients: String? = null
    private var draftSteps: String? = null
    private var draftNote: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        restoreState(savedInstanceState)

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
        }
        page.addView(ui.topBar(getString(R.string.recipes_title)) { finish() })
        page.addView(ui.text(getString(R.string.recipes_subtitle), 13f, palette.inkSoft))
        page.addView(ui.space(8))

        page.addView(Colorful.run { ui.coloredSection(getString(R.string.recipes_section_plan), palette.accent4) })
        page.addView(buildWeekHeader())
        weekGrid = ui.vertical(0)
        page.addView(weekGrid)
        page.addView(
            ui.primaryButton(getString(R.string.recipes_action_plan)) { planTodaysDinner() },
        )
        page.addView(ui.text(getString(R.string.recipes_plan_hint), 12f, palette.inkFaint))

        page.addView(Colorful.run { ui.coloredSection(getString(R.string.recipes_section_saved), palette.accent4) })
        tagRow = ui.horizontal()
        tagScroller = choiceScroller(tagRow)
        page.addView(tagScroller)
        recipeList = ui.vertical(0)
        page.addView(recipeList)
        page.addView(ui.secondaryButton(getString(R.string.recipes_action_add)) { showRecipeEditor(null) })

        page.addView(Colorful.run { ui.coloredSection(getString(R.string.recipes_section_shopping), palette.accent4) })
        shoppingCard = ui.vertical(0)
        page.addView(shoppingCard)
        page.addView(ui.text(getString(R.string.recipes_local_note), 12f, palette.inkFaint))

        pageScroll = ui.scroll(page)
        setContentView(pageScroll)
        render()
    }

    override fun onResume() {
        super.onResume()
        ScreenCaptureGuard.install(this)
        if (themeChangePending() || isGone()) return
        if (::pageScroll.isInitialized) render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_WEEK, weekStart.toString())
        outState.putInt(KEY_SCROLL, if (::pageScroll.isInitialized) pageScroll.scrollY else savedScroll)
        outState.putInt(KEY_SHOWN, recipeShown)
        tagFilter?.let { outState.putString(KEY_TAG, it) }
        if (editorOpen) {
            outState.putBoolean(KEY_EDITOR_OPEN, true)
            editorExistingId?.let { outState.putString(KEY_EDITOR_ID, it) }
            outState.putString(KEY_DRAFT_TITLE, editorTitleView?.text?.toString().orEmpty())
            outState.putString(KEY_DRAFT_PREP, editorPrepView?.text?.toString().orEmpty())
            outState.putString(KEY_DRAFT_TAGS, editorTagsView?.text?.toString().orEmpty())
            outState.putString(KEY_DRAFT_INGREDIENTS, editorIngredientsView?.text?.toString().orEmpty())
            outState.putString(KEY_DRAFT_STEPS, editorStepsView?.text?.toString().orEmpty())
            outState.putString(KEY_DRAFT_NOTE, editorNoteView?.text?.toString().orEmpty())
        }
    }

    override fun onDestroy() {
        runCatching { openDialog?.dismiss() }
        openDialog = null
        super.onDestroy()
    }

    private fun restoreState(state: Bundle?) {
        TimeFmt.parseDateOrNull(state?.getString(KEY_WEEK))?.let { weekStart = MealPlan.weekStart(it) }
        state?.getString(KEY_TAG)?.takeIf { it.isNotBlank() }?.let { tagFilter = it }
        state?.getInt(KEY_SHOWN, PAGE_SIZE)?.let { recipeShown = it.coerceAtLeast(PAGE_SIZE) }
        savedScroll = state?.getInt(KEY_SCROLL, 0) ?: 0
        if (state?.getBoolean(KEY_EDITOR_OPEN) == true) {
            pendingEditorRestore = true
            editorExistingId = state.getString(KEY_EDITOR_ID)?.takeIf { it.isNotBlank() }
            draftTitle = state.getString(KEY_DRAFT_TITLE)
            draftPrep = state.getString(KEY_DRAFT_PREP)
            draftTags = state.getString(KEY_DRAFT_TAGS)
            draftIngredients = state.getString(KEY_DRAFT_INGREDIENTS)
            draftSteps = state.getString(KEY_DRAFT_STEPS)
            draftNote = state.getString(KEY_DRAFT_NOTE)
        }
    }

    // ------------------------------------------------------------------ weekly planner

    private fun buildWeekHeader(): LinearLayout {
        val row = ui.horizontal(Gravity.CENTER_VERTICAL)
        row.addView(navButton("‹", getString(R.string.recipes_week_previous)) { shiftWeek(-1) })
        weekLabel = ui.text("", 17f, palette.ink, medium = true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(weekLabel)
        row.addView(navButton("›", getString(R.string.recipes_week_next)) { shiftWeek(1) })
        return row
    }

    private fun navButton(glyph: String, description: String, onClick: () -> Unit): TextView =
        ui.text(glyph, 22f, palette.ink, medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4))
            ui.minTarget(this)
            contentDescription = description
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun shiftWeek(delta: Long) {
        weekStart = MealPlan.weekStart(weekStart.plusWeeks(delta))
        render()
    }

    private fun planTodaysDinner() {
        val today = TimeFmt.today()
        val index = if (MealPlan.weekStart(today) == weekStart) {
            ChronoUnit.DAYS.between(weekStart, today).toInt().coerceIn(0, MealPlan.DAYS_PER_WEEK - 1)
        } else {
            0
        }
        showSlotEditor(index, MealSlot.DINNER)
    }

    private fun renderPlan() {
        weekLabel.text = weekRangeLabel(weekStart)
        weekGrid.removeAllViews()
        val card = ui.card(12)
        for (dayIndex in 0 until MealPlan.DAYS_PER_WEEK) {
            val date = MealPlan.dayDate(weekStart, dayIndex)
            card.addView(
                ui.text("${dayName(date)} ${date.dayOfMonth}", 12f, palette.inkFaint, medium = true),
            )
            val row = ui.horizontal(Gravity.CENTER_VERTICAL)
            for (meal in MealSlot.entries) {
                val slot = MealPlan.slotOf(weekSnapshot, dayIndex, meal)
                val filled = !slot?.title.isNullOrBlank()
                val chip = ui.chip(slotChipLabel(meal, slot), filled) {
                    showSlotEditor(dayIndex, meal)
                }
                chip.maxWidth = ui.dp(210)
                chip.setSingleLine(true)
                chip.ellipsize = TextUtils.TruncateAt.END
                chip.contentDescription = getString(
                    R.string.recipes_slot_desc,
                    dayName(date),
                    mealLabel(meal),
                    slot?.title?.takeIf { it.isNotBlank() } ?: getString(R.string.recipes_slot_add),
                )
                row.addView(chip)
            }
            card.addView(choiceScroller(row))
            if (dayIndex < MealPlan.DAYS_PER_WEEK - 1) card.addView(ui.divider())
        }
        weekGrid.addView(card)
        val planned = weekSnapshot.count { it.title.isNotBlank() }
        weekGrid.addView(
            ui.text(
                resources.getQuantityString(R.plurals.recipes_planned_meals, planned, planned),
                12f,
                palette.inkFaint,
            ),
        )
        weekGrid.addView(
            ui.ghostButton(getString(R.string.recipes_this_week)) {
                weekStart = MealPlan.weekStart(TimeFmt.today())
                render()
            }.apply {
                visibility = if (MealPlan.weekStart(TimeFmt.today()) == weekStart) View.GONE else View.VISIBLE
            },
        )
    }

    private fun slotChipLabel(meal: MealSlot, slot: PlanSlot?): String {
        val prefix = mealShort(meal)
        val value = slot?.title?.takeIf { it.isNotBlank() } ?: getString(R.string.recipes_slot_add)
        return getString(R.string.recipes_slot_chip, prefix, value)
    }

    private fun showSlotEditor(dayIndex: Int, meal: MealSlot) {
        val start = weekStart
        val slot = MealPlan.slotOf(weekSnapshot, dayIndex, meal)
        val date = MealPlan.dayDate(start, dayIndex)
        var pickedRecipeId: String? = slot?.recipeId

        val content = ui.vertical(4)
        content.addView(ui.text("${dayName(date)} ${date.dayOfMonth} ${monthName(date)} · ${mealLabel(meal)}", 13f, palette.inkSoft))
        content.addView(ui.space(6))
        content.addView(ui.label(getString(R.string.recipes_slot_pick)))
        val pickList = ui.vertical(0)
        content.addView(pickList)
        val freeInput = ui.input(getString(R.string.recipes_slot_free_hint), maxLength = MealPlan.TITLE_MAX)
        val candidates = recipeSnapshot.take(EDITOR_RECIPE_CAP)

        fun fillRows() {
            pickList.removeAllViews()
            for (recipe in candidates) {
                val selected = recipe.id == pickedRecipeId
                pickList.addView(
                    ui.horizontal(Gravity.CENTER_VERTICAL).apply {
                        setPaddingRelative(ui.dp(4), ui.dp(10), ui.dp(4), ui.dp(10))
                        minimumHeight = ui.dp(48)
                        isClickable = true
                        addView(
                            ui.text(
                                if (selected) "✓" else "○",
                                16f,
                                if (selected) palette.success else palette.inkFaint,
                                medium = true,
                            ).apply { setPaddingRelative(0, 0, ui.dp(10), 0) },
                        )
                        addView(ui.text(recipe.title, 15f, palette.ink))
                        setOnClickListener {
                            pickedRecipeId = if (selected) null else recipe.id
                            if (pickedRecipeId != null) freeInput.setText("")
                            fillRows()
                        }
                    },
                )
            }
            if (recipeSnapshot.size > candidates.size) {
                pickList.addView(ui.text(getString(R.string.recipes_slot_more, candidates.size), 12f, palette.inkFaint))
            }
        }
        fillRows()

        freeInput.setText(if (slot?.recipeId == null) slot?.title.orEmpty() else "")
        content.addView(freeInput)
        content.addView(ui.text(getString(R.string.recipes_slot_clear_hint), 12f, palette.inkFaint))

        ui.confirmWithView(
            title = getString(R.string.recipes_slot_title),
            content = content,
            positive = getString(R.string.save),
            onConfirm = {
                val recipeId = pickedRecipeId
                val label = freeInput.text.toString().trim()
                val failure = getString(R.string.recipes_slot_failed)
                runIo {
                    var error: String? = null
                    when {
                        recipeId != null -> when (val result = repos.setPlanSlot(start, dayIndex, meal, recipeId)) {
                            is Outcome.Ok -> Unit
                            is Outcome.Err -> error = result.message
                        }

                        label.isNotEmpty() -> when (val result = repos.setPlanSlot(start, dayIndex, meal, null, label)) {
                            is Outcome.Ok -> Unit
                            is Outcome.Err -> error = result.message
                        }

                        else -> runCatching { repos.clearPlanSlot(start, dayIndex, meal) }
                            .onFailure { error = failure }
                    }
                    runOnUi {
                        if (isGone()) return@runOnUi
                        error?.let { ui.toast(it) }
                        render()
                    }
                }
            },
        )
    }

    // ---------------------------------------------------------------------- recipes

    private fun renderRecipeList() {
        renderTagFilter()
        recipeList.removeAllViews()
        val visible = filteredRecipes()
        if (visible.isEmpty()) {
            recipeList.addView(
                ui.empty(
                    if (tagFilter == null) getString(R.string.recipes_empty)
                    else getString(R.string.recipes_tag_empty),
                ),
            )
            return
        }
        for (recipe in visible.take(recipeShown)) {
            recipeList.addView(recipeCard(recipe))
        }
        if (visible.size > recipeShown) {
            recipeList.addView(
                ui.secondaryButton(getString(R.string.recipes_show_more)) {
                    recipeShown += PAGE_SIZE
                    renderRecipeList()
                },
            )
        }
    }

    private fun renderTagFilter() {
        val tags = allTags()
        if (tags.isEmpty()) {
            tagScroller.visibility = View.GONE
            tagRow.removeAllViews()
            return
        }
        tagScroller.visibility = View.VISIBLE
        tagRow.removeAllViews()
        tagRow.addView(
            ui.chip(getString(R.string.recipes_tag_filter_all), tagFilter == null) {
                tagFilter = null
                renderRecipeList()
            },
        )
        for (tag in tags) {
            tagRow.addView(
                ui.chip(tag, tag.equals(tagFilter, ignoreCase = true)) {
                    tagFilter = tag
                    renderRecipeList()
                },
            )
        }
    }

    private fun filteredRecipes(): List<Recipe> =
        recipeSnapshot.filter { recipe ->
            val wanted = tagFilter ?: return@filter true
            RecipeDraft.decode(recipe.note).tags.any { it.equals(wanted, ignoreCase = true) }
        }

    private fun allTags(): List<String> = recipeSnapshot
        .flatMap { RecipeDraft.decode(it.note).tags }
        .distinctBy { it.lowercase(Locale.ROOT) }
        .sortedBy { it.lowercase(Locale.ROOT) }
        .take(TAG_FILTER_CAP)

    private fun recipeCard(recipe: Recipe): LinearLayout {
        val meta = RecipeDraft.decode(recipe.note)
        val card = ui.card(14)
        card.addView(ui.text(recipe.title, 16f, palette.ink, medium = true))
        val detailLine = buildList {
            meta.prepMinutes?.let { add(getString(R.string.recipes_prep_minutes, it)) }
            if (meta.tags.isNotEmpty()) {
                add(getString(R.string.recipes_tags_prefix, meta.tags.joinToString(", ")))
            }
        }.joinToString(" · ")
        if (detailLine.isNotEmpty()) card.addView(ui.text(detailLine, 12f, palette.inkFaint))
        val ingredients = resources.getQuantityString(
            R.plurals.recipes_ingredient_count,
            recipe.ingredients.size,
            recipe.ingredients.size,
        )
        val steps = resources.getQuantityString(
            R.plurals.recipes_step_count,
            recipe.steps.size,
            recipe.steps.size,
        )
        card.addView(ui.text("$ingredients · $steps", 12f, palette.inkSoft))
        if (meta.freeNote.isNotBlank()) {
            card.addView(ui.space(4))
            card.addView(ui.body(meta.freeNote.take(CARD_NOTE_CAP)))
        }
        val actions = ui.horizontal(Gravity.CENTER_VERTICAL)
        actions.addView(textAction(getString(R.string.recipes_action_edit), palette.primary) {
            showRecipeEditor(recipe)
        })
        actions.addView(textAction(getString(R.string.recipes_action_delete), palette.inkFaint) {
            confirmDeleteRecipe(recipe)
        })
        card.addView(actions)
        return card
    }

    private fun confirmDeleteRecipe(recipe: Recipe) {
        ui.confirm(
            getString(R.string.recipes_delete_title),
            getString(R.string.recipes_delete_message, recipe.title),
            getString(R.string.recipes_delete_action),
        ) {
            runIo {
                val error = runCatching { repos.deleteRecipe(recipe.id) }
                    .exceptionOrNull()
                    ?.let { getString(R.string.recipes_save_failed) }
                runOnUi {
                    if (isGone()) return@runOnUi
                    error?.let { ui.toast(it) }
                    if (editorExistingId == recipe.id) editorExistingId = null
                    render()
                }
            }
        }
    }

    private fun showRecipeEditor(existing: Recipe?, restored: Boolean = false) {
        val meta = existing?.let { RecipeDraft.decode(it.note) } ?: RecipeDraft.Meta()
        var titleText = existing?.title.orEmpty()
        var prepText = meta.prepMinutes?.toString().orEmpty()
        var tagsText = meta.tags.joinToString(", ")
        var ingredientsText = existing?.ingredients?.joinToString("\n").orEmpty()
        var stepsText = existing?.steps?.joinToString("\n").orEmpty()
        var noteText = meta.freeNote
        if (restored) {
            titleText = draftTitle ?: titleText
            prepText = draftPrep ?: prepText
            tagsText = draftTags ?: tagsText
            ingredientsText = draftIngredients ?: ingredientsText
            stepsText = draftSteps ?: stepsText
            noteText = draftNote ?: noteText
        }

        val content = ui.vertical(4)
        content.addView(ui.label(getString(R.string.recipes_field_title)))
        editorTitleView = ui.input(getString(R.string.recipes_title_hint), maxLength = MealPlan.TITLE_MAX)
            .apply { setText(titleText) }
        content.addView(editorTitleView)

        content.addView(ui.label(getString(R.string.recipes_field_prep)))
        editorPrepView = ui.input(getString(R.string.recipes_prep_hint), InputType.TYPE_CLASS_NUMBER, maxLength = 4)
            .apply { setText(prepText) }
        content.addView(editorPrepView)

        content.addView(ui.label(getString(R.string.recipes_field_tags)))
        editorTagsView = ui.input(getString(R.string.recipes_tags_hint), maxLength = 120)
            .apply { setText(tagsText) }
        content.addView(editorTagsView)

        content.addView(ui.label(getString(R.string.recipes_field_ingredients)))
        editorIngredientsView = multilineInput(getString(R.string.recipes_ingredients_hint), ingredientsText, 4)
        content.addView(editorIngredientsView)

        content.addView(ui.label(getString(R.string.recipes_field_steps)))
        editorStepsView = multilineInput(getString(R.string.recipes_steps_hint), stepsText, 4)
        content.addView(editorStepsView)

        content.addView(ui.label(getString(R.string.recipes_field_note)))
        editorNoteView = multilineInput(getString(R.string.recipes_note_hint), noteText, 2)
        content.addView(editorNoteView)

        editorOpen = true
        editorExistingId = existing?.id
        showFormDialog(
            title = getString(
                if (existing == null) R.string.recipes_editor_new else R.string.recipes_editor_edit,
            ),
            content = content,
            positive = getString(R.string.recipes_action_save),
            validate = { validateRecipeForm() },
            onConfirm = { commitRecipe(existing?.id) },
            onDismiss = {
                editorOpen = false
                editorTitleView = null
                editorPrepView = null
                editorTagsView = null
                editorIngredientsView = null
                editorStepsView = null
                editorNoteView = null
            },
        )
    }

    private fun validateRecipeForm(): Boolean {
        if (editorTitleView?.text?.toString()?.isBlank() != false) {
            ui.toast(getString(R.string.recipes_title_required))
            return false
        }
        val prepRaw = editorPrepView?.text?.toString().orEmpty().trim()
        if (prepRaw.isNotEmpty() && RecipeDraft.prepMinutes(prepRaw) == null) {
            ui.toast(getString(R.string.recipes_prep_invalid))
            return false
        }
        return true
    }

    private fun commitRecipe(existingId: String?) {
        val title = editorTitleView?.text?.toString().orEmpty().trim()
        val prep = RecipeDraft.prepMinutes(editorPrepView?.text?.toString().orEmpty())
        val tags = RecipeDraft.normalizeTags(editorTagsView?.text?.toString().orEmpty())
        val ingredients = splitLines(editorIngredientsView?.text?.toString().orEmpty())
        val steps = splitLines(editorStepsView?.text?.toString().orEmpty())
        val note = RecipeDraft.encode(prep, tags, editorNoteView?.text?.toString().orEmpty())
        val existing = existingId?.let { id -> recipeSnapshot.firstOrNull { it.id == id } }
        val draft = Recipe(
            id = existingId ?: Ids.newId(),
            title = title,
            note = note,
            servings = existing?.servings ?: DEFAULT_SERVINGS,
            ingredients = ingredients,
            steps = steps,
            authorId = existing?.authorId.orEmpty(),
            createdAt = existing?.createdAt ?: 0L,
        )
        runIo {
            val result = runCatching { repos.saveRecipe(draft) }.getOrNull()
            runOnUi {
                if (isGone()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> {
                        ui.toast(getString(R.string.recipes_saved))
                        render()
                    }

                    is Outcome.Err -> ui.toast(result.message)
                    null -> ui.toast(getString(R.string.recipes_save_failed))
                }
            }
        }
    }

    // --------------------------------------------------------------------- shopping

    private fun renderShopping() {
        shoppingCard.removeAllViews()
        val card = ui.card(16)
        val planned = weekSnapshot.count { it.title.isNotBlank() }
        card.addView(
            ui.text(
                resources.getQuantityString(R.plurals.recipes_planned_meals, planned, planned),
                13f,
                palette.inkSoft,
            ),
        )
        val diff = diffSnapshot
        when {
            diff == null -> card.addView(ui.body(getString(R.string.recipes_shopping_error)))
            planned == 0 -> card.addView(ui.body(getString(R.string.recipes_shopping_none)))
            diff.missing.isEmpty() -> {
                if (diff.covered.isNotEmpty()) {
                    card.addView(
                        ui.text(
                            resources.getQuantityString(
                                R.plurals.recipes_diff_covered,
                                diff.covered.size,
                                diff.covered.size,
                            ),
                            13f,
                            palette.success,
                            medium = true,
                        ),
                    )
                }
                card.addView(ui.body(getString(R.string.recipes_shopping_covered)))
            }

            else -> {
                card.addView(ui.space(4))
                card.addView(
                    ui.text(
                        resources.getQuantityString(
                            R.plurals.recipes_diff_missing,
                            diff.missing.size,
                            diff.missing.size,
                        ),
                        15f,
                        palette.ink,
                        medium = true,
                    ),
                )
                if (diff.covered.isNotEmpty()) {
                    card.addView(
                        ui.text(
                            resources.getQuantityString(
                                R.plurals.recipes_diff_covered,
                                diff.covered.size,
                                diff.covered.size,
                            ),
                            12f,
                            palette.inkFaint,
                        ),
                    )
                }
                card.addView(ui.space(4))
                card.addView(ui.body(diff.missing.take(PREVIEW_ITEMS).joinToString(" · ")))
                card.addView(
                    ui.primaryButton(getString(R.string.recipes_shopping_action)) {
                        previewMissingIngredients()
                    },
                )
            }
        }
        card.addView(ui.ghostButton(getString(R.string.recipes_open_lists)) { openLists() })
        shoppingCard.addView(card)
    }

    private fun previewMissingIngredients() {
        val diff = diffSnapshot
        if (diff == null) {
            ui.toast(getString(R.string.recipes_shopping_error))
            return
        }
        if (diff.missing.isEmpty()) {
            ui.toast(getString(R.string.recipes_diff_none))
            return
        }
        val shown = diff.missing.take(PREVIEW_ITEMS)
        val message = buildString {
            append(getString(R.string.recipes_diff_message))
            append("\n\n")
            for (item in shown) append("• ").append(item).append('\n')
            if (diff.missing.size > shown.size) {
                append(getString(R.string.recipes_diff_more, shown.size))
            }
        }
        val start = weekStart
        ui.confirm(
            getString(R.string.recipes_diff_title),
            message,
            getString(R.string.recipes_diff_confirm),
        ) {
            runIo {
                val result = runCatching { repos.addMissingToGrocery(start) }.getOrNull()
                runOnUi {
                    if (isGone()) return@runOnUi
                    when (result) {
                        is Outcome.Ok -> {
                            val added = result.value
                            ui.toast(
                                if (added.isEmpty()) getString(R.string.recipes_added_none)
                                else resources.getQuantityString(
                                    R.plurals.recipes_added_to_grocery,
                                    added.size,
                                    added.size,
                                ),
                            )
                            render()
                        }

                        is Outcome.Err -> ui.toast(result.message)
                        null -> ui.toast(getString(R.string.recipes_add_failed))
                    }
                }
            }
        }
    }

    private fun openLists() {
        startActivity(Intent(this, ListsActivity::class.java))
    }

    // ----------------------------------------------------------------------- render

    private fun render() {
        val generation = ++renderGeneration
        val start = weekStart
        runIo {
            val recipes = runCatching { repos.recipes() }.getOrDefault(emptyList())
            val week = runCatching { repos.weekPlan(start) }.getOrDefault(MealPlan.emptyWeek(start))
            val diff = (runCatching { repos.groceryDiff(start) }.getOrNull() as? Outcome.Ok)?.value
            runOnUi {
                if (isGone() || generation != renderGeneration) return@runOnUi
                recipeSnapshot = recipes
                weekSnapshot = week
                diffSnapshot = diff
                if (tagFilter?.let { wanted -> allTags().none { it.equals(wanted, ignoreCase = true) } } == true) {
                    tagFilter = null
                }
                renderPlan()
                renderRecipeList()
                renderShopping()
                if (pendingEditorRestore) {
                    pendingEditorRestore = false
                    val existing = editorExistingId?.let { id -> recipes.firstOrNull { it.id == id } }
                    showRecipeEditor(existing, restored = true)
                }
                if (savedScroll > 0) {
                    val target = savedScroll
                    savedScroll = 0
                    pageScroll.post { pageScroll.scrollTo(0, target) }
                }
            }
        }
    }

    // ---------------------------------------------------------------------- helpers

    private fun showFormDialog(
        title: String,
        content: View,
        positive: String,
        validate: () -> Boolean,
        onConfirm: () -> Unit,
        onDismiss: () -> Unit,
    ) {
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(content)
            .setPositiveButton(positive, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!validate()) return@setOnClickListener
                onConfirm()
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener {
            openDialog = null
            onDismiss()
        }
        openDialog = dialog
        dialog.show()
    }

    private fun multilineInput(hint: String, value: String, lines: Int): EditText =
        ui.input(
            hint,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            singleLine = false,
        ).apply {
            minLines = lines
            gravity = Gravity.TOP or Gravity.START
            setText(value)
        }

    private fun choiceScroller(row: LinearLayout): HorizontalScrollView =
        HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            row.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            addView(row)
        }

    private fun textAction(label: String, color: Int, onClick: () -> Unit): TextView =
        ui.text(label, 13f, color, medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(6), ui.dp(10), ui.dp(14), ui.dp(10))
            ui.minTarget(this)
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun splitLines(raw: String): List<String> =
        raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }

    private fun mealLabel(meal: MealSlot): String = getString(
        when (meal) {
            MealSlot.BREAKFAST -> R.string.recipes_meal_breakfast
            MealSlot.LUNCH -> R.string.recipes_meal_lunch
            MealSlot.DINNER -> R.string.recipes_meal_dinner
        },
    )

    private fun mealShort(meal: MealSlot): String = getString(
        when (meal) {
            MealSlot.BREAKFAST -> R.string.recipes_meal_short_breakfast
            MealSlot.LUNCH -> R.string.recipes_meal_short_lunch
            MealSlot.DINNER -> R.string.recipes_meal_short_dinner
        },
    )

    private fun dayName(date: LocalDate): String =
        date.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault()).uppercase(Locale.getDefault())

    private fun monthName(date: LocalDate): String =
        date.month.getDisplayName(TextStyle.SHORT, Locale.getDefault())

    private fun weekRangeLabel(start: LocalDate): String {
        val end = MealPlan.dayDate(start, MealPlan.DAYS_PER_WEEK - 1)
        val first = "${start.dayOfMonth} ${monthName(start)}"
        val last = "${end.dayOfMonth} ${monthName(end)}"
        return getString(R.string.recipes_week_range, first, last)
    }

    private companion object {
        const val PAGE_SIZE = 20
        const val TAG_FILTER_CAP = 12
        const val EDITOR_RECIPE_CAP = 30
        const val PREVIEW_ITEMS = 20
        const val CARD_NOTE_CAP = 180
        const val DEFAULT_SERVINGS = 2

        const val KEY_WEEK = "recipes_week"
        const val KEY_SCROLL = "recipes_section"
        const val KEY_SHOWN = "recipes_shown"
        const val KEY_TAG = "recipes_tag"
        const val KEY_EDITOR_OPEN = "recipes_editor_open"
        const val KEY_EDITOR_ID = "recipes_editor_id"
        const val KEY_DRAFT_TITLE = "recipes_draft_title"
        const val KEY_DRAFT_PREP = "recipes_draft_prep"
        const val KEY_DRAFT_TAGS = "recipes_draft_tags"
        const val KEY_DRAFT_INGREDIENTS = "recipes_draft_ingredients"
        const val KEY_DRAFT_STEPS = "recipes_draft_steps"
        const val KEY_DRAFT_NOTE = "recipes_draft_note"
    }
}
