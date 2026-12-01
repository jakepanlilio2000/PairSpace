// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.stories

import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.core.Validation
import com.pairspace.app.data.PinnedStatus
import com.pairspace.app.domain.Story
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.features.system.WidgetRefresh
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.ImageDecode
import com.pairspace.app.ui.Ui

class StoriesActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var list: LinearLayout
    private lateinit var pinnedBanner: LinearLayout
    private lateinit var pinInput: android.widget.EditText
    private lateinit var pinCard: android.view.View
    private lateinit var scroll: android.widget.ScrollView
    private var renderGeneration = 0

    /** Set by the widget "Status" deep link; consumed once the pinned banner is laid out (gap 2). */
    private var pendingPinnedScroll = false

    /** The single pinned status row (v3), read with every render. */
    private var pinned: PinnedStatus? = null

    private val reactions = listOf("❤️" to "love", "🔥" to "fire", "🥹" to "moved", "😅" to "laugh")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        // H-2/3c: pinned status and 24 h stories are private, so screenshots are detected here
        // (the helper self-disables below API 34 and on a FLAG_SECURE / locked window).
        ScreenCaptureGuard.install(this)
        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(24))
        }
        val top = ui.horizontal()
        top.addView(ui.display(getString(R.string.stories_title)), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(ui.text(getString(R.string.stories_add), 14f, palette.primary, medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
            ui.minTarget(this, 48)
            isClickable = true
            setOnClickListener { startActivity(Intent(this@StoriesActivity, AddStoryActivity::class.java)) }
        })
        page.addView(top)
        page.addView(ui.body("One line about right now. It disappears after 24 hours."))
        page.addView(ui.space(12))

        // v3 "Pin status": a status the partner sees on Home and on the widget (B_content §2.3).
        pinnedBanner = ui.vertical(0)
        page.addView(pinnedBanner)
        pinCard = ui.card(16).apply {
            addView(ui.label(getString(R.string.story_pin_hint)))
            addView(ui.space(6))
            pinInput = ui.input(
                getString(R.string.story_pin_hint),
                singleLine = false,
                maxLength = Validation.STORY_MAX,
            ).apply { minLines = 2 }
            addView(pinInput)
            addView(ui.submitButton(getString(R.string.story_pin_save)) { release ->
                val text = pinInput.text.toString().trim()
                if (text.isEmpty()) {
                    ui.toast(getString(R.string.story_error_empty))
                    release()
                    return@submitButton
                }
                runIo {
                    val result = repos.pinStatus(text, null)
                    runOnUi {
                        if (isGone()) return@runOnUi
                        when (result) {
                            is Outcome.Ok -> {
                                pinInput.setText("")
                                ui.toast(getString(R.string.memory_saved))
                                WidgetRefresh.requestAll(this@StoriesActivity)
                                render()
                            }
                            is Outcome.Err -> {
                                ui.toast(result.message)
                                release()
                            }
                        }
                    }
                }
            })
        }
        page.addView(pinCard)
        page.addView(ui.space(8))

        list = ui.vertical(0)
        page.addView(list)
        scroll = ui.scroll(page)
        setContentView(scroll)
        pendingPinnedScroll = intent?.getStringExtra(EXTRA_OPEN) == OPEN_PINNED
        render()
    }

    /**
     * Gap 2: a widget "Status" tap that arrives while this screen is already open (or after a
     * future launch-mode change) used to be dropped — only [onCreate] read the extra. Re-read the
     * same shared constant, remember that a scroll is pending and re-render; the scroll itself
     * only happens after the pinned banner has been laid out.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getStringExtra(EXTRA_OPEN) == OPEN_PINNED) {
            pendingPinnedScroll = true
            if (::list.isInitialized) render()
        }
    }

    override fun onResume() {
        super.onResume()
        if (themeChangePending() || isGone()) return
        if (::list.isInitialized) render()
    }

    /** Q-07: the active-story query (and its purge) runs off the UI thread. */
    private fun render() {
        val generation = ++renderGeneration
        runIo {
            val stories = runCatching { repos.activeStories() }.getOrDefault(emptyList())
            val userId = runCatching { repos.currentUser()?.id }.getOrNull()
            val couple = runCatching { repos.currentCouple() }.getOrNull()
            val partnerName = couple?.partner?.nickname
            val currentPin = runCatching { repos.pinnedStatus() }.getOrNull()
            runOnUi {
                if (isGone() || generation != renderGeneration) return@runOnUi
                pinned = currentPin
                renderPinnedBanner()
                list.removeAllViews()
                if (stories.isEmpty()) {
                    list.addView(ui.card(20).apply {
                        addView(ui.empty(getString(R.string.stories_empty)))
                        addView(ui.primaryButton(getString(R.string.stories_add)) {
                            startActivity(Intent(this@StoriesActivity, AddStoryActivity::class.java))
                        })
                    })
                    return@runOnUi
                }
                stories.forEach { story ->
                    list.addView(
                        storyCard(story, story.authorId == userId, partnerName ?: "Partner")
                    )
                }
            }
        }
    }

    private fun renderPinnedBanner() {
        pinnedBanner.removeAllViews()
        val current = pinned
        if (current == null) {
            pinnedBanner.visibility = View.GONE
            consumePinnedScroll()
            return
        }
        pinnedBanner.visibility = View.VISIBLE
        val card = ui.card(16)
        card.addView(ui.label(getString(R.string.stories_pinned_title)))
        card.addView(ui.space(6))
        card.addView(ui.text(current.text, 17f, palette.ink))
        card.addView(ui.space(4))
        card.addView(
            ui.text(
                getString(R.string.stories_pinned_since, TimeFmt.shortTimestamp(current.updatedAt)),
                11f,
                palette.inkFaint,
            )
        )
        card.addView(ui.secondaryButton(getString(R.string.story_unpin)) {
            ui.confirm(
                getString(R.string.story_unpin),
                getString(R.string.stories_pinned_title),
                getString(R.string.story_unpin),
            ) { unpin() }
        })
        pinnedBanner.addView(card)
        consumePinnedScroll()
    }

    /**
     * Gap 2: scroll to the pinned **banner**, not the pin editor, and only once it is laid out.
     * The old code captured `pinCard.top` in `onCreate` before `render()` made the banner
     * visible, so the page grew under the fixed offset and the deep link landed on the input.
     * When nothing is pinned the editor is the only sensible anchor, so that is the fallback.
     * A short `post` retry chain tolerates a view that is not measured on the first frame.
     */
    private fun consumePinnedScroll() {
        if (!pendingPinnedScroll || !::scroll.isInitialized || isGone()) return
        val target = if (pinnedBanner.visibility == View.VISIBLE) pinnedBanner else pinCard
        var attempts = 0

        fun scrollWhenLaidOut() {
            target.post {
                if (isGone()) return@post
                if (!target.isLaidOut || target.height == 0) {
                    if (attempts++ < MAX_SCROLL_ATTEMPTS) scrollWhenLaidOut()
                    return@post
                }
                pendingPinnedScroll = false
                scroll.smoothScrollTo(0, target.top)
            }
        }
        scrollWhenLaidOut()
    }

    private fun unpin() {
        runIo {
            runCatching { repos.unpinStatus() }
            runOnUi {
                if (isGone()) return@runOnUi
                WidgetRefresh.requestAll(this@StoriesActivity)
                render()
            }
        }
    }

    private fun storyCard(story: Story, mine: Boolean, partnerName: String): View {
        // Q-26: the story palette ignored the app theme, so dark mode showed glaring light
        // cards. The dark table keeps the same hues at a low value with light text.
        val background = StoryPalettes.background(story.backgroundIndex, palette.isDark)
        val foreground = StoryPalettes.foreground(story.backgroundIndex, palette.isDark)
        val card = ui.vertical(18, background)
        card.background = GradientDrawable().apply {
            cornerRadius = ui.dp(20).toFloat()
            setColor(background)
        }
        card.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = ui.dp(12) }

        val authorName = if (mine) "You" else partnerName
        val header = ui.horizontal()
        header.addView(ui.avatar(authorName, 18, 32))
        header.addView(
            ui.text(authorName, 12f, foreground, medium = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        val remainingMs = (story.expiresAt - System.currentTimeMillis()).coerceAtLeast(0)
        val hours = remainingMs / 3_600_000
        header.addView(ui.text("${hours}h left", 11f, foreground))
        card.addView(header)

        // v3/feature set G2.2: story photos are decoded sampled, off the main thread, and only
        // applied while the card is still attached.
        val photoPath = story.photoUri
        if (!photoPath.isNullOrBlank()) {
            card.addView(ui.space(12))
            val image = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ui.dp(240),
                )
                this.background = GradientDrawable().apply {
                    cornerRadius = ui.dp(16).toFloat()
                    setColor(palette.surfaceAlt)
                }
            }
            card.addView(image)
            runIo {
                val bitmap = ImageDecode.sampled(photoPath, ImageDecode.DETAIL_PX)
                runOnUi {
                    if (isGone() || !image.isAttachedToWindow) {
                        bitmap?.recycle()
                        return@runOnUi
                    }
                    if (bitmap != null) image.setImageBitmap(bitmap)
                }
            }
        }

        if (story.text.isNotBlank()) {
            card.addView(ui.space(14))
            card.addView(ui.text(story.text, 20f, foreground, light = true))
        }
        card.addView(ui.space(10))

        if (!mine) {
            if (story.reaction != null) {
                card.addView(ui.text(getString(R.string.story_reacted, story.reaction ?: ""), 12f, foreground))
            } else {
                val row = ui.horizontal()
                row.addView(ui.text(getString(R.string.story_react), 11f, foreground).apply {
                    setPaddingRelative(0, 0, ui.dp(10), 0)
                })
                reactions.forEach { (emoji, _) ->
                    val target = ui.text(emoji, 18f).apply {
                        gravity = Gravity.CENTER
                        setPadding(ui.dp(6), 0, ui.dp(6), 0)
                        ui.minTarget(this, 48)
                        isClickable = true
                        setOnClickListener {
                            repos.reactToStory(story.id, emoji)
                            render()
                        }
                    }
                    row.addView(target)
                }
                card.addView(row)
            }
        } else {
            card.addView(ui.text(TimeFmt.shortTimestamp(story.createdAt), 11f, foreground))
            // v3: pin one of my own stories as the couple's status (B_content §2.3).
            card.addView(ui.space(6))
            val pinRow = ui.horizontal()
            val isPinned = pinned?.storyId == story.id
            if (isPinned) {
                pinRow.addView(ui.text(getString(R.string.story_pinned), 12f, foreground, medium = true))
                pinRow.addView(ui.hgap(10))
                pinRow.addView(actionLink(getString(R.string.story_unpin), foreground) { unpin() })
            } else {
                pinRow.addView(actionLink(getString(R.string.story_pin), foreground) {
                    pinStory(story)
                })
            }
            card.addView(pinRow)
        }
        return card
    }

    private fun actionLink(label: String, color: Int, onClick: () -> Unit): android.widget.TextView =
        ui.text(label, 12f, color, medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(4), ui.dp(6), ui.dp(4), ui.dp(6))
            ui.minTarget(this, 48)
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun pinStory(story: Story) {
        if (story.text.isBlank()) {
            ui.toast(getString(R.string.story_pin_needs_text))
            return
        }
        runIo {
            val result = repos.pinStatus(story.text, story.id)
            runOnUi {
                if (isGone()) return@runOnUi
                when (result) {
                    is Outcome.Ok -> {
                        ui.toast(getString(R.string.story_pinned))
                        WidgetRefresh.requestAll(this@StoriesActivity)
                        render()
                    }
                    is Outcome.Err -> ui.toast(result.message)
                }
            }
        }
    }

    companion object {
        /** Deep-link extra used by the couple widget ("tap status" zone). */
        const val EXTRA_OPEN = "open"

        /** Value of [EXTRA_OPEN]: scroll to the pinned-status section. */
        const val OPEN_PINNED = "pinned"

        /** How many frames the deep-link scroll waits for the banner to be measured. */
        private const val MAX_SCROLL_ATTEMPTS = 8
    }
}

