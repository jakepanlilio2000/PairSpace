// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.RemoteViews
import com.pairspace.app.App
import com.pairspace.app.R
import com.pairspace.app.domain.Days
import com.pairspace.app.domain.WidgetLayoutVariant
import com.pairspace.app.domain.WidgetSizeBucket
import com.pairspace.app.features.main.MainActivity
import com.pairspace.app.features.timers.TimersActivity
import com.pairspace.app.ui.Palette
import com.pairspace.app.ui.Palettes
import com.pairspace.app.ui.ThemeManager
import java.time.LocalDate

/**
 * Home-screen widget mirroring the original "days together" widget family.
 *
 * v3 completion (F): real per-instance PendingIntents (two widgets used to share request code 0),
 * `onDeleted` / `onAppWidgetOptionsChanged` callbacks, palette-driven colours (the layout used to
 * be light-only) and a second tap target on the day count that opens the timers screen.
 *
 * v6 phase 1 (C §3.1–§3.6): the provider repaints the compact text-only variant for a small host
 * box (`WidgetSizeBucket`) and shows only a neutral label while the app lock is on. The compact
 * layout is also the declared `initialKeyguardLayout`, so no branch can paint user data there.
 */
class DaysTogetherWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        // Q-20/SEC-12: only ids that really belong to this component are honoured, so a
        // spoofed EXTRA_APPWIDGET_IDS cannot drive another host's widget.
        val targets = appWidgetIds.filter { it in managedIds(context, manager) }
        if (targets.isEmpty()) return
        val app = context.applicationContext as? App ?: return
        // Q-07: the DB read must not run on the broadcast main thread.
        val pending = goAsync()
        try {
            app.io.execute {
                try {
                    val palette = runCatching { ThemeManager.palette(app) }.getOrDefault(Palettes.light)
                    targets.forEach { id ->
                        runCatching {
                            manager.updateAppWidget(
                                id,
                                buildViews(app, context, id, palette, variantFor(manager, id)),
                            )
                        }.onFailure { Log.e(TAG, "widget update failed for $id", it) }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "widget update failed", t)
                } finally {
                    // Strict finish: the receiver is never left holding a wakelock.
                    pending.finish()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "could not schedule widget update", t)
            pending.finish()
        }
    }

    override fun onEnabled(context: Context) {
        requestUpdate(context)
    }

    /** Resize: repaint the widget whose options changed, with the right size bucket. */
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
                try {
                    if (appWidgetId !in managedIds(context, manager)) return@execute
                    val palette = runCatching { ThemeManager.palette(app) }.getOrDefault(Palettes.light)
                    manager.updateAppWidget(
                        appWidgetId,
                        buildViews(app, context, appWidgetId, palette, variantFor(manager, appWidgetId)),
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "widget resize failed", t)
                } finally {
                    pending.finish()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "could not schedule widget resize", t)
            pending.finish()
        }
    }

    /** Nothing is cached per id; the slot intents of the removed instance are cancelled. */
    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            cancelPending(context, id, SLOT_APP, appIntent(context))
            cancelPending(context, id, SLOT_TIMERS, timersTargetIntent(context))
        }
        Log.d(TAG, "widget removed: ${appWidgetIds.joinToString()}")
    }

    /** Small host box → compact, text-only layout; missing options mean FULL (pre-v6 behaviour). */
    private fun variantFor(manager: AppWidgetManager, appWidgetId: Int): WidgetLayoutVariant {
        val options = runCatching { manager.getAppWidgetOptions(appWidgetId) }.getOrNull()
        val width = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH) ?: 0
        val height = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT) ?: 0
        return WidgetSizeBucket.variantFor(width, height)
    }

    private fun buildViews(
        app: App,
        context: Context,
        id: Int,
        palette: Palette,
        variant: WidgetLayoutVariant,
    ): RemoteViews {
        val couple = runCatching { app.repos.currentCouple() }.getOrNull()
        val days = couple?.anniversary?.let { Days.together(it, LocalDate.now()) }
        // H-4: the widget is visible on the lock screen and recents; while the app lock is on
        // it must not leak the relationship day count, so it shows a generic label instead.
        val locked = runCatching { app.settings.appLockEnabled }.getOrDefault(false)
        val dayLabel = when {
            locked -> context.getString(R.string.widget_private)
            days == null -> context.getString(R.string.widget_none)
            // I-M2: day 1 is "1 day", not "1 days".
            days == 1L -> context.getString(R.string.widget_days_format_one, days)
            else -> context.getString(R.string.widget_days_format, days)
        }
        if (variant == WidgetLayoutVariant.COMPACT) {
            return RemoteViews(context.packageName, R.layout.widget_days_together_compact).apply {
                setTextViewText(R.id.widget_compact_primary, dayLabel)
                setInt(R.id.widget_compact_root, "setBackgroundColor", palette.surfaceAlt)
                setInt(R.id.widget_compact_primary, "setTextColor", palette.primary)
                setOnClickPendingIntent(R.id.widget_compact_root, openAppIntent(context, id))
            }
        }
        return RemoteViews(context.packageName, R.layout.widget_days_together).apply {
            setTextViewText(R.id.widget_days, dayLabel)
            setTextViewText(R.id.widget_caption, context.getString(R.string.home_days_together))
            // v3: the layout was hard-wired to the light palette. The widget now follows the
            // in-app theme, and [Palettes.light] is the explicit fallback when the theme read
            // fails — RemoteViews cannot resolve `?attr/...`, and `values-night/colors.xml` only
            // covers the initial/preview layout. A dark home screen never gets a cream card.
            setInt(R.id.widget_root, "setBackgroundColor", palette.surfaceAlt)
            setInt(R.id.widget_days, "setTextColor", palette.primary)
            setInt(R.id.widget_caption, "setTextColor", palette.inkFaint)
            // Q-20: the widget was not tappable at all; the whole card opens the app, and the
            // day count itself opens the live timers screen (relationship timer feature set).
            setOnClickPendingIntent(R.id.widget_root, openAppIntent(context, id))
            setOnClickPendingIntent(R.id.widget_days, openTimersIntent(context, id))
        }
    }

    private fun openAppIntent(context: Context, widgetId: Int): PendingIntent =
        pending(context, widgetId, SLOT_APP, appIntent(context))

    private fun appIntent(context: Context): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

    private fun openTimersIntent(context: Context, widgetId: Int): PendingIntent =
        pending(context, widgetId, SLOT_TIMERS, timersTargetIntent(context))

    private fun timersTargetIntent(context: Context): Intent =
        Intent(context, TimersActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }

    /** Distinct request codes per widget instance, provider and slot (two widgets used to collide). */
    private fun pending(context: Context, widgetId: Int, slot: Int, intent: Intent): PendingIntent =
        PendingIntent.getActivity(
            context,
            requestCode(widgetId, slot),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /** Removes one slot intent of a deleted instance (`FLAG_NO_CREATE` = no-op when absent). */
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

    companion object {
        private const val TAG = "DaysWidget"

        /**
         * Cross-provider request-code namespace: the couple widget owns 0..7 of each id's block,
         * this provider owns 8..15, so the two providers can never alias each other's intents
         * (gap 3). [SLOT_APP]/[SLOT_TIMERS] keep their legacy values 0/5 (the audit's evidence)
         * while still landing inside the 8..15 range.
         */
        private const val SLOTS_PER_WIDGET = 16
        private const val PROVIDER_SLOT_OFFSET = 8

        private const val SLOT_APP = 0
        private const val SLOT_TIMERS = 5

        private fun requestCode(widgetId: Int, slot: Int): Int =
            widgetId * SLOTS_PER_WIDGET + PROVIDER_SLOT_OFFSET + slot

        /** Ids the system currently associates with this provider. */
        fun managedIds(context: Context, manager: AppWidgetManager): IntArray =
            runCatching {
                manager.getAppWidgetIds(ComponentName(context.applicationContext, DaysTogetherWidgetProvider::class.java))
            }.getOrDefault(IntArray(0))

        /**
         * Q-20/SEC-12: the old helper called `notifyAppWidgetViewDataChanged` on a plain
         * TextView (a collection-view API) and therefore never redrew anything. This now
         * sends a real APPWIDGET_UPDATE broadcast for this component only.
         */
        fun requestUpdate(context: Context) {
            val app = context.applicationContext ?: return
            val manager = AppWidgetManager.getInstance(app) ?: return
            val ids = managedIds(app, manager)
            if (ids.isEmpty()) return
            val intent = Intent(app, DaysTogetherWidgetProvider::class.java).apply {
                action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
            }
            runCatching { app.sendBroadcast(intent) }
                .onFailure { Log.w(TAG, "could not request a widget refresh", it) }
        }
    }
}
