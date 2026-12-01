// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.pairspace.app.R
import com.pairspace.app.domain.CycleReminder
import com.pairspace.app.features.cycle.CycleTrackerActivity

/**
 * Posts the local cycle reminder on its own low-importance channel.
 *
 * Kept out of [LocalNotifier] on purpose: that class implements the `providers.Notifier`
 * contract shared with the place/check-in features, and the cycle reminder is a domain-driven
 * card (title/body decided by [com.pairspace.app.domain.CycleReminderPolicy]), not a third
 * `Notifier` method. Local only — no push service, no remote trigger.
 *
 * POST_NOTIFICATIONS-safe: on API 33+ the notification is skipped (and `false` is returned so
 * the receiver does not mark the day as delivered) when the runtime permission was refused.
 */
object CycleReminderNotifier {

    const val CHANNEL_CYCLE = "cycle"
    private const val NOTIFICATION_ID = 7_003
    private const val TAG = "CycleReminder"

    /** Idempotent channel creation; low importance so it never makes a sound. */
    fun ensureChannel(context: Context) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val channel = NotificationChannel(
                CHANNEL_CYCLE,
                context.getString(R.string.notify_channel_cycle),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "A heads-up before and on your predicted period start day"
            }
            manager.createNotificationChannel(channel)
        }.onFailure { Log.w(TAG, "could not create the cycle reminder channel", it) }
    }

    /** True when the app may post notifications on this API level / install. */
    fun canPost(context: Context): Boolean = try {
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    } catch (e: Exception) {
        // Unknown permission state: attempt the post; the manager call is guarded anyway.
        true
    }

    /**
     * Posts [reminder]; returns true only when the notification was actually accepted. The
     * caller persists "notified today" on true, so a refused permission retries next day
     * instead of silently swallowing the reminder forever.
     */
    fun post(context: Context, reminder: CycleReminder): Boolean {
        if (!canPost(context)) {
            Log.i(TAG, "notification permission not granted; skipping the cycle reminder")
            return false
        }
        return runCatching {
            ensureChannel(context)
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return false
            val intent = Intent(context, CycleTrackerActivity::class.java)
            val pending = PendingIntent.getActivity(
                context,
                NOTIFICATION_ID,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = Notification.Builder(context, CHANNEL_CYCLE)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(reminder.title)
                .setContentText(reminder.body)
                .setStyle(Notification.BigTextStyle().bigText(reminder.body))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
            true
        }.getOrElse { t ->
            Log.w(TAG, "could not post the cycle reminder", t)
            false
        }
    }
}


