package com.pocketcloud.agent.drop

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import com.pocketcloud.agent.security.CredentialStore
import com.pocketcloud.agent.security.LocalVaultCrypto
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.time.Instant

/**
 * Processes approved incoming Cloudora Drop transfers on Android Agent:
 * Validate sender -> Download encrypted blob -> Decrypt XChaCha20-Poly1305 ->
 * Verify SHA-256 -> Save to Pictures/Cloudora-Inbox/ -> Verify backup -> Optional cleanup.
 */
class DropTransferProcessor(
    private val context: Context,
    private val identity: DropDeviceIdentityManager = DropDeviceIdentityManager(context),
    private val driveRepo: DropDriveRepository = DropDriveRepository(identity),
    private val backupVerifier: DropBackupVerifier = DropBackupVerifier(driveRepo),
    private val cleanupManager: DropCleanupManager = DropCleanupManager(context, identity),
    private val notifications: DropNotificationManager = DropNotificationManager(context),
) {
    companion object {
        private val processLock = Any()
    }

    fun processDirectManifest(manifest: JSONObject, accountId: String = ""): Boolean = synchronized(processLock) {
        if (!identity.isEnabled() || !identity.isAuthenticated()) return false
        val transferId = manifest.optString("transferId", "")
        if (transferId.isBlank()) return false
        return runCatching {
            if (accountId.isNotBlank()) driveRepo.switchBackendAccount(accountId)
            val folders = driveRepo.ensureFolderStructure()
            if (driveRepo.findFileInFolder(folders.transfersCompletedId, "$transferId.json") != null) {
                driveRepo.ackTransferOnBackend(transferId, "RECEIVED")
                return true
            }
            processSingleTransfer("", manifest, folders)
            driveRepo.findFileInFolder(folders.transfersIncomingId, "${identity.getDeviceId()}_$transferId.json")?.let { (incId, _) ->
                runCatching { driveRepo.deleteDriveFile(incId) }
            }
            val deliveredHashes = mutableListOf<String>()
            val deliveredArr = org.json.JSONArray().apply {
                val filesArr = manifest.optJSONArray("files") ?: org.json.JSONArray()
                for (i in 0 until filesArr.length()) {
                    val f = filesArr.optJSONObject(i) ?: continue
                    val sha = f.optString("sha256", "")
                    if (sha.isNotBlank()) deliveredHashes.add(sha)
                    put(
                        JSONObject().apply {
                            put("sha256", sha)
                            put("fileName", f.optString("fileName", ""))
                            put("plainSize", f.optLong("plainSize", 0L))
                        },
                    )
                }
            }
            runCatching { driveRepo.appendDeliveredHashesToDrive(identity.getDeviceId(), deliveredHashes) }
            driveRepo.ackTransferOnBackend(transferId, "RECEIVED", deliveredFiles = deliveredArr)
            true
        }.onFailure { err ->
            val msg = err.message ?: "Receive failed"
            android.util.Log.e("CloudoraDrop", "Direct drop $transferId failed: $msg", err)
            notifications.showError("Cloudora Drop Error", msg)
            com.pocketcloud.agent.network.AgentStateStore.update { it.copy(lastError = "Drop: $msg") }
            driveRepo.ackTransferOnBackend(transferId, "FAILED", msg)
        }.getOrDefault(false)
    }

    fun processPendingIncoming(): Int = synchronized(processLock) {
        if (!identity.isEnabled() || !identity.isAuthenticated()) return 0
        var totalProcessed = 0
        val backendPending = driveRepo.fetchPendingFromBackend()
        for ((acctId, manifest) in backendPending) {
            if (processDirectManifest(manifest, acctId)) totalProcessed++
        }
        val preferred = identity.getPreferredAccountId()
        val accountIdsToCheck = runCatching {
            val all = driveRepo.listBackendAccountIds()
            when {
                all.isNotEmpty() && preferred.isNotBlank() -> (listOf(preferred) + all).distinct()
                all.isNotEmpty() -> all
                preferred.isNotBlank() -> listOf(preferred)
                else -> listOf("")
            }
        }.onFailure { err ->
            val msg = err.message ?: "Account lookup failed"
            android.util.Log.e("CloudoraDrop", "Drop account lookup failed: $msg", err)
            notifications.showError("Cloudora Drop Error", msg)
            com.pocketcloud.agent.network.AgentStateStore.update { it.copy(lastError = "Drop: $msg") }
        }.getOrElse { return totalProcessed }

        for (acctId in accountIdsToCheck) {
            runCatching {
                if (acctId.isNotBlank()) driveRepo.switchBackendAccount(acctId)
                driveRepo.registerSelfDevice()
                val incoming = driveRepo.listIncomingManifestsForSelf()
                if (incoming.isNotEmpty()) {
                    totalProcessed += processAccountIncoming(incoming)
                }
            }.onFailure { err ->
                val msg = err.message ?: "Drop sync failed"
                android.util.Log.e("CloudoraDrop", "Drop sync failed for $acctId: $msg", err)
                notifications.showError("Cloudora Drop Error", msg)
                com.pocketcloud.agent.network.AgentStateStore.update { it.copy(lastError = "Drop: $msg") }
            }
        }
        return totalProcessed
    }

    private fun processAccountIncoming(incoming: List<Pair<String, JSONObject>>): Int {
        val folders = driveRepo.ensureFolderStructure()
        var processed = 0
        for ((incomingDriveFileId, manifest) in incoming) {
            val transferId = manifest.optString("transferId", "")
            val senderId = manifest.optString("senderDeviceId", "")
            if (transferId.isBlank() || senderId.isBlank()) continue
            if (driveRepo.findFileInFolder(folders.transfersCompletedId, "$transferId.json") != null) {
                runCatching { driveRepo.deleteDriveFile(incomingDriveFileId) }
                continue // Duplicate manifest detection
            }
            if (!senderId.equals("web", ignoreCase = true) && driveRepo.findFileInFolder(folders.deviceRegistryId, "$senderId.json") != null && !driveRepo.isSenderApproved(senderId)) {
                manifest.put("downloadStatus", "FAILED")
                manifest.put("errorMessage", "Sender device $senderId is revoked")
                manifest.put("revision", manifest.optInt("revision", 1) + 1)
                driveRepo.upsertJsonFile(folders.transfersFailedId, "$transferId.json", manifest)
                continue
            }

            runCatching {
                processSingleTransfer(incomingDriveFileId, manifest, folders)
                processed++
            }.onFailure { err ->
                val msg = err.message ?: "Receive failed"
                android.util.Log.e("CloudoraDrop", "Drop transfer $transferId failed: $msg", err)
                notifications.showError("Cloudora Drop Error", msg)
                com.pocketcloud.agent.network.AgentStateStore.update { it.copy(lastError = "Drop: $msg") }
                manifest.put("downloadStatus", "FAILED")
                manifest.put("errorMessage", msg)
                manifest.put("updatedAt", Instant.now().toString())
                manifest.put("revision", manifest.optInt("revision", 1) + 1)
                runCatching { driveRepo.upsertJsonFile(folders.transfersFailedId, "$transferId.json", manifest) }
            }
        }
        return processed
    }

    private fun processSingleTransfer(
        incomingDriveFileId: String,
        manifest: JSONObject,
        folders: DropDriveRepository.FolderIds,
    ) {
        val transferId = manifest.getString("transferId")
        val ephPub = manifest.getString("senderEphemeralPubB64")
        val wrappedKey = manifest.getString("wrappedTransferKeyB64")
        val baseTransferId = transferId.substringBeforeLast('_', "").takeIf {
            transferId.contains('_') && transferId.substringAfterLast('_').all { ch -> ch.isDigit() }
        }
        fun unwrapWithAad(tid: String): ByteArray {
            fun unwrapWithAccountKey(): ByteArray {
                val (accPub, accPriv) = driveRepo.getDropAccountKeyPair()
                    ?: throw IllegalStateException("Missing Drop account fallback key on Drive")
                val kek = LocalVaultCrypto.deriveTransitKey(
                    agentPriv = accPriv,
                    agentPub = accPub,
                    clientPubB64 = ephPub,
                )
                return try {
                    LocalVaultCrypto.aeadDecrypt(kek, wrappedKey, "drop-key:$tid")
                } finally {
                    kek.fill(0)
                }
            }
            return if (manifest.optString("keyScope") == "account") {
                unwrapWithAccountKey()
            } else {
                runCatching { identity.unwrapTransferKey(tid, ephPub, wrappedKey) }
                    .getOrElse { unwrapWithAccountKey() }
            }
        }
        val isEncrypted = manifest.optBoolean("encrypted", true) &&
            !manifest.optString("encryptionVersion", "").equals("plain", ignoreCase = true)
        val transferKey = if (!isEncrypted) {
            ByteArray(0)
        } else {
            runCatching { unwrapWithAad(transferId) }
                .getOrElse { firstErr ->
                    if (baseTransferId != null) {
                        runCatching { unwrapWithAad(baseTransferId) }.getOrElse { throw firstErr }
                    } else {
                        throw firstErr
                    }
                }
        }
        val tmpDir = File(context.cacheDir, "drop_rx").apply { mkdirs() }
        val savedUris = java.util.Collections.synchronizedList(mutableListOf<Uri>())
        val rawDevName = manifest.optString("senderDeviceName", "")
            .ifBlank { manifest.optString("senderDeviceId", "") }
            .ifBlank { identity.getDeviceName() }
        val deviceTag = rawDevName.trim().replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').ifBlank { "Device" }
        val missingCount = java.util.concurrent.atomic.AtomicInteger(0)
        val completedCount = java.util.concurrent.atomic.AtomicInteger(0)

        try {
            val files = manifest.getJSONArray("files")
            val totalCount = files.length().coerceAtLeast(1)
            notifications.showProgress("Cloudora Drop", "Receiving ${files.length()} file(s)...", 0)

            var hasLargeFile = false
            for (i in 0 until files.length()) {
                val sz = files.getJSONObject(i).optLong("cipherSize", files.getJSONObject(i).optLong("plainSize", 0L))
                if (sz >= 10L * 1024L * 1024L) {
                    hasLargeFile = true
                    break
                }
            }
            val parallelism = minOf(if (hasLargeFile) 2 else 4, totalCount)
            val pool = java.util.concurrent.Executors.newFixedThreadPool(parallelism)
            try {
                val futures = (0 until files.length()).map { i ->
                    val f = files.getJSONObject(i)
                    pool.submit {
                        downloadAndSaveSingleFile(
                            f = f,
                            tmpDir = tmpDir,
                            isEncrypted = isEncrypted,
                            transferKey = transferKey,
                            deviceTag = deviceTag,
                            totalCount = totalCount,
                            savedUris = savedUris,
                            missingCount = missingCount,
                            completedCount = completedCount,
                        )
                    }
                }
                for (fut in futures) {
                    try {
                        fut.get()
                    } catch (e: java.util.concurrent.ExecutionException) {
                        throw (e.cause ?: e)
                    }
                }
            } finally {
                pool.shutdownNow()
            }

            val backupTarget = identity.getBackupTarget()
            val ver = backupVerifier.verifyTransferBackup(manifest, backupTarget)
            val cleanupStatus = cleanupManager.cleanupIfVerified(transferId, savedUris, ver)

            // Delete encrypted media blobs + incoming queue manifest from Google Drive once saved on Agent
            val driveIdsToDelete = mutableListOf<String>()
            for (i in 0 until files.length()) {
                val fid = files.getJSONObject(i).optString("driveFileId", "")
                if (fid.isNotBlank()) driveIdsToDelete.add(fid)
            }
            var deletedCount = 0
            for (fid in driveIdsToDelete) {
                if (runCatching { driveRepo.deleteDriveFile(fid) }.getOrDefault(false)) deletedCount++
            }
            runCatching { driveRepo.deleteDriveFile(incomingDriveFileId) }
            driveRepo.findFileInFolder(folders.manifestsId, "$transferId.json")?.let { (mId, _) ->
                runCatching { driveRepo.deleteDriveFile(mId) }
            }
            if (savedUris.isEmpty() && missingCount.get() > 0) {
                notifications.clearProgress()
                return
            }

            manifest.put("downloadStatus", "RECEIVED")
            manifest.put("backupStatus", if (ver.verified) "BACKED_UP" else "BACKUP_PENDING")
            manifest.put("cleanupStatus", "DELETED_FROM_DRIVE:$deletedCount/${driveIdsToDelete.size}:$cleanupStatus")
            manifest.put("updatedAt", Instant.now().toString())
            manifest.put("revision", manifest.optInt("revision", 1) + 1)

            val deliveredHashes = mutableListOf<String>()
            val deliveredArr = org.json.JSONArray().apply {
                for (i in 0 until files.length()) {
                    val f = files.optJSONObject(i) ?: continue
                    val sha = f.optString("sha256", "")
                    if (sha.isNotBlank()) deliveredHashes.add(sha)
                    put(
                        JSONObject().apply {
                            put("sha256", sha)
                            put("fileName", f.optString("fileName", ""))
                            put("plainSize", f.optLong("plainSize", 0L))
                        },
                    )
                }
            }
            runCatching { driveRepo.appendDeliveredHashesToDrive(identity.getDeviceId(), deliveredHashes) }
            driveRepo.ackTransferOnBackend(transferId, "RECEIVED", deliveredFiles = deliveredArr)

            notifications.showCompleted("Cloudora Drop", "Saved ${savedUris.size} file(s) to ${identity.getDestinationFolder()}")
        } finally {
            notifications.clearProgress()
            transferKey.fill(0)
        }
    }

    private fun downloadAndSaveSingleFile(
        f: JSONObject,
        tmpDir: File,
        isEncrypted: Boolean,
        transferKey: ByteArray,
        deviceTag: String,
        totalCount: Int,
        savedUris: MutableList<Uri>,
        missingCount: java.util.concurrent.atomic.AtomicInteger,
        completedCount: java.util.concurrent.atomic.AtomicInteger,
    ) {
        val fileId = f.getString("fileId")
        val driveFileId = f.getString("driveFileId")
        val fileName = f.getString("fileName")
        val mimeType = f.optString("mimeType", "application/octet-stream")
        val expectedSha = f.getString("sha256")
        val mediaKind = f.optString("mediaKind", "image")
        val capturedAtMs = f.optLong("capturedAtMs", System.currentTimeMillis())

        val tmpCipher = File(tmpDir, "$fileId.cldrop")
        try {
            try {
                var lastNotifMs = 0L
                driveRepo.downloadDriveFile(driveFileId, tmpCipher) { dlBytes, totalBytes ->
                    val now = System.currentTimeMillis()
                    if (now - lastNotifMs >= 600L) {
                        lastNotifMs = now
                        val pct = if (totalBytes > 0L) {
                            ((dlBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                        } else -1
                        val mbDone = dlBytes / (1024 * 1024)
                        val label = if (totalBytes > 0L) {
                            val mbTotal = (totalBytes / (1024 * 1024)).coerceAtLeast(1L)
                            "Downloading $fileName ($mbDone/$mbTotal MB · $pct%)"
                        } else {
                            "Downloading $fileName ($mbDone MB)"
                        }
                        notifications.showProgress("Cloudora Drop (${completedCount.get()}/$totalCount)", label, pct)
                    }
                }
            } catch (dlErr: Throwable) {
                if (dlErr.message?.contains("(404)") == true) {
                    android.util.Log.w("CloudoraDrop", "Drive file $driveFileId already deleted (404), skipping $fileName")
                    missingCount.incrementAndGet()
                    return
                }
                throw dlErr
            }
            val (destUri, isSaf) = createDestinationEntry(fileName, mimeType, mediaKind, capturedAtMs, deviceTag)
            try {
                val actualSha = FileInputStream(tmpCipher).use { cin ->
                    val outStream = try {
                        context.contentResolver.openOutputStream(destUri, if (isSaf) "wt" else "w")
                            ?: context.contentResolver.openOutputStream(destUri)
                    } catch (_: IllegalArgumentException) {
                        context.contentResolver.openOutputStream(destUri)
                    } ?: throw IllegalStateException("Cannot write $fileName")
                    outStream.use { pout ->
                        val sha = if (isEncrypted) {
                            decryptDropStream(transferKey, fileId, cin, pout)
                        } else {
                            copyAndHashPlainStream(cin, pout)
                        }
                        pout.flush()
                        sha
                    }
                }
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    deleteDestinationEntry(destUri, isSaf)
                    throw IllegalStateException("Checksum mismatch for $fileName")
                }
                if (!isSaf) finalizeMediaStoreEntry(destUri)
                savedUris.add(destUri)
            } catch (t: Throwable) {
                deleteDestinationEntry(destUri, isSaf)
                throw t
            }
        } finally {
            runCatching { tmpCipher.delete() }
        }
        val done = completedCount.incrementAndGet()
        val pct = (done * 100) / totalCount
        notifications.showProgress("Cloudora Drop", "Received $done/$totalCount", pct)
    }

    private fun copyAndHashPlainStream(
        plainIn: java.io.InputStream,
        plainOut: java.io.OutputStream,
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(256 * 1024)
        while (true) {
            val n = plainIn.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
            plainOut.write(buf, 0, n)
        }
        plainOut.flush()
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun decryptDropStream(
        transferKey: ByteArray,
        fileId: String,
        cipherIn: java.io.InputStream,
        plainOut: java.io.OutputStream,
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        val digestOut = java.security.DigestOutputStream(plainOut, md)
        LocalVaultCrypto.decryptV2WithFekToStream(
            fek = transferKey,
            fileId = "drop_$fileId",
            keyVersion = 1,
            cipherIn = cipherIn,
            plainOut = digestOut,
        )
        digestOut.flush()
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun createDestinationEntry(
        rawName: String,
        mimeType: String,
        mediaKind: String,
        capturedAtMs: Long,
        deviceTag: String = "Device",
    ): Pair<Uri, Boolean> {
        val vol = identity.getDestinationVolume()
        val credStore = CredentialStore(context)
        val sdUri = credStore.getVolumeUri("microsd")
        val internalUri = credStore.getVolumeUri("internal")
        val chosenSafUri = when (vol) {
            "microsd" -> {
                if (sdUri == null) throw IllegalStateException("SD Card is not authorized in Agent Storage tab")
                sdUri
            }
            "internal" -> internalUri
            else -> sdUri ?: internalUri
        }
        if (chosenSafUri != null) {
            val root = DocumentFile.fromTreeUri(context, chosenSafUri)
            if (root != null && root.canWrite()) {
                val categoryDirName = resolveCategoryFolderName(mediaKind, mimeType, rawName, deviceTag)
                val targetDir = root.findFile(categoryDirName)?.takeIf { it.isDirectory }
                    ?: root.listFiles().firstOrNull {
                        it.isDirectory && it.name.equals(categoryDirName, ignoreCase = true)
                    }
                    ?: root.createDirectory(categoryDirName)
                    ?: root.findFile(categoryDirName)?.takeIf { it.isDirectory }
                    ?: throw IllegalStateException("Cannot create folder $categoryDirName on selected storage")
                val safeMime = normalizeMime(mimeType, mediaKind)
                val uniqueName = makeUniqueSafName(targetDir, rawName)
                val created = targetDir.createFile(safeMime, uniqueName)
                    ?: throw IllegalStateException("Cannot create $uniqueName in $categoryDirName")
                return created.uri to true
            } else if (vol == "microsd") {
                throw IllegalStateException("SD Card is not writable or mounted")
            }
        }
        return insertMediaStoreEntry(rawName, mimeType, mediaKind, capturedAtMs, deviceTag) to false
    }

    private fun resolveCategoryFolderName(mediaKind: String, mimeType: String, rawName: String, deviceTag: String = "Device"): String {
        val ext = rawName.substringAfterLast('.', "").lowercase()
        return when {
            mediaKind == "image" || mediaKind == "video" ||
                mimeType.startsWith("image/") || mimeType.startsWith("video/") -> "photos_Videos_$deviceTag"
            mediaKind == "audio" || mimeType.startsWith("audio/") ||
                ext in setOf("mp3", "wav", "m4a", "aac", "flac", "ogg", "opus") -> "Audio"
            mediaKind == "apk" || mimeType == "application/vnd.android.package-archive" || ext == "apk" -> "APKs"
            mediaKind == "archive" || ext in setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz") -> "Archives"
            mediaKind == "document" || mimeType.startsWith("text/") || mimeType == "application/pdf" ||
                mimeType.contains("document") || mimeType.contains("msword") ||
                ext in setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "md", "rtf", "json", "xml") -> "Documents"
            else -> "Others"
        }
    }

    private fun makeUniqueSafName(dir: DocumentFile, rawName: String): String {
        if (dir.findFile(rawName) == null) return rawName
        val dot = rawName.lastIndexOf('.')
        val base = if (dot > 0) rawName.substring(0, dot) else rawName
        val ext = if (dot > 0) rawName.substring(dot) else ""
        var idx = 1
        while (idx < 1000) {
            val candidate = "${base}_$idx$ext"
            if (dir.findFile(candidate) == null) return candidate
            idx++
        }
        return "${base}_${System.currentTimeMillis()}$ext"
    }

    private fun deleteDestinationEntry(uri: Uri, isSaf: Boolean) {
        if (isSaf) {
            runCatching { DocumentFile.fromSingleUri(context, uri)?.delete() }
        } else {
            runCatching { context.contentResolver.delete(uri, null, null) }
        }
    }

    private fun normalizeMime(mimeType: String, mediaKind: String): String {
        val isVideo = mediaKind == "video" || mimeType.startsWith("video/")
        val isImage = mediaKind == "image" || mimeType.startsWith("image/")
        return when {
            mimeType.isNotBlank() && mimeType != "application/octet-stream" && !mimeType.endsWith("/*") -> mimeType
            isVideo -> "video/mp4"
            isImage -> "image/jpeg"
            else -> "application/octet-stream"
        }
    }

    private fun insertMediaStoreEntry(
        rawName: String,
        mimeType: String,
        mediaKind: String,
        capturedAtMs: Long,
        deviceTag: String = "Device",
    ): Uri {
        val category = resolveCategoryFolderName(mediaKind, mimeType, rawName, deviceTag)
        val isVideo = mediaKind == "video" || mimeType.startsWith("video/")
        val isImage = mediaKind == "image" || mimeType.startsWith("image/")
        val isMedia = isVideo || isImage
        val safeMime = normalizeMime(mimeType, mediaKind)
        val collection = when {
            isVideo -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            isImage -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        // Photos & Videos are combined into DCIM/photos_Videos_<Device>; all other file types go into Download/Cloudora-Inbox/<Category>
        val relPath = if (isMedia) {
            "DCIM/photos_Videos_$deviceTag"
        } else {
            "Download/Cloudora-Inbox/$category"
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, rawName)
            put(MediaStore.MediaColumns.MIME_TYPE, safeMime)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                if (isMedia) put(MediaStore.MediaColumns.DATE_TAKEN, capturedAtMs)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        return context.contentResolver.insert(collection, values)
            ?: throw IllegalStateException("MediaStore insert failed for $rawName")
    }

    private fun finalizeMediaStoreEntry(uri: Uri) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            context.contentResolver.update(uri, values, null, null)
        }
    }
}
