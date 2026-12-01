// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.notify

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.pairspace.app.App
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Q-18: the "Check-in reminders" switch wrote `notifyCheckIn` but nothing ever scheduled a
 * reminder (`Notifier.checkInReminder()` had no caller). This receiver, driven by an
 * inexact daily alarm, is the missing caller.
 *
 * Manifest entry (owned by the security batch):
 * `<receiver android:name=".features.notify.CheckInReminderReceiver" android:exported="false" />`
 */
class CheckInReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != CheckInReminders.ACTION_REMIND) return
        val app = context.applicationContext as? App ?: return
        if (!app.settings.notifyCheckIn) {
            CheckInReminders.cancel(context)
            return
        }
        val pending = goAsync()
        try {
            app.io.execute {
                try {
                    // Respect both the toggle and the day's check-in: no nagging after it is done.
                    val alreadyCheckedIn = runCatching { app.repos.todayCheckIn() != null }.getOrDefault(false)
                    if (app.settings.notifyCheckIn && !alreadyCheckedIn) {
                        runCatching {
                            app.providers.notifier.ensureChannels()
                            app.providers.notifier.checkInReminder()
                        }
                    }
                } catch (e: Exception) {
                    Log.w("CheckInReminder", "reminder delivery failed", e)
                } finally {
                    pending.finish()
                }
            }
        } catch (e: Exception) {
            // Executor rejected (process teardown): never leave the receiver unfinished.
            Log.w("CheckInReminder", "could not schedule reminder work", e)
            pending.finish()
        }
    }
}

/** Schedules/cancels the daily local check-in reminder. */
object CheckInReminders {

    const val ACTION_REMIND = "com.pairspace.app.action.CHECKIN_REMINDER"

    private const val REQUEST_CODE = 7_302
    private const val REMINDER_HOUR = 20

    /** Applies the stored preference: schedule when enabled, cancel otherwise. */
    fun sync(context: Context) {
        val app = context.applicationContext as? App ?: return
        if (app.settings.notifyCheckIn) schedule(context) else cancel(context)
    }

    fun schedule(context: Context) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(context, CheckInReminderReceiver::class.java).setAction(ACTION_REMIND)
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
        }.onFailure { Log.w("CheckInReminder", "could not schedule the daily reminder", it) }
    }

    fun cancel(context: Context) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(context, CheckInReminderReceiver::class.java).setAction(ACTION_REMIND)
        val pending = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        runCatching { manager.cancel(pending) }
    }

    /** The next local 20:00, today or tomorrow. */
    internal fun nextOccurrenceMillis(now: LocalDateTime = LocalDateTime.now(), zone: ZoneId = ZoneId.systemDefault()): Long {
        var target = now.withHour(REMINDER_HOUR).withMinute(0).withSecond(0).withNano(0)
        if (!target.isAfter(now)) target = target.plusDays(1)
        return target.atZone(zone).toInstant().toEpochMilli()
    }
}


