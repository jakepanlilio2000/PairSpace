// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import android.widget.RemoteViews
import com.pairspace.app.App
import com.pairspace.app.R
import com.pairspace.app.core.Logx
import com.pairspace.app.data.PinnedStatus
import com.pairspace.app.domain.ChatRules
import com.pairspace.app.domain.Days
import com.pairspace.app.domain.Story
import com.pairspace.app.domain.WidgetLayoutVariant
import com.pairspace.app.domain.WidgetRedaction
import com.pairspace.app.domain.WidgetSizeBucket
import com.pairspace.app.features.chat.ChatActivity
import com.pairspace.app.features.main.MainActivity
import com.pairspace.app.features.stories.StoriesActivity
import com.pairspace.app.features.timers.TimersActivity
import com.pairspace.app.ui.Palette
import com.pairspace.app.ui.Palettes
import com.pairspace.app.ui.ThemeManager
import java.time.LocalDate

/**
 * Second home-screen widget (v3 feature set): connection state, time together, the partner's latest
 * update and the pinned status, with one deep link per zone.
 *
 * Design rules (see REA_ANALYSIS/feature set/B_content.md §1.3):
 * * No collection-view service and no content-URI/`<provider>` image path — the only image is a
 *   small avatar bitmap produced here with `Canvas` and pushed with `setImageViewBitmap`
 *   (recycled after the update, and **never built** while the app lock is on).
 * * All database reads run on [App]'s io executor; the receiver finishes its `goAsync()` ticket
 *   in a `finally`, so a failure can never leak the broadcast.
 * * Every row degrades on its own (`runCatching`), so a missing couple/pinned row/partner shows a
 *   readable fallback instead of an empty widget or a crash.
 * * Colours are applied from the in-app palette, so the widget follows light/dark like the app.
 *
 * v6 phase 1 (C §3.1–§3.7): a small host box repaints the compact text-only layout
 * (`WidgetSizeBucket`), the lock-on surface shows neutral labels only (`WidgetRedaction`) and
 * slot 7 is the new "Explore" deep link into [MainActivity] (`EXTRA_OPEN`).
 */
class CoupleWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        // Q-20/SEC-12: only ids the system associates with THIS component are honoured, so a
        // spoofed EXTRA_APPWIDGET_IDS cannot drive a foreign widget.
        val targets = appWidgetIds.filter { it in managedIds(context, manager) }
        if (targets.isEmpty()) return
        val app = context.applicationContext as? App ?: return
        val pending = goAsync()
        try {
            app.io.execute {
                var avatar: Bitmap? = null
                try {
                    val locked = runCatching { app.settings.appLockEnabled }.getOrDefault(false)
                    val variants = targets.associateWith { variantFor(manager, it) }
                    val snapshot = readSnapshot(app, includeUserText = !locked)
                    val palette = runCatching { ThemeManager.palette(app) }.getOrDefault(Palettes.light)
                    // The avatar is only generated for a FULL, unlocked surface (perf + privacy).
                    avatar = if (
                        !locked && variants.values.any { it == WidgetLayoutVariant.FULL }
                    ) {
                        avatarBitmap(snapshot.partnerName, snapshot.partnerHue)
                    } else {
                        null
                    }
                    targets.forEach { id ->
                        val variant = variants[id] ?: WidgetLayoutVariant.FULL
                        runCatching {
                            manager.updateAppWidget(
                                id,
                                buildViews(app, context, id, snapshot, palette, avatar, locked, variant),
                            )
                        }.onFailure { Logx.w("Could not update the couple widget $id", it) }
                    }
                } catch (t: Throwable) {
                    Logx.w("Couple widget update failed", t)
                } finally {
                    avatar?.recycle()
                    pending.finish()
                }
            }
        } catch (t: Throwable) {
            Logx.w("Could not schedule a couple widget update", t)
            pending.finish()
        }
    }

    /** Resize: repaint only the widget whose options changed (and switch size bucket). */
    override fun onAppWidgetOptionsChanged(
        context: Context,
        manager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: android.os.Bundle?,
    ) {
        val app = context.applicationContext as? App ?: return
        val pending = goAsync()
        try {
            app.io.execute {
                var avatar: Bitmap? = null
                try {
                    if (appWidgetId !in managedIds(context, manager)) return@execute
                    val locked = runCatching { app.settings.appLockEnabled }.getOrDefault(false)
                    val variant = variantFor(manager, appWidgetId)
                    val snapshot = readSnapshot(app, includeUserText = !locked)
                    val palette = runCatching { ThemeManager.palette(app) }.getOrDefault(Palettes.light)
                    avatar = if (
                        !locked && variant == WidgetLayoutVariant.FULL
                    ) {
                        avatarBitmap(snapshot.partnerName, snapshot.partnerHue)
                    } else {
                        null
                    }
                    manager.updateAppWidget(
                        appWidgetId,
                        buildViews(app, context, appWidgetId, snapshot, palette, avatar, locked, variant),
                    )
                } catch (t: Throwable) {
                    Logx.w("Couple widget resize failed", t)
                } finally {
                    avatar?.recycle()
                    pending.finish()
                }
            }
        } catch (t: Throwable) {
            Logx.w("Could not schedule a couple widget resize", t)
            pending.finish()
        }
    }

    override fun onEnabled(context: Context) {
        requestUpdate(context)
    }

    /**
     * Nothing is cached per id (the next update re-reads the store), but the slot intents of the
     * removed instance are cancelled so a stale deep link cannot survive it.
     */
    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            cancelPending(context, id, SLOT_HOME, homeIntent(context))
            cancelPending(context, id, SLOT_TIMERS, timersIntent(context))
            cancelPending(context, id, SLOT_STORY, storyIntent(context))
            cancelPending(context, id, SLOT_CHECKIN, checkInIntent(context))
            cancelPending(context, id, SLOT_STATUS, statusIntent(context))
            cancelPending(context, id, SLOT_SINCE, timersIntent(context))
            cancelPending(context, id, SLOT_PARTNER, chatIntent(context))
            cancelPending(context, id, SLOT_EXPLORE, exploreIntent(context))
        }
        Logx.d("Couple widget removed: ${appWidgetIds.joinToString()}")
    }

    /** Small host box → compact, text-only layout; missing options mean FULL (pre-v6 behaviour). */
    private fun variantFor(manager: AppWidgetManager, appWidgetId: Int): WidgetLayoutVariant {
        val options = runCatching { manager.getAppWidgetOptions(appWidgetId) }.getOrNull()
        val width = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH) ?: 0
        val height = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT) ?: 0
        return WidgetSizeBucket.variantFor(width, height)
    }

    // ----------------------------------------------------------------- data snapshot

    /**
     * Everything the widget renders, read once per broadcast on the io executor.
     * [updateText] prefers the pinned status, then a partner story, then the last message from
     * the partner (the demo backend only writes partner-authored messages, see B_content §1.4.4).
     *
     * [includeUserText] is false while the app lock is on: no pinned/story/message prose is even
     * decrypted for the neutral surface. `pinnedPresent` lets the locked layout keep the zone
     * visible without reading its text.
     */
    private data class Snapshot(
        val bound: Boolean,
        val partnerName: String?,
        val partnerHue: Int,
        val days: Long?,
        val anniversary: LocalDate?,
        val updateText: String?,
        val pinned: PinnedStatus?,
        val pinnedPresent: Boolean,
    )

    private fun readSnapshot(app: App, includeUserText: Boolean): Snapshot {
        val repos = app.repos
        val couple = runCatching { repos.currentCouple() }.getOrNull()
        val partner = couple?.partner
        val days = runCatching { repos.daysTogether(couple) }.getOrNull()
        val pinned = if (includeUserText) runCatching { repos.pinnedStatus() }.getOrNull() else null
        val pinnedPresent = runCatching { repos.pins.exists() }.getOrDefault(false)
        val partnerStory = if (!includeUserText) null else runCatching {
            if (partner == null) null
            else repos.activeStories().firstOrNull { it.authorId == partner.id }
        }.getOrNull()
        val lastMessage = if (!includeUserText) null else runCatching {
            if (couple == null || partner == null) null
            else repos.messages.thread(couple.id).lastOrNull {
                it.senderId == partner.id && it.kind != com.pairspace.app.domain.MessageKind.SYSTEM
            }
        }.getOrNull()
        val update = pinned?.text
            ?: partnerStory?.let { storyText(it) }
            ?: lastMessage?.let { ChatRules.preview(it) }
        return Snapshot(
            bound = partner != null,
            partnerName = partner?.nickname,
            partnerHue = partner?.avatarHue ?: 12,
            days = days,
            anniversary = couple?.anniversary,
            updateText = update?.takeIf { it.isNotBlank() },
            pinned = pinned,
            pinnedPresent = pinnedPresent,
        )
    }

    private fun storyText(story: Story): String =
        story.text.ifBlank { "Shared a photo" }

    // -------------------------------------------------------------------- rendering

    private fun buildViews(
        app: App,
        context: Context,
        id: Int,
        snapshot: Snapshot,
        palette: Palette,
        avatar: Bitmap?,
        locked: Boolean,
        variant: WidgetLayoutVariant,
    ): RemoteViews {
        val compact = variant == WidgetLayoutVariant.COMPACT
        val privateLabel = context.getString(R.string.widget_private)
        val dayLabel = when {
            locked -> privateLabel
            snapshot.days == null -> context.getString(R.string.widget_days_none)
            // I-M2: day 1 is "1 day", not "1 days".
            snapshot.days == 1L -> context.getString(R.string.widget_days_format_one, snapshot.days)
            else -> context.getString(R.string.widget_days_format, snapshot.days)
        }
        if (compact) return buildCompact(context, id, palette, dayLabel, locked, privateLabel)

        val views = RemoteViews(context.packageName, R.layout.widget_couple)

        // Palette-driven colours (equivalent to a values-night override, without one).
        views.setInt(R.id.widget_root, "setBackgroundColor", palette.surface)
        views.setInt(R.id.widget_days, "setTextColor", palette.primary)
        views.setInt(R.id.widget_since, "setTextColor", palette.inkFaint)
        views.setInt(R.id.widget_status, "setTextColor", palette.ink)
        views.setInt(R.id.widget_update, "setTextColor", palette.inkSoft)
        views.setInt(R.id.widget_pinned, "setTextColor", palette.primaryDark)
        for (action in ACTION_IDS) {
            views.setInt(action, "setBackgroundColor", palette.surfaceAlt)
            views.setInt(action, "setTextColor", palette.primaryDark)
        }
        views.setTextViewText(R.id.widget_action_explore, EXPLORE_LABEL)

        views.setTextViewText(R.id.widget_days, dayLabel)
        // C §3.4: the "since" row falls back to the neutral title while the lock is on.
        views.setTextViewText(
            R.id.widget_since,
            if (locked) {
                LOCKED_TITLE
            } else if (snapshot.anniversary == null) {
                context.getString(R.string.widget_since_missing)
            } else {
                context.getString(R.string.widget_since_short, Days.formatSince(snapshot.anniversary))
            },
        )
        // The status row never carries the nickname on the locked surface.
        val statusText = if (snapshot.bound && snapshot.partnerName != null) {
            context.getString(R.string.widget_couple_connected, snapshot.partnerName)
        } else {
            context.getString(R.string.widget_none)
        }
        views.setTextViewText(
            R.id.widget_status,
            WidgetRedaction.forZone(
                locked = locked,
                compact = false,
                userText = statusText,
                fallback = context.getString(R.string.widget_none),
                privateLabel = LOCKED_TITLE,
                lockedLabel = LOCKED_TITLE,
            ),
        )
        // H-4: with the app lock on, the widget must not leak user-authored text (pinned status,
        // partner story or the last partner message) on the home/lock screen.
        views.setTextViewText(
            R.id.widget_update,
            WidgetRedaction.forZone(
                locked = locked,
                compact = false,
                userText = snapshot.updateText,
                fallback = context.getString(R.string.widget_couple_update_none),
                privateLabel = privateLabel,
                lockedLabel = privateLabel,
            ),
        )

        val pinned = snapshot.pinned
        when {
            !locked && pinned != null && pinned.text.isNotBlank() -> {
                views.setViewVisibility(R.id.widget_pinned, View.VISIBLE)
                views.setTextViewText(
                    R.id.widget_pinned,
                    context.getString(R.string.widget_couple_pinned, pinned.text),
                )
            }
            locked && snapshot.pinnedPresent -> {
                // The zone stays but only the neutral label is painted: no text is decrypted.
                views.setViewVisibility(R.id.widget_pinned, View.VISIBLE)
                views.setTextViewText(R.id.widget_pinned, privateLabel)
            }
            else -> views.setViewVisibility(R.id.widget_pinned, View.GONE)
        }

        if (avatar != null && WidgetRedaction.showsAvatar(locked, compact)) {
            views.setImageViewBitmap(R.id.widget_partner_avatar, avatar)
        } else {
            views.setViewVisibility(R.id.widget_partner_avatar, View.GONE)
        }

        // One PendingIntent per zone. Request codes are provider-unique: this provider owns
        // slots 0..7 of each widget id's 16-code block (`id * 16 + providerId * 8 + slot`), the
        // days widget owns 8..15, so two providers with the same appWidgetId can never alias.
        views.setOnClickPendingIntent(R.id.widget_root, pending(context, id, SLOT_HOME, homeIntent(context)))
        views.setOnClickPendingIntent(R.id.widget_days, pending(context, id, SLOT_TIMERS, timersIntent(context)))
        views.setOnClickPendingIntent(R.id.widget_since, pending(context, id, SLOT_SINCE, timersIntent(context)))
        views.setOnClickPendingIntent(R.id.widget_action_timers, pending(context, id, SLOT_TIMERS, timersIntent(context)))
        views.setOnClickPendingIntent(R.id.widget_action_story, pending(context, id, SLOT_STORY, storyIntent(context)))
        views.setOnClickPendingIntent(
            R.id.widget_action_checkin,
            pending(context, id, SLOT_CHECKIN, checkInIntent(context)),
        )
        views.setOnClickPendingIntent(
            R.id.widget_action_status,
            pending(context, id, SLOT_STATUS, statusIntent(context)),
        )
        views.setOnClickPendingIntent(
            R.id.widget_action_explore,
            pending(context, id, SLOT_EXPLORE, exploreIntent(context)),
        )
        views.setOnClickPendingIntent(R.id.widget_status, pending(context, id, SLOT_STATUS, statusIntent(context)))
        views.setOnClickPendingIntent(R.id.widget_update, pending(context, id, SLOT_STATUS, statusIntent(context)))
        views.setOnClickPendingIntent(R.id.widget_pinned, pending(context, id, SLOT_STATUS, statusIntent(context)))
        views.setOnClickPendingIntent(
            R.id.widget_partner_avatar,
            pending(context, id, SLOT_PARTNER, chatIntent(context)),
        )
        return views
    }

    /** Two neutral text rows, no avatar, no user text; the whole box opens the app. */
    private fun buildCompact(
        context: Context,
        id: Int,
        palette: Palette,
        dayLabel: String,
        locked: Boolean,
        privateLabel: String,
    ): RemoteViews {
        val primary = if (locked) LOCKED_TITLE else dayLabel
        val secondary = if (locked) privateLabel else context.getString(R.string.home_days_together)
        return RemoteViews(context.packageName, R.layout.widget_couple_compact).apply {
            setTextViewText(R.id.widget_compact_primary, primary)
            setTextViewText(R.id.widget_compact_secondary, secondary)
            setInt(R.id.widget_compact_root, "setBackgroundColor", palette.surfaceAlt)
            setInt(R.id.widget_compact_primary, "setTextColor", palette.primary)
            setInt(R.id.widget_compact_secondary, "setTextColor", palette.inkFaint)
            setOnClickPendingIntent(R.id.widget_compact_root, pending(context, id, SLOT_HOME, homeIntent(context)))
        }
    }

    // ---------------------------------------------------------------- deep-link contract

    private fun homeIntent(context: Context): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

    private fun checkInIntent(context: Context): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN, MainActivity.OPEN_CHECKIN)
        }

    /**
     * Slot 7: the "Explore" hub. The value is the same one `MainActivity.OPEN_EXPLORE` will
     * publish in the screen-handoff change; the widget owns the literal only until that constant
     * lands (it cannot reference a constant that does not exist yet).
     */
    private fun exploreIntent(context: Context): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN, OPEN_EXPLORE)
        }

    private fun statusIntent(context: Context): Intent =
        Intent(context, StoriesActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
            putExtra(StoriesActivity.EXTRA_OPEN, StoriesActivity.OPEN_PINNED)
        }

    private fun storyIntent(context: Context): Intent =
        Intent(context, com.pairspace.app.features.stories.AddStoryActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }

    private fun timersIntent(context: Context): Intent =
        Intent(context, TimersActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }

    /** The partner disc deep-links to the private chat, not the plain home screen (gap 1). */
    private fun chatIntent(context: Context): Intent =
        Intent(context, ChatActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }

    private fun pending(context: Context, widgetId: Int, slot: Int, intent: Intent): PendingIntent =
        PendingIntent.getActivity(
            context,
            requestCode(widgetId, slot),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /**
     * Cancels the slot intents of a removed widget instance (the audit's "deleted instances keep
     * their slots" gap). `FLAG_NO_CREATE` makes this a no-op when the intent is already gone, and
     * the same component/action shape as [pending] is required for the lookup to match.
     */
    private fun cancelPending(context: Context, widgetId: Int, slot: Int, intent: Intent) {
        runCatching {
            PendingIntent.getActivity(
                context,
                requestCode(widgetId, slot),
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            )?.cancel()
        }
    }

    // ------------------------------------------------------------------ avatar bitmap

    /**
     * The app has no avatar images (`users.avatar_uri` does not exist), so the widget draws the
     * same generated pastel disc + initial the screens use. Bounded to 96 px and recycled by the
     * caller right after `updateAppWidget`.
     */
    private fun avatarBitmap(name: String?, hue: Int): Bitmap? = runCatching {
        val label = name?.trim()?.takeIf { it.isNotEmpty() } ?: return@runCatching null
        val size = 96
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val fill = Color.HSVToColor(floatArrayOf(hue.toFloat().coerceIn(0f, 360f), 0.32f, 0.82f))
        val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, disc)
        val glyph = runCatching { String(Character.toChars(label.codePointAt(0))).uppercase() }
            .getOrDefault("?")
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AVATAR_INK
            textSize = size * 0.46f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textAlign = Paint.Align.CENTER
        }
        val metrics = text.fontMetrics
        val baseline = size / 2f - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(glyph, size / 2f, baseline, text)
        bitmap
    }.getOrNull()

    companion object {
        /**
         * Cross-provider request-code namespace. A widget id owns a block of [SLOTS_PER_WIDGET]
         * codes; this provider owns slots 0..7 ([PROVIDER_SLOT_OFFSET] = 0) and
         * [DaysTogetherWidgetProvider] owns 8..15, so `id * 16 + provider * 8 + slot` is unique
         * even when both providers were added with the same appWidgetId (the audit's gap 3:
         * `id*16+0` used to be the home slot in both providers).
         */
        private const val SLOTS_PER_WIDGET = 16
        private const val PROVIDER_SLOT_OFFSET = 0

        private const val SLOT_HOME = 0
        private const val SLOT_TIMERS = 1
        private const val SLOT_STORY = 2
        private const val SLOT_CHECKIN = 3
        private const val SLOT_STATUS = 4

        /** "Connected to …" / "since …" rows and the avatar are now real deep links (gap 1). */
        private const val SLOT_SINCE = 5
        private const val SLOT_PARTNER = 6

        /** Slot 7: the roadmap hub ("Explore"). The last free code in this provider's half. */
        private const val SLOT_EXPLORE = 7

        /**
         * Handoff constants. `widget_action_explore` / `widget_locked_title` are UI-owned string
         * resources (strings.xml is not part of the data-foundation change), so the widget keeps
         * the copy local until those resources land:
         *  * `EXPLORE_LABEL` → `@string/widget_action_explore` ("Explore");
         *  * `LOCKED_TITLE` → `@string/widget_locked_title` ("Your space").
         * `OPEN_EXPLORE` → `MainActivity.OPEN_EXPLORE` once that constant exists.
         */
        private const val OPEN_EXPLORE = "open_explore"
        private const val EXPLORE_LABEL = "Explore"
        private const val LOCKED_TITLE = "Your space"

        /** Request code for one zone of one widget instance (provider-unique). */
        private fun requestCode(widgetId: Int, slot: Int): Int =
            widgetId * SLOTS_PER_WIDGET + PROVIDER_SLOT_OFFSET + slot

        private val ACTION_IDS = intArrayOf(
            R.id.widget_action_timers,
            R.id.widget_action_story,
            R.id.widget_action_checkin,
            R.id.widget_action_status,
            R.id.widget_action_explore,
        )

        /** Fixed dark ink for the light pastel disc (Q-13 feature set with `Ui.avatar`). */
        private const val AVATAR_INK = 0xFF241D1A.toInt()
        /** Ids the system currently associates with this provider. */
        fun managedIds(context: Context, manager: AppWidgetManager): IntArray =
            runCatching {
                manager.getAppWidgetIds(
                    ComponentName(context.applicationContext, CoupleWidgetProvider::class.java)
                )
            }.getOrDefault(IntArray(0))

        /**
         * Sends a real APPWIDGET_UPDATE broadcast for this component only. `@JvmStatic` keeps
         * `WidgetRefresh.requestCouple` (reflection, D batch) working; no per-widget state is
         * cached, so this is the only refresh entry point needed.
         */
        @JvmStatic
        fun requestUpdate(context: Context) {
            val app = context.applicationContext ?: return
            val manager = AppWidgetManager.getInstance(app) ?: return
            val ids = managedIds(app, manager)
            if (ids.isEmpty()) return
            val intent = Intent(app, CoupleWidgetProvider::class.java).apply {
                action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
            }
            runCatching { app.sendBroadcast(intent) }
                .onFailure { Logx.w("Could not request a couple widget refresh", it) }
        }
    }
}
