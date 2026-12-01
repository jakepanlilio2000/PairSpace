// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.widget.RemoteViews
import com.pairspace.app.App
import com.pairspace.app.R
import com.pairspace.app.core.Logx
import com.pairspace.app.domain.CanvasWidget
import com.pairspace.app.domain.DoodleMeta
import com.pairspace.app.domain.WidgetRedaction
import com.pairspace.app.features.doodle.DoodleActivity
import com.pairspace.app.ui.ImageDecode
import com.pairspace.app.ui.Palettes
import com.pairspace.app.ui.ThemeManager
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Live canvas widget (`docs/design/H_WIDGET_WRAPPED.md` §2), the third provider.
 *
 * **Hard invariant:** while the app lock is enabled this provider renders only the neutral
 * placeholder — it never reads [com.pairspace.app.features.doodle.DoodleStore], never decodes a
 * bitmap and never calls `setImageViewBitmap`. The guard is the first thing `onUpdate` does and it
 * returns before the canvas store is touched; the placeholder layout contains no `ImageView` at all,
 * so even a future mistake cannot paint pixels.
 */
class LiveCanvasWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        val targets = appWidgetIds.filter { it in managedIds(context, manager) }
        if (targets.isEmpty()) return
        val app = context.applicationContext as? App ?: return
        val pending = goAsync()
        try {
            app.io.execute {
                var bitmap: Bitmap? = null
                try {
                    val locked = runCatching { app.settings.appLockEnabled }.getOrDefault(false)
                    val palette = runCatching { ThemeManager.palette(app) }.getOrDefault(Palettes.light)
                    if (locked || !WidgetRedaction.showsCanvasBitmap(locked)) {
                        // HARD INVARIANT: nothing below this line runs while the lock is on.
                        targets.forEach { id ->
                            runCatching {
                                manager.updateAppWidget(id, placeholderViews(context, id, palette, locked = true))
                            }.onFailure { Logx.w("Could not update the canvas placeholder $id", it) }
                        }
                        return@execute
                    }
                    val meta = runCatching { app.canvas.latest() }.getOrNull()
                    val state = CanvasWidget.state(locked = false, hasDoodle = meta != null)
                    val edge = CanvasWidget.bitmapEdgePx(
                        widthDp = runCatching {
                            manager.getAppWidgetOptions(targets.first())
                                .getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
                        }.getOrDefault(180),
                        density = context.resources.displayMetrics.density,
                    )
                    if (state == CanvasWidget.CanvasWidgetState.READY && meta?.filePath != null) {
                        bitmap = runCatching { ImageDecode.sampled(meta.filePath, edge) }.getOrNull()
                    }
                    targets.forEach { id ->
                        runCatching {
                            if (state == CanvasWidget.CanvasWidgetState.READY) {
                                manager.updateAppWidget(id, readyViews(context, id, meta, bitmap, palette))
                            } else {
                                manager.updateAppWidget(id, placeholderViews(context, id, palette, locked = false))
                            }
                        }.onFailure { Logx.w("Could not update the canvas widget $id", it) }
                    }
                } catch (t: Throwable) {
                    Logx.w("Live canvas widget update failed", t)
                } finally {
                    bitmap?.recycle()
                    pending.finish()
                }
            }
        } catch (t: Throwable) {
            Logx.w("Could not schedule a live canvas update", t)
            pending.finish()
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        manager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: android.os.Bundle?,
    ) {
        if (appWidgetId !in managedIds(context, manager)) return
        onUpdate(context, manager, intArrayOf(appWidgetId))
    }

    override fun onEnabled(context: Context) {
        requestUpdate(context)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            cancelPending(context, id, SLOT_OPEN)
            cancelPending(context, id, SLOT_REPLY)
        }
    }

    // ----------------------------------------------------------------- rendering

    private fun readyViews(
        context: Context,
        id: Int,
        meta: DoodleMeta?,
        bitmap: Bitmap?,
        palette: com.pairspace.app.ui.Palette,
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_live_canvas)
        views.setInt(R.id.widget_canvas_root, "setBackgroundColor", palette.surface)
        views.setInt(R.id.widget_canvas_title, "setTextColor", palette.inkFaint)
        views.setInt(R.id.widget_canvas_caption, "setTextColor", palette.inkSoft)
        views.setInt(R.id.widget_canvas_reply, "setBackgroundColor", palette.surfaceAlt)
        views.setInt(R.id.widget_canvas_reply, "setTextColor", palette.primaryDark)
        views.setTextViewText(R.id.widget_canvas_title, context.getString(R.string.widget_canvas_title))
        views.setTextViewText(R.id.widget_canvas_reply, context.getString(R.string.widget_canvas_reply))
        views.setTextViewText(R.id.widget_canvas_caption, caption(context, meta))
        if (bitmap != null) {
            views.setImageViewBitmap(R.id.widget_canvas_image, bitmap)
        }
        pending(context, id, SLOT_OPEN)?.let { views.setOnClickPendingIntent(R.id.widget_canvas_root, it) }
        pending(context, id, SLOT_REPLY)?.let { views.setOnClickPendingIntent(R.id.widget_canvas_reply, it) }
        return views
    }

    private fun placeholderViews(
        context: Context,
        id: Int,
        palette: com.pairspace.app.ui.Palette,
        locked: Boolean,
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_live_canvas_placeholder)
        views.setInt(R.id.widget_canvas_placeholder_root, "setBackgroundColor", palette.surfaceAlt)
        views.setInt(R.id.widget_canvas_placeholder_title, "setTextColor", palette.primary)
        views.setInt(R.id.widget_canvas_placeholder_body, "setTextColor", palette.inkFaint)
        views.setTextViewText(
            R.id.widget_canvas_placeholder_title,
            if (locked) context.getString(R.string.widget_locked_title) else context.getString(R.string.widget_canvas_empty),
        )
        views.setTextViewText(
            R.id.widget_canvas_placeholder_body,
            if (locked) context.getString(R.string.widget_private) else context.getString(R.string.widget_canvas_hint),
        )
        pending(context, id, SLOT_OPEN)?.let { views.setOnClickPendingIntent(R.id.widget_canvas_placeholder_root, it) }
        return views
    }

    private fun caption(context: Context, meta: DoodleMeta?): String {
        if (meta == null) return context.getString(R.string.widget_canvas_caption)
        val date = Instant.ofEpochMilli(meta.createdAtMs).atZone(ZoneId.systemDefault()).toLocalDate()
        val today = java.time.LocalDate.now()
        val label = when (date) {
            today -> "today"
            today.minusDays(1) -> "yesterday"
            else -> date.format(DateTimeFormatter.ofPattern("d MMM", Locale.getDefault()))
        }
        return context.getString(R.string.widget_canvas_updated, label)
    }

    // ------------------------------------------------------------- deep links

    private fun openIntent(context: Context): Intent =
        Intent(context, DoodleActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(DoodleActivity.EXTRA_OPEN, DoodleActivity.OPEN_DOODLE)
        }

    private fun pending(context: Context, widgetId: Int, slot: Int): PendingIntent? {
        val code = WidgetRequestCodes.canvas(widgetId, slot) ?: run {
            Logx.w("Live canvas: widget id $widgetId is outside the request-code range")
            return null
        }
        return PendingIntent.getActivity(
            context,
            code,
            openIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun cancelPending(context: Context, widgetId: Int, slot: Int) {
        val code = WidgetRequestCodes.canvas(widgetId, slot) ?: return
        runCatching {
            PendingIntent.getActivity(
                context,
                code,
                openIntent(context),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            )?.cancel()
        }
    }

    companion object {
        private const val SLOT_OPEN = 0
        private const val SLOT_REPLY = 1

        fun managedIds(context: Context, manager: AppWidgetManager): IntArray = runCatching {
            manager.getAppWidgetIds(
                ComponentName(context.applicationContext, LiveCanvasWidgetProvider::class.java),
            )
        }.getOrDefault(IntArray(0))

        @JvmStatic
        fun requestUpdate(context: Context) {
            val app = context.applicationContext ?: return
            val manager = AppWidgetManager.getInstance(app) ?: return
            val ids = managedIds(app, manager)
            if (ids.isEmpty()) return
            val intent = Intent(app, LiveCanvasWidgetProvider::class.java).apply {
                action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
            }
            runCatching { app.sendBroadcast(intent) }
                .onFailure { Logx.w("Could not request a live canvas refresh", it) }
        }
    }
}
