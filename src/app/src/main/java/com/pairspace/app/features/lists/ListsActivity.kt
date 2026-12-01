// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.lists

import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.pairspace.app.core.Ids
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui

/**
 * Shared lists screen (offline private beta module).
 *
 * Grocery, packing and watchlist lists with add / check / delete and a per-list progress
 * line ("3 of 7 done"). Checked rows move to the bottom, which keeps the open items together
 * without losing the order inside each half. Items live as a private JSON blob; the screen
 * only renders and never does database or file work on the main thread.
 */
class ListsActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var store: ListsStore

    private lateinit var headerCard: LinearLayout
    private lateinit var listChips: LinearLayout
    private lateinit var progressLabel: TextView
    private lateinit var itemsList: LinearLayout
    private lateinit var addButton: TextView
    private lateinit var itemInput: EditText

    private var selectedList = ListsStore.LIST_GROCERY
    private var renderGeneration = 0
    private var draftTitle: String? = null

    /** In-memory snapshot so a toggle can be saved and rendered without a reload race. */
    private var itemsByList: Map<String, List<SharedItem>> = emptyMap()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        store = ListsStore(this)
        draftTitle = savedInstanceState?.getString(KEY_DRAFT_TITLE)
        savedInstanceState?.getString(KEY_SELECTED_LIST)?.let { saved ->
            if (saved in ListsStore.LIST_IDS) selectedList = saved
        }

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
        }
        page.addView(ui.topBar("Shared lists") { finish() })
        page.addView(ui.text("Groceries, packing and things to watch together.", 13f, palette.inkSoft))
        page.addView(ui.space(12))

        headerCard = ui.vertical(0)
        page.addView(headerCard)

        listChips = ui.horizontal()
        page.addView(listChips)
        page.addView(ui.space(10))

        progressLabel = ui.text("", 13f, palette.inkSoft, medium = true)
        page.addView(progressLabel)

        itemsList = ui.vertical(0)
        page.addView(itemsList)

        page.addView(Colorful.run { ui.coloredSection("Add an item", palette.accent2) })
        page.addView(buildForm())

        setContentView(ui.scroll(page))
        render()
    }

    override fun onResume() {
        super.onResume()
        ScreenCaptureGuard.install(this)
        if (themeChangePending() || isGone()) return
        if (::itemsList.isInitialized) render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_DRAFT_TITLE, itemInput.text.toString())
        outState.putString(KEY_SELECTED_LIST, selectedList)
    }

    private fun buildForm(): LinearLayout {
        val card = ui.card(16)
        card.addView(ui.label("New item for ${ListsStore.displayName(selectedList)}"))
        itemInput = ui.input("Milk, socks, a film", maxLength = ListRules.MAX_TITLE).apply {
            if (!draftTitle.isNullOrBlank()) setText(draftTitle)
        }
        card.addView(itemInput)
        addButton = ui.primaryButton("Add item") { submitItem() }
        card.addView(addButton)
        return card
    }

    private fun submitItem() {
        val title = ListRules.normalizeTitle(itemInput.text.toString())
        if (title == null) {
            ui.toast("Type what to add first")
            return
        }
        val current = itemsByList[selectedList].orEmpty()
        val item = SharedItem(
            id = Ids.newId(),
            title = title,
            checked = false,
            createdAt = System.currentTimeMillis(),
        )
        save(selectedList, current + item)
        itemInput.setText("")
        ui.toast("Added to ${ListsStore.displayName(selectedList)}")
    }

    // --------------------------------------------------------------------- render

    private fun render() {
        val generation = ++renderGeneration
        runIo {
            val loaded = ListsStore.LIST_IDS.associateWith { listId ->
                runCatching { store.items(listId) }.getOrDefault(emptyList())
            }
            runOnUi {
                if (isGone() || generation != renderGeneration) return@runOnUi
                itemsByList = loaded
                renderHeader()
                renderListChips()
                renderProgress()
                renderItems()
            }
        }
    }

    private fun renderHeader() {
        headerCard.removeAllViews()
        val card = Colorful.run { ui.gradientCard(palette.heroStart, palette.heroEnd) }
        card.addView(ui.text("SHARED LISTS", 11f, palette.onHero, medium = true))
        card.addView(ui.space(4))
        val total = itemsByList.values.sumOf { it.size }
        val done = itemsByList.values.sumOf { items -> items.count { it.checked } }
        card.addView(ui.text(
            when {
                total == 0 -> "Nothing on the lists yet"
                total == 1 -> "1 item across 3 lists"
                else -> "$total items across 3 lists"
            },
            22f,
            palette.onHero,
            light = true,
        ))
        card.addView(ui.space(5))
        card.addView(ui.text("$done done · ${total - done} open", 12f, palette.onHero))
        headerCard.addView(card)
    }

    private fun renderListChips() {
        listChips.removeAllViews()
        for (listId in ListsStore.LIST_IDS) {
            val items = itemsByList[listId].orEmpty()
            val done = items.count { it.checked }
            val label = "${ListsStore.displayName(listId)} ($done/${items.size})"
            listChips.addView(ui.chip(label, listId == selectedList) {
                selectedList = listId
                renderListChips()
                renderProgress()
                renderItems()
            })
        }
    }

    private fun renderProgress() {
        val items = itemsByList[selectedList].orEmpty()
        val done = items.count { it.checked }
        progressLabel.text = "${ListsStore.displayName(selectedList)} · ${ListRules.progressLabel(done, items.size)}"
    }

    private fun renderItems() {
        itemsList.removeAllViews()
        val items = ListRules.ordered(itemsByList[selectedList].orEmpty())
        if (items.isEmpty()) {
            itemsList.addView(ui.empty("No items in this list yet."))
            return
        }
        for (item in items) {
            itemsList.addView(itemCard(item))
        }
    }

    private fun itemCard(item: SharedItem): LinearLayout {
        val card = if (item.checked) {
            Colorful.run { ui.tintedCard(palette.inkFaint, 12) }
        } else {
            ui.card(12)
        }
        val row = ui.horizontal(Gravity.CENTER_VERTICAL)
        val toggle = ui.text(
            if (item.checked) "✓" else "○",
            19f,
            if (item.checked) palette.success else palette.inkFaint,
            medium = true,
        ).apply {
            gravity = Gravity.CENTER
            ui.minTarget(this)
            isClickable = true
            contentDescription = if (item.checked) "Mark not done" else "Mark done"
            setOnClickListener { toggle(item) }
        }
        row.addView(toggle)

        val title = ui.text(
            item.title,
            15f,
            if (item.checked) palette.inkFaint else palette.ink,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (item.checked) paintFlags = paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
        }
        row.addView(title)

        val remove = ui.text("✕", 16f, palette.inkFaint).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(8), 0, 0, 0)
            ui.minTarget(this)
            isClickable = true
            contentDescription = "Remove item"
            setOnClickListener { removeItem(item) }
        }
        row.addView(remove)
        card.addView(row)
        return card
    }

    private fun toggle(item: SharedItem) {
        val current = itemsByList[selectedList].orEmpty()
        val updated = current.map { if (it.id == item.id) it.copy(checked = !it.checked) else it }
        save(selectedList, updated)
    }

    private fun removeItem(item: SharedItem) {
        val current = itemsByList[selectedList].orEmpty()
        save(selectedList, current.filterNot { it.id == item.id })
        ui.toast("Item removed")
    }

    /**
     * Applies [updated] to the in-memory snapshot immediately so the progress line and the
     * checked ordering feel instant, then persists on the background executor.
     */
    private fun save(listId: String, updated: List<SharedItem>) {
        itemsByList = itemsByList + (listId to updated)
        renderHeader()
        renderListChips()
        renderProgress()
        renderItems()
        runIo {
            runCatching { store.saveItems(listId, updated) }
        }
    }

    private companion object {
        const val KEY_DRAFT_TITLE = "lists_draft_title"
        const val KEY_SELECTED_LIST = "lists_selected_list"
    }
}
