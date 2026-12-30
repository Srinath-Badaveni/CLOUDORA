package com.cloudora.client.drop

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
import androidx.core.content.ContextCompat
import com.cloudora.client.CloudApiClient
import com.cloudora.client.MainActivity
import com.cloudora.client.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground Service for Cloudora Drop background uploads.
 * - Keeps uploading reliably when the user leaves the app or locks the screen.
 * - Automatically pauses when network drops and resumes when network returns.
 * - Shows live progress notification with Pause / Resume / Cancel actions.
 */
class DropUploadService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var uploadJob: Job? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    companion object {
        private const val CHANNEL_ID = "cloudora_drop_upload_channel"
        private const val NOTIF_ID = 4088
        private const val ACTION_START = "com.cloudora.client.drop.ACTION_START"
        private const val ACTION_PAUSE = "com.cloudora.client.drop.ACTION_PAUSE"
        private const val ACTION_RESUME = "com.cloudora.client.drop.ACTION_RESUME"
        private const val ACTION_CANCEL = "com.cloudora.client.drop.ACTION_CANCEL"
        private const val ACTION_PKCE_AUTH = "com.cloudora.client.drop.ACTION_PKCE_AUTH"
        private const val EXTRA_LOGIN_HINT = "login_hint"

        fun startPkceAuth(context: Context, loginHintEmail: String) {
            DropUploadStateBus.clearPkceResult()
            val intent = Intent(context, DropUploadService::class.java)
                .setAction(ACTION_PKCE_AUTH)
                .putExtra(EXTRA_LOGIN_HINT, loginHintEmail)
            ContextCompat.startForegroundService(context, intent)
        }

