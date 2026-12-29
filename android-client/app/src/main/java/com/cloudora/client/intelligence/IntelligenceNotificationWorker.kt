package com.cloudora.client.intelligence

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.cloudora.client.ClientPrefs
import com.cloudora.client.MainActivity
import com.cloudora.client.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class IntelligenceNotificationWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val prefs = ClientPrefs(applicationContext)
        val serverUrl = prefs.getServerUrl()
        val cookie = prefs.getCookie()
        if (!serverUrl.startsWith("http") || cookie.isNullOrBlank()) {
            return@withContext Result.success()
        }

        val dash = IntelligenceApi.getDashboard(serverUrl, cookie).getOrNull()
            ?: return@withContext Result.success()
        if (dash.disabled) return@withContext Result.success()

        if (!canPost(applicationContext)) return@withContext Result.success()
        ensureChannels(applicationContext)

        val localPrefs = applicationContext.getSharedPreferences("cloudora_intelligence_notifs", Context.MODE_PRIVATE)
        val mgr = NotificationManagerCompat.from(applicationContext)
        val logo = runCatching { BitmapFactory.decodeResource(applicationContext.resources, R.drawable.ic_cloudora_logo) }.getOrNull()

        // 1. Critical & Important notifications (deduplicated locally by id)
        if (dash.prefs.importantAlertsEnabled) {
            dash.notifications.filter { it.status == "unread" && it.priority != "INFORMATIONAL" }.take(3).forEachIndexed { idx, n ->
                val seenKey = "alert_${n.id}"
                if (!localPrefs.getBoolean(seenKey, false)) {
                    val notif = NotificationCompat.Builder(applicationContext, CHANNEL_ALERTS)
                        .setSmallIcon(R.drawable.ic_cloudora_notif)
                        .setLargeIcon(logo)
                        .setColor(0xFFF5A623.toInt())
                        .setSubText("Storage & Backup Alert")
                        .setContentTitle(n.title)
                        .setContentText(n.body)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(n.body))
                        .setCategory(NotificationCompat.CATEGORY_STATUS)
                        .setAutoCancel(true)
                        .setContentIntent(deepLinkIntent(applicationContext, n.actionRoute, 5100 + idx))
                        .build()
                    runCatching { mgr.notify(5100 + idx, notif) }
                    localPrefs.edit().putBoolean(seenKey, true).apply()
                }
            }
        }

        // 2. Daily Briefing (once per local dateKey after configured briefing hour)
        val briefing = dash.briefing
        if (dash.prefs.dailyBriefingEnabled && briefing != null) {
            val sentDate = localPrefs.getString("last_briefing_date", "") ?: ""
            if (sentDate != briefing.dateKey) {
                val summaryBody = briefing.bullets.take(3).joinToString(" · ")
                val notif = NotificationCompat.Builder(applicationContext, CHANNEL_BRIEFING)
                    .setSmallIcon(R.drawable.ic_cloudora_notif)
                    .setLargeIcon(logo)
                    .setColor(0xFF151619.toInt())
                    .setSubText("Daily Briefing")
                    .setContentTitle(briefing.headline)
                    .setContentText(summaryBody)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(briefing.bullets.joinToString("\n")))
                    .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
                    .setAutoCancel(true)
                    .setContentIntent(deepLinkIntent(applicationContext, "intelligence", 5200))
                    .build()
                runCatching { mgr.notify(5200, notif) }
                localPrefs.edit().putString("last_briefing_date", briefing.dateKey).apply()
            }
        }

        Result.success()
    }

    companion object {
        private const val CHANNEL_ALERTS = "cloudora_critical_alerts"
        private const val CHANNEL_BRIEFING = "cloudora_daily_briefing"

        private fun canPost(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    return false
                }
            }
            return NotificationManagerCompat.from(context).areNotificationsEnabled()
        }

        private fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                if (mgr.getNotificationChannel(CHANNEL_ALERTS) == null) {
                    mgr.createNotificationChannel(
                        NotificationChannel(CHANNEL_ALERTS, "Storage & Backup Alerts", NotificationManager.IMPORTANCE_HIGH)
                    )
                }
                if (mgr.getNotificationChannel(CHANNEL_BRIEFING) == null) {
                    mgr.createNotificationChannel(
                        NotificationChannel(CHANNEL_BRIEFING, "Daily Cloudora Briefing", NotificationManager.IMPORTANCE_DEFAULT)
                    )
                }
            }
        }

        private fun deepLinkIntent(context: Context, route: String, reqCode: Int): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("cloudora_route", route)
            }
            return PendingIntent.getActivity(
                context,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }
}
