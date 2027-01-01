package com.cloudora.client.transfer

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class UploadPolicy {
    VAULT_BACKUP,
    QUICK_DROP,
    CLOUD_PIN,
}

enum class UploadTransport {
    AUTO,
    LAN_DIRECT,
    DRIVE_DROP,
    CLOUD_STAGING,
}

data class UnifiedTransferSnapshot(
    val active: Boolean = false,
    val policy: UploadPolicy = UploadPolicy.VAULT_BACKUP,
    val transport: UploadTransport = UploadTransport.AUTO,
    val transferId: String = "",
    val title: String = "",
    val currentFile: String = "",
    val completedFiles: Int = 0,
    val totalFiles: Int = 0,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val paused: Boolean = false,
    val transferState: TransferLifecycleState = TransferLifecycleState.UPLOADING,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long = -1L,
    val resumedFromBytes: Long = 0L,
    val networkStatus: String = "",
    val statusMessage: String = "",
    val errorMessage: String = "",
    val updatedAtMs: Long = 0L,
) {
    val progress: Float
        get() = when {
            totalBytes > 0L -> (bytesTransferred.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            totalFiles > 0 -> (completedFiles.toFloat() / totalFiles.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }

    val remainingBytes: Long
        get() = (totalBytes - bytesTransferred).coerceAtLeast(0L)
}

/**
 * Single Unified Upload Bus shared across Files Upload, Auto-Backup, and Cloudora Drop.
 */
object UnifiedUploadBus {
    private val _state = MutableStateFlow(UnifiedTransferSnapshot())
    val state: StateFlow<UnifiedTransferSnapshot> = _state.asStateFlow()

    fun publish(snapshot: UnifiedTransferSnapshot) {
        _state.value = snapshot.copy(updatedAtMs = System.currentTimeMillis())
    }

    fun finish(policy: UploadPolicy, summaryMessage: String, totalFiles: Int = 0, totalBytes: Long = 0L) {
        _state.value = UnifiedTransferSnapshot(
            active = false,
            policy = policy,
            transport = _state.value.transport,
            completedFiles = totalFiles,
            totalFiles = totalFiles,
            bytesTransferred = totalBytes,
            totalBytes = totalBytes,
            paused = false,
            statusMessage = summaryMessage,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    fun fail(policy: UploadPolicy, error: String) {
        _state.value = _state.value.copy(
            active = false,
            policy = policy,
            paused = false,
            errorMessage = error,
            statusMessage = error,
            updatedAtMs = System.currentTimeMillis(),
        )
    }
}
