package com.cloudora.client.drop

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

data class DropSelectedMedia(
    val uri: Uri,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val mediaKind: String,
)

data class DropActiveProgress(
    val transferId: String = "",
    val state: DropTransferState = DropTransferState.CREATED,
    val currentFileName: String = "",
    val completedFiles: Int = 0,
    val totalFiles: Int = 0,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val error: String = "",
    val statusMessage: String = "",
)

data class PendingDropBatch(
    val items: List<DropSelectedMedia>,
    val recipient: DropDeviceRecord,
    val serverUrl: String,
    val cookie: String,
    val selectedAccountId: String,
)

object DropUploadStateBus {
    private val _progress = MutableStateFlow(DropActiveProgress())
    val progress: StateFlow<DropActiveProgress> = _progress.asStateFlow()

    val paused = AtomicBoolean(false)
    val cancelled = AtomicBoolean(false)
    private val autoPausedByNetwork = AtomicBoolean(false)
    @Volatile
    private var pendingBatch: PendingDropBatch? = null

    fun enqueueBatch(batch: PendingDropBatch) {
        pendingBatch = batch
        paused.set(false)
        cancelled.set(false)
        autoPausedByNetwork.set(false)
        _progress.value = DropActiveProgress(
            state = DropTransferState.UPLOADING,
            totalFiles = batch.items.size,
            totalBytes = batch.items.sumOf { it.sizeBytes },
        )
    }

    fun consumePendingBatch(): PendingDropBatch? {
        val b = pendingBatch
        pendingBatch = null
        return b
    }

    fun update(p: DropActiveProgress) {
        _progress.value = p
    }

    fun pause(byNetwork: Boolean) {
        paused.set(true)
        autoPausedByNetwork.set(byNetwork)
        val cur = _progress.value
        if (cur.state == DropTransferState.UPLOADING) {
            _progress.value = cur.copy(
                state = DropTransferState.PAUSED,
                statusMessage = if (byNetwork) "Paused — waiting for network" else "Paused by user",
            )
        }
    }

    fun resume() {
        paused.set(false)
        autoPausedByNetwork.set(false)
        val cur = _progress.value
        if (cur.state == DropTransferState.PAUSED) {
            _progress.value = cur.copy(state = DropTransferState.UPLOADING, statusMessage = "Resuming upload...")
        }
    }

    fun cancel() {
        cancelled.set(true)
        paused.set(false)
        autoPausedByNetwork.set(false)
        _progress.value = _progress.value.copy(state = DropTransferState.CANCELLED, statusMessage = "Cancelled")
    }

    fun isAutoPausedByNetwork(): Boolean = autoPausedByNetwork.get()

    fun markFinished(message: String) {
        _progress.value = _progress.value.copy(
            state = DropTransferState.READY,
            statusMessage = message,
            error = "",
        )
    }

    fun markFailed(err: String) {
        _progress.value = _progress.value.copy(
            state = DropTransferState.FAILED,
            error = err,
        )
    }

    private val _pkceResult = MutableStateFlow<Pair<String?, String?>>(null to null)
    val pkceResult: StateFlow<Pair<String?, String?>> = _pkceResult.asStateFlow()

    fun clearPkceResult() {
        _pkceResult.value = null to null
    }

    fun postPkceSuccess(email: String) {
        _pkceResult.value = email to null
    }

    fun postPkceError(err: String) {
        _pkceResult.value = null to err
    }
}

/**
 * Coordinates end-to-end Cloudora Drop sends:
 * Select -> Reserve 10 GB/day quota -> Encrypt streaming (XChaCha20-Poly1305) ->
 * Resumable Drive upload -> Immutable manifest publish to Cloudora-Drop/Manifests & Incoming.
 */
