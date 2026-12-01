// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.chores

import android.app.DatePickerDialog
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.pairspace.app.core.Ids
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.domain.ChoreRotation
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui
import java.time.LocalDate

/**
 * Shared chores screen (offline private beta module).
 *
 * Chores are grouped as mine, yours and ours. Every chore keeps a Monday-based weekly owner
 * (see `ChoreRotation`), so the two of you alternate automatically without storing an owner,
 * and a chore that was not completed last week is shown as due. Completion is stored as the
 * week index of the last tick, which also survives rotation and process death.
 */
class ChoresActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var store: ChoreStore

    private lateinit var headerCard: LinearLayout
    private lateinit var filterRow: LinearLayout
    private lateinit var choresList: LinearLayout
    private lateinit var scopeChoices: LinearLayout
    private lateinit var titleInput: EditText
    private lateinit var dueButton: TextView
    private lateinit var clearDueButton: TextView
    private lateinit var addButton: TextView

    private var filterScope: ChoreScope = ChoreScope.OURS
    private var formScope: ChoreScope = ChoreScope.OURS
    private var formDueDate: LocalDate? = null
    private var selfId = "self"
    private var partnerId: String? = null
    private var partnerName = "Partner"
    private var renderGeneration = 0
    private var draftTitle: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        store = ChoreStore(this)
        restoreDraft(savedInstanceState)

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
        }
        page.addView(ui.topBar("Chores") { finish() })
        page.addView(ui.text("One shared list, alternating owners each week.", 13f, palette.inkSoft))
        page.addView(ui.space(12))

        headerCard = ui.vertical(0)
        page.addView(headerCard)

        filterRow = ui.horizontal()
        val filterScroller = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            addView(filterRow)
        }
        page.addView(filterScroller)

        choresList = ui.vertical(0)
        page.addView(choresList)

        page.addView(Colorful.run { ui.coloredSection("Add a chore", palette.accent2) })
        page.addView(buildForm())

        setContentView(ui.scroll(page))
        render()
    }

    override fun onResume() {
        super.onResume()
        ScreenCaptureGuard.install(this)
        if (themeChangePending() || isGone()) return
        if (::choresList.isInitialized) render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_TITLE, titleInput.text.toString())
        outState.putString(KEY_SCOPE, formScope.name)
        outState.putString(KEY_FILTER, filterScope.name)
        outState.putString(KEY_DUE, formDueDate?.toString())
    }

    private fun restoreDraft(state: Bundle?) {
        if (state == null) return
        draftTitle = state.getString(KEY_TITLE)
        state.getString(KEY_SCOPE)?.let { raw ->
            formScope = runCatching { ChoreScope.valueOf(raw) }.getOrDefault(ChoreScope.OURS)
        }
        state.getString(KEY_FILTER)?.let { raw ->
            filterScope = runCatching { ChoreScope.valueOf(raw) }.getOrDefault(ChoreScope.OURS)
        }
        TimeFmt.parseDateOrNull(state.getString(KEY_DUE))?.let { formDueDate = it }
    }

    // ------------------------------------------------------------------ add form

    private fun buildForm(): LinearLayout {
        val card = ui.card(16)
        card.addView(ui.label("Task"))
        titleInput = ui.input("Vacuum the flat", maxLength = 60).apply {
            if (!draftTitle.isNullOrBlank()) setText(draftTitle)
        }
        card.addView(titleInput)

        card.addView(ui.label("Whose task"))
        scopeChoices = ui.horizontal()
        card.addView(scopeScroller(scopeChoices))
        fillScopeChoices()

        card.addView(ui.space(6))
        card.addView(ui.label("Due date"))
        dueButton = ui.secondaryButton(dueLabel()) { showDatePicker() }
        card.addView(dueButton)
        clearDueButton = ui.ghostButton("Clear due date") {
            formDueDate = null
            updateDueButton()
        }
        card.addView(clearDueButton)
        clearDueButton.visibility = if (formDueDate == null) View.GONE else View.VISIBLE

        card.addView(ui.space(8))
        addButton = ui.primaryButton("Add chore") { submitChore() }
        card.addView(addButton)
        return card
    }

    private fun scopeScroller(row: LinearLayout): HorizontalScrollView =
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

    private fun fillScopeChoices() {
        scopeChoices.removeAllViews()
        for (scope in ChoreScope.values()) {
            scopeChoices.addView(ui.chip(scopeLabel(scope), scope == formScope) {
                formScope = scope
                fillScopeChoices()
            })
        }
    }

    private fun showDatePicker() {
        val initial = formDueDate ?: TimeFmt.today()
        DatePickerDialog(
            this,
            { _, year, month, day -> formDueDate = LocalDate.of(year, month + 1, day); updateDueButton() },
            initial.year,
            initial.monthValue - 1,
            initial.dayOfMonth,
        ).show()
    }

    private fun updateDueButton() {
        dueButton.text = dueLabel()
        if (::clearDueButton.isInitialized) {
            clearDueButton.visibility = if (formDueDate == null) View.GONE else View.VISIBLE
        }
    }

    private fun dueLabel(): String =
        formDueDate?.let { "Due · ${dateLabel(it)}" } ?: "No due date"

    private fun submitChore() {
        val title = titleInput.text.toString().trim()
        if (title.isEmpty()) {
            ui.toast("Give the chore a name")
            return
        }
        val chore = Chore(
            id = Ids.newId(),
            title = title,
            scope = formScope,
            dueDate = formDueDate,
            lastDoneWeek = null,
            createdAt = System.currentTimeMillis(),
        )
        filterScope = formScope
        addButton.isEnabled = false
        runIo {
            val result = runCatching { store.add(chore) }
            runOnUi {
                if (isGone()) return@runOnUi
                addButton.isEnabled = true
                result.onSuccess {
                    titleInput.setText("")
                    formDueDate = null
                    updateDueButton()
                    ui.toast("Chore added")
                    render()
                }.onFailure { ui.toast("Could not save the chore") }
            }
        }
    }

    // --------------------------------------------------------------------- render

    private data class Snapshot(
        val chores: List<Chore>,
        val selfId: String,
        val partnerId: String?,
        val partnerName: String,
    )

    private fun render() {
        val generation = ++renderGeneration
        runIo {
            val couple = runCatching { repos.currentCouple() }.getOrNull()
            val self = couple?.selfId?.takeIf { it.isNotBlank() }
                ?: runCatching { repos.currentUser()?.id }.getOrNull()
                ?: "self"
            val snapshot = Snapshot(
                chores = runCatching { store.chores() }.getOrDefault(emptyList()),
                selfId = self,
                partnerId = couple?.partner?.id,
                partnerName = couple?.partner?.nickname?.takeIf { it.isNotBlank() } ?: "Partner",
            )
            runOnUi {
                if (isGone() || generation != renderGeneration) return@runOnUi
                selfId = snapshot.selfId
                partnerId = snapshot.partnerId
                partnerName = snapshot.partnerName
                val currentWeek = ChoreRotation.weekIndex(TimeFmt.today())
                renderHeader(snapshot.chores, currentWeek)
                renderFilters(snapshot.chores)
                renderList(snapshot.chores, currentWeek)
            }
        }
    }

    private fun renderHeader(chores: List<Chore>, currentWeek: Long) {
        headerCard.removeAllViews()
        val card = Colorful.run { ui.gradientCard(palette.heroStart, palette.heroEnd) }
        card.addView(ui.text("THIS WEEK", 11f, palette.onHero, medium = true))
        card.addView(ui.space(4))
        card.addView(ui.text(
            "Week of ${dateLabel(ChoreRotation.weekStart(currentWeek))}",
            24f,
            palette.onHero,
            light = true,
        ))
        card.addView(ui.space(6))
        val done = chores.count { ChoreRotation.isDoneThisWeek(currentWeek, it.lastDoneWeek) }
        card.addView(ui.text(
            when {
                chores.isEmpty() -> "Nothing scheduled yet"
                chores.size == 1 -> "1 chore tracked · $done done this week"
                else -> "${chores.size} chores tracked · $done done this week"
            },
            12f,
            palette.onHero,
        ))
        card.addView(ui.text("Owners alternate every Monday.", 12f, palette.onHero))
        headerCard.addView(card)
    }

    private fun renderFilters(chores: List<Chore>) {
        filterRow.removeAllViews()
        filterRow.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        for (scope in ChoreScope.values()) {
            val count = chores.count { it.scope == scope }
            filterRow.addView(ui.chip("${scopeLabel(scope)} ($count)", scope == filterScope) {
                filterScope = scope
                renderFilters(chores)
                renderList(chores, ChoreRotation.weekIndex(TimeFmt.today()))
            })
        }
    }

    private fun renderList(chores: List<Chore>, currentWeek: Long) {
        choresList.removeAllViews()
        val visible = chores.filter { it.scope == filterScope }
        if (visible.isEmpty()) {
            val message = when (filterScope) {
                ChoreScope.MINE -> "No tasks of your own yet."
                ChoreScope.YOURS -> "No tasks for $partnerName yet."
                ChoreScope.OURS -> "No shared chores yet. Add the first one below."
            }
            choresList.addView(ui.empty(message))
            return
        }
        val today = TimeFmt.today()
        for (chore in visible) {
            choresList.addView(choreCard(chore, currentWeek, today))
        }
    }

    private fun choreCard(chore: Chore, currentWeek: Long, today: LocalDate): LinearLayout {
        val doneThisWeek = ChoreRotation.isDoneThisWeek(currentWeek, chore.lastDoneWeek)
        val card = ui.card(14)
        val row = ui.horizontal(Gravity.CENTER_VERTICAL)
        val toggle = ui.text(
            if (doneThisWeek) "✓" else "○",
            20f,
            if (doneThisWeek) palette.success else palette.inkFaint,
            medium = true,
        ).apply {
            gravity = Gravity.CENTER
            ui.minTarget(this)
            isClickable = true
            contentDescription = if (doneThisWeek) "Mark not done" else "Mark done"
            setOnClickListener { toggleChore(chore, currentWeek) }
        }
        row.addView(toggle)

        val column = ui.vertical(0).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        column.addView(ui.text(
            chore.title,
            15f,
            if (doneThisWeek) palette.inkFaint else palette.ink,
            medium = true,
        ))
        val assignee = ChoreRotation.assigneeFor(chore.id, currentWeek, selfId, partnerId)
        val ownerName = when {
            assignee == selfId -> "you"
            partnerId != null && assignee == partnerId -> partnerName
            else -> partnerName
        }
        column.addView(ui.text("Up this week: $ownerName", 12f, palette.inkSoft))
        if (chore.dueDate != null || !doneThisWeek) {
            val status = statusLabel(doneThisWeek, chore.dueDate, today)
            column.addView(ui.text(status.first, 12f, status.second))
        }
        row.addView(column)

        val remove = ui.text("✕", 16f, palette.inkFaint).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(8), 0, 0, 0)
            ui.minTarget(this)
            isClickable = true
            contentDescription = "Remove chore"
            setOnClickListener {
                ui.confirm("Remove chore", "This task is deleted on this device.", "Remove") {
                    runIo {
                        runCatching { store.delete(chore.id) }
                        runOnUi { if (!isGone()) render() }
                    }
                }
            }
        }
        row.addView(remove)
        card.addView(row)
        return card
    }

    private fun statusLabel(doneThisWeek: Boolean, dueDate: LocalDate?, today: LocalDate): Pair<String, Int> {
        if (doneThisWeek) return "Done this week" to palette.success
        if (dueDate != null && dueDate.isBefore(today)) return "Overdue · was due ${dateLabel(dueDate)}" to palette.primary
        if (dueDate != null) return "Due ${dateLabel(dueDate)}" to palette.inkSoft
        return "Not done yet" to palette.inkFaint
    }

    private fun toggleChore(chore: Chore, currentWeek: Long) {
        val newValue = if (ChoreRotation.isDoneThisWeek(currentWeek, chore.lastDoneWeek)) null else currentWeek
        runIo {
            runCatching { store.setCompletion(chore.id, newValue) }
            runOnUi { if (!isGone()) render() }
        }
    }

    private fun scopeLabel(scope: ChoreScope): String = when (scope) {
        ChoreScope.MINE -> "Mine"
        ChoreScope.YOURS -> "Yours"
        ChoreScope.OURS -> "Ours"
    }

    private fun dateLabel(date: LocalDate): String =
        "${date.dayOfMonth} ${date.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }} ${date.year}"

    private companion object {
        const val KEY_TITLE = "chores_draft_title"
        const val KEY_SCOPE = "chores_draft_scope"
        const val KEY_FILTER = "chores_draft_filter"
        const val KEY_DUE = "chores_draft_due"
    }
}