        fun startUpload(
            context: Context,
            items: List<DropSelectedMedia>,
            recipient: DropDeviceRecord,
            serverUrl: String,
            cookie: String?,
            selectedAccountId: String,
        ) {
            DropUploadStateBus.enqueueBatch(
                PendingDropBatch(
                    items = items,
                    recipient = recipient,
                    serverUrl = serverUrl,
                    cookie = cookie.orEmpty(),
                    selectedAccountId = selectedAccountId,
                ),
            )
            val intent = Intent(context, DropUploadService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun pause(context: Context) {
            DropUploadStateBus.pause(byNetwork = false)
            context.startService(Intent(context, DropUploadService::class.java).setAction(ACTION_PAUSE))
        }

        fun resume(context: Context) {
            DropUploadStateBus.resume()
            context.startService(Intent(context, DropUploadService::class.java).setAction(ACTION_RESUME))
        }

        fun cancel(context: Context) {
            DropUploadStateBus.cancel()
            context.startService(Intent(context, DropUploadService::class.java).setAction(ACTION_CANCEL))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        registerNetworkMonitor()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> {
                DropUploadStateBus.pause(byNetwork = false)
                updateNotification(DropUploadStateBus.progress.value)
                return START_NOT_STICKY
            }
            ACTION_RESUME -> {
                DropUploadStateBus.resume()
                updateNotification(DropUploadStateBus.progress.value)
                return START_STICKY
            }
            ACTION_CANCEL -> {
                DropUploadStateBus.cancel()
                uploadJob?.cancel()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PKCE_AUTH -> {
                val hint = intent.getStringExtra(EXTRA_LOGIN_HINT).orEmpty()
                val notif = NotificationCompat.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                    .setContentTitle("Cloudora Drop · Authorizing Google")
                    .setContentText("Waiting for Google sign-in in Chrome...")
                    .setOngoing(true)
                    .build()
                startForeground(NOTIF_ID, notif)
                uploadJob?.cancel()
                uploadJob = serviceScope.launch {
                    try {
                        val drive = DropDriveService(applicationContext)
                        val res = drive.runLoopbackPkceAuth(hint) { authUrl ->
                            val browserIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(authUrl)).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(browserIntent)
                        }
                        res.onSuccess { email ->
                            DropUploadStateBus.postPkceSuccess(email)
                        }.onFailure { err ->
                            DropUploadStateBus.postPkceError(err.message ?: "PKCE OAuth failed")
                        }
                    } finally {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
                return START_NOT_STICKY
            }
        }

        startForeground(NOTIF_ID, buildNotification(DropUploadStateBus.progress.value))
        val batch = DropUploadStateBus.consumePendingBatch() ?: return START_NOT_STICKY

        uploadJob?.cancel()
        val notifJob = serviceScope.launch {
            var lastPush = 0L
            DropUploadStateBus.progress.collect { p ->
                if (p.state != DropTransferState.UPLOADING && p.state != DropTransferState.PAUSED) {
                    return@collect
                }
                val now = System.currentTimeMillis()
                if (now - lastPush >= 400L || p.state == DropTransferState.PAUSED) {
                    lastPush = now
                    updateNotification(p)
                }
            }
        }
        uploadJob = serviceScope.launch {
            try {
                val repo = DropRepository(applicationContext)
                repo.driveService.ensureBackendCredentials(
                    batch.serverUrl,
                    batch.cookie,
                    batch.selectedAccountId,
                )
                val manager = DropTransferManager(applicationContext, repo)
                val (filteredItems, skippedDupes) = manager.filterDuplicates(
                    items = batch.items,
                    receiverDeviceId = batch.recipient.deviceId,
                    serverUrl = batch.serverUrl,
                    cookie = batch.cookie,
                )
                if (filteredItems.isEmpty()) {
                    val msg = "Skipped $skippedDupes duplicate file(s) already saved on ${batch.recipient.deviceName}"
                    DropUploadStateBus.markFinished(msg)
                    postFinalNotification("Cloudora Drop · Already Saved", msg)
                    return@launch
                }
                var totalFilesSent = 0
                var dispatchActiveCount = 0
                var accountsUsed = 0
                val res = manager.sendMediaBatchWithFailover(
                    items = filteredItems,
                    recipient = batch.recipient,
                    serverUrl = batch.serverUrl,
                    cookie = batch.cookie,
                    onAccountBatchReady = { acctId, manifest ->
                        accountsUsed++
                        totalFilesSent += manifest.files.size
                        if (batch.cookie.isNotBlank() && batch.serverUrl.startsWith("http")) {
                            runCatching {
                                CloudApiClient.dispatchDropTransfer(
                                    serverUrl = batch.serverUrl,
                                    cookie = batch.cookie,
                                    receiverDeviceId = batch.recipient.deviceId,
                                    accountId = acctId.ifBlank { batch.selectedAccountId },
                                    transferId = manifest.transferId,
                                    manifestJson = manifest.toJson(),
                                ).onSuccess { n -> if (n > 0) dispatchActiveCount += n }
                            }
                        }
                    },
                )
                res.onSuccess { manifest ->
                    val dupeSuffix = if (skippedDupes > 0) " (skipped $skippedDupes duplicate(s))" else ""
                    val count = if (totalFilesSent > 0) totalFilesSent else manifest.files.size
                    val splitNote = if (accountsUsed > 1) " across $accountsUsed Drive accounts" else ""
                    val msg = if (batch.cookie.isNotBlank() && batch.serverUrl.startsWith("http")) {
                        if (dispatchActiveCount > 0) "Sent $count file(s)$splitNote$dupeSuffix · Agent downloading now"
                        else "Sent $count file(s) to Drive$splitNote$dupeSuffix · Queued for Agent"
                    } else {
                        "Sent $count file(s)$dupeSuffix encrypted to ${batch.recipient.deviceName}"
                    }
                    DropUploadStateBus.markFinished(msg)
                    postFinalNotification("Cloudora Drop Sent", msg)
                }.onFailure { err ->
                    val msg = err.message ?: "Upload failed"
                    DropUploadStateBus.markFailed(msg)
                    postFinalNotification("Cloudora Drop Failed", msg)
                }
            } finally {
                notifJob.cancel()
                stopForeground(STOP_FOREGROUND_REMOVE)
                getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
                stopSelf()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        networkCallback?.let { runCatching { connectivityManager?.unregisterNetworkCallback(it) } }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun registerNetworkMonitor() {
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (DropUploadStateBus.isAutoPausedByNetwork()) {
                    DropUploadStateBus.resume()
                    updateNotification(DropUploadStateBus.progress.value)
                }
            }

            override fun onLost(network: Network) {
                val st = DropUploadStateBus.progress.value.state
                if (st == DropTransferState.UPLOADING) {
                    DropUploadStateBus.pause(byNetwork = true)
                    updateNotification(DropUploadStateBus.progress.value)
                }
            }
        }
        networkCallback = cb
        runCatching { connectivityManager?.registerDefaultNetworkCallback(cb) }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Cloudora Drop Uploads", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private fun updateNotification(p: DropActiveProgress) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIF_ID, buildNotification(p))
    }

    private fun postFinalNotification(title: String, text: String) {
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val nm = getSystemService(NotificationManager::class.java)
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloudora_notif)
            .setColor(0xFF7C8CFF.toInt())
            .setSubText("Cloudora Drop")
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        nm?.notify(NOTIF_ID + 1, notif)
    }

    private fun buildNotification(p: DropActiveProgress): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pct = if (p.totalBytes > 0L) ((p.bytesTransferred * 100L) / p.totalBytes).toInt().coerceIn(0, 100) else 0
        val isPaused = p.state == DropTransferState.PAUSED
        val title = when {
            isPaused && DropUploadStateBus.isAutoPausedByNetwork() -> "Cloudora Drop · Waiting for network"
            isPaused -> "Cloudora Drop · Paused ($pct%)"
            p.totalFiles > 0 -> "Cloudora Drop · Sending ${p.completedFiles + 1}/${p.totalFiles} ($pct%)"
            else -> "Cloudora Drop · Preparing upload..."
        }
        val text = buildString {
            if (p.currentFileName.isNotBlank()) append(p.currentFileName).append(" · ")
            append(formatNotifBytes(p.bytesTransferred)).append(" / ").append(formatNotifBytes(p.totalBytes))
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloudora_notif)
            .setColor(0xFF151619.toInt())
            .setSubText("Cloudora Drop")
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, pct, p.totalBytes <= 0L)

        if (isPaused) {
            val resumePi = PendingIntent.getService(
                this,
                1,
                Intent(this, DropUploadService::class.java).setAction(ACTION_RESUME),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(android.R.drawable.ic_media_play, "Resume", resumePi)
        } else {
            val pausePi = PendingIntent.getService(
                this,
                2,
                Intent(this, DropUploadService::class.java).setAction(ACTION_PAUSE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(android.R.drawable.ic_media_pause, "Pause", pausePi)
        }
        val cancelPi = PendingIntent.getService(
            this,
            3,
            Intent(this, DropUploadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPi)
        return builder.build()
    }

    private fun formatNotifBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB")
        var v = bytes.toDouble()
        var i = 0
        while (v >= 1024.0 && i < units.size - 1) {
            v /= 1024.0
            i++
        }
        return if (i == 0) "${v.toInt()} B" else String.format("%.1f %s", v, units[i])
    }
}
