package com.cloudora.client

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale

enum class UploadFileStatus {
    PENDING,
    UPLOADING,
    COMMITTED,
    SKIPPED,
    FAILED,
}

data class UploadFileEntry(
    val id: String,
    val name: String,
    val relativePath: String = "",
    val totalBytes: Long = 0L,
    val uploadedBytes: Long = 0L,
    val status: UploadFileStatus = UploadFileStatus.PENDING,
    val resumedFromBytes: Long = 0L,
    val error: String? = null,
)

data class UploadProgressSnapshot(
    val active: Boolean = false,
    val mode: String = "Upload",
    val currentFile: String = "",
    val fileIndex: Int = 0,
    val totalFiles: Int = 0,
    val fileBytesUploaded: Long = 0L,
    val fileTotalBytes: Long = 0L,
    val overallBytesUploaded: Long = 0L,
    val overallTotalBytes: Long = 0L,
    val uploadedCount: Int = 0,
    val resumedCount: Int = 0,
    val skippedCount: Int = 0,
    val failedCount: Int = 0,
    val statusMessage: String = "No active upload or backup.",
    val lastError: String? = null,
    val files: List<UploadFileEntry> = emptyList(),
    val recentItems: List<String> = emptyList(),
    val updatedAtMs: Long = 0L,
) {
    val overallProgress: Float
        get() = when {
            overallTotalBytes > 0L -> (overallBytesUploaded.toFloat() / overallTotalBytes.toFloat()).coerceIn(0f, 1f)
            totalFiles > 0 -> ((uploadedCount + skippedCount + failedCount).toFloat() / totalFiles.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }

    val fileProgress: Float
        get() = when {
            fileTotalBytes > 0L -> (fileBytesUploaded.toFloat() / fileTotalBytes.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }
}

object UploadProgressTracker {
    private val _state = MutableStateFlow(UploadProgressSnapshot())
    val state: StateFlow<UploadProgressSnapshot> = _state.asStateFlow()

    fun startSession(
        mode: String,
        totalFiles: Int,
        totalBytes: Long,
        files: List<UploadFileEntry> = emptyList(),
    ) {
        _state.value = UploadProgressSnapshot(
            active = true,
            mode = mode,
            currentFile = if (totalFiles > 0) "Preparing..." else "Scanning folders...",
            fileIndex = 0,
            totalFiles = totalFiles,
            fileBytesUploaded = 0L,
            fileTotalBytes = 0L,
            overallBytesUploaded = 0L,
            overallTotalBytes = totalBytes.coerceAtLeast(0L),
            uploadedCount = 0,
            resumedCount = 0,
            skippedCount = 0,
            failedCount = 0,
            statusMessage = "$mode started",
            lastError = null,
            files = files,
            recentItems = emptyList(),
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    fun updateTotals(totalFiles: Int, totalBytes: Long) {
        _state.update {
            it.copy(
                totalFiles = totalFiles.coerceAtLeast(it.totalFiles),
                overallTotalBytes = totalBytes.coerceAtLeast(it.overallTotalBytes),
                updatedAtMs = System.currentTimeMillis(),
            )
        }
        val cur = _state.value
        com.cloudora.client.transfer.UnifiedUploadBus.publish(
            com.cloudora.client.transfer.UnifiedTransferSnapshot(
                active = cur.active,
                policy = com.cloudora.client.transfer.UploadPolicy.VAULT_BACKUP,
                transport = com.cloudora.client.transfer.UploadTransport.AUTO,
                title = cur.mode,
                currentFile = cur.currentFile,
                completedFiles = cur.uploadedCount,
                totalFiles = cur.totalFiles,
                bytesTransferred = cur.overallBytesUploaded,
                totalBytes = cur.overallTotalBytes,
                statusMessage = cur.statusMessage,
            ),
        )
    }

    fun updateFileProgress(
        fileId: String = "",
        fileName: String,
        fileIndex: Int,
        fileUploadedBytes: Long,
        fileTotalBytes: Long,
        completedBytesBeforeFile: Long,
    ) {
        _state.update { cur ->
            val overallDone = (completedBytesBeforeFile + fileUploadedBytes).coerceAtLeast(0L)
            val newOverallTotal = maxOf(cur.overallTotalBytes, overallDone)
            val pct = if (newOverallTotal > 0L) ((overallDone * 100L) / newOverallTotal).toInt().coerceIn(0, 100) else 0
            val updatedFiles = if (fileId.isNotBlank() && cur.files.isNotEmpty()) {
                cur.files.map { entry ->
                    if (entry.id == fileId) {
                        entry.copy(
                            uploadedBytes = fileUploadedBytes.coerceAtLeast(0L),
                            totalBytes = maxOf(entry.totalBytes, fileTotalBytes.coerceAtLeast(0L)),
                            status = UploadFileStatus.UPLOADING,
                            error = null,
                        )
                    } else {
                        entry
                    }
                }
            } else {
                cur.files
            }
            cur.copy(
                active = true,
                currentFile = fileName,
                fileIndex = fileIndex,
                fileBytesUploaded = fileUploadedBytes.coerceAtLeast(0L),
                fileTotalBytes = fileTotalBytes.coerceAtLeast(0L),
                overallBytesUploaded = overallDone,
                overallTotalBytes = newOverallTotal,
                statusMessage = "${cur.mode}: $fileName ($pct%)",
                files = updatedFiles,
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    fun recordFileOutcome(
        fileId: String = "",
        fileName: String,
        uploaded: Boolean = false,
        resumedFromBytes: Long = 0L,
        skipped: Boolean = false,
        failed: Boolean = false,
        error: String? = null,
    ) {
        _state.update { cur ->
            val label = when {
                uploaded && resumedFromBytes > 0L -> "Resumed (${formatCompactBytes(resumedFromBytes)}) & committed: $fileName"
                uploaded -> "Committed: $fileName"
                skipped -> "Skipped (same file): $fileName"
                failed -> "Failed: $fileName${if (!error.isNullOrBlank()) " — $error" else ""}"
                else -> fileName
            }
            val nextStatus = when {
                uploaded -> UploadFileStatus.COMMITTED
                skipped -> UploadFileStatus.SKIPPED
                failed -> UploadFileStatus.FAILED
                else -> UploadFileStatus.PENDING
            }
            val updatedFiles = if (fileId.isNotBlank() && cur.files.isNotEmpty()) {
                cur.files.map { entry ->
                    if (entry.id == fileId) {
                        entry.copy(
                            uploadedBytes = if (uploaded || skipped) entry.totalBytes else entry.uploadedBytes,
                            status = nextStatus,
                            resumedFromBytes = resumedFromBytes,
                            error = error,
                        )
                    } else {
                        entry
                    }
                }
            } else {
                cur.files
            }
            cur.copy(
                uploadedCount = cur.uploadedCount + if (uploaded) 1 else 0,
                resumedCount = cur.resumedCount + if (uploaded && resumedFromBytes > 0L) 1 else 0,
                skippedCount = cur.skippedCount + if (skipped) 1 else 0,
                failedCount = cur.failedCount + if (failed) 1 else 0,
                lastError = error ?: cur.lastError,
                files = updatedFiles,
                recentItems = (listOf(label) + cur.recentItems).take(25),
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    fun finishSession(summaryMessage: String, lastError: String? = null) {
        _state.update { cur ->
            val finalBytes = if (cur.overallTotalBytes > 0L && lastError == null && cur.failedCount == 0) {
                cur.overallTotalBytes
            } else {
                cur.overallBytesUploaded
            }
            cur.copy(
                active = false,
                overallBytesUploaded = finalBytes,
                statusMessage = summaryMessage,
                lastError = lastError ?: cur.lastError,
                updatedAtMs = System.currentTimeMillis(),
            )
        }
        val snap = _state.value
        if (lastError != null) {
            com.cloudora.client.transfer.UnifiedUploadBus.fail(
                com.cloudora.client.transfer.UploadPolicy.VAULT_BACKUP,
                lastError,
            )
        } else {
            com.cloudora.client.transfer.UnifiedUploadBus.finish(
                policy = com.cloudora.client.transfer.UploadPolicy.VAULT_BACKUP,
                summaryMessage = summaryMessage,
                totalFiles = snap.totalFiles,
                totalBytes = snap.overallTotalBytes,
            )
        }
    }
}

object UploadNotificationHelper {
    private const val CHANNEL_ID = "cloudora_uploads"
    private const val NOTIFICATION_ID = 4102

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Uploads & Backups",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Shows live progress for Cloudora file uploads and folder backups"
                }
                mgr.createNotificationChannel(ch)
            }
        }
    }

    private fun canNotify(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return false
            }
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    private fun contentIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            4102,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun postProgress(context: Context, snapshot: UploadProgressSnapshot) {
        if (!snapshot.active || !canNotify(context)) return
        ensureChannel(context)

        val indeterminate = snapshot.overallTotalBytes <= 0L && snapshot.totalFiles <= 0
        val pct = (snapshot.overallProgress * 100f).toInt().coerceIn(0, 100)
        val countLabel = if (snapshot.totalFiles > 0 && snapshot.fileIndex > 0) {
            " (${snapshot.fileIndex}/${snapshot.totalFiles})"
        } else {
            ""
        }
        val title = "Cloudora ${snapshot.mode}$countLabel"
        val body = if (snapshot.currentFile.isNotBlank()) {
            "${snapshot.currentFile} • ${formatCompactBytes(snapshot.overallBytesUploaded)} / ${formatCompactBytes(snapshot.overallTotalBytes)} ($pct%)"
        } else {
            snapshot.statusMessage
        }

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloudora_notif)
            .setColor(0xFF151619.toInt())
            .setSubText("Backup & Upload")
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setProgress(100, pct, indeterminate)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent(context))
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notif)
        }
    }

    fun postCompleted(context: Context, snapshot: UploadProgressSnapshot) {
        if (!canNotify(context)) return
        ensureChannel(context)

        val hasFailure = snapshot.failedCount > 0 || !snapshot.lastError.isNullOrBlank()
        val title = if (hasFailure) {
            "Cloudora ${snapshot.mode} finished with issues"
        } else {
            "Cloudora ${snapshot.mode} complete"
        }
        val text = snapshot.statusMessage

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloudora_notif)
            .setColor(0xFF7C8CFF.toInt())
            .setSubText("Backup & Upload")
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setProgress(0, 0, false)
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(contentIntent(context))
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notif)
        }
    }
}

fun formatCompactBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}
