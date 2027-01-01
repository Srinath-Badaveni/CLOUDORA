package com.pocketcloud.agent.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.pocketcloud.agent.MainActivity
import com.pocketcloud.agent.R
import com.pocketcloud.agent.network.AgentStateStore
import com.pocketcloud.agent.network.LanDirectServer
import com.pocketcloud.agent.network.LanMulticastBeacon
import com.pocketcloud.agent.network.LanNsdAdvertiser
import com.pocketcloud.agent.network.PocketCloudClient
import com.pocketcloud.agent.network.WifiDirectGroupManager
import com.pocketcloud.agent.security.CredentialStore
import com.pocketcloud.agent.security.LocalVaultCrypto
import com.pocketcloud.agent.storage.MediaStoreContentWatcher
import com.pocketcloud.agent.storage.SafStorageAdapter
import com.pocketcloud.agent.transfer.TransferEngine
import com.pocketcloud.agent.ui.AgentVaultSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

class AgentForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var lanDirectServer: LanDirectServer? = null
    private var lanNsdAdvertiser: LanNsdAdvertiser? = null
    private var lanMulticastBeacon: LanMulticastBeacon? = null
    private var wifiDirectGroupManager: WifiDirectGroupManager? = null
    private var mediaStoreWatcher: MediaStoreContentWatcher? = null

    companion object {
        private const val CHANNEL_ID = "pocketcloud_agent_channel"
        private const val NOTIF_ID = 1001
        const val ACTION_START = "com.pocketcloud.agent.START"
        const val ACTION_STOP = "com.pocketcloud.agent.STOP"

        @Volatile
        var sharedClient: PocketCloudClient? = null
            private set

        fun start(context: Context) {
            val intent = Intent(context, AgentForegroundService::class.java).apply { action = ACTION_START }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, AgentForegroundService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val credStore = CredentialStore(this)
        credStore.loadV3Hierarchy()
        LocalVaultCrypto.activeVrk?.let { AgentVaultSession.vrk = it }
        val adapters = mapOf(
            "internal" to SafStorageAdapter(this, credStore, "internal", "Internal Storage"),
            "microsd" to SafStorageAdapter(this, credStore, "microsd", "Portable microSD"),
        )
        val transferEngine = TransferEngine(this, adapters)
        val directSrv = LanDirectServer(transferEngine, this, adapters).also {
            it.start()
            lanDirectServer = it
        }
        val devId = credStore.getCredentials()?.deviceId.orEmpty()
        lanNsdAdvertiser = LanNsdAdvertiser(this).also {
            if (directSrv.port > 0) it.start(directSrv.port, devId)
        }
        lanMulticastBeacon = LanMulticastBeacon(this).also {
            if (directSrv.port > 0) it.start(directSrv.port, devId)
        }
        wifiDirectGroupManager = WifiDirectGroupManager(this).also { it.startGroup() }
        sharedClient = PocketCloudClient(this, credStore, adapters, transferEngine, serviceScope, directSrv)
        mediaStoreWatcher = MediaStoreContentWatcher(this) {
            adapters.values.forEach { it.invalidateCache() }
            sharedClient?.triggerUsbVaultSync(force = true)
            com.pocketcloud.agent.capsule.CapsuleWorkerScheduler.enqueueIncrementalPipeline(this)
        }.also { it.start() }
        com.pocketcloud.agent.capsule.CapsuleWorkerScheduler.schedulePeriodicMaintenance(this)
        com.pocketcloud.agent.agent.AgentWorkerScheduler.schedulePeriodic(this)

        connectivityManager = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                sharedClient?.reconnectNow()
                sharedClient?.triggerPendingDeliveryPoll()
                val p = lanDirectServer?.port ?: 0
                if (p > 0) {
                    lanNsdAdvertiser?.start(p, credStore.getCredentials()?.deviceId.orEmpty())
                }
                serviceScope.launch(Dispatchers.IO) {
                    val dropIdentity = com.pocketcloud.agent.drop.DropDeviceIdentityManager(this@AgentForegroundService)
                    if (dropIdentity.isEnabled() && dropIdentity.isAuthenticated()) {
                        runCatching {
                            com.pocketcloud.agent.drop.DropTransferProcessor(this@AgentForegroundService, dropIdentity)
                                .processPendingIncoming()
                        }
                    }
                }
            }

            override fun onLost(network: Network) {
                AgentStateStore.update { it.copy(connectionState = "Waiting for network...") }
            }
        }
        networkCallback = cb
        connectivityManager?.registerDefaultNetworkCallback(cb)

        val work = PeriodicWorkRequestBuilder<HealthCheckWorker>(15, TimeUnit.MINUTES).build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "pocketcloud_health",
            ExistingPeriodicWorkPolicy.KEEP,
            work,
        )
        if (com.pocketcloud.agent.drop.DropDeviceIdentityManager(this).isEnabled()) {
            val dropConstraints = androidx.work.Constraints.Builder()
                .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
                .build()
            val dropWork = PeriodicWorkRequestBuilder<com.pocketcloud.agent.drop.DropSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(dropConstraints)
                .build()
            WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                "cloudora_drop_sync",
                ExistingPeriodicWorkPolicy.KEEP,
                dropWork,
            )
            WorkManager.getInstance(this).enqueue(
                androidx.work.OneTimeWorkRequestBuilder<com.pocketcloud.agent.drop.DropSyncWorker>()
                    .setConstraints(dropConstraints)
                    .build(),
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            sharedClient?.disconnect()
            AgentStateStore.update { it.copy(isServiceRunning = false) }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(NOTIF_ID, buildNotification("PocketCloud Agent active"))
        AgentStateStore.update { it.copy(isServiceRunning = true) }
        sharedClient?.connect()
        return START_STICKY
    }

    override fun onDestroy() {
        networkCallback?.let { runCatching { connectivityManager?.unregisterNetworkCallback(it) } }
        mediaStoreWatcher?.stop()
        lanMulticastBeacon?.stop()
        lanNsdAdvertiser?.stop()
        lanDirectServer?.stop()
        wifiDirectGroupManager?.stopGroup()
        sharedClient?.disconnect()
        AgentStateStore.update { it.copy(isServiceRunning = false) }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Cloudora Storage & Drop Agent",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Keeps Cloudora Agent connected for storage sync, LAN transfers, and Drop"
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AgentForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Cloudora Agent")
            .setContentText(text)
            .setSubText("Storage & Drop Agent")
            .setSmallIcon(R.drawable.ic_cloudora_notif)
            .setColor(0xFF151619.toInt())
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }
}
