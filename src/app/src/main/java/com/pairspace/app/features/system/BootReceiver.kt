// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.pairspace.app.App
import com.pairspace.app.features.notify.CheckInReminders
import com.pairspace.app.features.notify.CycleReminders

/**
 * Re-schedules everything that lives in the AlarmManager / AppWidgetManager after the device
 * reboots or the clock/timezone changes (feature item 10).
 *
 * Scheduled alarms and widget updates do not survive a reboot (and a daily reminder is tied to
 * the local 20:00, so a timezone change invalidates it). This receiver re-applies the stored
 * preferences:
 *  - the daily check-in reminder ([CheckInReminders.sync]),
 *  - the daily cycle/period reminder ([CycleReminders.sync], gap C1.7),
 *  - both widget providers ([WidgetRefresh.requestAll]).
 *
 * Manifest: `.features.system.BootReceiver`, exported=false, with an intent-filter for
 * BOOT_COMPLETED, MY_PACKAGE_REPLACED, TIME_SET and TIMEZONE_CHANGED; requires
 * RECEIVE_BOOT_COMPLETED. Nothing here runs on the main thread: the receiver finishes through
 * `goAsync()` after the work completes, in both success and failure paths.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in ACTIONS) return
        val app = context.applicationContext as? App ?: return
        val pending = goAsync()
        try {
            app.io.execute {
                try {
                    // Re-arm the daily reminders from the persisted toggles, then refresh widgets.
                    runCatching { CheckInReminders.sync(app) }
                        .onFailure { Log.w(TAG, "could not reschedule check-in reminders", it) }
                    runCatching { CycleReminders.sync(app) }
                        .onFailure { Log.w(TAG, "could not reschedule cycle reminders", it) }
                    WidgetRefresh.requestAll(app)
                } catch (t: Throwable) {
                    Log.w(TAG, "boot rescheduling failed", t)
                } finally {
                    // Strict finish: the receiver is never left holding a wakelock.
                    pending.finish()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "could not schedule boot work", t)
            pending.finish()
        }
    }

    companion object {
        private const val TAG = "BootReceiver"

        /** Actions that invalidate alarms/widgets. */
        val ACTIONS: Set<String> = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
        )
    }
}