class DropTransferManager(
    private val context: Context,
    private val repository: DropRepository,
) {
    private val _progress = MutableStateFlow(DropActiveProgress())
    val progress: StateFlow<DropActiveProgress> = DropUploadStateBus.progress

    private fun publishProgress(p: DropActiveProgress) {
        _progress.value = p
        DropUploadStateBus.update(p)
    }

    fun cancelActive() {
        DropUploadStateBus.cancel()
    }

    fun computeSha256(uri: Uri): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(256 * 1024)
        context.contentResolver.openInputStream(uri)?.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun filterDuplicates(
        items: List<DropSelectedMedia>,
        receiverDeviceId: String,
        serverUrl: String,
        cookie: String,
    ): Pair<List<DropSelectedMedia>, Int> {
        if (items.isEmpty() || repository.settings.value.allowDuplicates) return items to 0
        val itemHashes = items.map { it to runCatching { computeSha256(it.uri) }.getOrDefault("") }
        val nonBlankHashes = itemHashes.mapNotNull { (_, h) -> h.takeIf { it.isNotBlank() } }.distinct()
        val backendHashes = com.cloudora.client.CloudApiClient.checkDropDuplicates(
            serverUrl = serverUrl,
            cookie = cookie,
            receiverDeviceId = receiverDeviceId,
            hashes = nonBlankHashes,
        ).getOrDefault(emptySet())
        val driveHashes = runCatching {
            val folders = repository.driveService.ensureFolderStructure()
            repository.driveService.fetchDeliveredHashesFromDrive(folders, receiverDeviceId)
        }.getOrDefault(emptySet())
        val historyHashes = repository.history.value
            .filter {
                it.receiverDeviceId == receiverDeviceId &&
                    (it.uploadStatus == DropTransferState.READY || it.uploadStatus == DropTransferState.COMPLETED)
            }
            .flatMap { it.files }
            .mapNotNull { it.sha256.trim().lowercase().takeIf { s -> s.isNotBlank() } }
            .toSet()
        val remoteExisting = backendHashes + driveHashes + historyHashes
        val seenInBatch = HashSet<String>()
        val unique = mutableListOf<DropSelectedMedia>()
        var skipped = 0
        for ((item, hash) in itemHashes) {
            if (hash.isNotBlank() && (hash in remoteExisting || !seenInBatch.add(hash))) {
                skipped++
            } else {
                unique.add(item)
            }
        }
        return unique to skipped
    }

    private fun waitWhilePaused() {
        while (DropUploadStateBus.paused.get() && !DropUploadStateBus.cancelled.get()) {
            Thread.sleep(300L)
        }
        if (DropUploadStateBus.cancelled.get()) throw IllegalStateException("Transfer cancelled")
    }

    fun resolveMediaMeta(uri: Uri): DropSelectedMedia {
        var name = "media_${System.currentTimeMillis()}"
        var size = 0L
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (nIdx >= 0) name = c.getString(nIdx) ?: name
                if (sIdx >= 0) size = c.getLong(sIdx)
            }
        }
        val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
        val ext = name.substringAfterLast('.', "").lowercase()
        val kind = when {
            mime.startsWith("video/") || ext in setOf("mp4", "mkv", "mov", "webm", "avi", "m4v", "3gp") -> "video"
            mime.startsWith("image/") || ext in setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp", "dng", "raw") -> "image"
            mime.startsWith("audio/") || ext in setOf("mp3", "wav", "m4a", "aac", "flac", "ogg", "opus") -> "audio"
            mime == "application/vnd.android.package-archive" || ext == "apk" -> "apk"
            ext in setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz") || mime.contains("zip") || mime.contains("compressed") -> "archive"
            mime.startsWith("text/") || mime == "application/pdf" || mime.contains("document") || mime.contains("msword") ||
                ext in setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "md", "rtf", "json", "xml") -> "document"
            else -> "other"
        }
        return DropSelectedMedia(uri, name, mime, size, kind)
    }

    fun sendMediaBatch(
        items: List<DropSelectedMedia>,
        recipient: DropDeviceRecord,
    ): Result<DropTransferManifest> = runCatching {
        require(repository.settings.value.enabled) { "Cloudora Drop is disabled in Settings" }
        require(items.isNotEmpty()) { "Select at least one file" }
        require(!recipient.revoked && recipient.approved) { "Recipient device is not approved" }

        DropUploadStateBus.cancelled.set(false)
        waitWhilePaused()
        repository.registerSelfAndFetchDevices()
        val totalPlain = items.sumOf { it.sizeBytes }
        val drive = repository.driveService
        val folders = drive.ensureFolderStructure()
        val usesAccountFallbackKey = recipient.publicKeyX25519B64.isBlank()
        val targetPubKey = if (usesAccountFallbackKey) {
            drive.getOrCreateDropAccountPublicKeyB64(folders)
        } else {
            recipient.publicKeyX25519B64
        }

        val transferId = "drop_${UUID.randomUUID()}"
        val nowIso = Instant.now().toString()
        val envelope = DropEncryptionService.createTransferEnvelope(transferId, targetPubKey)
        val uploadedItems = mutableListOf<DropFileItem>()
        val knownDeliveredHashes = if (repository.settings.value.allowDuplicates) {
            emptySet()
        } else {
            val driveSet = runCatching { drive.fetchDeliveredHashesFromDrive(folders, recipient.deviceId) }.getOrDefault(emptySet())
            val histSet = repository.history.value
                .filter {
                    it.receiverDeviceId == recipient.deviceId &&
                        (it.uploadStatus == DropTransferState.READY || it.uploadStatus == DropTransferState.COMPLETED)
                }
                .flatMap { it.files }
                .mapNotNull { it.sha256.trim().lowercase().takeIf { s -> s.isNotBlank() } }
                .toSet()
            driveSet + histSet
        }
        val seenHashesInBatch = HashSet<String>()
        var cumulativeBytes = 0L

        try {
            var manifest = DropTransferManifest(
                transferId = transferId,
                senderDeviceId = repository.getOrCreateDeviceId(),
                receiverDeviceId = recipient.deviceId,
                createdAt = nowIso,
                updatedAt = nowIso,
                files = emptyList(),
                totalSize = totalPlain,
                senderEphemeralPubB64 = envelope.senderEphemeralPubB64,
                wrappedTransferKeyB64 = envelope.wrappedTransferKeyB64,
                uploadStatus = DropTransferState.UPLOADING,
                revision = 1,
            )
            repository.saveManifestToHistory(manifest)

            val tmpDir = File(context.cacheDir, "drop_tx").apply { mkdirs() }
            val chunkSz = repository.settings.value.chunkSizeBytes

            items.forEachIndexed { idx, media ->
                waitWhilePaused()
                val fileId = UUID.randomUUID().toString().replace("-", "")
                val tmpCipher = File(tmpDir, "$fileId.cldrop")
                try {
                    publishProgress(
                        DropActiveProgress(
                            transferId = transferId,
                            state = DropTransferState.UPLOADING,
                            currentFileName = media.fileName,
                            completedFiles = idx,
                            totalFiles = items.size,
                            bytesTransferred = cumulativeBytes,
                            totalBytes = totalPlain,
                        ),
                    )
                    val (shaHex, cipherSize) = context.contentResolver.openInputStream(media.uri)?.use { plainIn ->
                        FileOutputStream(tmpCipher).use { cipherOut ->
                            DropEncryptionService.encryptStream(envelope.transferKey, fileId, plainIn, cipherOut)
                        }
                    } ?: throw IllegalStateException("Cannot read ${media.fileName}")

                    val normSha = shaHex.trim().lowercase()
                    if (!repository.settings.value.allowDuplicates &&
                        (normSha in knownDeliveredHashes || !seenHashesInBatch.add(normSha))
                    ) {
                        cumulativeBytes += media.sizeBytes
                        return@forEachIndexed
                    }

                    val targetFolder = when (media.mediaKind) {
                        "video" -> folders.mediaVideosId
                        "image" -> folders.mediaImagesId
                        "document" -> folders.mediaDocumentsId
                        "audio" -> folders.mediaAudioId
                        "archive" -> folders.mediaArchivesId
                        "apk" -> folders.mediaApksId
                        else -> folders.mediaOthersId
                    }
                    val neededBytes = cipherSize + 4L * 1024L * 1024L
                    while (drive.getDriveFreeBytes() < neededBytes) {
                        DropUploadStateBus.pause(byNetwork = false)
                        publishProgress(
                            DropActiveProgress(
                                transferId = transferId,
                                state = DropTransferState.PAUSED,
                                currentFileName = media.fileName,
                                completedFiles = idx,
                                totalFiles = items.size,
                                bytesTransferred = cumulativeBytes,
                                totalBytes = totalPlain,
                                statusMessage = "Paused — Drive full (waiting for Agent to receive & free space)",
                            ),
                        )
                        Thread.sleep(5_000L)
                        if (DropUploadStateBus.cancelled.get()) throw IllegalStateException("Transfer cancelled")
                        if (drive.getDriveFreeBytes() >= neededBytes) {
                            DropUploadStateBus.resume()
                            break
                        }
                        waitWhilePaused()
                    }
                    var driveId: String? = null
                    while (driveId == null) {
                        waitWhilePaused()
                        try {
                            driveId = drive.uploadFileResumable(
                                folderId = targetFolder,
                                fileName = "${transferId}_$fileId.cldrop",
                                sourceFile = tmpCipher,
                                chunkSizeBytes = chunkSz,
                                shouldCancel = { DropUploadStateBus.cancelled.get() || DropUploadStateBus.paused.get() },
                                onProgress = { sent, _ ->
                                    publishProgress(
                                        DropActiveProgress(
                                            transferId = transferId,
                                            state = DropTransferState.UPLOADING,
                                            currentFileName = media.fileName,
                                            completedFiles = idx,
                                            totalFiles = items.size,
                                            bytesTransferred = cumulativeBytes + minOf(sent, media.sizeBytes),
                                            totalBytes = totalPlain,
                                        ),
                                    )
                                },
                            )
                        } catch (t: Throwable) {
                            if (DropUploadStateBus.cancelled.get()) throw t
                            if (DropUploadStateBus.paused.get() || t is java.io.IOException) {
                                DropUploadStateBus.pause(byNetwork = !DropUploadStateBus.paused.get() || DropUploadStateBus.isAutoPausedByNetwork())
                                publishProgress(
                                    DropActiveProgress(
                                        transferId = transferId,
                                        state = DropTransferState.PAUSED,
                                        currentFileName = media.fileName,
                                        completedFiles = idx,
                                        totalFiles = items.size,
                                        bytesTransferred = cumulativeBytes,
                                        totalBytes = totalPlain,
                                        statusMessage = "Paused — waiting for network",
                                    ),
                                )
                                waitWhilePaused()
                            } else {
                                throw t
                            }
                        }
                    }
                    cumulativeBytes += media.sizeBytes
                    uploadedItems.add(
                        DropFileItem(
                            fileId = fileId,
                            fileName = media.fileName,
                            mimeType = media.mimeType,
                            plainSize = media.sizeBytes,
                            cipherSize = cipherSize,
                            sha256 = shaHex,
                            driveFileId = driveId,
                            capturedAtMs = System.currentTimeMillis(),
                            mediaKind = media.mediaKind,
                        )
                    )
                } finally {
                    runCatching { tmpCipher.delete() }
                }
            }

            val batchChecksum = uploadedItems.joinToString(":") { it.sha256 }
            manifest = manifest.copy(
                updatedAt = Instant.now().toString(),
                files = uploadedItems,
                checksum = batchChecksum,
                uploadStatus = DropTransferState.READY,
                revision = 2,
                keyScope = if (usesAccountFallbackKey) "account" else "device",
            )
            val manifestJson = manifest.toJson()
            drive.upsertJsonFile(folders.manifestsId, "$transferId.json", manifestJson)
            drive.upsertJsonFile(folders.transfersIncomingId, "${recipient.deviceId}_$transferId.json", manifestJson)
            repository.saveManifestToHistory(manifest)
            publishProgress(
                DropActiveProgress(
                    transferId = transferId,
                    state = DropTransferState.READY,
                    completedFiles = items.size,
                    totalFiles = items.size,
                    bytesTransferred = totalPlain,
                    totalBytes = totalPlain,
                ),
            )
            manifest
        } catch (t: Throwable) {
            if (DropUploadStateBus.cancelled.get()) {
                for (uploaded in uploadedItems) {
                    runCatching { drive.deleteDriveFile(uploaded.driveFileId) }
                }
            }
            val failState = if (DropUploadStateBus.cancelled.get()) DropTransferState.CANCELLED else DropTransferState.FAILED
            val failedManifest = DropTransferManifest(
                transferId = transferId,
                senderDeviceId = repository.getOrCreateDeviceId(),
                receiverDeviceId = recipient.deviceId,
                createdAt = nowIso,
                updatedAt = Instant.now().toString(),
                files = uploadedItems,
                totalSize = totalPlain,
                senderEphemeralPubB64 = envelope.senderEphemeralPubB64,
                wrappedTransferKeyB64 = envelope.wrappedTransferKeyB64,
                uploadStatus = failState,
                revision = 2,
                errorMessage = t.message ?: "Upload failed",
            )
            repository.saveManifestToHistory(failedManifest)
            publishProgress(DropUploadStateBus.progress.value.copy(state = failState, error = t.message ?: "Upload failed"))
            throw t
        } finally {
            envelope.transferKey.fill(0)
        }
    }
}
