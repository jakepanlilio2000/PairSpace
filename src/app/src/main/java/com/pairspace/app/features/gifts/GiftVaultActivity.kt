// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.gifts

import android.app.AlertDialog
import android.app.DatePickerDialog
import android.os.Bundle
import android.text.InputType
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
import com.pairspace.app.domain.Gift
import com.pairspace.app.domain.GiftState
import com.pairspace.app.domain.GiftVault
import com.pairspace.app.domain.GiftVisibility
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

/**
 * The gift vault, with the two surfaces the privacy contract keeps apart.
 *
 *  * **Shared wishlist** — rendered only from `repos.partnerFacingGifts()`, so a private row can
 *    never appear here. Each row says plainly that it is visible to both of you
 *    ([GiftVault.visibilityNote]).
 *  * **Gift ideas for partner** — the user's own surprises, loaded through
 *    `repos.giftVault(includePrivate = true)` and filtered to [GiftVisibility.PRIVATE]. The tab
 *    banner and every row state that these stay on this device; `GiftVault.syncable` (the only
 *    feed the pairing layer may read) never picks them up because it keeps SHARED rows only.
 *
 * New rows inherit the visibility of the tab they were created on; editing never changes it, so an
 * accidental tap cannot move a surprise onto the partner surface. Create/edit/delete/advance go
 * through `repos.saveGift`, `repos.deleteGift` and `repos.setGiftState`. All reads and writes run
 * on the shared `App.instance.io` executor; the tab, the scroll position and an open editor
 * survive a rotation. The screen is private, so [ScreenCaptureGuard.install] runs in [onResume].
 */
class GiftVaultActivity : BaseActivity() {

    private enum class VaultTab { SHARED, PRIVATE }

    private lateinit var ui: Ui

    private lateinit var pageScroll: ScrollView
    private lateinit var heroCard: LinearLayout
    private lateinit var tabRow: LinearLayout
    private lateinit var contentContainer: LinearLayout

    private var tab: VaultTab = VaultTab.SHARED
    private var giftShown: Int = PAGE_SIZE
    private var renderGeneration = 0
    private var savedScroll = 0
    private var partnerName: String = ""

    private var sharedGifts: List<Gift> = emptyList()
    private var privateGifts: List<Gift> = emptyList()

