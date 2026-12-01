// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.pairspace.app.R
import com.pairspace.app.features.main.MainActivity
import com.pairspace.app.providers.Notifier

/** Local notifications only: no push service, no Firebase, no remote trigger. */
class LocalNotifier(private val context: Context) : Notifier {

    private val manager: NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    override fun ensureChannels() {
        val places = NotificationChannel(
            CHANNEL_PLACES,
            context.getString(R.string.notify_channel_places),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply { description = "When you arrive at a saved place" }
        val checkIn = NotificationChannel(
            CHANNEL_CHECKIN,
            context.getString(R.string.notify_channel_checkin),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = "A daily reminder to check in" }
        manager.createNotificationChannel(places)
        manager.createNotificationChannel(checkIn)
    }

    override fun placeAlert(placeName: String, body: String) {
        post(
            id = placeName.hashCode(),
            channel = CHANNEL_PLACES,
            title = context.getString(R.string.notify_place_enter, placeName),
            body = body,
        )
    }

    override fun checkInReminder() {
        post(
            id = 7_001,
            channel = CHANNEL_CHECKIN,
            title = context.getString(R.string.notify_checkin),
            body = context.getString(R.string.home_checkin_prompt),
        )
    }

    private fun post(id: Int, channel: String, title: String, body: String) {
        ensureChannels()
        val intent = Intent(context, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            context,
            id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(context, channel)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        manager.notify(id, notification)
    }

    companion object {
        private const val CHANNEL_PLACES = "places"
        private const val CHANNEL_CHECKIN = "checkin"
    }
}


