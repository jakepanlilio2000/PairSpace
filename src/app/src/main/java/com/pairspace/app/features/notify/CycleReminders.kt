// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.notify

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import com.pairspace.app.App
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Schedules/cancels the daily local cycle reminder (feature set gap C1.7, follow-up to batch D).
 *
 * Modelled exactly on [CheckInReminders]: an **inexact** `RTC_WAKEUP` repeating alarm (no
 * `SCHEDULE_EXACT_ALARM` permission), an explicit broadcast to [CycleReminderReceiver]
 * (declared `exported=false`, no intent-filter) and a stable request code so re-scheduling is
 * idempotent. The alarm is only a "wake up and evaluate" tick: the decision itself is the pure
 * [com.pairspace.app.domain.CycleReminderPolicy], so the notification fires on exactly the
 * two relevant days and stays silent otherwise.
 *
 * No network, no Service, no WorkManager: `AlarmManager` + `BroadcastReceiver` only.
 */
object CycleReminders {

    const val ACTION_REMIND = "com.pairspace.app.action.CYCLE_REMINDER"

    private const val REQUEST_CODE = 7_303

    /** Local 09:00 — the reminder is a morning heads-up, not a midnight alarm. */
    private const val REMINDER_HOUR = 9

    /**
     * Applies the stored preference: arms the daily alarm when "Cycle reminders" is on **and**
     * a period start exists, otherwise cancels it. Safe to call repeatedly (boot, settings
     * toggle, after a cycle write); call it off the main thread — it reads the database.
     */
    fun sync(context: Context) {
        val app = context.applicationContext as? App ?: return
        if (app.settings.notifyCycle) schedule(context) else cancel(context)
    }

    /**
     * Arms the daily 09:00 inexact alarm. No-op (well, cancel — so a stale alarm cannot fire)
     * when the switch is off or there is no cycle data to predict from.
     */
    fun schedule(context: Context) {
        val app = context.applicationContext as? App ?: return
        if (!app.settings.notifyCycle) {
            cancel(context)
            return
        }
        val hasCycleData = runCatching { app.repos.cycleMeta().lastStart != null }
            .getOrDefault(false)
        if (!hasCycleData) {
            // A start date is required before a prediction (and therefore a reminder) exists.
            cancel(context)
            return
        }
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(context, CycleReminderReceiver::class.java).setAction(ACTION_REMIND)
        val pending = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        runCatching {
            manager.setInexactRepeating(
                AlarmManager.RTC_WAKEUP,
                nextOccurrenceMillis(),
                AlarmManager.INTERVAL_DAY,
                pending,
            )
        }.onFailure { Log.w(TAG, "could not schedule the daily cycle reminder", it) }
    }

    fun cancel(context: Context) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(context, CycleReminderReceiver::class.java).setAction(ACTION_REMIND)
        val pending = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        runCatching { manager.cancel(pending) }
            .onFailure { Log.w(TAG, "could not cancel the daily cycle reminder", it) }
    }

    /** The next local 09:00, today or tomorrow. Same shape as [CheckInReminders]. */
    internal fun nextOccurrenceMillis(
        now: LocalDateTime = LocalDateTime.now(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long {
        var target = now.withHour(REMINDER_HOUR).withMinute(0).withSecond(0).withNano(0)
        if (!target.isAfter(now)) target = target.plusDays(1)
        return target.atZone(zone).toInstant().toEpochMilli()
    }

    private const val TAG = "CycleReminder"
}



