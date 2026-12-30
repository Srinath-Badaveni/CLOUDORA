package com.pocketcloud.agent.drop

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.pocketcloud.agent.MainActivity
import com.pocketcloud.agent.R

class DropNotificationManager(private val context: Context) {
    private val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Cloudora Drop Transfers",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Shows progress and completion for incoming Cloudora Drop transfers"
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        context,
        NOTIF_ID,
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    fun showProgress(
        title: String,
        text: String,
        progress: Int = -1,
        notifId: Int = NOTIF_ID,
        subText: String = "Cloudora Drop Receiver",
    ) {
        val b = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloudora_notif)
            .setColor(0xFF151619.toInt())
            .setSubText(subText)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openAppIntent())
            .setOnlyAlertOnce(true)
            .setOngoing(true)
        if (progress in 0..100) {
            b.setProgress(100, progress, false)
        } else {
            b.setProgress(0, 0, true)
        }
        nm.notify(notifId, b.build())
    }

    fun clearProgress(notifId: Int = NOTIF_ID) {
        nm.cancel(notifId)
    }

    fun showCompleted(
        title: String,
        text: String,
        notifId: Int = NOTIF_ID,
        subText: String = "Cloudora Drop Receiver",
    ) {
        nm.cancel(notifId)
        val b = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloudora_notif)
            .setColor(0xFF7C8CFF.toInt())
            .setSubText(subText)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
        nm.notify(notifId + 1, b.build())
    }

    fun showError(
        title: String,
        text: String,
        notifId: Int = NOTIF_ID,
        subText: String = "Cloudora Drop Receiver",
    ) {
        nm.cancel(notifId)
        val b = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloudora_notif)
            .setColor(0xFF151619.toInt())
            .setSubText(subText)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
        nm.notify(notifId + 2, b.build())
    }

    companion object {
        private const val CHANNEL_ID = "cloudora_drop_channel"
        private const val NOTIF_ID = 3021
    }
}