/**
 * Background treatments for stories; deliberately muted rather than candy-bright.
 * A dark counterpart keeps the same hue family at low value for the in-app dark theme (Q-26).
 */
object StoryPalettes {
    private val backgrounds = intArrayOf(
        0xFFF7E4DC.toInt(),
        0xFFE8EFEA.toInt(),
        0xFF271F1B.toInt(),
        0xFFE4E9F0.toInt(),
        0xFFF3EDE0.toInt(),
    )
    private val foregrounds = intArrayOf(
        0xFF7A3B2B.toInt(),
        0xFF2F4A3A.toInt(),
        0xFFF7E4DC.toInt(),
        0xFF2C3E4C.toInt(),
        0xFF5A4A2F.toInt(),
    )
    private val darkBackgrounds = intArrayOf(
        0xFF3A2A24.toInt(),
        0xFF26302B.toInt(),
        0xFF171210.toInt(),
        0xFF232930.toInt(),
        0xFF302B22.toInt(),
    )
    private val darkForegrounds = intArrayOf(
        0xFFF2D9CE.toInt(),
        0xFFDDEAE0.toInt(),
        0xFFF1E6DE.toInt(),
        0xFFDDE6EC.toInt(),
        0xFFEDE4D2.toInt(),
    )

    fun background(index: Int, dark: Boolean = false): Int {
        val table = if (dark) darkBackgrounds else backgrounds
        return table[index.coerceIn(0, table.size - 1)]
    }

    fun foreground(index: Int, dark: Boolean = false): Int {
        val table = if (dark) darkForegrounds else foregrounds
        return table[index.coerceIn(0, table.size - 1)]
    }

    fun count(): Int = backgrounds.size
}