    // Editor lifecycle: a rotation with the gift form open puts it back on screen.
    private var editorOpen = false
    private var editorExistingId: String? = null
    private var editorVisibility = GiftVisibility.SHARED
    private var editorDate: LocalDate? = null
    private var pendingEditorRestore = false
    private var openDialog: AlertDialog? = null
    private var editorTitleView: EditText? = null
    private var editorNoteView: EditText? = null
    private var editorUrlView: EditText? = null
    private var editorPriceView: EditText? = null
    private var editorOccasionView: EditText? = null
    private var editorDateButton: TextView? = null
    private var draftTitle: String? = null
    private var draftNote: String? = null
    private var draftUrl: String? = null
    private var draftPrice: String? = null
    private var draftOccasion: String? = null
    private var draftVisibility: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        restoreState(savedInstanceState)
        partnerName = getString(R.string.gifts_partner_fallback)

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
        }
        page.addView(ui.topBar(getString(R.string.gifts_title)) { finish() })
        page.addView(ui.text(getString(R.string.gifts_subtitle), 13f, palette.inkSoft))
        page.addView(ui.space(8))

        heroCard = ui.vertical(0)
        page.addView(heroCard)

        tabRow = ui.horizontal()
        page.addView(choiceScroller(tabRow))

        contentContainer = ui.vertical(0).apply { setPadding(0, ui.dp(8), 0, 0) }
        page.addView(contentContainer)

        page.addView(ui.text(getString(R.string.gifts_local_note), 12f, palette.inkFaint))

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
        outState.putString(KEY_TAB, tab.name)
        outState.putInt(KEY_SCROLL, if (::pageScroll.isInitialized) pageScroll.scrollY else savedScroll)
        outState.putInt(KEY_SHOWN, giftShown)
        if (editorOpen) {
            outState.putBoolean(KEY_EDITOR_OPEN, true)
            editorExistingId?.let { outState.putString(KEY_EDITOR_ID, it) }
            outState.putString(KEY_DRAFT_VISIBILITY, editorVisibility.name)
            outState.putString(KEY_DRAFT_DATE, editorDate?.toString().orEmpty())
            outState.putString(KEY_DRAFT_TITLE, editorTitleView?.text?.toString().orEmpty())
            outState.putString(KEY_DRAFT_NOTE, editorNoteView?.text?.toString().orEmpty())
            outState.putString(KEY_DRAFT_URL, editorUrlView?.text?.toString().orEmpty())
            outState.putString(KEY_DRAFT_PRICE, editorPriceView?.text?.toString().orEmpty())
            outState.putString(KEY_DRAFT_OCCASION, editorOccasionView?.text?.toString().orEmpty())
        }
    }

    override fun onDestroy() {
        runCatching { openDialog?.dismiss() }
        openDialog = null
        super.onDestroy()
    }

    private fun restoreState(state: Bundle?) {
        state?.getString(KEY_TAB)?.let { raw ->
            tab = runCatching { VaultTab.valueOf(raw) }.getOrDefault(VaultTab.SHARED)
        }
        state?.getInt(KEY_SHOWN, PAGE_SIZE)?.let { giftShown = it.coerceAtLeast(PAGE_SIZE) }
        savedScroll = state?.getInt(KEY_SCROLL, 0) ?: 0
        if (state?.getBoolean(KEY_EDITOR_OPEN) == true) {
            pendingEditorRestore = true
            editorExistingId = state.getString(KEY_EDITOR_ID)?.takeIf { it.isNotBlank() }
            state.getString(KEY_DRAFT_VISIBILITY)?.let { raw ->
                editorVisibility = runCatching { GiftVisibility.valueOf(raw) }
                    .getOrDefault(GiftVisibility.SHARED)
            }
            editorDate = TimeFmt.parseDateOrNull(state.getString(KEY_DRAFT_DATE))
            draftTitle = state.getString(KEY_DRAFT_TITLE)
            draftNote = state.getString(KEY_DRAFT_NOTE)
            draftUrl = state.getString(KEY_DRAFT_URL)
            draftPrice = state.getString(KEY_DRAFT_PRICE)
            draftOccasion = state.getString(KEY_DRAFT_OCCASION)
        }
    }

    // ------------------------------------------------------------------------ render

    private fun render() {
        val generation = ++renderGeneration
        val fallback = getString(R.string.gifts_partner_fallback)
        runIo {
            val all = runCatching { repos.giftVault(true) }.getOrDefault(emptyList())
            val shared = runCatching { repos.partnerFacingGifts() }.getOrDefault(emptyList())
            val privateIdeas = all.filter { it.visibility == GiftVisibility.PRIVATE }
            val name = runCatching { repos.currentCouple()?.partner?.nickname }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: fallback
            runOnUi {
                if (isGone() || generation != renderGeneration) return@runOnUi
                partnerName = name
                sharedGifts = shared
                privateGifts = privateIdeas
                renderHero()
                renderContent()
                if (pendingEditorRestore) {
                    pendingEditorRestore = false
                    val existing = editorExistingId?.let { id -> all.firstOrNull { it.id == id } }
                    showGiftEditor(existing, restored = true)
                }
                if (savedScroll > 0) {
                    val target = savedScroll
                    savedScroll = 0
                    pageScroll.post { pageScroll.scrollTo(0, target) }
                }
            }
        }
    }

    private fun renderHero() {
        heroCard.removeAllViews()
        val card = Colorful.run { ui.gradientCard(palette.heroStart, palette.heroEnd) }
        card.addView(ui.text(getString(R.string.gifts_hero_headline), 22f, palette.onHero, light = true))
        card.addView(ui.space(6))
        card.addView(
            ui.text(
                resources.getQuantityString(
                    R.plurals.gifts_hero_shared,
                    sharedGifts.size,
                    sharedGifts.size,
                ),
                13f,
                palette.onHero,
            ),
        )
        card.addView(
            ui.text(
                resources.getQuantityString(
                    R.plurals.gifts_hero_private,
                    privateGifts.size,
                    privateGifts.size,
                ),
                13f,
                palette.onHero,
            ),
        )
        heroCard.addView(card)
    }

    private fun renderContent() {
        tabRow.removeAllViews()
        tabRow.addView(
            ui.chip(getString(R.string.gifts_tab_shared), tab == VaultTab.SHARED) {
                switchTab(VaultTab.SHARED)
            },
        )
        tabRow.addView(
            ui.chip(getString(R.string.gifts_tab_private, partnerName), tab == VaultTab.PRIVATE) {
                switchTab(VaultTab.PRIVATE)
            },
        )

        contentContainer.removeAllViews()
        contentContainer.addView(banner())
        val gifts = visibleGifts()
        if (gifts.isEmpty()) {
            contentContainer.addView(
                ui.empty(
                    if (tab == VaultTab.SHARED) getString(R.string.gifts_empty_shared)
                    else getString(R.string.gifts_empty_private),
                ),
            )
            contentContainer.addView(
                ui.primaryButton(getString(R.string.gifts_empty_action)) { showGiftEditor(null) },
            )
            return
        }
        for (gift in gifts.take(giftShown)) {
            contentContainer.addView(giftCard(gift))
        }
        if (gifts.size > giftShown) {
            contentContainer.addView(
                ui.secondaryButton(getString(R.string.gifts_show_more)) {
                    giftShown += PAGE_SIZE
                    renderContent()
                },
            )
        }
        contentContainer.addView(
            ui.primaryButton(getString(R.string.gifts_action_add)) { showGiftEditor(null) },
        )
    }

    private fun banner(): LinearLayout {
        val accent = if (tab == VaultTab.PRIVATE) palette.accent3 else palette.accent2
        val color = if (tab == VaultTab.PRIVATE) GiftVisibility.PRIVATE else GiftVisibility.SHARED
        val card = Colorful.run { ui.tintedCard(accent) }
        val row = ui.horizontal(Gravity.CENTER_VERTICAL)
        row.addView(
            Colorful.run { ui.tintedIcon(if (tab == VaultTab.PRIVATE) "🔒" else "🎁", accent, 36) },
        )
        val column = ui.vertical(0).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        column.addView(ui.text(GiftVault.visibilityNote(color), 13f, palette.ink, medium = true))
        column.addView(
            ui.text(
                if (tab == VaultTab.PRIVATE) getString(R.string.gifts_private_banner)
                else getString(R.string.gifts_shared_banner),
                12f,
                palette.inkSoft,
            ),
        )
        row.addView(column)
        card.addView(row)
        return card
    }

    private fun switchTab(next: VaultTab) {
        if (tab == next) return
        tab = next
        giftShown = PAGE_SIZE
        renderContent()
    }

    private fun visibleGifts(): List<Gift> =
        if (tab == VaultTab.PRIVATE) privateGifts else sharedGifts

    private fun giftCard(gift: Gift): LinearLayout {
        val card = ui.card(14)
        val top = ui.horizontal(Gravity.CENTER_VERTICAL)
        val column = ui.vertical(0).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        column.addView(ui.text(gift.title, 16f, palette.ink, medium = true))
        column.addView(ui.text(GiftVault.visibilityNote(gift.visibility), 12f, palette.inkFaint))
        top.addView(column)
        top.addView(Colorful.run { ui.badge(GiftVault.stateLabel(gift.state), stateAccent(gift.state)) })
        card.addView(top)

        val meta = buildList {
            if (gift.occasion.isNotBlank()) {
                add(getString(R.string.gifts_occasion_meta, gift.occasion))
            }
            gift.forDate?.let { add(getString(R.string.gifts_date_meta, dateLabel(it))) }
        }.joinToString(" · ")
        if (meta.isNotEmpty()) {
            card.addView(ui.space(3))
            card.addView(ui.text(meta, 12f, palette.inkSoft))
        }
        if (gift.priceLabel.isNotBlank()) {
            card.addView(ui.text(gift.priceLabel, 13f, palette.ink, medium = true))
        }
        if (gift.note.isNotBlank()) {
            card.addView(ui.space(3))
            card.addView(ui.body(gift.note.take(CARD_NOTE_CAP)))
        }
        if (gift.url.isNotBlank()) {
            card.addView(ui.text(getString(R.string.gifts_link_meta, gift.url), 12f, palette.inkFaint))
        }

        val actions = ui.horizontal(Gravity.CENTER_VERTICAL)
        val next = nextState(gift.state)
        if (next != null) {
            actions.addView(
                textAction(getString(nextStateLabel(next)), palette.primary) { advanceState(gift, next) },
            )
        }
        actions.addView(textAction(getString(R.string.gifts_action_edit), palette.primary) {
            showGiftEditor(gift)
        })
        actions.addView(textAction(getString(R.string.gifts_action_delete), palette.inkFaint) {
            confirmDeleteGift(gift)
        })
        card.addView(actions)
        return card
    }

    private fun stateAccent(state: GiftState): Int = when (state) {
        GiftState.IDEA -> palette.accent3
        GiftState.BOUGHT -> palette.accent2
        GiftState.WRAPPED -> palette.primary
        GiftState.GIVEN -> palette.success
    }

    private fun nextState(state: GiftState): GiftState? = when (state) {
        GiftState.IDEA -> GiftState.BOUGHT
        GiftState.BOUGHT -> GiftState.WRAPPED
        GiftState.WRAPPED -> GiftState.GIVEN
        GiftState.GIVEN -> null
    }

    private fun nextStateLabel(next: GiftState): Int = when (next) {
        GiftState.BOUGHT -> R.string.gifts_action_bought
        GiftState.WRAPPED -> R.string.gifts_action_wrapped
        GiftState.GIVEN -> R.string.gifts_action_given
        GiftState.IDEA -> R.string.gifts_action_add
    }

    private fun advanceState(gift: Gift, next: GiftState) {
        val failure = getString(R.string.gifts_state_failed)
        runIo {
            val result = runCatching { repos.setGiftState(gift.id, next) }.getOrNull()
            runOnUi {
                if (isGone()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> render()
                    is Outcome.Err -> ui.toast(result.message)
                    null -> ui.toast(failure)
                }
            }
        }
    }

    private fun confirmDeleteGift(gift: Gift) {
        ui.confirm(
            getString(R.string.gifts_delete_title),
            getString(R.string.gifts_delete_message, gift.title),
            getString(R.string.gifts_delete_action),
        ) {
            val failure = getString(R.string.gifts_save_failed)
            runIo {
                val error = runCatching { repos.deleteGift(gift.id) }
                    .exceptionOrNull()
                    ?.let { failure }
                runOnUi {
                    if (isGone()) return@runOnUi
                    error?.let { ui.toast(it) }
                    render()
                }
            }
        }
    }

    // ------------------------------------------------------------------------ editor

    private fun showGiftEditor(existing: Gift?, restored: Boolean = false) {
        var titleText = existing?.title.orEmpty()
        var noteText = existing?.note.orEmpty()
        var urlText = existing?.url.orEmpty()
        var priceText = existing?.priceLabel.orEmpty()
        var occasionText = existing?.occasion.orEmpty()
        var visibility = existing?.visibility ?: if (tab == VaultTab.PRIVATE) {
            GiftVisibility.PRIVATE
        } else {
            GiftVisibility.SHARED
        }
        editorDate = if (restored) editorDate else existing?.forDate
        if (restored) {
            titleText = draftTitle ?: titleText
            noteText = draftNote ?: noteText
            urlText = draftUrl ?: urlText
            priceText = draftPrice ?: priceText
            occasionText = draftOccasion ?: occasionText
            draftVisibility?.let { raw ->
                visibility = runCatching { GiftVisibility.valueOf(raw) }.getOrDefault(visibility)
            }
        }
        editorVisibility = visibility

        val content = ui.vertical(4)
        content.addView(
            ui.text(
                getString(
                    if (visibility == GiftVisibility.PRIVATE) R.string.gifts_editor_target_private
                    else R.string.gifts_editor_target_shared,
                ),
                13f,
                if (visibility == GiftVisibility.PRIVATE) palette.accent3 else palette.accent2,
                medium = true,
            ),
        )
        content.addView(ui.space(4))

        content.addView(ui.label(getString(R.string.gifts_field_title)))
        editorTitleView = ui.input(getString(R.string.gifts_title_hint), maxLength = GiftVault.TITLE_MAX)
            .apply { setText(titleText) }
        content.addView(editorTitleView)

        content.addView(ui.label(getString(R.string.gifts_field_note)))
        editorNoteView = multilineInput(getString(R.string.gifts_note_hint), noteText, 2)
        content.addView(editorNoteView)

        content.addView(ui.label(getString(R.string.gifts_field_url)))
        editorUrlView = ui.input(getString(R.string.gifts_url_hint), InputType.TYPE_CLASS_TEXT, maxLength = URL_INPUT_MAX)
            .apply { setText(urlText) }
        content.addView(editorUrlView)

        content.addView(ui.label(getString(R.string.gifts_field_price)))
        editorPriceView = ui.input(getString(R.string.gifts_price_hint), maxLength = GiftVault.PRICE_MAX)
            .apply { setText(priceText) }
        content.addView(editorPriceView)

        content.addView(ui.label(getString(R.string.gifts_field_occasion)))
        editorOccasionView = ui.input(getString(R.string.gifts_occasion_hint), maxLength = GiftVault.TITLE_MAX)
            .apply { setText(occasionText) }
        content.addView(editorOccasionView)

        content.addView(ui.label(getString(R.string.gifts_field_date)))
        editorDateButton = ui.secondaryButton("") { pickGiftDate() }
        content.addView(editorDateButton)
        content.addView(ui.ghostButton(getString(R.string.gifts_action_clear_date)) {
            editorDate = null
            updateDateButton()
        })
        updateDateButton()
        content.addView(ui.text(getString(R.string.gifts_date_hint), 12f, palette.inkFaint))

        editorOpen = true
        editorExistingId = existing?.id
        showFormDialog(
            title = getString(
                when {
                    existing != null -> R.string.gifts_editor_edit
                    visibility == GiftVisibility.PRIVATE -> R.string.gifts_editor_new_private
                    else -> R.string.gifts_editor_new_shared
                },
            ),
            content = content,
            positive = getString(R.string.gifts_action_save),
            validate = { validateGiftForm() },
            onConfirm = { commitGift(existing?.id) },
            onDismiss = {
                editorOpen = false
                editorTitleView = null
                editorNoteView = null
                editorUrlView = null
                editorPriceView = null
                editorOccasionView = null
                editorDateButton = null
            },
        )
    }

    private fun updateDateButton() {
        val date = editorDate
        editorDateButton?.text = if (date == null) {
            getString(R.string.gifts_date_none)
        } else {
            getString(R.string.gifts_date_meta, dateLabel(date))
        }
    }

    private fun pickGiftDate() {
        val base = editorDate ?: TimeFmt.today()
        DatePickerDialog(
            this,
            { _, year, month, day ->
                editorDate = LocalDate.of(year, month + 1, day)
                updateDateButton()
            },
            base.year,
            base.monthValue - 1,
            base.dayOfMonth,
        ).show()
    }

    private fun validateGiftForm(): Boolean {
        if (editorTitleView?.text?.toString()?.isBlank() != false) {
            ui.toast(getString(R.string.gifts_title_required))
            return false
        }
        return true
    }

    private fun commitGift(existingId: String?) {
        val existing = existingId?.let { id ->
            (sharedGifts + privateGifts).firstOrNull { it.id == id }
        }
        val gift = Gift(
            id = existingId ?: Ids.newId(),
            title = editorTitleView?.text?.toString().orEmpty().trim(),
            note = editorNoteView?.text?.toString().orEmpty().trim(),
            url = editorUrlView?.text?.toString().orEmpty().trim(),
            priceLabel = editorPriceView?.text?.toString().orEmpty().trim(),
            occasion = editorOccasionView?.text?.toString().orEmpty().trim(),
            forDate = editorDate,
            visibility = existing?.visibility ?: editorVisibility,
            state = existing?.state ?: GiftState.IDEA,
            authorId = existing?.authorId.orEmpty(),
            imagePath = existing?.imagePath,
            createdAt = existing?.createdAt ?: 0L,
            updatedAt = 0L,
        )
        runIo {
            val result = runCatching { repos.saveGift(gift) }.getOrNull()
            runOnUi {
                if (isGone()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> {
                        ui.toast(getString(R.string.gifts_saved))
                        tab = if (result.value.visibility == GiftVisibility.PRIVATE) {
                            VaultTab.PRIVATE
                        } else {
                            VaultTab.SHARED
                        }
                        render()
                    }

                    is Outcome.Err -> ui.toast(result.message)
                    null -> ui.toast(getString(R.string.gifts_save_failed))
                }
            }
        }
    }

    // ----------------------------------------------------------------------- helpers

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

    private fun dateLabel(date: LocalDate): String {
        val month = date.month.getDisplayName(TextStyle.SHORT, Locale.getDefault())
        return "${date.dayOfMonth} $month ${date.year}"
    }

    private companion object {
        const val PAGE_SIZE = 20
        const val CARD_NOTE_CAP = 220
        const val URL_INPUT_MAX = 512

        const val KEY_TAB = "gifts_section"
        const val KEY_SCROLL = "gifts_scroll"
        const val KEY_SHOWN = "gifts_shown"
        const val KEY_EDITOR_OPEN = "gifts_editor_open"
        const val KEY_EDITOR_ID = "gifts_editor_id"
        const val KEY_DRAFT_VISIBILITY = "gifts_draft_visibility"
        const val KEY_DRAFT_DATE = "gifts_draft_date"
        const val KEY_DRAFT_TITLE = "gifts_draft_title"
        const val KEY_DRAFT_NOTE = "gifts_draft_note"
        const val KEY_DRAFT_URL = "gifts_draft_url"
        const val KEY_DRAFT_PRICE = "gifts_draft_price"
        const val KEY_DRAFT_OCCASION = "gifts_draft_occasion"
    }
}
