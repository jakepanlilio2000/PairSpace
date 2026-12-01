// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.memories

import android.app.AlertDialog
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.pairspace.app.R
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.domain.Memory
import com.pairspace.app.domain.Story
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.ImageDecode
import com.pairspace.app.ui.Ui
import com.pairspace.app.ui.dpf
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.Month
import java.time.format.TextStyle
import java.time.temporal.WeekFields
import java.util.Locale

/**
 * Monthly journal calendar (v3 content item 3, gap-2 B items G-B1..G-B6).
 *
 * A weekday-aligned month grid with one indicator per day that has a memory and/or a story: a
 * thumbnail when the day has a photo, a dot when it has memories only, and a distinct ring for
 * story days. Tapping a day opens a sheet listing that day's memories **and stories** (stories
 * are historical now — the 24 h expiry is no longer a delete). Pure grid maths live in
 * [CalendarGrid] (android-free, JVM-testable); this screen only lays out framework views and
 * decodes thumbnails off the UI thread.
 *
 * One query per month: the journal is loaded once (bounded) and the month's stories are read with
 * the half-open `[monthStart, nextMonthStart)` epoch range, so no per-cell database hit exists.
 */
class MemoryCalendarActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var monthLabel: TextView
    private lateinit var weekdayRow: LinearLayout
    private lateinit var grid: GridView
    private lateinit var emptyMonth: View
    private lateinit var adapter: DayAdapter

    private var year: Int = LocalDate.now().year
    private var month: Int = LocalDate.now().monthValue
    private var memories: List<Memory> = emptyList()
    private var stories: List<Story> = emptyList()
    private var milestones: Map<String, String> = emptyMap()

    /** One O(n) pass instead of a journal-wide scan on every adapter bind (G-B6). */
    private var photoByDate: Map<LocalDate, String> = emptyMap()

    private var renderGeneration = 0

    /**
     * `onCreate` schedules the first render; the `onResume` that follows must not read the
     * journal a second time on open (the old code did two full reads before the first frame).
     */
    private var skipNextResumeRender = false

    private val thumbCache = LruCache<String, android.graphics.Bitmap>(THUMB_CACHE_ENTRIES)

    private val firstDayOfWeek: DayOfWeek =
        runCatching { WeekFields.of(Locale.getDefault()).firstDayOfWeek }.getOrDefault(DayOfWeek.MONDAY)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(16))
        }
        page.addView(ui.topBar(getString(R.string.calendar_title)) { finish() })

        val nav = ui.horizontal()
        nav.addView(navArrow("‹", getString(R.string.calendar_previous), -1))
        monthLabel = ui.text("", 18f, palette.ink, medium = true).apply {
            gravity = Gravity.CENTER
        }
        nav.addView(monthLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        nav.addView(navArrow("›", getString(R.string.calendar_next), 1))
        page.addView(nav)

        val todayRow = ui.horizontal(Gravity.END)
        todayRow.addView(
            ui.text(getString(R.string.calendar_today), 12f, palette.primary, medium = true).apply {
                gravity = Gravity.CENTER
                setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6))
                ui.minTarget(this, 48)
                isClickable = true
                setOnClickListener {
                    val today = LocalDate.now()
                    year = today.year
                    month = today.monthValue
                    render()
                }
            }
        )
        page.addView(todayRow)

        weekdayRow = ui.horizontal().apply {
            setPadding(0, ui.dp(4), 0, ui.dp(2))
        }
        page.addView(weekdayRow)
        buildWeekdayHeader()

        // G-B3: month-level empty state. The grid stays visible so any day can still be tapped
        // (and its day sheet offers the pre-dated composer); the message explains the blank grid.
        emptyMonth = ui.empty(getString(R.string.calendar_month_empty)).apply {
            visibility = View.GONE
        }
        page.addView(emptyMonth)

        adapter = DayAdapter()
        grid = GridView(this).apply {
            numColumns = 7
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            isVerticalScrollBarEnabled = false
            setSelector(android.R.color.transparent)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            this.adapter = this@MemoryCalendarActivity.adapter
            onItemClickListener = android.widget.AdapterView.OnItemClickListener { _, _, position, _ ->
                val cell = runCatching {
                    this@MemoryCalendarActivity.adapter.cells[position]
                }.getOrNull() ?: return@OnItemClickListener
                val date = cell.date ?: return@OnItemClickListener
                showDaySheet(date)
            }
        }
        page.addView(grid)

        page.addView(legendRow())
        setContentView(page)
        render()
        skipNextResumeRender = true
    }

    override fun onResume() {
        super.onResume()
        if (themeChangePending() || isGone()) return
        if (!::grid.isInitialized) return
        // The first onResume follows onCreate's render; only refresh when coming back from
        // another screen (add memory / story / detail).
        if (skipNextResumeRender) {
            skipNextResumeRender = false
            return
        }
        render()
    }

    private fun navArrow(glyph: String, description: String, delta: Int): TextView =
        ui.text(glyph, 24f, palette.ink, medium = true).apply {
            gravity = Gravity.CENTER
            contentDescription = description
            ui.minTarget(this, 48)
            isClickable = true
            setOnClickListener {
                val shifted = CalendarGrid.shiftMonth(year, month, delta)
                year = shifted.first
                month = shifted.second
                render()
            }
        }

    private fun buildWeekdayHeader() {
        weekdayRow.removeAllViews()
        CalendarGrid.weekdayOrder(firstDayOfWeek).forEach { day ->
            val label = day.getDisplayName(TextStyle.SHORT, Locale.getDefault())
            weekdayRow.addView(
                ui.text(label, 11f, palette.inkFaint, medium = true).apply {
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
            )
        }
    }

    /** G-B4: a real key — memory dot vs story ring — instead of the bare "Has photos" label. */
    private fun legendRow(): LinearLayout = ui.horizontal(Gravity.CENTER).apply {
        setPadding(0, ui.dp(6), 0, 0)
        addView(swatch(sizeDp = 5, color = palette.primary, ring = false))
        addView(
            ui.text(getString(R.string.calendar_legend_memories), 11f, palette.inkFaint).apply {
                setPadding(ui.dp(5), 0, ui.dp(14), 0)
            }
        )
        addView(swatch(sizeDp = 8, color = palette.primaryDark, ring = true))
        addView(
            ui.text(getString(R.string.calendar_legend_stories), 11f, palette.inkFaint).apply {
                setPadding(ui.dp(5), 0, 0, 0)
            }
        )
    }

    private fun swatch(sizeDp: Int, color: Int, ring: Boolean): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(ui.dp(sizeDp), ui.dp(sizeDp))
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (ring) {
                setColor(android.graphics.Color.TRANSPARENT)
                setStroke(dpf(1.5f).toInt().coerceAtLeast(2), color)
            } else {
                setColor(color)
            }
        }
    }

    // -------------------------------------------------------------------- data

    private fun render() {
        val generation = ++renderGeneration
        val targetYear = year
        val targetMonth = month
        monthLabel.text = monthTitle(targetYear, targetMonth)
        val (fromMs, toMs) = CalendarGrid.monthRangeMs(targetYear, targetMonth)
        runIo {
            // G-B2: story history is retention-bounded here — the calendar is the screen that
            // owns historical stories, so it is the honest place for the periodic prune.
            runCatching { repos.purgeStoryHistory() }
            // One bounded read for the whole journal; CalendarGrid filters by month (no per-cell
            // query). The DAO's default limit is 200, so the calendar asks for a wider window.
            val loaded = runCatching { repos.memories.list(limit = CALENDAR_LIMIT) }.getOrDefault(emptyList())
            val loadedStories = runCatching { repos.storiesBetween(fromMs, toMs) }.getOrDefault(emptyList())
            val labels = runCatching { repos.memories.milestones() }.getOrDefault(emptyMap())
            val photoIndex = buildPhotoIndex(loaded)
            runOnUi {
                if (isGone() || generation != renderGeneration) return@runOnUi
                memories = loaded
                stories = loadedStories
                milestones = labels
                photoByDate = photoIndex
                val cells = CalendarGrid.cells(
                    targetYear,
                    targetMonth,
                    firstDayOfWeek,
                    loaded,
                    loadedStories,
                )
                adapter.submit(cells)
                grid.invalidateViews()
                emptyMonth.visibility = if (CalendarGrid.hasEntries(cells)) View.GONE else View.VISIBLE
            }
        }
    }

    /** Path of the first photo per day; computed once off the UI thread (G-B6). */
    private fun buildPhotoIndex(loaded: List<Memory>): Map<LocalDate, String> {
        val result = HashMap<LocalDate, String>()
        loaded.forEach { memory ->
            val path = memory.photoUris.firstOrNull { it.isNotBlank() } ?: return@forEach
            result.putIfAbsent(memory.date, path)
        }
        return result
    }

    private fun monthTitle(year: Int, month: Int): String =
        getString(
            R.string.calendar_month_label,
            Month.of(month).getDisplayName(TextStyle.FULL, Locale.getDefault()),
            year,
        )

    private fun storiesOn(date: LocalDate): List<Story> =
        stories.filter { CalendarGrid.dateOf(it.createdAt) == date }

    // ------------------------------------------------------------------- sheet

    private fun showDaySheet(date: LocalDate) {
        val entries = memories.filter { it.date == date }
        val dayStories = storiesOn(date)
        val content = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0)
        }
        content.addView(ui.label(TimeFmt.humanDay(TimeFmt.startOfDayMs(date))))
        content.addView(ui.space(8))
        if (entries.isEmpty() && dayStories.isEmpty()) {
            content.addView(ui.body(getString(R.string.calendar_day_empty)))
        }
        val dialog = AlertDialog.Builder(this)
            .setNegativeButton(getString(R.string.close), null)
            .create()
        entries.forEach { memory ->
            val row = ui.horizontal()
            row.minimumHeight = ui.dp(48)
            val column = ui.vertical(0)
            column.addView(ui.text(memory.title, 15f, palette.ink, medium = true))
            val milestone = milestones[memory.id]
            if (!milestone.isNullOrBlank()) {
                column.addView(ui.space(4))
                column.addView(milestoneBadge(ui, milestone))
            }
            row.addView(column, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(ui.text("›", 20f, palette.inkFaint))
            row.isClickable = true
            row.setOnClickListener {
                dialog.dismiss()
                startActivity(
                    Intent(this, MemoryDetailActivity::class.java)
                        .putExtra(MemoryDetailActivity.EXTRA_MEMORY_ID, memory.id)
                )
            }
            content.addView(row)
            content.addView(ui.divider())
        }
        // G-B1/G-B7: the day's stories. There is no story-detail screen in the app and
        // StoriesActivity only shows the 24 h window, so an archived story opens an inline
        // detail sheet here instead of a destination that cannot display it.
        if (dayStories.isNotEmpty()) {
            content.addView(ui.label(getString(R.string.calendar_legend_stories)))
            content.addView(ui.space(4))
            dayStories.forEach { story ->
                val row = ui.horizontal()
                row.minimumHeight = ui.dp(48)
                val column = ui.vertical(0)
                column.addView(ui.text(storyPreview(story), 15f, palette.ink, medium = true))
                column.addView(
                    ui.text(
                        TimeFmt.shortTimestamp(story.createdAt),
                        12f,
                        palette.inkFaint,
                    )
                )
                row.addView(column, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(ui.text("›", 20f, palette.inkFaint))
                row.isClickable = true
                row.setOnClickListener {
                    dialog.dismiss()
                    showStoryDetail(story)
                }
                content.addView(row)
                content.addView(ui.divider())
            }
        }
        content.addView(ui.space(8))
        content.addView(
            ui.primaryButton(getString(R.string.calendar_add_for_day)) {
                dialog.dismiss()
                startActivity(AddMemoryActivity.intent(this, date))
            }
        )
        dialog.setView(ui.scroll(content))
        dialog.show()
    }

    private fun storyPreview(story: Story): String {
        val text = story.text.trim().replace('\n', ' ')
        if (text.isNotEmpty()) return if (text.length > SNIPPET_MAX) text.take(SNIPPET_MAX) + "…" else text
        return getString(R.string.calendar_story_photo)
    }

    /** Inline story detail (text + photo + reaction); the calendar is the only story archive. */
    private fun showStoryDetail(story: Story) {
        val content = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0)
        }
        content.addView(ui.label(TimeFmt.shortTimestamp(story.createdAt)))
        if (story.text.isNotBlank()) {
            content.addView(ui.space(6))
            content.addView(ui.body(story.text))
        }
        val photoPath = story.photoUri
        val image = if (!photoPath.isNullOrBlank()) {
            ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ui.dp(220),
                ).apply { topMargin = ui.dp(8) }
                background = GradientDrawable().apply {
                    cornerRadius = ui.dp(14).toFloat()
                    setColor(palette.surfaceAlt)
                }
                tag = photoPath
            }.also { content.addView(it) }
        } else {
            null
        }
        story.reaction?.let { reaction ->
            content.addView(ui.space(8))
            content.addView(ui.text(getString(R.string.story_reacted, reaction), 12f, palette.inkFaint))
        }
        content.addView(ui.space(12))
        val dialog = AlertDialog.Builder(this)
            .setNegativeButton(getString(R.string.close), null)
            .create()
        dialog.setView(ui.scroll(content))
        dialog.show()
        if (image != null && photoPath != null) {
            runIo {
                val bitmap = ImageDecode.sampled(photoPath, STORY_DETAIL_PX)
                runOnUi {
                    if (isGone() || image.tag != photoPath || !image.isAttachedToWindow) return@runOnUi
                    if (bitmap != null) image.setImageBitmap(bitmap)
                }
            }
        }
    }

    // ------------------------------------------------------------------ adapter

    private inner class DayAdapter : BaseAdapter() {
        var cells: List<CalendarGrid.Cell> = emptyList()
            private set

        fun submit(value: List<CalendarGrid.Cell>) {
            cells = value
            notifyDataSetChanged()
        }

        override fun getCount(): Int = cells.size

        override fun getItem(position: Int): Any? = cells.getOrNull(position)?.date

        override fun getItemId(position: Int): Long =
            cells.getOrNull(position)?.date?.toEpochDay() ?: -1L

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val cell = cells.getOrNull(position)
            val date = cell?.date
            val holder = (convertView as? LinearLayout) ?: LinearLayout(this@MemoryCalendarActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ui.dp(52),
                )
            }
            holder.removeAllViews()
            holder.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            if (cell == null || date == null) return holder

            val today = LocalDate.now()
            val hasMemories = cell.memoryCount > 0
            val hasStories = cell.storyCount > 0
            val dayText = ui.text(
                date.dayOfMonth.toString(),
                14f,
                when {
                    date == today -> palette.onPrimary
                    hasMemories || hasStories -> palette.ink
                    else -> palette.inkFaint
                },
                medium = hasMemories || hasStories || date == today,
            ).apply { gravity = Gravity.CENTER }
            if (date == today) {
                dayText.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(palette.primary)
                }
                dayText.layoutParams = LinearLayout.LayoutParams(ui.dp(28), ui.dp(28))
            }
            holder.addView(dayText)

            if (hasMemories || hasStories) {
                val indicators = LinearLayout(this@MemoryCalendarActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = ui.dp(2) }
                }
                if (cell.hasPhoto) {
                    indicators.addView(memoryThumb(date))
                } else if (hasMemories) {
                    indicators.addView(memoryDot())
                }
                if (hasStories) {
                    indicators.addView(if (cell.storyHasPhoto) storyDot() else storyRing())
                }
                holder.addView(indicators)
            }
            return holder
        }

        private fun memoryDot(): View = View(this@MemoryCalendarActivity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(palette.primary)
            }
            layoutParams = LinearLayout.LayoutParams(ui.dp(5), ui.dp(5))
        }

        /** Filled disc: that day has a story with a photo. */
        private fun storyDot(): View = View(this@MemoryCalendarActivity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(palette.accent)
            }
            layoutParams = LinearLayout.LayoutParams(ui.dp(7), ui.dp(7)).apply {
                marginStart = ui.dp(4)
            }
        }

        /** Outline ring: that day has a text story (distinct from the filled memory dot). */
        private fun storyRing(): View = View(this@MemoryCalendarActivity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(android.graphics.Color.TRANSPARENT)
                setStroke(dpf(1.5f).toInt().coerceAtLeast(2), palette.primaryDark)
            }
            layoutParams = LinearLayout.LayoutParams(ui.dp(8), ui.dp(8)).apply {
                marginStart = ui.dp(3)
            }
        }

        private fun memoryThumb(date: LocalDate): View {
            val thumb = ImageView(this@MemoryCalendarActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(ui.dp(20), ui.dp(20))
                background = GradientDrawable().apply {
                    cornerRadius = ui.dp(6).toFloat()
                    setColor(palette.surfaceAlt)
                }
            }
            val path = photoByDate[date] ?: return thumb
            thumb.tag = path
            val cached = thumbCache.get(path)
            if (cached != null) {
                thumb.setImageBitmap(cached)
                return thumb
            }
            runIo {
                val bitmap = ImageDecode.sampled(path, INDICATOR_PX)
                runOnUi {
                    if (isGone() || thumb.tag != path || !thumb.isAttachedToWindow) {
                        // Not recycled: the bitmap may already be in the cache for another cell.
                        return@runOnUi
                    }
                    if (bitmap != null) {
                        thumbCache.put(path, bitmap)
                        thumb.setImageBitmap(bitmap)
                    }
                }
            }
            return thumb
        }
    }

    private companion object {
        /** Wide enough for a full journal in one read; the DAO default (200) is too small here. */
        const val CALENDAR_LIMIT = 2_000
        const val INDICATOR_PX = 96
        const val STORY_DETAIL_PX = ImageDecode.DETAIL_PX
        const val THUMB_CACHE_ENTRIES = 48
        const val SNIPPET_MAX = 64
    }
}



