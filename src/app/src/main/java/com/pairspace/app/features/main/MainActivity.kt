// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.main

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.data.PinnedStatus
import com.pairspace.app.domain.ActivityKind
import com.pairspace.app.domain.ActivityLabel
import com.pairspace.app.domain.CheckIn
import com.pairspace.app.domain.Couple
import com.pairspace.app.domain.Days
import com.pairspace.app.domain.InboxItem
import com.pairspace.app.domain.LocationPoint
import com.pairspace.app.domain.PartnerPresence
import com.pairspace.app.domain.PlaceAlert
import com.pairspace.app.domain.PresenceSimulator
import com.pairspace.app.domain.TimerFormat
import com.pairspace.app.domain.User
import com.pairspace.app.domain.WeatherSnapshot
import com.pairspace.app.features.chat.ChatActivity
import com.pairspace.app.features.cycle.CycleCareActivity
import com.pairspace.app.features.cycle.CycleTrackerActivity
import com.pairspace.app.features.hub.RoadmapHubActivity
import com.pairspace.app.features.location.LiveTravel
import com.pairspace.app.features.location.LocationHistoryActivity
import com.pairspace.app.features.location.LocationServicesActivity
import com.pairspace.app.features.location.MapStyleStore
import com.pairspace.app.features.location.PlaceAlertActivity
import com.pairspace.app.features.love.LoveMapActivity
import com.pairspace.app.features.memories.AddMemoryActivity
import com.pairspace.app.features.memories.MemoriesActivity
import com.pairspace.app.features.memories.MemoryCalendarActivity
import com.pairspace.app.features.notify.CheckInReminders
import com.pairspace.app.features.onboarding.BindPartnerActivity
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.features.settings.SettingsActivity
import com.pairspace.app.features.stories.StoriesActivity
import com.pairspace.app.features.system.WidgetRefresh
import com.pairspace.app.features.timers.TickerView
import com.pairspace.app.features.timers.TimersActivity
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.MapCanvas
import com.pairspace.app.ui.MapMarker
import com.pairspace.app.ui.MapStyle
import com.pairspace.app.ui.Ui
import java.util.Locale

class MainActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var content: FrameLayout
    private lateinit var tabBar: LinearLayout
    private var tab = Tab.HOME

    /** Bumped on every render; stale async results are dropped (Q-21/Q-27). */
    private var renderGeneration = 0

    /** I-H2: the unread partner count is loaded off the UI thread with the tab snapshot. */
    private var unseenCount = 0

    /**
     * One-shot deep-link target from a widget tap. The companion constants
     * ([EXTRA_OPEN]/[OPEN_CHECKIN]/[OPEN_EXPLORE]) are the widget contract: a tap either focuses
     * the check-in card or opens the roadmap hub once.
     */
    private var pendingOpen: String? = null

    /** Last observed app-lock state: a flip while in the background repaints the widgets (H-4). */
    private var lastAppLockEnabled: Boolean? = null

    private enum class Tab { HOME, LOCATION, CHAT, YOU }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        // H-2/3c: Home shows the pinned status, check-in state and the timer card — install the
        // screenshot detector here too (it self-disables below API 34 and on a FLAG_SECURE
        // window, i.e. while the app lock is on; the helper itself is owned by the security batch).
        ScreenCaptureGuard.install(this)

        if (repos.currentUser() == null) {
            finish()
            return
        }
        providers.ensureNotifications()
        // Q-18: keep the daily reminder alarm in sync with the stored preference.
        CheckInReminders.sync(this)
        // Q-05: restore the selected tab across rotation / process death.
        tab = savedInstanceState?.getString(KEY_TAB)
            ?.let { runCatching { Tab.valueOf(it) }.getOrNull() } ?: Tab.HOME
        // v3/feature set §7-4: the couple widget deep-links into Home ("tap check-in"). The extra name
        // and its value come from the companion constants so the widget can never drift.
        pendingOpen = intent?.getStringExtra(EXTRA_OPEN)
        if (pendingOpen == OPEN_CHECKIN || pendingOpen == OPEN_EXPLORE) {
            tab = Tab.HOME
        }
        lastAppLockEnabled = runCatching { settings.appLockEnabled }.getOrDefault(false)
        // Gap 6: widgets repaint on a fresh Home (this also covers the theme switch, because a
        // palette change recreates the activity through BaseActivity) and after an app-lock flip
        // detected in onResume, instead of waiting for the 30 min platform update.
        WidgetRefresh.requestAll(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.background)
        }
        content = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(10))
            setBackgroundColor(palette.surface)
        }
        root.addView(content)
        root.addView(tabBar)
        setContentView(root)
        renderTab()
        // One-shot Explore hop: the couple widget's slot 7 / a future shortcut lands on Home and
        // opens the hub exactly once. Consuming it after the first render means back returns Home.
        openPendingExplore()
        requestNotificationPermissionIfNeeded()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_TAB, tab.name)
    }

    /** Local notifications are the only delivery channel; ask once on API 33+. */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < 33) return
        if (!notificationsBlocked()) return
        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), RC_NOTIFICATIONS)
    }

    /** Q-18: denial is no longer silent — it is reported and surfaced on Home. */
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == RC_NOTIFICATIONS) {
            if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                renderTab()
            } else {
                ui.toast("Notifications are off — place alerts and check-in reminders will not appear.")
                renderTab()
            }
        }
    }

    private fun notificationsBlocked(): Boolean =
        Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun openNotificationSettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        }.onFailure { ui.toast("Open system settings to allow notifications.") }
    }

    override fun onResume() {
        super.onResume()
        // Gap 6 / H-4: returning from Settings after toggling the app lock must repaint both
        // widgets immediately — otherwise the private pinned status that was hidden before the
        // toggle can stay visible on the home screen until the next periodic update.
        val lockedNow = runCatching { settings.appLockEnabled }.getOrDefault(false)
        if (lastAppLockEnabled != null && lastAppLockEnabled != lockedNow) {
            lastAppLockEnabled = lockedNow
            WidgetRefresh.requestAll(this)
        }
        if (themeChangePending() || isGone()) return
        if (::ui.isInitialized) renderTab()
    }

    /**
     * Widget deep-link re-entry (gap 1): the widget currently launches with `CLEAR_TOP`, so the
     * activity is recreated and [onCreate] consumes the extra. A future launch-mode change (or a
     * tap while this instance is already resumed) would otherwise silently drop the route, which
     * the audit flagged. Re-read the same shared constants and route again.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val open = intent.getStringExtra(EXTRA_OPEN) ?: return
        pendingOpen = open
        if (open == OPEN_CHECKIN || open == OPEN_EXPLORE) tab = Tab.HOME
        if (::ui.isInitialized && !isGone()) {
            renderTab()
            openPendingExplore()
        }
    }

    /**
     * Consumes [OPEN_EXPLORE] once. The value is cleared before the hub starts, so a rotation or a
     * later resume on Home cannot open the hub a second time (same contract as [OPEN_CHECKIN]).
     */
    private fun openPendingExplore() {
        if (pendingOpen != OPEN_EXPLORE) return
        pendingOpen = null
        startActivity(Intent(this, RoadmapHubActivity::class.java))
    }

    // -------------------------------------------------------------- navigation

    private fun renderTab() {
        val generation = ++renderGeneration
        content.removeAllViews()
        val view = when (tab) {
            Tab.HOME -> buildHomeAsync(generation)
            Tab.LOCATION -> buildLocationAsync(generation)
            Tab.CHAT -> buildConversations()
            Tab.YOU -> buildYou()
        }
        content.addView(view)
        renderTabBar()
        refreshUnseen(generation)
    }

    /**
     * I-H2: `renderTabBar()` used to run `unseenFromPartner()` on the UI thread for every render
     * (onCreate, every tab tap and every onResume). It now reads the cached snapshot count and
     * this background pass refreshes it, repainting the badges only when it changed.
     */
    private fun refreshUnseen(generation: Int) {
        runIo {
            val unseen = runCatching { repos.unseenFromPartner() }.getOrDefault(0)
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                if (unseen == unseenCount) return@runOnUi
                unseenCount = unseen
                renderTabBar()
            }
        }
    }

    private fun renderTabBar() {
        tabBar.removeAllViews()
        val items = listOf(
            Tab.HOME to "Home",
            Tab.LOCATION to "Places",
            Tab.CHAT to "Chat",
            Tab.YOU to "You",
        )
        items.forEach { (target, label) ->
            val selected = target == tab
            val unseen = if (target == Tab.CHAT) unseenCount else 0
            val column = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(ui.dp(6), ui.dp(8), ui.dp(6), ui.dp(6))
                minimumHeight = ui.dp(48)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                isClickable = true
                setOnClickListener {
                    if (tab == target) return@setOnClickListener
                    tab = target
                    renderTab()
                }
            }
            val glyph = when (target) {
                Tab.HOME -> "🏠"
                Tab.LOCATION -> "📍"
                Tab.CHAT -> "💬"
                Tab.YOU -> "🙂"
            }
            column.addView(ui.text(glyph, 16f, if (selected) palette.primary else palette.inkFaint))
            column.addView(ui.text(label, 12f, if (selected) palette.primary else palette.inkFaint, medium = selected))
            column.addView(View(this).apply {
                background = if (selected) {
                    android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                        intArrayOf(palette.heroStart, palette.heroEnd),
                    ).apply { cornerRadius = ui.dp(100).toFloat() }
                } else null
                layoutParams = LinearLayout.LayoutParams(ui.dp(26), ui.dp(4)).apply { topMargin = ui.dp(5) }
            })
            if (unseen > 0) {
                column.addView(ui.text("$unseen", 10f, palette.onPrimary, medium = true).apply {
                    gravity = Gravity.CENTER
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(palette.primary)
                    }
                    layoutParams = LinearLayout.LayoutParams(ui.dp(18), ui.dp(18)).apply { topMargin = ui.dp(2) }
                })
            }
            tabBar.addView(column)
        }
    }

    // -------------------------------------------------------------------- home

    /** Everything the Home tab needs, read once on a background thread (Q-07/Q-27). */
    private data class HomeData(
        val user: User?,
        val couple: Couple?,
        val days: Long?,
        val checkIn: CheckIn?,
        val streak: Int,
        val latest: LocationPoint?,
        val inbox: List<InboxItem>,
        val unseen: Int,
    )

    private fun loadHomeData(): HomeData {
        val user = repos.currentUser()
        val couple = repos.currentCouple()
        return HomeData(
            user = user,
            couple = couple,
            days = repos.daysTogether(couple),
            checkIn = repos.todayCheckIn(),
            streak = repos.streak(),
            latest = repos.latestLocation(),
            inbox = repos.inbox.list(3),
            unseen = repos.unseenFromPartner(),
        )
    }

    /**
     * Q-07: the Home render issues a dozen queries (the streak alone is one query per day).
     * They now run as a single background snapshot; the tab paints a placeholder first.
     */
    private fun buildHomeAsync(generation: Int): View {
        val placeholder = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(24))
            addView(ui.body("Loading…"))
        }
        runIo {
            val data = runCatching { loadHomeData() }.getOrNull()
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                content.removeAllViews()
                content.addView(
                    if (data == null) ui.scroll(
                        ui.vertical(0).apply {
                            setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(24))
                            addView(ui.empty("Could not read your data. Try again."))
                            addView(ui.secondaryButton("Retry") { renderTab() })
                        }
                    ) else buildHome(data, generation)
                )
            }
        }
        return ui.scroll(placeholder)
    }

    private fun buildHome(data: HomeData, generation: Int): View {
        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(24))
        }

        val header = ui.horizontal()
        header.addView(
            ui.vertical(0).apply {
                addView(ui.label(TimeFmt.humanDay(System.currentTimeMillis())))
                addView(ui.space(4))
                addView(ui.display("Hi, ${data.user?.nickname ?: "you"}"))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        header.addView(ui.avatar(data.user?.nickname ?: "?", data.user?.avatarHue ?: 12, 44))
        page.addView(header)
        page.addView(ui.space(18))

        if (notificationsBlocked()) {
            page.addView(ui.card(16).apply {
                addView(ui.text("Notifications are off", 15f, palette.ink, medium = true))
                addView(ui.space(4))
                addView(ui.body("Place alerts and check-in reminders cannot appear until you allow notifications."))
                addView(ui.secondaryButton("Open notification settings") { openNotificationSettings() })
            })
        }

        page.addView(buildDaysCard(data.couple, data.days))
        // v3 content: pinned status, live timers, partner distance (all F-owned cards).
        page.addView(buildPinnedCard(generation))
        page.addView(buildTimerCard(data.couple))
        page.addView(buildDistanceCard(data.latest, data.couple))
        page.addView(buildPartnerCard(data.couple))
        val checkInCard = buildCheckInCard(data.checkIn, data.streak)
        page.addView(checkInCard)
        if (pendingOpen == OPEN_CHECKIN) {
            pendingOpen = null
            focusOn(checkInCard)
        }
        page.addView(buildWeatherCard(data.latest, generation))
        page.addView(Colorful.run { ui.coloredSection("Shortcuts", palette.accent4) })

        val grid = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val left = ui.vertical(0).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val right = ui.vertical(0).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        left.addView(shortcut("Chat", "Talk now", "💬", palette.accent2) {
            startActivity(Intent(this, ChatActivity::class.java))
        })
        left.addView(shortcut("Memories", "Keep a moment", "📷", palette.heroEnd) {
            startActivity(Intent(this, MemoriesActivity::class.java))
        })
        right.addView(shortcut("Places", "Share where you are", "📍", palette.primary) {
            tab = Tab.LOCATION
            renderTab()
        })
        right.addView(shortcut("Stories", "One line, 24h", "✨", palette.accent3) {
            startActivity(Intent(this, StoriesActivity::class.java))
        })
        grid.addView(left)
        grid.addView(right)
        page.addView(grid)
        // Roadmap hub entry (C §1.2): one full-width row directly under the shortcut grid, so Home
        // stays a summary instead of becoming a directory of twelve destinations.
        page.addView(ui.row(getString(R.string.hub_entry_home), getString(R.string.hub_entry_home_subtitle)) {
            startActivity(Intent(this, RoadmapHubActivity::class.java))
        })

        // v3 journal / timers / love-map entries (F-owned Home links).
        page.addView(Colorful.run { ui.coloredSection(getString(R.string.home_journal), palette.accent2) })
        page.addView(ui.row(getString(R.string.home_journal), getString(R.string.home_journal_subtitle)) {
            startActivity(Intent(this, MemoriesActivity::class.java))
        })
        page.addView(ui.row(getString(R.string.home_calendar), "") {
            startActivity(Intent(this, MemoryCalendarActivity::class.java))
        })
        page.addView(ui.row(getString(R.string.home_timers), getString(R.string.home_timers_subtitle)) {
            startActivity(TimersActivity.intent(this))
        })
        page.addView(ui.row(getString(R.string.home_love_map), getString(R.string.home_love_map_subtitle)) {
            startActivity(Intent(this, LoveMapActivity::class.java))
        })
        page.addView(ui.row(getString(R.string.home_cycle), getString(R.string.home_cycle_subtitle)) {
            startActivity(Intent(this, CycleTrackerActivity::class.java))
        })

        if (data.inbox.isNotEmpty()) {
            page.addView(Colorful.run { ui.coloredSection("Recent", palette.accent3) })
            data.inbox.forEach { item ->
                val cardView = ui.card(14)
                cardView.addView(ui.text(item.title, 15f, palette.ink, medium = true))
                cardView.addView(ui.space(3))
                cardView.addView(ui.body(com.pairspace.app.domain.InboxText.forDisplay(item.body)))
                cardView.addView(ui.space(4))
                cardView.addView(ui.text(TimeFmt.shortTimestamp(item.createdAt), 11f, palette.inkFaint))
                page.addView(cardView)
            }
        }

        return ui.scroll(page)
    }

    private fun shortcut(title: String, subtitle: String, glyph: String, accent: Int, onClick: () -> Unit): LinearLayout =
        Colorful.run { ui.tintedCard(accent) }.apply {
            val row = ui.horizontal(android.view.Gravity.CENTER_VERTICAL)
            row.addView(Colorful.run { ui.tintedIcon(glyph, accent) })
            val col = ui.vertical(0).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(ui.text(title, 16f, palette.ink, medium = true))
            col.addView(ui.text(subtitle, 12f, palette.inkSoft))
            row.addView(col)
            addView(row)
            isClickable = true
            setOnClickListener { onClick() }
        }

    // ------------------------------------------------- v3 Home cards (F-owned)

    /**
     * Pinned status card (B_content §2.3): the pinned line, when it was pinned, and the two
     * actions. The row is hidden entirely when nothing is pinned, and it is loaded on the io
     * executor so the Home render keeps its single background snapshot (Q-07).
     */
    private fun buildPinnedCard(generation: Int): View {
        val card = ui.card(16)
        val container = ui.vertical(0)
        card.addView(container)
        runIo {
            val pinned = runCatching { repos.pinnedStatus() }.getOrNull()
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                if (!container.isAttachedToWindow) return@runOnUi
                container.removeAllViews()
                if (pinned == null) {
                    card.visibility = View.GONE
                    return@runOnUi
                }
                container.addView(ui.label(getString(R.string.home_pinned_label)))
                container.addView(ui.space(6))
                container.addView(ui.text(pinned.text, 16f, palette.ink))
                container.addView(ui.space(4))
                container.addView(ui.text(TimeFmt.shortTimestamp(pinned.updatedAt), 11f, palette.inkFaint))
                container.addView(ui.space(8))
                val actions = ui.horizontal()
                actions.addView(
                    ui.text(getString(R.string.home_pinned_change), 13f, palette.primary, medium = true).apply {
                        gravity = Gravity.CENTER
                        setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6))
                        ui.minTarget(this, 48)
                        isClickable = true
                        setOnClickListener { changePinnedStatus(pinned.text) }
                    }
                )
                actions.addView(ui.hgap(6))
                actions.addView(
                    ui.text(getString(R.string.home_pinned_unpin), 13f, palette.inkFaint, medium = true).apply {
                        gravity = Gravity.CENTER
                        setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6))
                        ui.minTarget(this, 48)
                        isClickable = true
                        setOnClickListener { unpinStatus() }
                    }
                )
                container.addView(actions)
            }
        }
        return card
    }

    private fun changePinnedStatus(current: String) {
        val input = ui.input(
            getString(R.string.story_pin_hint),
            singleLine = false,
            maxLength = com.pairspace.app.core.Validation.STORY_MAX,
        ).apply { minLines = 2; setText(current) }
        ui.confirmWithView(
            title = getString(R.string.home_pinned_change),
            content = input,
            positive = getString(R.string.save),
            onConfirm = {
                val text = input.text.toString().trim()
                runIo {
                    val result = repos.pinStatus(text, null)
                    runOnUi {
                        if (isGone()) return@runOnUi
                        when (result) {
                            is Outcome.Ok -> {
                                WidgetRefresh.requestAll(this)
                                renderTab()
                            }
                            is Outcome.Err -> ui.toast(result.message)
                        }
                    }
                }
            },
            validate = { input.text.toString().isNotBlank() },
        )
    }

    private fun unpinStatus() {
        runIo {
            runCatching { repos.unpinStatus() }
            runOnUi {
                if (isGone()) return@runOnUi
                // v3 G1.7: both widgets drop the pinned row immediately.
                WidgetRefresh.requestAll(this)
                renderTab()
            }
        }
    }

    /** Compact live relationship timer: per-second count-up + next-anniversary countdown. */
    private fun buildTimerCard(couple: Couple?): View {
        val card = ui.card(16)
        card.addView(ui.label(getString(R.string.timer_together)))
        card.addView(ui.space(6))
        val anniversary = couple?.anniversary
        if (anniversary == null) {
            card.addView(ui.body(getString(R.string.timer_no_anniversary)))
            card.addView(ui.secondaryButton(getString(R.string.home_timer_open)) {
                startActivity(TimersActivity.intent(this))
            })
            return card
        }
        val startMs = TimeFmt.startOfDayMs(anniversary)
        card.addView(
            ticking(26f, palette.primary, light = true) {
                timerClock(startMs, System.currentTimeMillis())
            }
        )
        card.addView(ui.space(4))
        val nextAnniversaryMs = TimeFmt.startOfDayMs(Days.nextAnniversary(anniversary, java.time.LocalDate.now()))
        card.addView(
            ticking(12f, palette.inkSoft) {
                "${TimerFormat.humanCountdown(nextAnniversaryMs, System.currentTimeMillis())} ${getString(R.string.timer_to_go)}"
            }
        )
        card.addView(ui.space(8))
        val row = ui.horizontal()
        row.addView(
            ui.text(getString(R.string.home_timers), 13f, palette.primary, medium = true).apply {
                gravity = Gravity.CENTER
                setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6))
                ui.minTarget(this, 48)
                isClickable = true
                setOnClickListener { startActivity(TimersActivity.intent(this@MainActivity)) }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        row.addView(
            ui.text(getString(R.string.home_timer_add_short), 13f, palette.inkFaint, medium = true).apply {
                gravity = Gravity.CENTER
                setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6))
                ui.minTarget(this, 48)
                isClickable = true
                setOnClickListener { startActivity(TimersActivity.intent(this@MainActivity, add = true)) }
            }
        )
        card.addView(row)
        return card
    }

    /** Compact distance card using E's pure Presence helper (no NaN, unit-formatted). */
    private fun buildDistanceCard(self: LocationPoint?, couple: Couple?): View {
        val card = ui.card(16)
        card.addView(ui.label(getString(R.string.home_distance_label)))
        card.addView(ui.space(6))
        if (couple?.partner == null) {
            card.addView(ui.body(getString(R.string.home_partner_absent)))
            return card
        }
        val now = System.currentTimeMillis()
        val partner = PresenceSimulator.partnerLocation(
            nowMs = now,
            seed = couple.id,
            anchorLatitude = self?.latitude ?: DEFAULT_MAP_LATITUDE,
            anchorLongitude = self?.longitude ?: DEFAULT_MAP_LONGITUDE,
        )
        val meters = PresenceSimulator.safeDistanceMeters(self, partner)
        if (meters == null) {
            card.addView(ui.body(getString(R.string.home_distance_unknown)))
        } else {
            card.addView(
                ui.text(
                    getString(R.string.home_distance, PresenceSimulator.formatDistance(meters)),
                    17f,
                    palette.ink,
                    medium = true,
                )
            )
        }
        card.addView(ui.space(4))
        card.addView(
            ui.text(
                "${ActivityLabel.label(partner.activity)} · ${getString(R.string.home_distance_simulated)}",
                11f,
                palette.inkFaint,
            )
        )
        return card
    }

    /** A self-ticking label; the view stops itself when it leaves the window. */
    private fun ticking(
        sizeSp: Float,
        color: Int,
        medium: Boolean = false,
        light: Boolean = false,
        label: () -> CharSequence,
    ): TickerView = TickerView(this).apply {
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        typeface = Typeface.create(
            when {
                light -> "sans-serif-light"
                medium -> "sans-serif-medium"
                else -> "sans-serif"
            },
            Typeface.NORMAL,
        )
        includeFontPadding = false
        bind(label)
    }

    /** "12 days 04:31:07" — the live count-up shared by Home and the timers screen. */
    private fun timerClock(startMs: Long, nowMs: Long): CharSequence {
        val parts = TimerFormat.countUp(startMs, nowMs)
        return String.format(
            Locale.ROOT,
            "%s %02d:%02d:%02d",
            TimerFormat.dayCountLabel(parts.days),
            parts.hours,
            parts.minutes,
            parts.seconds,
        )
    }

    /** Scrolls [anchor] into view inside the Home ScrollView after layout (widget deep link). */
    private fun focusOn(anchor: View) {
        anchor.post {
            var node: View? = anchor
            while (node != null && node !is android.widget.ScrollView) {
                node = node.parent as? View
            }
            val scroll = node as? android.widget.ScrollView ?: return@post
            if (anchor.isAttachedToWindow) scroll.smoothScrollTo(0, anchor.top)
        }
    }

    private fun buildDaysCard(couple: Couple?, days: Long?): View {
        val heroSoft = android.graphics.Color.argb(
            0xF0,
            android.graphics.Color.red(palette.onHero),
            android.graphics.Color.green(palette.onHero),
            android.graphics.Color.blue(palette.onHero),
        )
        val card = Colorful.run { ui.gradientCard(palette.heroStart, palette.heroEnd) }
        if (days == null) {
            card.addView(ui.text(getString(R.string.home_days_together).uppercase(), 11f, heroSoft, medium = true).apply { letterSpacing = 0.12f })
            card.addView(ui.space(8))
            card.addView(ui.text("—", 52f, palette.onHero, light = true))
            card.addView(ui.text("Add your anniversary to count the days.", 14f, heroSoft))
            return card
        }
        val anniversary = couple?.anniversary
        val topRow = ui.horizontal(android.view.Gravity.CENTER_VERTICAL)
        val left = ui.vertical(0).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        left.addView(
            ui.text(
                (if (days == 1L) getString(R.string.home_day_together) else getString(R.string.home_days_together)).uppercase(),
                11f, heroSoft, medium = true,
            ).apply { letterSpacing = 0.12f }
        )
        left.addView(ui.space(4))
        left.addView(ui.text(days.toString(), 56f, palette.onHero, light = true))
        if (anniversary != null) {
            left.addView(ui.text(getString(R.string.home_since, Days.formatSince(anniversary)), 13f, heroSoft))
        }
        topRow.addView(left)
        if (anniversary != null) {
            val milestone = Days.nextMilestone(days)
            val previous = previousMilestone(days)
            val progress = ((days - previous).toFloat() / (milestone - previous).toFloat()).coerceIn(0f, 1f)
            val ringColumn = ui.vertical(0).apply { gravity = android.view.Gravity.CENTER_HORIZONTAL }
            ringColumn.addView(Colorful.run { ui.ring(progress, palette.onHero, 84, 8, 0x4D) })
            ringColumn.addView(ui.space(4));
            ringColumn.addView(ui.text(Days.milestoneLabel(milestone - days, milestone), 10f, heroSoft))
            topRow.addView(ringColumn)
            card.addView(topRow)
            return card
        }
        card.addView(topRow)
        return card
    }

    private fun previousMilestone(days: Long): Long {
        val milestones = longArrayOf(0, 100, 200, 365, 500, 730, 1000, 1460, 1825, 2555, 3650)
        return milestones.lastOrNull { it <= days } ?: 0
    }

    private fun progressBar(progress: Float): View {
        val track = FrameLayout(this).apply {
            setBackgroundColor(palette.line)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(6))
        }
        val fill = View(this).apply {
            setBackgroundColor(palette.primary)
            layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        track.addView(fill)
        track.post {
            val width = track.width
            if (width > 0) {
                fill.layoutParams = FrameLayout.LayoutParams((width * progress).toInt(), ViewGroup.LayoutParams.MATCH_PARENT)
                fill.requestLayout()
            }
        }
        return track
    }

    private fun buildPartnerCard(couple: Couple?): View {
        val card = ui.card(16)
        val partner = couple?.partner
        if (partner == null) {
            card.addView(ui.label("Partner"))
            card.addView(ui.space(8))
            card.addView(ui.body(getString(R.string.home_partner_absent)))
            card.addView(ui.space(10))
            card.addView(ui.secondaryButton(getString(R.string.home_connect)) {
                startActivity(Intent(this, BindPartnerActivity::class.java))
            })
            return card
        }
        val row = ui.horizontal()
        row.addView(ui.avatar(partner.nickname, partner.avatarHue, 44))
        row.addView(
            ui.vertical(0).apply {
                addView(ui.text(partner.nickname, 17f, palette.ink, medium = true))
                addView(ui.space(3))
                addView(
                    ui.text(
                        when {
                            partner.online -> "Online now"
                            partner.lastSeenMs <= 0L -> "Connected on this device"
                            else -> "Last seen ${TimeFmt.relative(partner.lastSeenMs, System.currentTimeMillis())}"
                        },
                        12f,
                        if (partner.online) palette.success else palette.inkFaint
                    )
                )
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        row.addView(ui.text("Chat", 13f, palette.primary, medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6))
            ui.minTarget(this, 48)
            isClickable = true
            setOnClickListener { startActivity(Intent(this@MainActivity, ChatActivity::class.java)) }
        })
        card.addView(row)
        return card
    }

    private fun buildCheckInCard(checkIn: CheckIn?, streak: Int): View {
        val card = ui.card(18)
        card.addView(ui.label(getString(R.string.home_checkin_title)))
        card.addView(ui.space(8))
        if (checkIn != null) {
            card.addView(ui.text(getString(R.string.home_checkin_done), 18f, palette.success, medium = true))
            card.addView(ui.space(4))
            card.addView(ui.body(if (streak > 1) getString(R.string.home_streak, streak) else "Come back tomorrow to start a streak."))
        } else {
            card.addView(ui.body(getString(R.string.home_checkin_prompt)))
            card.addView(ui.space(10))
            // Multiple rapid taps used to race the check-in insert; one flight at a time.
            card.addView(ui.submitButton("Check in") { release ->
                runIo {
                    val result = repos.checkInToday()
                    runOnUi {
                        if (isGone()) return@runOnUi
                        when (result) {
                            is Outcome.Ok -> {
                                ui.toast("Checked in.")
                                // Gap 6: the days-only refresh left the couple widget's update
                                // row stale for up to 30 min after the widget's own check-in
                                // deep link, so both providers are refreshed together now.
                                WidgetRefresh.requestAll(this)
                                renderTab()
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
        return card
    }

    private fun buildWeatherCard(point: LocationPoint?, generation: Int): View {
        val card = ui.card(18)
        card.addView(ui.label(getString(R.string.home_weather)))
        card.addView(ui.space(8))
        val container = ui.vertical(0)
        card.addView(container)
        if (point == null && providers.weather.id != "mock") {
            container.addView(ui.body("Share a location first, or switch the weather provider to the offline sample."))
            return card
        }
        container.addView(ui.body("Reading…"))
        val latitude = point?.latitude ?: 0.0
        val longitude = point?.longitude ?: 0.0
        val label = point?.let { "Your last shared point" } ?: "Sample location"
        runIo {
            val result = providers.weather.current(latitude, longitude, label)
            runOnUi {
                // Q-21/Q-27: ignore results from a render that has already been replaced.
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                if (!container.isAttachedToWindow) return@runOnUi
                container.removeAllViews()
                when (result) {
                    is Outcome.Ok -> {
                        val weather: WeatherSnapshot = result.value
                        val row = ui.horizontal()
                        row.addView(ui.text("${weather.temperatureC}°", 34f, palette.ink, light = true))
                        row.addView(ui.hgap(12))
                        row.addView(
                            ui.vertical(0).apply {
                                addView(ui.text(weather.label, 15f, palette.ink, medium = true))
                                addView(ui.space(3))
                                addView(ui.text(weather.locationLabel, 12f, palette.inkFaint))
                            },
                            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        )
                        container.addView(row)
                        if (providers.weather.id == "mock") {
                            container.addView(ui.space(6))
                            container.addView(ui.text("Offline sample — configure a weather provider in settings.", 11f, palette.inkFaint))
                        }
                    }
                    is Outcome.Err -> {
                        container.addView(ui.body("Weather is unavailable: ${result.message}"))
                        container.addView(ui.space(8))
                        container.addView(ui.secondaryButton("Open provider settings") {
                            startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
                        })
                    }
                }
            }
        }
        return card
    }

    // ---------------------------------------------------------------- location

    /** I-H2: everything the Places tab renders, read once on the io executor. */
    private data class PlacesData(
        val couple: Couple?,
        val places: List<PlaceAlert>,
        val latest: LocationPoint?,
        val pointCount: Int,
        val tripCount: Int,
        val latestActivity: String?,
    )

    private fun loadPlacesData(): PlacesData {
        val couple = repos.currentCouple()
        return PlacesData(
            couple = couple,
            places = repos.places.list(),
            latest = repos.latestLocation(),
            pointCount = repos.locations.count(),
            tripCount = repos.loveMapTrips().size,
            latestActivity = repos.latestActivity(),
        )
    }

    /**
     * I-H2: the Places tab used to build synchronously with seven database queries on the UI
     * thread (and on every `onResume`). It now paints the "Loading…" placeholder first, reads a
     * single snapshot on [runIo], and renders it on the UI thread guarded by [renderGeneration]
     * — the same pattern as [buildHomeAsync]. Strings and rows are unchanged.
     */
    private fun buildLocationAsync(generation: Int): View {
        val placeholder = ui.vertical(0).apply {
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(24))
            addView(ui.topBar(getString(R.string.location_title)))
            addView(ui.space(6))
            addView(ui.body("Loading…"))
        }
        runIo {
            val data = runCatching { loadPlacesData() }.getOrNull()
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                content.removeAllViews()
                content.addView(
                    if (data == null) {
                        ui.scroll(ui.vertical(0).apply {
                            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(24))
                            addView(ui.topBar(getString(R.string.location_title)))
                            addView(ui.space(6))
                            addView(ui.empty("Could not read your places. Try again."))
                            addView(ui.secondaryButton("Retry") { renderTab() })
                        })
                    } else {
                        buildLocation(data)
                    }
                )
            }
        }
        return ui.scroll(placeholder)
    }

    private fun buildLocation(data: PlacesData): View {
        val page = ui.vertical(0).apply {
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(24))
        }
        page.addView(ui.topBar(getString(R.string.location_title)))
        page.addView(ui.space(6))

        val mapStyleStore = providers.mapStyles
        val couple = data.couple
        val partner = couple?.partner
        val partnerName = partner?.nickname ?: "Partner"
        val seed = couple?.id ?: partner?.id ?: "local-demo"
        val places = data.places
        val initialLatest = data.latest
        var latest = initialLatest
        val anchorLatitude = initialLatest?.latitude ?: DEFAULT_MAP_LATITUDE
        val anchorLongitude = initialLatest?.longitude ?: DEFAULT_MAP_LONGITUDE

        /**
         * Gap 4: the deterministic partner fix is now the continuous demo route, so every
         * Live-Travel tick (and any manual repaint) really moves the marker. The old 90 s
         * bucketed drift is kept in [PresenceSimulator.partnerLocation] for the static cards and
         * its unit tests; the route is bucketed only for `updatedAtMs`.
         */
        fun presenceAt(nowMs: Long, self: LocationPoint?): PartnerPresence =
            PresenceSimulator.routePosition(
                nowMs,
                seed,
                self?.latitude ?: anchorLatitude,
                self?.longitude ?: anchorLongitude,
                mapStyleStore.liveIntervalMs,
            )

        fun markersFor(presence: PartnerPresence, self: LocationPoint?): List<MapMarker> = buildList {
            self?.let { add(MapMarker(it.latitude, it.longitude, palette.primary, "You")) }
            places.forEach { add(MapMarker(it.latitude, it.longitude, palette.sky, it.name)) }
            if (partner != null) {
                add(MapMarker(presence.latitude, presence.longitude, palette.accent, partnerName, presence.activity))
            }
        }

        val map = MapCanvas(this).apply {
            tileProvider = providers.map
            // v3: Standard/Satellite switch; the offline grid fallback is unchanged.
            styleProvider = mapStyleStore.accessor()
            mapStyle = mapStyleStore.style
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(260))
            setBackgroundColor(palette.surfaceAlt)
        }
        if (latest != null) {
            map.setCenter(latest.latitude, latest.longitude)
            map.setZoom(14)
        } else {
            map.setZoom(11)
        }
        map.setMarkers(markersFor(presenceAt(System.currentTimeMillis(), latest), latest))
        map.onMapTap = { lat, lon -> ui.toast("Pin: %.4f, %.4f".format(lat, lon)) }
        page.addView(map)

        // Gap 3: the Standard/Satellite switch used to live only inside Love Map, so the style
        // could not be changed from the main Places tab at all. Same [MapStyleStore] wiring as
        // LoveMapActivity: persist the choice, flip the canvas (it evicts the tile cache and
        // refetches) and update the "not configured" hint for the newly selected style.
        val styleRow = ui.horizontal()
        page.addView(ui.space(8))
        page.addView(styleRow)
        val unconfiguredHint = ui.text(getString(R.string.location_map_unconfigured), 11f, palette.inkFaint)
        page.addView(unconfiguredHint)

        fun styleLabel(style: MapStyle): String = when (style) {
            MapStyle.STANDARD -> "Standard"
            MapStyle.SATELLITE -> "Satellite"
        }

        fun renderStyleChips() {
            styleRow.removeAllViews()
            MapStyle.entries.forEach { style ->
                styleRow.addView(
                    ui.chip(styleLabel(style), mapStyleStore.style == style) {
                        mapStyleStore.style = style
                        map.mapStyle = style
                        renderStyleChips()
                        unconfiguredHint.visibility =
                            if (mapStyleStore.provider(style).isConfigured()) View.GONE else View.VISIBLE
                    }
                )
            }
        }
        unconfiguredHint.visibility =
            if (mapStyleStore.provider(mapStyleStore.style).isConfigured()) View.GONE else View.VISIBLE
        renderStyleChips()

        page.addView(ui.space(14))

        // ---- distance card (F1): self's last fix vs the deterministic demo partner presence
        val distanceCard = ui.card(18)
        distanceCard.addView(ui.label("Distance to partner"))
        distanceCard.addView(ui.space(6))
        val distanceValue = ui.text("—", 34f, palette.primary, light = true)
        val distanceMeta = ui.text("", 12f, palette.inkFaint)
        distanceCard.addView(distanceValue)
        distanceCard.addView(ui.space(4))
        distanceCard.addView(distanceMeta)

        fun renderDistance() {
            val nowMs = System.currentTimeMillis()
            // I-H2: rendered from the loaded snapshot — no SQLite read on the UI thread.
            val self = latest
            val presence = presenceAt(nowMs, self)
            map.setMarkers(markersFor(presence, self))
            when {
                partner == null -> {
                    distanceValue.text = "—"
                    distanceMeta.text = "Connect a partner to see how far apart you are."
                }
                // Privacy: the demo partner position is never shown as a distance while the
                // user's own sharing is off (reciprocity, not just a label).
                !settings.locationSharing -> {
                    distanceValue.text = "Hidden"
                    distanceMeta.text = "Sharing is off — distance hidden."
                }
                self == null -> {
                    distanceValue.text = "—"
                    distanceMeta.text = getString(R.string.home_distance_unknown)
                }
                else -> {
                    val meters = PresenceSimulator.safeDistanceMeters(self, presence)
                    if (meters == null) {
                        distanceValue.text = "—"
                        distanceMeta.text = "Distance unavailable."
                    } else {
                        distanceValue.text = PresenceSimulator.formatDistance(meters)
                        distanceMeta.text = buildString {
                            append(partnerName)
                            append(" · ")
                            append(ActivityLabel.label(presence.activity))
                            append(" · ")
                            append(TimeFmt.relative(presence.updatedAtMs, nowMs))
                            append(" · simulated demo position")
                        }
                    }
                }
            }
        }
        /** I-H2: the manual refresh re-reads the self fix off the UI thread, then repaints. */
        fun refreshDistanceAsync() {
            runIo {
                val fresh = runCatching { repos.latestLocation() }.getOrNull()
                runOnUi {
                    if (isGone() || themeChangePending() || !map.isAttachedToWindow) return@runOnUi
                    latest = fresh
                    renderDistance()
                }
            }
        }
        distanceCard.addView(ui.secondaryButton("Refresh distance") { refreshDistanceAsync() })
        page.addView(distanceCard)

        // ---- live travel (F3 + gap 4): periodic refresh with a persisted cadence
        val liveCard = ui.card(16)
        val liveSubtitle = ui.text("", 12f, palette.inkFaint)
        val liveRow = ui.horizontal()
        liveRow.addView(
            ui.vertical(0).apply {
                addView(ui.text("Live travel", 16f, palette.ink, medium = true))
                addView(ui.space(3))
                addView(liveSubtitle)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        val liveSwitch = Switch(this).apply { isChecked = mapStyleStore.liveTravel }
        liveRow.addView(liveSwitch)
        liveCard.addView(liveRow)
        liveCard.addView(ui.space(8))
        val cadenceRow = ui.horizontal()
        liveCard.addView(cadenceRow)
        page.addView(liveCard)

        // Bound to the canvas: pauses when the window is hidden and stops on detach, so the tab
        // can own its own refresh loop without touching the activity lifecycle. The cadence is
        // fixed per instance, so changing it refreshes the ticker instead of mutating it.
        var liveTravel: LiveTravel? = null

        fun restartLiveTravel() {
            liveTravel?.release()
            liveTravel = null
            if (!mapStyleStore.liveTravel) return
            liveTravel = LiveTravel(
                anchor = map,
                intervalMs = mapStyleStore.liveIntervalMs,
                onTick = { refreshDistanceAsync() },
            ).also { it.start() }
        }

        fun renderLiveTravel() {
            val live = mapStyleStore.liveTravel
            liveSubtitle.text = if (live) {
                "Refreshes the partner position every ${mapStyleStore.liveIntervalMs / 1000} s"
            } else {
                "Manual refresh"
            }
            if (liveSwitch.isChecked != live) liveSwitch.isChecked = live
            cadenceRow.removeAllViews()
            MapStyleStore.LIVE_INTERVALS_MS.forEach { intervalMs ->
                cadenceRow.addView(
                    ui.chip(MapStyleStore.intervalLabel(intervalMs), live && mapStyleStore.liveIntervalMs == intervalMs) {
                        mapStyleStore.liveIntervalMs = intervalMs
                        mapStyleStore.liveTravel = true
                        restartLiveTravel()
                        renderLiveTravel()
                        renderDistance()
                    }
                )
            }
            cadenceRow.addView(ui.chip("Manual", !live) {
                mapStyleStore.liveTravel = false
                restartLiveTravel()
                renderLiveTravel()
                renderDistance()
            })
        }

        liveSwitch.setOnCheckedChangeListener { _, checked ->
            mapStyleStore.liveTravel = checked
            restartLiveTravel()
            renderLiveTravel()
            renderDistance()
        }
        restartLiveTravel()
        renderLiveTravel()
        renderDistance()

        val shareCard = ui.card(16)
        val row = ui.horizontal()
        row.addView(
            ui.vertical(0).apply {
                addView(ui.text(getString(R.string.location_share_toggle), 16f, palette.ink, medium = true))
                addView(ui.space(3))
                addView(ui.text(
                    if (settings.locationSharing) getString(R.string.location_sharing_on) else getString(R.string.location_sharing_off),
                    12f, palette.inkFaint
                ))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        row.addView(Switch(this).apply {
            isChecked = settings.locationSharing
            setOnCheckedChangeListener { _, checked ->
                settings.locationSharing = checked
                renderTab()
            }
        })
        shareCard.addView(row)
        page.addView(shareCard)

        if (initialLatest != null) {
            val info = ui.card(16)
            info.addView(ui.label("Last shared"))
            info.addView(ui.space(6))
            info.addView(ui.text("${"%.4f".format(initialLatest.latitude)}, ${"%.4f".format(initialLatest.longitude)}", 16f, palette.ink, medium = true))
            info.addView(ui.space(4))
            info.addView(ui.text(getString(R.string.location_last_seen, TimeFmt.relative(initialLatest.createdAt, System.currentTimeMillis())), 12f, palette.inkFaint))
            page.addView(info)
        } else {
            page.addView(ui.card(16).apply { addView(ui.body(getString(R.string.location_no_points))) })
        }

        page.addView(ui.secondaryButton("Share my place now") {
            startActivity(Intent(this, LocationServicesActivity::class.java))
        })
        page.addView(ui.row(getString(R.string.location_place_alerts), "${places.size} saved") {
            startActivity(Intent(this, PlaceAlertActivity::class.java))
        })
        page.addView(ui.divider())
        page.addView(ui.row(getString(R.string.location_history), "${data.pointCount} points") {
            startActivity(Intent(this, LocationHistoryActivity::class.java))
        })

        // ---- v3 rows: Love Map + activity status
        page.addView(ui.divider())
        page.addView(ui.row("Love Map", "${data.tripCount} trips · trail and map styles") {
            startActivity(Intent(this, LoveMapActivity::class.java))
        })
        val lastActivity = ActivityLabel.fromName(data.latestActivity)
        page.addView(ui.row(
            "Activity status",
            if (lastActivity == ActivityKind.UNKNOWN) {
                "Not recorded yet — detect it while you save a place"
            } else {
                "${ActivityLabel.label(lastActivity)} · last recorded"
            },
        ) {
            startActivity(Intent(this, LocationServicesActivity::class.java))
        })
        return ui.scroll(page)
    }

    // -------------------------------------------------------------------- chat

    private fun buildConversations(): View {
        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(16), ui.dp(20), ui.dp(24))
        }
        page.addView(ui.display("Chat"))
        page.addView(ui.space(4))
        page.addView(ui.body("Everything is stored on this device."))
        page.addView(ui.space(16))

        val couple = repos.currentCouple()
        val partner = couple?.partner
        if (partner == null) {
            page.addView(ui.card(18).apply {
                addView(ui.body("Connect a partner to start a conversation."))
                addView(ui.space(10))
                addView(ui.secondaryButton(getString(R.string.home_connect)) {
                    startActivity(Intent(this@MainActivity, BindPartnerActivity::class.java))
                })
            })
            return ui.scroll(page)
        }
        val threadId = repos.threadId()
        val last = repos.messages.latest(threadId)
        // I-H2: the badge count comes from the background snapshot, not a UI-thread query.
        val unseen = unseenCount
        val card = ui.card(16).apply {
            val row = ui.horizontal()
            row.addView(ui.avatar(partner.nickname, partner.avatarHue, 48))
            val column = ui.vertical(0)
            column.addView(ui.text(partner.nickname, 17f, palette.ink, medium = true))
            column.addView(ui.space(4))
            column.addView(ui.text(
                last?.let { com.pairspace.app.domain.ChatRules.preview(it) } ?: "No messages yet",
                13f, palette.inkSoft
            ))
            row.addView(column, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (unseen > 0) {
                row.addView(ui.text("$unseen", 12f, palette.onPrimary, medium = true).apply {
                    gravity = Gravity.CENTER
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(palette.primary)
                    }
                    layoutParams = LinearLayout.LayoutParams(ui.dp(24), ui.dp(24))
                })
            }
            addView(row)
            isClickable = true
            setOnClickListener { startActivity(Intent(this@MainActivity, ChatActivity::class.java)) }
        }
        page.addView(card)
        page.addView(ui.text(getString(R.string.chat_mock_notice), 11f, palette.inkFaint))
        page.addView(ui.space(14))
        page.addView(ui.secondaryButton(getString(R.string.chat_send)) {
            startActivity(Intent(this@MainActivity, ChatActivity::class.java))
        })
        page.addView(ui.ghostButton(getString(R.string.chat_menu_clear)) {
            ui.confirm("Clear conversation", getString(R.string.chat_clear_confirm), "Clear") {
                repos.messages.clear(threadId)
                renderTab()
            }
        })
        return ui.scroll(page)
    }

    // --------------------------------------------------------------------- you

    private fun buildYou(): View {
        val user = repos.currentUser()
        val couple = repos.currentCouple()
        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(16), ui.dp(20), ui.dp(24))
        }
        page.addView(ui.display("You"))
        page.addView(ui.space(16))

        val header = ui.card(18)
        val row = ui.horizontal()
        row.addView(ui.avatar(user?.nickname ?: "?", user?.avatarHue ?: 12, 60))
        row.addView(
            ui.vertical(0).apply {
                addView(ui.text(user?.nickname ?: "Guest", 19f, palette.ink, medium = true))
                addView(ui.space(4))
                addView(ui.text(user?.email ?: "", 12f, palette.inkFaint))
                if (!user?.bio.isNullOrBlank()) {
                    addView(ui.space(6))
                    addView(ui.body(user?.bio ?: ""))
                }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        header.addView(row)
        page.addView(header)

        val days = repos.daysTogether(couple)
        val rel = ui.card(16)
        rel.addView(ui.label("Relationship"))
        rel.addView(ui.space(6))
        rel.addView(ui.text(
            if (couple?.partner != null) "Connected to ${couple.partner.nickname}" else "Not connected",
            15f, palette.ink, medium = true
        ))
        if (days != null) rel.addView(ui.text(Days.dayCountLabel(days), 13f, palette.inkSoft))
        rel.addView(ui.space(10))
        rel.addView(ui.secondaryButton(if (couple?.partner != null) "Disconnect partner" else "Connect partner") {
            if (couple?.partner != null) {
                ui.confirm("Disconnect", "Disconnect from ${couple.partner.nickname}? Messages stay on this device.", "Disconnect") {
                    repos.unbindPartner()
                    renderTab()
                }
            } else {
                startActivity(Intent(this, BindPartnerActivity::class.java))
            }
        })
        page.addView(rel)

        // v3 content links (F-owned "You" additions).
        page.addView(ui.row(getString(R.string.hub_entry_home), getString(R.string.hub_entry_home_subtitle)) {
            startActivity(Intent(this, RoadmapHubActivity::class.java))
        })
        page.addView(ui.row(getString(R.string.home_timers), getString(R.string.home_timers_subtitle)) {
            startActivity(TimersActivity.intent(this))
        })
        page.addView(ui.row(getString(R.string.home_journal), getString(R.string.home_journal_subtitle)) {
            startActivity(Intent(this, MemoriesActivity::class.java))
        })
        page.addView(ui.row(getString(R.string.home_calendar), "") {
            startActivity(Intent(this, MemoryCalendarActivity::class.java))
        })
        page.addView(ui.row(getString(R.string.home_love_map), getString(R.string.home_love_map_subtitle)) {
            startActivity(Intent(this, LoveMapActivity::class.java))
        })
        page.addView(ui.row(getString(R.string.home_cycle), getString(R.string.home_cycle_subtitle)) {
            startActivity(Intent(this, CycleTrackerActivity::class.java))
        })
        page.addView(ui.row(getString(R.string.home_cycle_care), getString(R.string.home_cycle_care_subtitle)) {
            startActivity(Intent(this, CycleCareActivity::class.java))
        })

        page.addView(ui.divider())
        page.addView(ui.row(getString(R.string.settings_edit_profile), user?.email ?: "") {
            startActivity(Intent(this, SettingsActivity::class.java))
        })
        page.addView(ui.row(getString(R.string.settings_providers), settings.backendMode.name.lowercase()) {
            startActivity(Intent(this, SettingsActivity::class.java))
        })
        page.addView(ui.row(getString(R.string.settings_about), "") {
            startActivity(Intent(this, SettingsActivity::class.java))
        })
        page.addView(ui.space(16))
        page.addView(ui.ghostButton(getString(R.string.settings_signout)) {
            repos.signOut()
            finishAffinity()
        })
        page.addView(ui.space(10))
        page.addView(ui.text(getString(R.string.settings_ads_note), 11f, palette.inkFaint))
        return ui.scroll(page)
    }

    // Not `private`: F's CoupleWidgetProvider reads the two deep-link constants below by
    // qualified name (`MainActivity.EXTRA_OPEN`). Nothing else here is used outside this file.
    companion object {
        private const val KEY_TAB = "main_selected_tab"
        private const val RC_NOTIFICATIONS = 7_301

        /** Same anchor as [MapCanvas]'s default, used when no self fix exists yet. */
        private const val DEFAULT_MAP_LATITUDE = 48.8566
        private const val DEFAULT_MAP_LONGITUDE = 2.3522

        // ---- widget deep-link contract (read by F's CoupleWidgetProvider; no behaviour here).
        // The extras are pure routing constants: the widget builds `Intent(MainActivity)` with
        // EXTRA_OPEN = OPEN_CHECKIN so a tap lands on the check-in surface, or
        // EXTRA_OPEN = OPEN_EXPLORE for the hub (slot 7). Both are consumed once by this activity.
        const val EXTRA_OPEN = "extra_open"
        const val OPEN_CHECKIN = "open_checkin"
        const val OPEN_EXPLORE = "open_explore"
    }
}









