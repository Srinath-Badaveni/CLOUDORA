package com.pocketcloud.agent.drop

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat

class DropNotificationManager(private val context: Context) {
    private val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Cloudora Drop Transfers", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
    }

    fun showProgress(title: String, text: String, progress: Int = -1) {
        val b = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
        if (progress in 0..100) b.setProgress(100, progress, false)
        nm.notify(NOTIF_ID, b.build())
    }

    fun clearProgress() {
        nm.cancel(NOTIF_ID)
    }

    fun showCompleted(title: String, text: String) {
        nm.cancel(NOTIF_ID)
        val b = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
        nm.notify(NOTIF_ID + 1, b.build())
    }

    fun showError(title: String, text: String) {
        nm.cancel(NOTIF_ID)
        val b = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
        nm.notify(NOTIF_ID + 2, b.build())
    }

    companion object {
        private const val CHANNEL_ID = "cloudora_drop_channel"
        private const val NOTIF_ID = 3021
    }
}
