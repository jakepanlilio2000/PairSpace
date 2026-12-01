// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.wrapped

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import com.pairspace.app.R
import com.pairspace.app.core.Logx
import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.CoupleWrapped
import com.pairspace.app.domain.CoupleWrappedCards
import com.pairspace.app.domain.WrappedPeriod
import com.pairspace.app.domain.WrappedSources
import com.pairspace.app.domain.WrappedStats
import com.pairspace.app.domain.WrappedStrings
import com.pairspace.app.features.doodle.DoodleActivity
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.features.share.ShareProvider
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui
import java.io.File
import java.time.LocalDate
import java.util.Locale

/**
 * Couple Wrapped screen (`docs/design/H_WIDGET_WRAPPED.md` §4.8): four period chips, a
 * Canvas-rendered card preview, "Save image" through [ShareProvider] + `ACTION_SEND`, and the
 * friendly empty state. All reads and renders run on `App.io`.
 */
class WrappedActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var scroll: ScrollView
    private lateinit var cardsHolder: LinearLayout
    private lateinit var hero: LinearLayout
    private lateinit var emptyState: LinearLayout

    private var periodIndex = 0
    private var savedScroll = 0
    private var sources: WrappedSources = WrappedSources()
    private var stats: WrappedStats? = null
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        periodIndex = savedInstanceState?.getInt(KEY_PERIOD, 0) ?: 0
        savedScroll = savedInstanceState?.getInt(KEY_SCROLL, 0) ?: 0

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
            addView(ui.topBar(getString(R.string.wrapped_title)) { finish() })
        }
        page.addView(ui.body(getString(R.string.wrapped_subtitle)))
        page.addView(ui.space(10))
        page.addView(periodChips())
        page.addView(ui.space(10))

        hero = ui.vertical(0)
        page.addView(hero)
        emptyState = ui.vertical(0)
        page.addView(emptyState)
        cardsHolder = ui.vertical(0)
        page.addView(cardsHolder)

        page.addView(ui.space(12))
        val saveButton = ui.submitButton(getString(R.string.wrapped_save_image)) { release ->
            saveImage(release)
        }
        page.addView(saveButton)
        page.addView(ui.secondaryButton(getString(R.string.wrapped_start_doodle)) {
            startActivity(Intent(this, DoodleActivity::class.java))
        })

        scroll = ui.scroll(page)
        setContentView(scroll)
        loadStats()
    }

    override fun onResume() {
        super.onResume()
        ScreenCaptureGuard.install(this)
        if (themeChangePending() || isGone()) return
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_PERIOD, periodIndex)
        outState.putInt(KEY_SCROLL, if (::scroll.isInitialized) scroll.scrollY else savedScroll)
    }

    private fun periodChips(): LinearLayout {
        val row = ui.horizontal()
        val labels = listOf(
            R.string.wrapped_period_month,
            R.string.wrapped_period_last_month,
            R.string.wrapped_period_year,
            R.string.wrapped_period_last_year,
        )
        labels.forEachIndexed { index, label ->
            row.addView(ui.chip(getString(label), index == periodIndex) {
                periodIndex = index
                loadStats()
            })
        }
        return row
    }

    private fun periodFor(today: LocalDate): WrappedPeriod? = when (periodIndex) {
        0 -> CoupleWrapped.clampToToday(CoupleWrapped.monthOf(today), today)
        1 -> CoupleWrapped.previousMonth(today)
        2 -> CoupleWrapped.yearToDate(today)
        else -> CoupleWrapped.previousYear(today)
    }

    private fun loadStats() {
        val today = LocalDate.now()
        val loader = WrappedSourcesLoader(this)
        runIo {
            val loaded = loader.load()
            val period = periodFor(today)
            val computed = period?.let { CoupleWrapped.compute(it, loaded) }
            runOnUi {
                if (isGone() || themeChangePending()) return@runOnUi
                sources = loaded
                stats = computed
                render(computed)
            }
        }
    }

    private fun render(summary: WrappedStats?) {
        hero.removeAllViews()
        cardsHolder.removeAllViews()
        emptyState.removeAllViews()
        if (summary == null) {
            emptyState.addView(ui.empty(getString(R.string.wrapped_empty)))
            return
        }
        val heroCard = Colorful.run { ui.gradientCard(palette.heroStart, palette.heroEnd) }
        heroCard.addView(ui.text(CoupleWrapped.periodLabel(summary.period, Locale.getDefault()).uppercase(Locale.ROOT), 11f, palette.onHero, medium = true))
        heroCard.addView(ui.space(6))
        heroCard.addView(
            ui.text(
                summary.daysTogether?.let { days ->
                    if (days == 1L) getString(R.string.wrapped_days_together_one, days)
                    else getString(R.string.wrapped_days_together, days)
                } ?: getString(R.string.wrapped_no_anniversary),
                24f,
                palette.onHero,
                light = true,
            ),
        )
        heroCard.addView(ui.space(4))
        heroCard.addView(
            ui.text(
                if (summary.daysInPeriod == 1) {
                    getString(R.string.wrapped_days_in_period_one, summary.daysInPeriod)
                } else {
                    getString(R.string.wrapped_days_in_period, summary.daysInPeriod)
                },
                12f,
                palette.onHero,
            ),
        )
        hero.addView(heroCard)

        if (summary.isEmpty) {
            emptyState.addView(ui.empty(getString(R.string.wrapped_empty)))
            return
        }
        val strings = wrappedStrings(summary)
        val paletteNow = palette
        runIo {
            val renderer = WrappedCardRenderer(this, paletteNow)
            val bitmaps = ArrayList<Bitmap>()
            for (card in CoupleWrappedCards.cards(summary, strings)) {
                bitmaps.add(renderer.render(card, 720, 540))
            }
            runOnUi {
                if (isGone()) {
                    bitmaps.forEach { it.recycle() }
                    return@runOnUi
                }
                cardsHolder.removeAllViews()
                for (bitmap in bitmaps) {
                    val image = ImageView(this)
                    image.setImageBitmap(bitmap)
                    image.adjustViewBounds = true
                    image.contentDescription = strings.title
                    cardsHolder.addView(
                        image,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = ui.dp(10) },
                    )
                }
                if (summary.isSparse) {
                    cardsHolder.addView(ui.text(strings.sparseNote, 12f, palette.inkFaint))
                }
                cardsHolder.addView(ui.text(strings.footer, 11f, palette.inkFaint))
            }
        }
    }

    private fun wrappedStrings(summary: WrappedStats): WrappedStrings = WrappedStrings(
        title = getString(R.string.wrapped_card_cover),
        periodLabel = CoupleWrapped.periodLabel(summary.period, Locale.getDefault()),
        daysTogetherLabel = summary.daysTogether?.let {
            if (it == 1L) getString(R.string.wrapped_days_together_one, it)
            else getString(R.string.wrapped_days_together, it)
        } ?: getString(R.string.wrapped_days_together_none),
        statLabels = mapOf(
            "title" to getString(R.string.wrapped_card_stats),
            "checkins" to getString(R.string.wrapped_stat_checkins),
            "places" to getString(R.string.wrapped_stat_places),
            "memories" to getString(R.string.wrapped_stat_memories),
            "stories" to getString(R.string.wrapped_stat_stories),
            "photos" to getString(R.string.wrapped_stat_photos),
            "songs" to getString(R.string.wrapped_stat_songs),
            "capsules" to getString(R.string.wrapped_stat_capsules),
        ),
        placesTitle = getString(R.string.wrapped_card_places),
        momentsTitle = getString(R.string.wrapped_card_moments),
        moneyTitle = getString(R.string.wrapped_card_money),
        sparseNote = getString(R.string.wrapped_sparse_note),
        footer = "PairSpace",
    )

    private fun saveImage(release: () -> Unit) {
        val summary = stats
        if (summary == null || summary.isEmpty || busy) {
            if (summary?.isEmpty != false) ui.toast(getString(R.string.wrapped_empty))
            release()
            return
        }
        busy = true
        val strings = wrappedStrings(summary)
        val paletteNow = palette
        runIo {
            var bitmap: Bitmap? = null
            var file: File? = null
            val prepared = runCatching {
                bitmap = WrappedPoster.render(this, summary, strings, paletteNow)
                val directory = ShareProvider.cacheDir(this)
                directory.listFiles()?.forEach { it.delete() }
                file = File(directory, "wrapped-${summary.period.key}.png")
                file!!.outputStream().use { output ->
                    check(bitmap!!.compress(Bitmap.CompressFormat.PNG, 100, output)) { "compress failed" }
                }
                file!!
            }
            bitmap?.recycle()
            runOnUi {
                busy = false
                release()
                val rendered = prepared.getOrNull()
                if (rendered == null) {
                    ui.toast(getString(R.string.wrapped_share_unavailable))
                    return@runOnUi
                }
                val uri = ShareProvider.uriFor(this, rendered)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, getString(R.string.wrapped_share_subject))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val sendFailure = Outcome.Err("share_unavailable", "no share target")
                runCatching {
                    startActivity(Intent.createChooser(send, getString(R.string.wrapped_save_image)))
                }.onFailure {
                    Logx.w("Could not share the Wrapped image", it)
                    ui.toast(getString(R.string.wrapped_share_unavailable))
                }
                check(sendFailure is Outcome.Err)
            }
        }
    }

    private companion object {
        const val KEY_PERIOD = "wrapped_period_index"
        const val KEY_SCROLL = "wrapped_scroll"
    }
}
