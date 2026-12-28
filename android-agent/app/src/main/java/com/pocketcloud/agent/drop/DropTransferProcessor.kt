package com.pocketcloud.agent.drop

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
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
            driveRepo.ackTransferOnBackend(transferId, "RECEIVED")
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
            if (preferred.isNotBlank()) {
                listOf(preferred)
            } else {
                driveRepo.listBackendAccountIds().ifEmpty { listOf("") }
            }
        }.onFailure { err ->
            val msg = err.message ?: "Account lookup failed"
            android.util.Log.e("CloudoraDrop", "Drop account lookup failed: $msg", err)
            notifications.showError("Cloudora Drop Error", msg)
            com.pocketcloud.agent.network.AgentStateStore.update { it.copy(lastError = "Drop: $msg") }
        }.getOrElse { return 0 }

        var totalProcessed = 0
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
        val transferKey = if (manifest.optString("keyScope") == "account") {
            val (accPub, accPriv) = driveRepo.getDropAccountKeyPair()
                ?: throw IllegalStateException("Missing Drop account fallback key on Drive")
            val kek = LocalVaultCrypto.deriveTransitKey(
                agentPriv = accPriv,
                agentPub = accPub,
                clientPubB64 = ephPub,
            )
            try {
                LocalVaultCrypto.aeadDecrypt(kek, wrappedKey, "drop-key:$transferId")
            } finally {
                kek.fill(0)
            }
        } else {
            identity.unwrapTransferKey(transferId, ephPub, wrappedKey)
        }
        val tmpDir = File(context.cacheDir, "drop_rx").apply { mkdirs() }
        val savedUris = mutableListOf<Uri>()

        try {
            val files = manifest.getJSONArray("files")
            notifications.showProgress("Cloudora Drop", "Receiving ${files.length()} file(s)...", 0)
            for (i in 0 until files.length()) {
                val f = files.getJSONObject(i)
                val fileId = f.getString("fileId")
                val driveFileId = f.getString("driveFileId")
                val fileName = f.getString("fileName")
                val mimeType = f.optString("mimeType", "application/octet-stream")
                val expectedSha = f.getString("sha256")
                val mediaKind = f.optString("mediaKind", "image")
                val capturedAtMs = f.optLong("capturedAtMs", System.currentTimeMillis())

                val tmpCipher = File(tmpDir, "$fileId.cldrop")
                try {
                    driveRepo.downloadDriveFile(driveFileId, tmpCipher)
                    val destUri = insertMediaStoreEntry(fileName, mimeType, mediaKind, capturedAtMs)
                    try {
                        val actualSha = FileInputStream(tmpCipher).use { cin ->
                            context.contentResolver.openOutputStream(destUri)?.use { pout ->
                                decryptDropStream(transferKey, fileId, cin, pout)
                            } ?: throw IllegalStateException("Cannot write $fileName")
                        }
                        if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                            runCatching { context.contentResolver.delete(destUri, null, null) }
                            throw IllegalStateException("Checksum mismatch for $fileName")
                        }
                        finalizeMediaStoreEntry(destUri)
                        savedUris.add(destUri)
                    } catch (t: Throwable) {
                        runCatching { context.contentResolver.delete(destUri, null, null) }
                        throw t
                    }
                } finally {
                    runCatching { tmpCipher.delete() }
                }
                val pct = ((i + 1) * 100) / files.length().coerceAtLeast(1)
                notifications.showProgress("Cloudora Drop", "Received ${i + 1}/${files.length()}", pct)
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

            manifest.put("downloadStatus", "RECEIVED")
            manifest.put("backupStatus", if (ver.verified) "BACKED_UP" else "BACKUP_PENDING")
            manifest.put("cleanupStatus", "DELETED_FROM_DRIVE:$deletedCount/${driveIdsToDelete.size}:$cleanupStatus")
            manifest.put("updatedAt", Instant.now().toString())
            manifest.put("revision", manifest.optInt("revision", 1) + 1)

            driveRepo.upsertJsonFile(folders.manifestsId, "$transferId.json", manifest)
            driveRepo.upsertJsonFile(folders.transfersCompletedId, "$transferId.json", manifest)
            notifications.showCompleted("Cloudora Drop", "Saved ${savedUris.size} file(s) to ${identity.getDestinationFolder()}")
        } finally {
            transferKey.fill(0)
        }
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

    private fun insertMediaStoreEntry(
        rawName: String,
        mimeType: String,
        mediaKind: String,
        capturedAtMs: Long,
    ): Uri {
        val destFolder = identity.getDestinationFolder()
        val isVideo = mediaKind == "video" || mimeType.startsWith("video/")
        val safeMime = when {
            mimeType.isNotBlank() && mimeType != "application/octet-stream" && !mimeType.endsWith("/*") -> mimeType
            isVideo -> "video/mp4"
            else -> "image/jpeg"
        }
        val collection = if (isVideo) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val relPath = if (isVideo && destFolder.startsWith("Pictures/")) {
            destFolder.replaceFirst("Pictures/", "Movies/")
        } else {
            destFolder
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, rawName)
            put(MediaStore.MediaColumns.MIME_TYPE, safeMime)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                put(MediaStore.MediaColumns.DATE_TAKEN, capturedAtMs)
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
