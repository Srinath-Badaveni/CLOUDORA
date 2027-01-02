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
        com.cloudora.client.transfer.UnifiedUploadBus.publish(
            com.cloudora.client.transfer.UnifiedTransferSnapshot(
                active = p.state == DropTransferState.UPLOADING || p.state == DropTransferState.PAUSED,
                policy = com.cloudora.client.transfer.UploadPolicy.QUICK_DROP,
                transport = com.cloudora.client.transfer.UploadTransport.DRIVE_DROP,
                transferId = p.transferId,
                title = "Cloudora Drop",
                currentFile = p.currentFileName,
                completedFiles = p.completedFiles,
                totalFiles = p.totalFiles,
                bytesTransferred = p.bytesTransferred,
                totalBytes = p.totalBytes,
                paused = p.state == DropTransferState.PAUSED,
                statusMessage = p.statusMessage,
                errorMessage = p.error,
            ),
        )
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

    @Volatile
    private var cachedRankedAccounts: List<String> = emptyList()
    @Volatile
    private var cachedRankedAtMs: Long = 0L

    fun sendMediaBatch(
        items: List<DropSelectedMedia>,
        recipient: DropDeviceRecord,
    ): Result<DropTransferManifest> = sendMediaBatchWithFailover(
        items = items,
        recipient = recipient,
        serverUrl = "",
        cookie = null,
        onAccountBatchReady = { _, _ -> },
    )

    fun sendMediaBatchWithFailover(
        items: List<DropSelectedMedia>,
        recipient: DropDeviceRecord,
        serverUrl: String,
        cookie: String?,
        onAccountBatchReady: (accountId: String, manifest: DropTransferManifest) -> Unit,
    ): Result<DropTransferManifest> = runCatching {
        require(repository.settings.value.enabled) { "Cloudora Drop is disabled in Settings" }
        require(items.isNotEmpty()) { "Select at least one file" }
        require(!recipient.revoked && recipient.approved) { "Recipient device is not approved" }

        val skipEncryption = com.cloudora.client.ClientPrefs(context).isSkipEncryptionEnabled()
        DropUploadStateBus.cancelled.set(false)
        waitWhilePaused()
        if (!skipEncryption && recipient.publicKeyX25519B64.isBlank()) {
            runCatching { repository.registerSelfAndFetchDevices() }
        }
        val totalPlain = items.sumOf { it.sizeBytes }
        val drive = repository.driveService
        val settings = repository.settings.value

        val rankedAccounts = run {
            val now = System.currentTimeMillis()
            if (cachedRankedAccounts.isNotEmpty() && (now - cachedRankedAtMs) < 60_000L) {
                cachedRankedAccounts
            } else {
                val overviewAccounts = if (serverUrl.startsWith("http") && !cookie.isNullOrBlank()) {
                    com.cloudora.client.CloudApiClient.fetchCloudServicesState(serverUrl, cookie)
                        .getOrNull()?.gdrive?.accounts.orEmpty()
                        .filter { it.enabled && !it.status.equals("reauth_required", ignoreCase = true) }
                } else {
                    emptyList()
                }
                val computed = if (overviewAccounts.isEmpty()) {
                    listOf(settings.selectedAccountId)
                } else {
                    val dropOnly = overviewAccounts.filter { it.mode.equals("drop", ignoreCase = true) }
                    val pool = if (dropOnly.isNotEmpty()) dropOnly else overviewAccounts
                    val rankIdx = settings.rankedAccountIds.withIndex().associate { it.value to it.index }
                    pool.sortedWith(
                        compareBy(
                            { rankIdx[it.id] ?: Int.MAX_VALUE },
                            { if (it.id == settings.selectedAccountId) 0 else 1 },
                            { -it.freeUsableBytes },
                        ),
                    ).map { it.id }
                }
                cachedRankedAccounts = computed
                cachedRankedAtMs = now
                computed
            }
        }

        val knownDeliveredHashes = if (settings.allowDuplicates) {
            emptySet()
        } else {
            val histSet = repository.history.value
                .filter {
                    it.receiverDeviceId == recipient.deviceId &&
                        (it.uploadStatus == DropTransferState.READY || it.uploadStatus == DropTransferState.COMPLETED)
                }
                .flatMap { it.files }
                .mapNotNull { it.sha256.trim().lowercase().takeIf { s -> s.isNotBlank() } }
                .toSet()
            histSet
        }
        val seenHashesInBatch = HashSet<String>()
        var cumulativeBytes = 0L
        val tmpDir = File(context.cacheDir, "drop_tx").apply { mkdirs() }
        val chunkSz = settings.chunkSizeBytes

        var acctIdx = 0
        var currentAccountId = rankedAccounts[acctIdx]
        var folders: DropDriveService.DropFolderIds? = null
        var usesAccountFallbackKey = recipient.publicKeyX25519B64.isBlank()
        var targetPubKey = recipient.publicKeyX25519B64
        var transferId = "drop_${UUID.randomUUID()}"
        var nowIso = Instant.now().toString()
        var envelope: DropEncryptionService.WrappedTransferEnvelope? = null
        var uploadedItems = mutableListOf<DropFileItem>()
        var pendingBatchItems = mutableListOf<DropFileItem>()
        var pendingBatchBytes = 0L
        var batchSeq = 0
        var manifest = DropTransferManifest(
            transferId = transferId,
            senderDeviceId = repository.getOrCreateDeviceId(),
            senderDeviceName = android.os.Build.MODEL ?: "Device",
            receiverDeviceId = recipient.deviceId,
            createdAt = nowIso,
            updatedAt = nowIso,
            files = emptyList(),
            totalSize = totalPlain,
        )
        var driveDeliveredHashes = emptySet<String>()
        var lastSealedManifest: DropTransferManifest? = null

        fun openAccountSession(acctId: String) {
            if (acctId.isNotBlank() &&
                acctId != drive.getActiveBackendAccountId() &&
                serverUrl.startsWith("http") &&
                !cookie.isNullOrBlank()
            ) {
                drive.switchToBackendAccount(serverUrl, cookie, acctId).getOrThrow()
            }
            val nextFolders = drive.ensureFolderStructure()
            folders = nextFolders
            usesAccountFallbackKey = !skipEncryption && recipient.publicKeyX25519B64.isBlank()
            targetPubKey = when {
                skipEncryption -> ""
                usesAccountFallbackKey -> drive.getOrCreateDropAccountPublicKeyB64(nextFolders)
                else -> recipient.publicKeyX25519B64
            }
            if (!settings.allowDuplicates) {
                driveDeliveredHashes = runCatching {
                    drive.fetchDeliveredHashesFromDrive(nextFolders, recipient.deviceId)
                }.getOrDefault(emptySet())
            }
            transferId = "drop_${UUID.randomUUID()}"
            nowIso = Instant.now().toString()
            envelope = if (skipEncryption) {
                null
            } else {
                try {
                    DropEncryptionService.createTransferEnvelope(transferId, targetPubKey)
                } catch (_: Throwable) {
                    usesAccountFallbackKey = true
                    targetPubKey = drive.getOrCreateDropAccountPublicKeyB64(nextFolders)
                    DropEncryptionService.createTransferEnvelope(transferId, targetPubKey)
                }
            }
            uploadedItems = mutableListOf()
            pendingBatchItems = mutableListOf()
            pendingBatchBytes = 0L
            batchSeq = 0
            manifest = DropTransferManifest(
                transferId = transferId,
                senderDeviceId = repository.getOrCreateDeviceId(),
                senderDeviceName = android.os.Build.MODEL ?: "Device",
                receiverDeviceId = recipient.deviceId,
                createdAt = nowIso,
                updatedAt = nowIso,
                files = emptyList(),
                totalSize = totalPlain,
                encrypted = !skipEncryption,
                encryptionVersion = if (skipEncryption) "plain" else "drop-xchacha20-v1",
                senderEphemeralPubB64 = envelope?.senderEphemeralPubB64 ?: "",
                wrappedTransferKeyB64 = envelope?.wrappedTransferKeyB64 ?: "",
                uploadStatus = DropTransferState.UPLOADING,
                revision = 1,
            )
            repository.saveManifestToHistory(manifest)
        }

        fun sealCurrentBatch(): DropTransferManifest? {
            if (pendingBatchItems.isEmpty()) return null
            val activeFolders = folders ?: return null
            val batchItems = pendingBatchItems.toList()
            pendingBatchItems.clear()
            pendingBatchBytes = 0L
            val batchTransferId = "${transferId}_b${batchSeq++}"
            val batchChecksum = batchItems.joinToString(":") { it.sha256 }
            val (batchEphPub, batchWrappedKey) = if (skipEncryption) {
                "" to ""
            } else {
                val activeEnv = envelope ?: return null
                DropEncryptionService.wrapExistingTransferKey(
                    transferId = batchTransferId,
                    transferKey = activeEnv.transferKey,
                    receiverPublicKeyX25519B64 = targetPubKey,
                )
            }
            val sealed = manifest.copy(
                transferId = batchTransferId,
                updatedAt = Instant.now().toString(),
                files = batchItems,
                totalSize = batchItems.sumOf { it.plainSize },
                checksum = batchChecksum,
                encrypted = !skipEncryption,
                encryptionVersion = if (skipEncryption) "plain" else "drop-xchacha20-v1",
                senderEphemeralPubB64 = batchEphPub,
                wrappedTransferKeyB64 = batchWrappedKey,
                uploadStatus = DropTransferState.READY,
                revision = 2,
                keyScope = if (skipEncryption) "plain" else if (usesAccountFallbackKey) "account" else "device",
            )
            val manifestJson = sealed.toJson()
            drive.upsertJsonFile(activeFolders.manifestsId, "$batchTransferId.json", manifestJson)
            drive.upsertJsonFile(activeFolders.transfersIncomingId, "${recipient.deviceId}_$batchTransferId.json", manifestJson)
            repository.saveManifestToHistory(sealed)
            onAccountBatchReady(currentAccountId, sealed)
            lastSealedManifest = sealed
            return sealed
        }

        // Initialize first reachable ranked account
        while (true) {
            try {
                openAccountSession(currentAccountId)
                break
            } catch (t: Throwable) {
                if (acctIdx + 1 < rankedAccounts.size) {
                    acctIdx++
                    currentAccountId = rankedAccounts[acctIdx]
                } else {
                    throw t
                }
            }
        }

        try {
            var idx = 0
            while (idx < items.size) {
                val media = items[idx]
                waitWhilePaused()
                val fileId = UUID.randomUUID().toString().replace("-", "")
                val tmpCipher = File(tmpDir, "$fileId.cldrop")
                var switchedAccount = false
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
                    var shaHex: String
                    var cipherSize: Long
                    var driveId: String? = null
                    var fileSessionUri = ""

                    if (skipEncryption && media.sizeBytes > 0L) {
                        cipherSize = media.sizeBytes
                        val neededBytes = cipherSize + 4L * 1024L * 1024L
                        if (drive.getDriveFreeBytes() < neededBytes && acctIdx + 1 < rankedAccounts.size) {
                            runCatching { sealCurrentBatch() }
                            acctIdx++
                            currentAccountId = rankedAccounts[acctIdx]
                            openAccountSession(currentAccountId)
                            switchedAccount = true
                            continue
                        }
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
                                    statusMessage = "Paused — All Drive accounts full (waiting for Agent)",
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

                        val activeFolders = folders ?: throw IllegalStateException("Drive folders not initialized")
                        val targetFolder = when (media.mediaKind) {
                            "video" -> activeFolders.mediaVideosId
                            "image" -> activeFolders.mediaImagesId
                            "document" -> activeFolders.mediaDocumentsId
                            "audio" -> activeFolders.mediaAudioId
                            "archive" -> activeFolders.mediaArchivesId
                            "apk" -> activeFolders.mediaApksId
                            else -> activeFolders.mediaOthersId
                        }

                        var streamedSha = ""
                        while (driveId == null) {
                            waitWhilePaused()
                            try {
                                val (id, hash) = drive.uploadUriResumable(
                                    context = context,
                                    folderId = targetFolder,
                                    fileName = media.fileName,
                                    sourceUri = media.uri,
                                    totalSize = media.sizeBytes,
                                    chunkSizeBytes = chunkSz,
                                    existingSessionUri = fileSessionUri,
                                    onSessionCreated = { uri -> fileSessionUri = uri },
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
                                driveId = id
                                streamedSha = hash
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
                                } else if (acctIdx + 1 < rankedAccounts.size) {
                                    runCatching { sealCurrentBatch() }
                                    acctIdx++
                                    currentAccountId = rankedAccounts[acctIdx]
                                    openAccountSession(currentAccountId)
                                    switchedAccount = true
                                    break
                                } else {
                                    throw t
                                }
                            }
                        }
                        if (switchedAccount) continue
                        shaHex = streamedSha
                        seenHashesInBatch.add(shaHex.trim().lowercase())
                    } else {
                        val (encSha, encSize) = context.contentResolver.openInputStream(media.uri)?.use { plainIn ->
                            FileOutputStream(tmpCipher).use { cipherOut ->
                                if (skipEncryption) {
                                    val md = java.security.MessageDigest.getInstance("SHA-256")
                                    val buf = ByteArray(256 * 1024)
                                    var totalCopied = 0L
                                    while (true) {
                                        val n = plainIn.read(buf)
                                        if (n <= 0) break
                                        md.update(buf, 0, n)
                                        cipherOut.write(buf, 0, n)
                                        totalCopied += n
                                    }
                                    cipherOut.flush()
                                    val hex = md.digest().joinToString("") { "%02x".format(it) }
                                    hex to totalCopied
                                } else {
                                    val activeEnv = envelope ?: throw IllegalStateException("Transfer envelope not initialized")
                                    DropEncryptionService.encryptStream(activeEnv.transferKey, fileId, plainIn, cipherOut)
                                }
                            }
                        } ?: throw IllegalStateException("Cannot read ${media.fileName}")
                        shaHex = encSha
                        cipherSize = encSize

                        val normSha = shaHex.trim().lowercase()
                        if (!settings.allowDuplicates &&
                            (normSha in knownDeliveredHashes || normSha in driveDeliveredHashes || !seenHashesInBatch.add(normSha))
                        ) {
                            cumulativeBytes += media.sizeBytes
                            idx++
                            continue
                        }

                        val neededBytes = cipherSize + 4L * 1024L * 1024L
                        if (drive.getDriveFreeBytes() < neededBytes) {
                            if (acctIdx + 1 < rankedAccounts.size) {
                                runCatching { sealCurrentBatch() }
                                acctIdx++
                                currentAccountId = rankedAccounts[acctIdx]
                                openAccountSession(currentAccountId)
                                switchedAccount = true
                                continue
                            }
                        }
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
                                    statusMessage = "Paused — All Drive accounts full (waiting for Agent)",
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

                        val activeFolders = folders ?: throw IllegalStateException("Drive folders not initialized")
                        val targetFolder = when (media.mediaKind) {
                            "video" -> activeFolders.mediaVideosId
                            "image" -> activeFolders.mediaImagesId
                            "document" -> activeFolders.mediaDocumentsId
                            "audio" -> activeFolders.mediaAudioId
                            "archive" -> activeFolders.mediaArchivesId
                            "apk" -> activeFolders.mediaApksId
                            else -> activeFolders.mediaOthersId
                        }

                        while (driveId == null) {
                            waitWhilePaused()
                            try {
                                driveId = drive.uploadFileResumable(
                                    folderId = targetFolder,
                                    fileName = "${transferId}_$fileId.cldrop",
                                    sourceFile = tmpCipher,
                                    chunkSizeBytes = chunkSz,
                                    existingSessionUri = fileSessionUri,
                                    onSessionCreated = { uri -> fileSessionUri = uri },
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
                                } else if (acctIdx + 1 < rankedAccounts.size) {
                                    runCatching { sealCurrentBatch() }
                                    acctIdx++
                                    currentAccountId = rankedAccounts[acctIdx]
                                    openAccountSession(currentAccountId)
                                    switchedAccount = true
                                    break
                                } else {
                                    throw t
                                }
                            }
                        }
                        if (switchedAccount) continue
                    }

                    cumulativeBytes += media.sizeBytes
                    val item = DropFileItem(
                        fileId = fileId,
                        fileName = media.fileName,
                        mimeType = media.mimeType,
                        plainSize = media.sizeBytes,
                        cipherSize = cipherSize,
                        sha256 = shaHex,
                        driveFileId = driveId!!,
                        capturedAtMs = System.currentTimeMillis(),
                        mediaKind = media.mediaKind,
                    )
                    uploadedItems.add(item)
                    pendingBatchItems.add(item)
                    pendingBatchBytes += item.plainSize
                    if (pendingBatchItems.size >= 25 || pendingBatchBytes >= 100L * 1024L * 1024L) {
                        runCatching { sealCurrentBatch() }
                    }
                    idx++
                } finally {
                    runCatching { tmpCipher.delete() }
                }
            }

            sealCurrentBatch()
            val finalManifest = lastSealedManifest ?: manifest.copy(
                updatedAt = Instant.now().toString(),
                uploadStatus = DropTransferState.READY,
                revision = 2,
            )
            publishProgress(
                DropActiveProgress(
                    transferId = finalManifest.transferId,
                    state = DropTransferState.READY,
                    completedFiles = items.size,
                    totalFiles = items.size,
                    bytesTransferred = totalPlain,
                    totalBytes = totalPlain,
                ),
            )
            finalManifest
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
                senderEphemeralPubB64 = envelope?.senderEphemeralPubB64 ?: "",
                wrappedTransferKeyB64 = envelope?.wrappedTransferKeyB64 ?: "",
                uploadStatus = failState,
                revision = 2,
                errorMessage = t.message ?: "Upload failed",
            )
            repository.saveManifestToHistory(failedManifest)
            publishProgress(DropUploadStateBus.progress.value.copy(state = failState, error = t.message ?: "Upload failed"))
            throw t
        } finally {
            envelope?.transferKey?.fill(0)
        }
    }
}
