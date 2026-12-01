// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.pet

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.domain.Pet
import com.pairspace.app.domain.PetEvent
import com.pairspace.app.domain.PetEventKind
import com.pairspace.app.domain.PetStage
import com.pairspace.app.domain.PetState
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Palette
import com.pairspace.app.ui.Palettes
import com.pairspace.app.ui.Ui
import com.pairspace.app.ui.dp
import com.pairspace.app.ui.dpf
import java.util.Locale

/**
 * Virtual pet & shared room (roadmap F5, docs/design/C_UI_NAV.md §2.3).
 *
 * The pet row is read through `Repositories.pet()`, which is the only place that advances the pet
 * to now ([PetState.tick] over `lastTickAtMs` plus the check-in date set). This screen therefore
 * never does decay maths of its own: decay stays deterministic, idempotent for a clock that moved
 * backwards (the engine returns the row unchanged when `now <= lastTickAtMs`) and capped for a long
 * absence. Care actions go through `Repositories.petCare`, the single ritual write path, and every
 * row in the log comes from that same event table.
 *
 * The room and the pet are drawn programmatically by [PetRoomView] (circles, ovals, paths, arcs and
 * the palette tokens only) and the three stat meters by [PetStatBar]. No bitmap asset is bundled.
 */
class VirtualPetActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var content: LinearLayout

    private var renderGeneration = 0

    /** Number of care-log rows shown; "Show more" grows it (restored after process death). */
    private var visibleEvents = DEFAULT_VISIBLE_EVENTS

    /** Draft of the adopt / rename field, kept across a palette refresh. */
    private var nameDraft: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        if (savedInstanceState != null) {
            visibleEvents = savedInstanceState.getInt(KEY_VISIBLE_EVENTS, DEFAULT_VISIBLE_EVENTS)
            nameDraft = savedInstanceState.getString(KEY_NAME_DRAFT)
        }

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
            addView(ui.topBar(getString(R.string.pet_title)) { finish() })
            addView(ui.body(getString(R.string.pet_intro)))
            addView(ui.space(12))
        }
        content = ui.vertical(0)
        page.addView(content)
        setContentView(ui.scroll(page))
        render()
    }

    override fun onResume() {
        super.onResume()
        ScreenCaptureGuard.install(this)
        if (themeChangePending() || isGone()) return
        if (::content.isInitialized) render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_VISIBLE_EVENTS, visibleEvents)
        outState.putString(KEY_NAME_DRAFT, nameDraft)
    }

    // ------------------------------------------------------------------------ render

    private fun render() {
        val generation = ++renderGeneration
        runIo {
            val pet = runCatching { repos.pet() }.getOrNull()
            val log = runCatching { repos.petEvents(EVENT_LIMIT) }.getOrDefault(emptyList())
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                build(pet, log)
            }
        }
    }

    private fun build(pet: Pet?, log: List<PetEvent>) {
        content.removeAllViews()
        if (pet == null) {
            content.addView(Colorful.run { ui.coloredSection(getString(R.string.pet_section_pet), palette.accent4) })
            content.addView(ui.empty(getString(R.string.pet_empty)))
            content.addView(
                ui.card(16).apply {
                    addView(ui.primaryButton(getString(R.string.pet_empty_action)) { showAdoptDialog() })
                }
            )
            return
        }

        content.addView(Colorful.run { ui.coloredSection(getString(R.string.pet_section_pet), palette.accent4) })
        content.addView(petCard(pet))

        content.addView(Colorful.run { ui.coloredSection(getString(R.string.pet_section_room), palette.accent3) })
        content.addView(roomCard(pet))

        content.addView(Colorful.run { ui.coloredSection(getString(R.string.pet_section_care), palette.success) })
        content.addView(careCard(pet))

        content.addView(Colorful.run { ui.coloredSection(getString(R.string.pet_section_log), palette.sky) })
        content.addView(logCard(log))
    }

    private fun petCard(pet: Pet): LinearLayout {
        val card = ui.card(14)
        val roomView = PetRoomView(this).apply {
            palette = this@VirtualPetActivity.palette
            bind(pet)
        }
        card.addView(
            roomView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(232)),
        )
        card.addView(ui.space(10))
        val nameRow = ui.horizontal()
        nameRow.addView(ui.text(PetState.glyph(pet), 22f, palette.ink))
        nameRow.addView(ui.hgap(10))
        nameRow.addView(
            ui.vertical(0).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(ui.text(pet.name, 20f, palette.ink, medium = true))
                addView(ui.space(2))
                addView(ui.text(getString(R.string.pet_stage, stageLabel(pet.stage)), 12f, palette.inkSoft))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        card.addView(nameRow)
        card.addView(ui.space(10))
        card.addView(
            xpBar(pet),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(10)),
        )
        card.addView(ui.space(4))
        card.addView(ui.text(xpLabel(pet), 12f, palette.inkFaint))
        card.addView(ui.space(8))
        val caredFor = !PetState.needsCare(pet)
        card.addView(
            ui.text(
                getString(if (caredFor) R.string.pet_all_good else R.string.pet_needs_care),
                13f,
                if (caredFor) palette.success else palette.primary,
                medium = true,
            )
        )
        card.addView(ui.secondaryButton(getString(R.string.pet_action_rename)) { showRenameDialog(pet) })
        card.addView(ui.text(getString(R.string.pet_decay_note), 11f, palette.inkFaint))
        return card
    }

    private fun roomCard(pet: Pet): LinearLayout {
        val card = ui.card(16)
        val current = PetRooms.normalize(pet.roomTheme)
        card.addView(ui.label(getString(R.string.pet_section_room)))
        val row = ui.horizontal()
        PetRooms.THEMES.forEach { theme ->
            row.addView(ui.chip(themeLabel(theme), theme == current) { switchTheme(theme) })
        }
        card.addView(chooser(row))
        card.addView(ui.space(4))
        card.addView(ui.text(getString(R.string.pet_room_label, themeLabel(current)), 12f, palette.inkFaint))
        return card
    }

    private fun careCard(pet: Pet): LinearLayout {
        val card = ui.card(16)
        card.addView(ui.label(getString(R.string.pet_section_care)))
        val row = ui.horizontal()
        CARE_ACTIONS.forEach { (kind, labelRes) ->
            row.addView(ui.chip(getString(labelRes), false) { care(kind) })
        }
        card.addView(chooser(row))
        card.addView(ui.space(10))
        card.addView(
            statBlock(
                getString(R.string.pet_stat_hunger),
                PetState.hungerLabel(pet.hunger),
                pet.hunger,
                palette.accent4,
            )
        )
        card.addView(ui.space(10))
        card.addView(
            statBlock(
                getString(R.string.pet_stat_mood),
                PetState.moodLabel(pet.mood),
                pet.mood,
                palette.success,
            )
        )
        card.addView(ui.space(10))
        card.addView(
            statBlock(
                getString(R.string.pet_stat_energy),
                getString(R.string.pet_stat_level),
                pet.energy,
                palette.sky,
            )
        )
        return card
    }

    private fun statBlock(label: String, engineLabel: String, value: Int, accent: Int): LinearLayout {        val block = ui.vertical(0)
        val row = ui.horizontal()
        row.addView(
            ui.text(label, 13f, palette.inkSoft),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        row.addView(
            ui.text(getString(R.string.pet_stat_value, engineLabel, value), 12f, palette.inkFaint),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        block.addView(row)
        block.addView(ui.space(5))
        block.addView(
            PetStatBar(this, accent, palette.surfaceAlt).apply {
                progress = value.coerceIn(0, 100) / 100f
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(9)),
        )
        return block
    }

    private fun xpBar(pet: Pet): PetStatBar {
        val next = PetState.nextStageXp(pet.stage)
        val progress = if (next == null || next <= 0) 1f else (pet.xp.toFloat() / next.toFloat()).coerceIn(0f, 1f)
        return PetStatBar(this, palette.accent3, palette.surfaceAlt).apply { this.progress = progress }
    }

    private fun logCard(log: List<PetEvent>): LinearLayout {
        val card = ui.card(16)
        if (log.isEmpty()) {
            card.addView(ui.body(getString(R.string.pet_log_empty)))
            return card
        }
        val now = System.currentTimeMillis()
        log.take(visibleEvents).forEach { event ->
            val row = ui.horizontal()
            row.addView(Colorful.run { ui.tintedIcon(kindGlyph(event.kind), kindAccent(event.kind), 34) })
            row.addView(
                ui.vertical(0).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    addView(
                        ui.text(
                            getString(
                                R.string.pet_log_row,
                                kindLabel(event.kind),
                                TimeFmt.relative(event.atMs, now),
                            ),
                            13f,
                            palette.ink,
                        )
                    )
                    if (event.note.isNotBlank()) {
                        addView(ui.space(2))
                        addView(ui.text(event.note, 12f, palette.inkFaint))
                    }
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            card.addView(row)
            card.addView(ui.space(8))
        }
        if (log.size > visibleEvents) {
            card.addView(
                ui.secondaryButton(getString(R.string.pet_show_more)) {
                    visibleEvents = EVENT_LIMIT
                    render()
                }
            )
        }
        return card
    }

    // ------------------------------------------------------------------------ writes

    private fun care(kind: PetEventKind) {
        runIo {
            val result = runCatching { repos.petCare(kind) }
                .getOrElse { Outcome.Err("io", getString(R.string.play_error_save)) }
            runOnUi {
                if (isGone() || themeChangePending()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> {
                        ui.toast(getString(R.string.pet_care_saved))
                        render()
                    }
                    is Outcome.Err -> ui.toast(result.message)
                }
            }
        }
    }

    private fun adopt(name: String) {
        runIo {
            val result = runCatching { repos.createPet(name, SPECIES) }
                .getOrElse { Outcome.Err("io", getString(R.string.play_error_save)) }
            runOnUi {
                if (isGone() || themeChangePending()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> {
                        ui.toast(getString(R.string.pet_adopted))
                        render()
                    }
                    is Outcome.Err -> ui.toast(result.message)
                }
            }
        }
    }

    private fun rename(name: String) {
        runIo {
            val result = runCatching { repos.renamePet(name) }
                .getOrElse { Outcome.Err("io", getString(R.string.play_error_save)) }
            runOnUi {
                if (isGone() || themeChangePending()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> {
                        ui.toast(getString(R.string.pet_renamed))
                        render()
                    }
                    is Outcome.Err -> ui.toast(result.message)
                }
            }
        }
    }

    private fun switchTheme(theme: String) {
        runIo {
            val result = runCatching { repos.setRoomTheme(theme) }
                .getOrElse { Outcome.Err("io", getString(R.string.play_error_save)) }
            runOnUi {
                if (isGone() || themeChangePending()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> {
                        ui.toast(getString(R.string.pet_theme_saved))
                        render()
                    }
                    is Outcome.Err -> ui.toast(result.message)
                }
            }
        }
    }

    // ------------------------------------------------------------------------ dialogs

    private fun showAdoptDialog() {
        val input = ui.input(getString(R.string.pet_name_hint), maxLength = NAME_MAX).apply {
            if (!nameDraft.isNullOrBlank()) setText(nameDraft)
        }
        val column = ui.vertical(0).apply {
            setPadding(ui.dp(4), ui.dp(8), ui.dp(4), 0)
            addView(ui.label(getString(R.string.pet_name_hint)))
            addView(ui.space(6))
            addView(input)
        }
        ui.confirmWithView(
            title = getString(R.string.pet_empty_action),
            content = column,
            positive = getString(R.string.pet_adopt),
            onConfirm = {
                val name = input.text.toString().trim()
                nameDraft = null
                adopt(name)
            },
            validate = {
                nameDraft = input.text.toString()
                if (input.text.toString().isBlank()) {
                    ui.toast(getString(R.string.pet_name_hint))
                    false
                } else {
                    true
                }
            },
        )
    }

    private fun showRenameDialog(pet: Pet) {
        val input = ui.prefilledInput(getString(R.string.pet_name_hint), pet.name, maxLength = NAME_MAX)
        val column = ui.vertical(0).apply {
            setPadding(ui.dp(4), ui.dp(8), ui.dp(4), 0)
            addView(ui.label(getString(R.string.pet_name_hint)))
            addView(ui.space(6))
            addView(input)
        }
        ui.confirmWithView(
            title = getString(R.string.pet_rename_title),
            content = column,
            positive = getString(R.string.save),
            onConfirm = { rename(input.text.toString().trim()) },
            validate = {
                if (input.text.toString().isBlank()) {
                    ui.toast(getString(R.string.pet_name_hint))
                    false
                } else {
                    true
                }
            },
        )
    }

    // ------------------------------------------------------------------------ helpers

    private fun chooser(row: LinearLayout): HorizontalScrollView = HorizontalScrollView(this).apply {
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

    private fun stageLabel(stage: PetStage): String = getString(
        when (stage) {
            PetStage.EGG -> R.string.pet_stage_egg
            PetStage.BABY -> R.string.pet_stage_baby
            PetStage.CHILD -> R.string.pet_stage_child
            PetStage.TEEN -> R.string.pet_stage_teen
            PetStage.ADULT -> R.string.pet_stage_adult
        }
    )

    private fun xpLabel(pet: Pet): String {
        val next = PetState.nextStageXp(pet.stage)
        return if (next == null) {
            getString(R.string.pet_xp_max, pet.xp)
        } else {
            getString(R.string.pet_xp_next, pet.xp, next)
        }
    }

    private fun themeLabel(theme: String): String = getString(
        when (theme) {
            "night" -> R.string.pet_theme_night
            "garden" -> R.string.pet_theme_garden
            "starlight" -> R.string.pet_theme_starlight
            else -> R.string.pet_theme_cozy
        }
    )

    private fun kindLabel(kind: PetEventKind): String = getString(
        when (kind) {
            PetEventKind.FEED -> R.string.pet_log_feed
            PetEventKind.PLAY -> R.string.pet_log_play
            PetEventKind.RITUAL -> R.string.pet_log_ritual
            PetEventKind.CLEAN -> R.string.pet_log_clean
            PetEventKind.NAP -> R.string.pet_log_rest
            PetEventKind.CHECK_IN -> R.string.pet_log_checkin
        }
    )

    private fun kindGlyph(kind: PetEventKind): String = when (kind) {
        PetEventKind.FEED -> "\uD83C\uDF4E"
        PetEventKind.PLAY -> "\uD83C\uDFBE"
        PetEventKind.RITUAL -> "\uD83D\uDD6F"
        PetEventKind.CLEAN -> "\uD83E\uDDFC"
        PetEventKind.NAP -> "\uD83D\uDE34"
        PetEventKind.CHECK_IN -> "\u2705"
    }

    private fun kindAccent(kind: PetEventKind): Int = when (kind) {
        PetEventKind.FEED -> palette.accent4
        PetEventKind.PLAY -> palette.accent2
        PetEventKind.RITUAL -> palette.accent3
        PetEventKind.CLEAN -> palette.sky
        PetEventKind.NAP -> palette.sky
        PetEventKind.CHECK_IN -> palette.success
    }

    private companion object {
        const val KEY_VISIBLE_EVENTS = "pet_visible_events"
        const val KEY_NAME_DRAFT = "pet_name_draft"

        /** Rows read from `pet_events`; the log shows [DEFAULT_VISIBLE_EVENTS] until "Show more". */
        const val EVENT_LIMIT = 60
        const val DEFAULT_VISIBLE_EVENTS = 20
        const val NAME_MAX = 40

        /** `PetState.initial` seeds the egg row; the species is not a user-facing choice yet. */
        const val SPECIES = "egg"

        val CARE_ACTIONS: List<Pair<PetEventKind, Int>> = listOf(
            PetEventKind.FEED to R.string.pet_action_feed,
            PetEventKind.PLAY to R.string.pet_action_play,
            PetEventKind.NAP to R.string.pet_action_rest,
            PetEventKind.CLEAN to R.string.pet_action_clean,
            PetEventKind.CHECK_IN to R.string.pet_action_checkin,
        )
    }
}

/**
 * The four room themes. Storage values are the strings written into `pet_state.room_theme`, so the
 * list is append-only: a stored theme must keep rendering after an update. Unknown or blank rows
 * fall back to the engine's own default (`PetState.initial` seeds `cozy`).
 */
object PetRooms {

    const val DEFAULT = "cozy"

    val THEMES: List<String> = listOf("cozy", "night", "garden", "starlight")

    fun normalize(raw: String?): String {
        val value = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return if (value in THEMES) value else DEFAULT
    }
}

/** A 9 dp progress meter; the accent and track are palette tokens supplied by the screen. */
private class PetStatBar(context: Context, private val accent: Int, private val track: Int) : View(context) {

    var progress: Float = 0f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = View.MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(width.takeIf { it > 0 } ?: context.dp(240), context.dp(9))
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0) return
        val h = height.toFloat()
        val radius = h / 2f
        paint.style = Paint.Style.FILL
        paint.color = track
        rect.set(0f, 0f, width.toFloat(), h)
        canvas.drawRoundRect(rect, radius, radius, paint)
        val filled = width.toFloat() * progress.coerceIn(0f, 1f)
        if (filled <= 0f) return
        paint.color = accent
        rect.set(0f, 0f, filled.coerceAtLeast(h), h)
        canvas.drawRoundRect(rect, radius, radius, paint)
    }
}

/**
 * The room: floor and wall washes, a theme decoration (lamp, moon, leaves or stars) and the pet
 * itself — an egg, or a bird that grows with its stage. Everything is canvas geometry in palette
 * tokens; there is no bitmap, vector drawable or bundled art.
 */
private class PetRoomView(context: Context) : View(context) {

    var palette: Palette = Palettes.light
    var pet: Pet? = null
        private set
    var theme: String = PetRooms.DEFAULT
        private set

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val path = Path()

    fun bind(current: Pet?) {
        pet = current
        theme = PetRooms.normalize(current?.roomTheme)
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = View.MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(width.takeIf { it > 0 } ?: context.dp(300), context.dp(232))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val radius = context.dpf(22f)
        paint.style = Paint.Style.FILL
        paint.color = palette.cardTint
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, radius, radius, paint)

        paint.color = wash(themeAccent(), 0x24)
        rect.set(0f, 0f, w, h * 0.72f)
        canvas.drawRoundRect(rect, radius, radius, paint)

        paint.color = palette.surfaceAlt
        rect.set(0f, h * 0.72f, w, h)
        canvas.drawRoundRect(rect, radius, radius, paint)

        drawDecoration(canvas, w, h)
        drawPet(canvas, w, h)
    }

    private fun themeAccent(): Int = when (theme) {
        "night" -> palette.sky
        "garden" -> palette.success
        "starlight" -> palette.accent3
        else -> palette.accent4
    }

    private fun drawDecoration(canvas: Canvas, w: Float, h: Float) {
        paint.style = Paint.Style.FILL
        when (theme) {
            "night" -> {
                paint.color = wash(palette.accent4, 0xAA)
                canvas.drawCircle(w * 0.84f, h * 0.16f, h * 0.075f, paint)
                paint.color = wash(palette.ink, 0x55)
                for (index in 0 until 5) {
                    val x = w * (0.12f + index * 0.09f)
                    val y = h * (0.12f + (index % 2) * 0.07f)
                    canvas.drawCircle(x, y, h * 0.012f, paint)
                }
            }
            "garden" -> {
                paint.color = wash(palette.success, 0x66)
                canvas.drawOval(w * 0.06f, h * 0.56f, w * 0.24f, h * 0.68f, paint)
                canvas.drawOval(w * 0.76f, h * 0.62f, w * 0.96f, h * 0.74f, paint)
                canvas.drawOval(w * 0.18f, h * 0.64f, w * 0.32f, h * 0.72f, paint)
            }
            "starlight" -> {
                paint.color = wash(palette.accent3, 0x77)
                for (index in 0 until 4) {
                    val x = w * (0.14f + index * 0.2f)
                    val y = h * (0.12f + (index % 2) * 0.08f)
                    canvas.drawCircle(x, y, h * 0.014f, paint)
                }
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = context.dpf(2f)
                paint.color = wash(palette.accent3, 0xAA)
                val cx = w * 0.82f
                val cy = h * 0.2f
                val arm = h * 0.05f
                canvas.drawLine(cx - arm, cy, cx + arm, cy, paint)
                canvas.drawLine(cx, cy - arm, cx, cy + arm, paint)
                paint.style = Paint.Style.FILL
            }
            else -> {
                paint.color = wash(palette.accent4, 0x66)
                canvas.drawCircle(w * 0.16f, h * 0.2f, h * 0.075f, paint)
                paint.color = wash(palette.accent2, 0x33)
                rect.set(w * 0.04f, h * 0.62f, w * 0.26f, h * 0.7f)
                canvas.drawRoundRect(rect, h * 0.04f, h * 0.04f, paint)
                rect.set(w * 0.74f, h * 0.64f, w * 0.96f, h * 0.72f)
                canvas.drawRoundRect(rect, h * 0.04f, h * 0.04f, paint)
            }
        }
    }

    private fun drawPet(canvas: Canvas, w: Float, h: Float) {
        val current = pet ?: return
        val stage = current.stage
        val cx = w * 0.5f
        val floor = h * 0.78f
        paint.style = Paint.Style.FILL
        if (stage == PetStage.EGG) {
            val eggWidth = h * 0.26f
            val eggHeight = h * 0.32f
            paint.color = palette.surface
            rect.set(cx - eggWidth / 2f, floor - eggHeight, cx + eggWidth / 2f, floor)
            canvas.drawOval(rect, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = context.dpf(2f)
            paint.color = palette.line
            canvas.drawOval(rect, paint)
            paint.style = Paint.Style.FILL
            paint.color = wash(palette.accent4, 0x99)
            canvas.drawCircle(cx - eggWidth * 0.18f, floor - eggHeight * 0.65f, h * 0.014f, paint)
            canvas.drawCircle(cx + eggWidth * 0.22f, floor - eggHeight * 0.42f, h * 0.012f, paint)
            canvas.drawCircle(cx + eggWidth * 0.05f, floor - eggHeight * 0.24f, h * 0.011f, paint)
            return
        }

        val bodyRadius = when (stage) {
            PetStage.BABY -> h * 0.13f
            PetStage.CHILD -> h * 0.17f
            PetStage.TEEN -> h * 0.2f
            else -> h * 0.23f
        }
        val cy = floor - bodyRadius
        paint.color = palette.accent4
        canvas.drawCircle(cx, cy, bodyRadius, paint)
        paint.color = wash(palette.cardTint, 0xCC)
        rect.set(cx - bodyRadius * 0.62f, cy - bodyRadius * 0.05f, cx + bodyRadius * 0.62f, cy + bodyRadius * 0.82f)
        canvas.drawOval(rect, paint)

        // Eyes: ink dots with a highlight.
        paint.color = palette.ink
        val eyeRadius = bodyRadius * 0.12f
        canvas.drawCircle(cx - bodyRadius * 0.34f, cy - bodyRadius * 0.2f, eyeRadius, paint)
        canvas.drawCircle(cx + bodyRadius * 0.34f, cy - bodyRadius * 0.2f, eyeRadius, paint)
        paint.color = palette.surface
        canvas.drawCircle(cx - bodyRadius * 0.3f, cy - bodyRadius * 0.24f, eyeRadius * 0.4f, paint)
        canvas.drawCircle(cx + bodyRadius * 0.38f, cy - bodyRadius * 0.24f, eyeRadius * 0.4f, paint)

        // Beak and feet.
        paint.color = palette.accent3
        path.reset()
        path.moveTo(cx - bodyRadius * 0.16f, cy + bodyRadius * 0.12f)
        path.lineTo(cx + bodyRadius * 0.16f, cy + bodyRadius * 0.12f)
        path.lineTo(cx, cy + bodyRadius * 0.34f)
        path.close()
        canvas.drawPath(path, paint)
        canvas.drawOval(
            cx - bodyRadius * 0.5f,
            floor - bodyRadius * 0.1f,
            cx - bodyRadius * 0.1f,
            floor + bodyRadius * 0.06f,
            paint,
        )
        canvas.drawOval(
            cx + bodyRadius * 0.1f,
            floor - bodyRadius * 0.1f,
            cx + bodyRadius * 0.5f,
            floor + bodyRadius * 0.06f,
            paint,
        )

        // Comb grows with the stage, like the engine's evolution ladder.
        if (stage == PetStage.TEEN || stage == PetStage.ADULT) {
            paint.color = palette.primary
            val comb = if (stage == PetStage.ADULT) 3 else 2
            for (index in 0 until comb) {
                val x = cx - bodyRadius * 0.3f + index * bodyRadius * 0.3f
                canvas.drawCircle(x, cy - bodyRadius * 0.95f, bodyRadius * 0.12f, paint)
            }
        }

        // Mood: the mouth follows the stored stat, never the wall clock.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = context.dpf(2.4f)
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = palette.ink
        val mouth = bodyRadius * 0.4f
        rect.set(cx - mouth, cy + bodyRadius * 0.3f, cx + mouth, cy + bodyRadius * 0.72f)
        when {
            current.mood >= 60 -> canvas.drawArc(rect, 20f, 140f, false, paint)
            current.mood >= 30 -> canvas.drawLine(cx - mouth * 0.7f, cy + bodyRadius * 0.5f, cx + mouth * 0.7f, cy + bodyRadius * 0.5f, paint)
            else -> canvas.drawArc(rect, 200f, 140f, false, paint)
        }
        paint.style = Paint.Style.FILL

        if (current.mood >= 70) drawHeart(canvas, cx + bodyRadius * 1.25f, cy - bodyRadius * 0.95f, bodyRadius * 0.22f)
        if (current.energy < 30) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = context.dpf(2f)
            paint.color = wash(palette.sky, 0xCC)
            canvas.drawCircle(cx + bodyRadius * 1.3f, cy - bodyRadius * 1.4f, bodyRadius * 0.12f, paint)
            canvas.drawCircle(cx + bodyRadius * 1.55f, cy - bodyRadius * 1.8f, bodyRadius * 0.08f, paint)
            paint.style = Paint.Style.FILL
        }
    }

    private fun drawHeart(canvas: Canvas, cx: Float, cy: Float, size: Float) {
        paint.style = Paint.Style.FILL
        paint.color = palette.accent2
        canvas.drawCircle(cx - size * 0.5f, cy, size * 0.62f, paint)
        canvas.drawCircle(cx + size * 0.5f, cy, size * 0.62f, paint)
        path.reset()
        path.moveTo(cx - size * 1.02f, cy + size * 0.18f)
        path.lineTo(cx, cy + size * 1.5f)
        path.lineTo(cx + size * 1.02f, cy + size * 0.18f)
        path.close()
        canvas.drawPath(path, paint)
    }

    private fun wash(token: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(token), Color.green(token), Color.blue(token))
}
