package com.presentplus.app.core.notifications

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.presentplus.app.core.datastore.PresentPreferencesDataSource
import com.presentplus.app.domain.model.SemVer
import com.presentplus.app.domain.model.UpdateChannel
import com.presentplus.app.domain.repository.UpdateRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

@HiltWorker
class UpdateCheckWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val updateRepository: UpdateRepository,
    private val prefsDataSource: PresentPreferencesDataSource,
    private val notificationManager: PresentNotificationManager
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val WORK_NAME = "present_plus_optional_update_check"

        fun scheduleIfEnabled(context: Context, enabled: Boolean) {
            val wm = WorkManager.getInstance(context)
            if (!enabled) {
                wm.cancelUniqueWork(WORK_NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(24, TimeUnit.HOURS).build()
            wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }

    override suspend fun doWork(): Result {
        val prefs = prefsDataSource.preferences.first()
        if (!prefs.scheduledUpdateChecksEnabled) return Result.success()

        val channel = runCatching { UpdateChannel.valueOf(prefs.updateChannel) }
            .getOrDefault(UpdateChannel.STABLE)

        val latest = updateRepository.checkForUpdates(channel).getOrNull() ?: return Result.success()
        val installed = updateRepository.getInstalledVersionName()

        if (!SemVer.isNewer(latest.version, installed)) return Result.success()
        if (!prefs.updateNotificationsEnabled) return Result.success()
        if (prefs.lastNotifiedVersion == latest.version) return Result.success()

        val shouldNotify = (latest.isSecurityUpdate && prefs.notifySecurityUpdates) ||
            (latest.isCriticalFix && prefs.notifyCriticalFixes) ||
            (latest.releaseChannel == "STABLE" && prefs.notifyStableUpdates)

        if (shouldNotify) {
            notificationManager.showNotification(
                id = 9001,
                channelId = PresentNotificationManager.CHANNEL_WELLBEING,
                title = "PRESENT+ v${latest.version} Available",
                body = latest.whatsNew.ifBlank { "Open You → About PRESENT+ → Updates to review." }
            )
            prefsDataSource.setLastNotifiedVersion(latest.version)
        }
        return Result.success()
    }
}
