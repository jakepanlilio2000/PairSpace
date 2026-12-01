// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.pairspace.app.App
import com.pairspace.app.domain.CycleMeta
import com.pairspace.app.domain.CycleReminderPolicy
import java.time.LocalDate

/**
 * Delivers the local period/care reminder when the daily alarm fires (feature set gap C1.7).
 *
 * Flow, all off the main thread:
 * 1. read today's cycle meta (`cycle_meta` + the pure [CycleReminderPolicy]),
 * 2. post at most one low-importance notification per day (the delivered ISO date is stored in
 *    [com.pairspace.app.data.SettingsStore.cycleReminderLastDate]),
 * 3. re-arm the next day's 09:00 tick (idempotent with the repeating alarm).
 *
 * No network, no Service, no UI launch; `goAsync()` is finished in every path so the receiver
 * never leaks its broadcast wakelock.
 *
 * Manifest: `.features.notify.CycleReminderReceiver`, `exported="false"`, no intent-filter — it
 * is only ever started by the explicit `PendingIntent` in [CycleReminders].
 */
class CycleReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != CycleReminders.ACTION_REMIND) return
        val app = context.applicationContext as? App ?: return
        if (!app.settings.notifyCycle) {
            CycleReminders.cancel(context)
            return
        }
        val pending = goAsync()
        try {
            app.io.execute {
                try {
                    deliver(app, context)
                } catch (e: Exception) {
                    Log.w(TAG, "cycle reminder delivery failed", e)
                } finally {
                    // Re-arm before finishing: the next daily tick must not depend on a
                    // successful post. schedule() is idempotent and re-checks the switch/data.
                    runCatching { CycleReminders.schedule(context) }
                        .onFailure { Log.w(TAG, "could not re-arm the cycle reminder", it) }
                    pending.finish()
                }
            }
        } catch (e: Exception) {
            // Executor rejected (process teardown): never leave the receiver unfinished.
            Log.w(TAG, "could not schedule cycle reminder work", e)
            pending.finish()
        }
    }

    private fun deliver(app: App, context: Context) {
        val today = LocalDate.now()
        val alreadyNotifiedToday = app.settings.cycleReminderLastDate == today.toString()
        val meta = runCatching { app.repos.cycleMeta() }.getOrDefault(CycleMeta())
        val reminder = CycleReminderPolicy.forToday(
            meta = meta,
            today = today,
            enabled = app.settings.notifyCycle,
            alreadyNotifiedToday = alreadyNotifiedToday,
        ) ?: return
        val posted = CycleReminderNotifier.post(context, reminder)
        if (posted) {
            // Only a delivered notification counts; a refused permission retries tomorrow.
            app.settings.cycleReminderLastDate = today.toString()
        }
    }

    private companion object {
        const val TAG = "CycleReminder"
    }
}



