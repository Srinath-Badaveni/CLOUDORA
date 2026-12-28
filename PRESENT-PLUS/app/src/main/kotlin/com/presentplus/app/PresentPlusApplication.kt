package com.presentplus.app

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.presentplus.app.core.datastore.PresentPreferencesDataSource
import com.presentplus.app.core.notifications.PresentNotificationManager
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class PresentPlusApplication : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var notificationManager: PresentNotificationManager

    @Inject
    lateinit var prefsDataSource: PresentPreferencesDataSource

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        notificationManager.ensureChannels()
        appScope.launch {
            val prefs = prefsDataSource.preferences.first()
            val currentCode = BuildConfig.VERSION_CODE
            if (prefs.lastSeenAppVersionCode in 1 until currentCode &&
                prefs.updateNotificationsEnabled &&
                prefs.notifyAfterUpdate
            ) {
                notificationManager.showNotification(
                    id = 9002,
                    channelId = PresentNotificationManager.CHANNEL_WELLBEING,
                    title = "PRESENT+ Updated to v${BuildConfig.VERSION_NAME}",
                    body = "Your local data and settings have been preserved."
                )
            }
            if (prefs.lastSeenAppVersionCode != currentCode) {
                prefsDataSource.setLastSeenAppVersionCode(currentCode)
            }
        }
    }
}
