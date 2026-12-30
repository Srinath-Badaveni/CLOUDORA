package com.pocketcloud.agent.transfer

import android.content.Context
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.pocketcloud.agent.network.GoogleDriveTransferHelper
import com.pocketcloud.agent.protocol.Protocol
import com.pocketcloud.agent.security.LocalVaultCrypto
import com.pocketcloud.agent.security.PairedCredentials
import com.pocketcloud.agent.security.PathSanitizer
import com.pocketcloud.agent.security.PlainIndexStore
import com.pocketcloud.agent.storage.SafStorageAdapter
import com.pocketcloud.agent.ui.AgentVaultSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

data class TransferRecordUi(
    val transferId: String,
    val direction: String,
    val fileName: String,
    val volumeKey: String,
    val bytesTransferred: Long,
    val totalSize: Long,
    val status: String,
    val sha256: String? = null,
    val error: String? = null,
)

class TransferEngine(
    private val context: Context,
    private val adapters: Map<String, SafStorageAdapter>,
) {
    private val credentialStore = com.pocketcloud.agent.security.CredentialStore(context)

    private fun ensureKeysLoaded() {
        if (LocalVaultCrypto.activeVrk == null) {
            credentialStore.getRawVrk()?.let {
                LocalVaultCrypto.activeVrk = it
                AgentVaultSession.vrk = it
            }
        }
        if (LocalVaultCrypto.activeVaultKeys.isEmpty()) {
            credentialStore.loadV3Hierarchy()
        }
        if (AgentVaultSession.vrk == null) {
            AgentVaultSession.vrk = LocalVaultCrypto.activeVrk
        }
    }

    private fun resolveVrk(): ByteArray? {
        ensureKeysLoaded()
        return AgentVaultSession.vrk ?: LocalVaultCrypto.activeVrk
    }

    private fun canDecryptHierarchyEntry(
        encryptionVersion: String,
        vaultId: String,
        keyWrapNonce: String,
        userIdHint: String = "",
    ): Boolean {
        val vrk = resolveVrk() ?: return false
        if (vrk.isEmpty()) return false
        if (encryptionVersion == "e2ee-v3" || (vaultId.isNotBlank() && keyWrapNonce.isNotBlank())) {
            val effectiveUserId = LocalVaultCrypto.activeUserId.ifBlank { userIdHint }
            return vaultId.isNotBlank() &&
                keyWrapNonce.isNotBlank() &&
                LocalVaultCrypto.activeVaultKeys.containsKey(vaultId) &&
                effectiveUserId.isNotBlank()
        }
        return true
    }

    private data class ActiveUpload(
        val transferId: String,
        val volumeKey: String,
        val tempDoc: DocumentFile,
        val outputStream: OutputStream,
        val targetDirRel: String,
        val desiredName: String,
        val totalSize: Long,
        val expectedSha256: String?,
        val digest: MessageDigest,
        var bytesReceived: Long = 0L,
        val fileId: String = "",
        val encryptionVersion: String = "",
        val keyVersion: Int = 1,
        val vaultKeyVersion: Int = 1,
        val wrappedFek: String = "",
        val keyWrapNonce: String = "",
        val vaultId: String = "",
        val userId: String = "",
        val streamHeader: String = "",
        val encryptedMeta: String = "",
    )

    private val activeUploads = ConcurrentHashMap<String, ActiveUpload>()

    private data class StageCloudResult(
        val provider: String,
        val driveAccountId: String,
        val driveFileId: String,
        val objectKey: String,
        val size: Long,
        val isSegmentedWindow: Boolean,
        val offset: Long,
        val reencryptedVersion: String,
        val completedAtMs: Long,
    )

    private val inFlightStageUploads = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<StageCloudResult>>()
    private val recentStageUploads = ConcurrentHashMap<String, StageCloudResult>()
    private val recentStageLock = Any()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    private val _records = MutableStateFlow<List<TransferRecordUi>>(emptyList())
    val records: StateFlow<List<TransferRecordUi>> = _records.asStateFlow()

    private fun upsertRecord(record: TransferRecordUi) {
        val current = _records.value.toMutableList()
        val idx = current.indexOfFirst { it.transferId == record.transferId }
        if (idx >= 0) current[idx] = record else current.add(0, record)
        _records.value = current.take(50)
    }

    fun startUpload(msg: JSONObject): JSONObject {
        val transferId = msg.getString("transferId")
        val volumeKey = msg.getString("volumeKey")
        val targetDir = msg.optString("targetDir", "")
        val fileName = PathSanitizer.sanitizeName(msg.optString("fileName", "upload.bin"), "upload.bin")
        val totalSize = msg.optLong("totalSize", 0L)
        val expectedSha256 = msg.optString("expectedSha256", "").takeIf { it.isNotBlank() && it != "null" }
        val resumeRequested = msg.optBoolean("resume", false)

        val adapter = adapters[volumeKey] ?: throw IllegalArgumentException("Unknown volume: $volumeKey")
        val status = adapter.probeStatus()
        if (!status.writable) {
            throw IllegalStateException("${adapter.label} is not writable (${status.status})")
        }
        adapter.resolveDirectory(targetDir) // validate target directory exists

        activeUploads.remove(transferId)?.let { prev ->
            runCatching {
                prev.outputStream.flush()
                prev.outputStream.close()
            }
        }

        val tmpDir = adapter.getOrCreateTempDir()
        val partName = "${PathSanitizer.sanitizeName(transferId)}.part"
        val existingPart = if (resumeRequested) tmpDir.findFile(partName) else null
        val digest = MessageDigest.getInstance("SHA-256")
        var initialOffset = 0L
        val tempDoc: DocumentFile
        val outStream: OutputStream

        if (existingPart != null && existingPart.length() > 0L && (totalSize <= 0L || existingPart.length() <= totalSize)) {
            var hashedBytes = 0L
            val buf = ByteArray(64 * 1024)
            context.contentResolver.openInputStream(existingPart.uri)?.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                    hashedBytes += n
                }
            }
            initialOffset = hashedBytes
            tempDoc = existingPart
            outStream = adapter.openOutputStream(tempDoc, append = true)
        } else {
            tmpDir.findFile(partName)?.delete()
            tempDoc = tmpDir.createFile("application/octet-stream", partName)
                ?: throw IllegalStateException("Cannot create temporary upload file")
            outStream = adapter.openOutputStream(tempDoc, append = false)
        }

        cancelled.remove(transferId)

        activeUploads[transferId] = ActiveUpload(
            transferId = transferId,
            volumeKey = volumeKey,
            tempDoc = tempDoc,
            outputStream = outStream,
            targetDirRel = PathSanitizer.normalizeRelativePath(targetDir).joinToString("/"),
            desiredName = fileName,
            totalSize = totalSize,
            expectedSha256 = expectedSha256?.lowercase(),
            digest = digest,
            bytesReceived = initialOffset,
            fileId = msg.optString("fileId", ""),
            encryptionVersion = msg.optString("encryptionVersion", ""),
            keyVersion = msg.optInt("keyVersion", 1),
            vaultKeyVersion = msg.optInt("vaultKeyVersion", msg.optInt("keyVersion", 1)),
            wrappedFek = msg.optString("wrappedFek", ""),
            keyWrapNonce = msg.optString("keyWrapNonce", ""),
            vaultId = msg.optString("vaultId", ""),
            userId = msg.optString("userId", ""),
            streamHeader = msg.optString("streamHeader", ""),
            encryptedMeta = msg.optString("encryptedMeta", ""),
        )

        upsertRecord(
            TransferRecordUi(
                transferId = transferId,
                direction = "upload",
                fileName = fileName,
                volumeKey = volumeKey,
                bytesTransferred = initialOffset,
                totalSize = totalSize,
                status = "transferring",
            )
        )

        return JSONObject().apply {
            put("transferId", transferId)
            put("offset", initialOffset)
        }
    }

    fun handleUploadChunk(header: JSONObject, payload: ByteArray, ws: WebSocket) {
        val transferId = header.getString("transferId")
        val state = activeUploads[transferId]
            ?: throw IllegalStateException("No active upload for $transferId")

        val expectedChunkSha = header.optString("chunkSha256", "")
        if (expectedChunkSha.isNotEmpty()) {
            val actual = sha256Hex(payload)
            if (!actual.equals(expectedChunkSha, ignoreCase = true)) {
                throw IllegalStateException("Chunk SHA-256 mismatch")
            }
        }

        val offset = header.optLong("offset", -1L)
        if (offset >= 0 && offset != state.bytesReceived) {
            throw IllegalStateException("Unexpected chunk offset $offset, expected ${state.bytesReceived}")
        }

        state.outputStream.write(payload)
        state.digest.update(payload)
        state.bytesReceived += payload.size

        upsertRecord(
            TransferRecordUi(
                transferId = transferId,
                direction = "upload",
                fileName = state.desiredName,
                volumeKey = state.volumeKey,
                bytesTransferred = state.bytesReceived,
                totalSize = state.totalSize,
                status = "transferring",
            )
        )

        ws.send(
            JSONObject().apply {
                put("protocolVersion", Protocol.VERSION)
                put("type", Protocol.UPLOAD_PROGRESS)
                put("transferId", transferId)
                put("bytesReceived", state.bytesReceived)
                put("totalSize", state.totalSize)
                put("status", "transferring")
            }.toString()
        )
    }

    fun completeUpload(transferId: String): JSONObject {
        val state = activeUploads.remove(transferId)
            ?: throw IllegalStateException("No active upload for $transferId")

        runCatching {
            state.outputStream.flush()
            state.outputStream.close()
        }

        val actualSha = state.digest.digest().joinToString("") { "%02x".format(it) }
        if (state.expectedSha256 != null && !actualSha.equals(state.expectedSha256, ignoreCase = true)) {
            runCatching { state.tempDoc.delete() }
            upsertRecord(
                TransferRecordUi(
                    transferId = transferId,
                    direction = "upload",
                    fileName = state.desiredName,
                    volumeKey = state.volumeKey,
                    bytesTransferred = state.bytesReceived,
                    totalSize = state.totalSize,
                    status = "failed",
                    error = "SHA-256 mismatch",
                )
            )
            throw IllegalStateException("Full-file SHA-256 mismatch")
        }

        val adapter = adapters[state.volumeKey]!!
        val vrk = resolveVrk()
        var decryptedName: String? = null
        var decryptedRel: String? = null

        if (
            vrk != null &&
            canDecryptHierarchyEntry(state.encryptionVersion, state.vaultId, state.keyWrapNonce, state.userId) &&
            state.fileId.isNotBlank() &&
            state.wrappedFek.isNotBlank() &&
            state.encryptedMeta.isNotBlank()
        ) {
            val tmpDir = adapter.getOrCreateTempDir()
            val plainPartName = "${PathSanitizer.sanitizeName(transferId)}.plainpart"
            tmpDir.findFile(plainPartName)?.delete()
            val tempPlainDoc = tmpDir.createFile("application/octet-stream", plainPartName)
                ?: throw IllegalStateException("Cannot create plaintext temp file")
            try {
                val meta = LocalVaultCrypto.decryptMetadata(vrk, state.encryptedMeta, state.fileId)
                val originalName = PathSanitizer.sanitizeName(meta.optString("name", state.desiredName), state.desiredName)
                val targetFolder = resolveTargetFolderFromMeta(meta)
                context.contentResolver.openInputStream(state.tempDoc.uri)?.use { cIn ->
                    adapter.openOutputStream(tempPlainDoc, append = false).use { pOut ->
                        val isSecretStream = state.streamHeader.isNotBlank() && state.encryptionVersion != "e2ee-v2"
                        if (isSecretStream) {
                            LocalVaultCrypto.decryptFileStream(
                                vrk = vrk,
                                wrappedFekB64 = state.wrappedFek,
                                streamHeaderB64 = state.streamHeader,
                                fileId = state.fileId,
                                keyVersion = state.keyVersion,
                                cipherIn = cIn,
                                plainOut = pOut,
                                vaultId = state.vaultId,
                                keyWrapNonce = state.keyWrapNonce,
                                vaultKeyVersion = state.vaultKeyVersion,
                                userIdHint = state.userId,
                                encryptionVersion = state.encryptionVersion.ifBlank { LocalVaultCrypto.E2EE_VERSION_V1 },
                            )
                        } else {
                            LocalVaultCrypto.decryptV2FileStream(
                                vrk = vrk,
                                wrappedFekB64 = state.wrappedFek,
                                fileId = state.fileId,
                                keyVersion = state.keyVersion,
                                cipherIn = cIn,
                                plainOut = pOut,
                                vaultId = state.vaultId,
                                keyWrapNonce = state.keyWrapNonce,
                                vaultKeyVersion = state.vaultKeyVersion,
                                userIdHint = state.userId,
                                encryptionVersion = state.encryptionVersion.ifBlank { LocalVaultCrypto.E2EE_VERSION_V2 },
                            )
                        }
                        pOut.flush()
                    }
                } ?: throw IllegalStateException("Failed to read uploaded ciphertext")

                val destDir = adapter.resolveDirectory(targetFolder)
                destDir.findFile(originalName)?.delete()
                val ext = originalName.substringAfterLast('.', "").lowercase()
                val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
                val savedName = moveTempDocToTarget(adapter, tempPlainDoc, destDir, originalName, mimeType)
                runCatching { state.tempDoc.delete() }
                val finalRelPath = if (targetFolder.isBlank()) savedName else "$targetFolder/$savedName"
                decryptedName = savedName
                decryptedRel = finalRelPath
                savePlainIndexEntry(
                    fileId = state.fileId,
                    volumeKey = state.volumeKey,
                    plainRelPath = finalRelPath,
                    encryptionVersion = state.encryptionVersion.ifBlank { "e2ee-v2" },
                    keyVersion = state.keyVersion,
                    wrappedFek = state.wrappedFek,
                    vaultId = state.vaultId,
                    vaultKeyVersion = state.vaultKeyVersion,
                    keyWrapNonce = state.keyWrapNonce,
                    userId = state.userId.ifBlank { LocalVaultCrypto.activeUserId },
                )
            } catch (err: Throwable) {
                android.util.Log.w("TransferEngine", "Upload local plaintext save failed for ${state.fileId}: ${err.message}", err)
                // Keep verified encrypted upload in .cloudora-vault if local key is stale/mismatched
                runCatching { tempPlainDoc.delete() }
            }
        }

        val finalName: String
        val finalRel: String
        if (decryptedName != null && decryptedRel != null) {
            finalName = decryptedName
            finalRel = decryptedRel
        } else if (state.encryptionVersion in setOf("e2ee-v1", "e2ee-v2", "e2ee-v3")) {
            val encExt = when (state.encryptionVersion) {
                "e2ee-v3" -> "clde3"
                "e2ee-v2" -> "clde2"
                else -> "clde"
            }
            val safeId = PathSanitizer.sanitizeName(state.fileId.ifBlank { transferId })
            finalName = "$safeId.$encExt"
            val vaultDir = adapter.resolveDirectory(".cloudora-vault")
            vaultDir.findFile(finalName)?.delete()
            moveTempDocToTarget(adapter, state.tempDoc, vaultDir, finalName, "application/octet-stream")
            finalRel = ".cloudora-vault/$finalName"
        } else {
            val targetDir = adapter.resolveDirectory(state.targetDirRel)
            val existing = targetDir.listFiles().mapNotNull { it.name }.toSet()
            finalName = PathSanitizer.uniqueName(existing, state.desiredName)
            val ext = finalName.substringAfterLast('.', "").lowercase()
            val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            val finalDoc = targetDir.createFile(mimeType, finalName)
                ?: throw IllegalStateException("Cannot create final file $finalName")

            // Stream from verified .part file to final SAF destination, then delete .part
            context.contentResolver.openInputStream(state.tempDoc.uri)?.use { input ->
                adapter.openOutputStream(finalDoc, append = false).use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                    output.flush()
                }
            } ?: throw IllegalStateException("Failed to finalize upload from temp file")

            runCatching { state.tempDoc.delete() }
            finalRel = if (state.targetDirRel.isEmpty()) finalName else "${state.targetDirRel}/$finalName"
        }

        upsertRecord(
            TransferRecordUi(
                transferId = transferId,
                direction = "upload",
                fileName = finalName,
                volumeKey = state.volumeKey,
                bytesTransferred = state.bytesReceived,
                totalSize = state.bytesReceived,
                status = "completed",
                sha256 = actualSha,
            )
        )

        return JSONObject().apply {
            put("transferId", transferId)
            put("volumeKey", state.volumeKey)
            put("fileName", finalName)
            put("relativePath", finalRel)
            put("size", state.bytesReceived)
            put("sha256", actualSha)
        }
    }

    fun cancelTransfer(transferId: String): Boolean {
        cancelled.add(transferId)
        val state = activeUploads.remove(transferId) ?: return false
        runCatching { state.outputStream.close() }
        runCatching { state.tempDoc.delete() }
        upsertRecord(
            TransferRecordUi(
                transferId = transferId,
                direction = "upload",
                fileName = state.desiredName,
                volumeKey = state.volumeKey,
                bytesTransferred = state.bytesReceived,
                totalSize = state.totalSize,
                status = "cancelled",
            )
        )
        return true
    }

    fun streamDownload(
        transferId: String,
        requestId: String,
        deviceId: String,
        volumeKey: String,
        relPath: String,
        fileId: String = "",
        chunkSize: Int,
        ws: WebSocket,
        wrappedFekHint: String = "",
        keyVersionHint: Int = 1,
        encryptionVersionHint: String = "",
        vaultIdHint: String = "",
        vaultKeyVersionHint: Int = keyVersionHint,
        keyWrapNonceHint: String = "",
        userIdHint: String = "",
    ) {
        val adapter = adapters[volumeKey] ?: throw IllegalArgumentException("Unknown volume: $volumeKey")
        val extractedFileId = fileId.ifBlank { relPath.substringAfterLast('/').substringBefore('.') }
        val resolved = resolveOutboundEncryptedSource(
            adapter = adapter,
            volumeKey = volumeKey,
            relPath = relPath,
            fileId = extractedFileId,
            wrappedFekHint = wrappedFekHint,
            keyVersionHint = keyVersionHint,
            encryptionVersionHint = encryptionVersionHint,
            vaultIdHint = vaultIdHint,
            vaultKeyVersionHint = vaultKeyVersionHint,
            keyWrapNonceHint = keyWrapNonceHint,
            userIdHint = userIdHint,
        )
        val totalSize = resolved.totalSize
        val effectiveChunk = chunkSize.coerceIn(64 * 1024, 256 * 1024)
        val buffer = ByteArray(effectiveChunk)
        val fullDigest = MessageDigest.getInstance("SHA-256")
        var offset = 0L
        var chunkIndex = 0

        upsertRecord(
            TransferRecordUi(
                transferId = transferId,
                direction = "download",
                fileName = resolved.displayName,
                volumeKey = volumeKey,
                bytesTransferred = 0L,
                totalSize = totalSize,
                status = "transferring",
            )
        )

        try {
            resolved.inputStream.use { stream ->
                while (true) {
                    if (cancelled.contains(transferId)) {
                        throw IllegalStateException("Download cancelled")
                    }

                    // Backpressure: keep queue well below OkHttp's 16 MiB MAX_QUEUE_SIZE so large streams never drop at ~15.5 MB
                    var queueWaitMs = 0L
                    while (ws.queueSize() > 2L * 1024L * 1024L) {
                        if (cancelled.contains(transferId)) {
                            throw IllegalStateException("Download cancelled")
                        }
                        if (queueWaitMs >= 60_000L) {
                            throw IllegalStateException("WebSocket send queue stalled")
                        }
                        Thread.sleep(25)
                        queueWaitMs += 25L
                    }

                    var readTotal = 0
                    while (readTotal < effectiveChunk) {
                        val n = stream.read(buffer, readTotal, effectiveChunk - readTotal)
                        if (n < 0) break
                        readTotal += n
                    }
                    if (readTotal <= 0) break

                    val slice = if (readTotal == buffer.size) buffer else buffer.copyOf(readTotal)
                    fullDigest.update(slice)
                    val chunkSha = sha256Hex(slice)

                    val header = JSONObject().apply {
                        put("protocolVersion", Protocol.VERSION)
                        put("type", Protocol.DOWNLOAD_CHUNK)
                        put("requestId", requestId)
                        put("transferId", transferId)
                        put("deviceId", deviceId)
                        put("chunkIndex", chunkIndex)
                        put("offset", offset)
                        put("length", readTotal)
                        put("totalSize", totalSize)
                        put("chunkSha256", chunkSha)
                        if (resolved.encryptionVersion.isNotBlank()) {
                            put("encryptionVersion", resolved.encryptionVersion)
                            if (resolved.encryptionVersion == "e2ee-v2") {
                                put("frameSize", 1048576)
                            }
                        }
                    }

                    val frame = Protocol.encodeBinaryFrame(header, slice, readTotal)
                    if (!ws.send(frame.toByteString())) {
                        throw IllegalStateException("WebSocket send failed during download")
                    }

                    offset += readTotal
                    chunkIndex++

                    upsertRecord(
                        TransferRecordUi(
                            transferId = transferId,
                            direction = "download",
                            fileName = resolved.displayName,
                            volumeKey = volumeKey,
                            bytesTransferred = offset,
                            totalSize = totalSize,
                            status = "transferring",
                        )
                    )
                }
            }

            if (offset != totalSize) {
                throw IllegalStateException("File modified or deleted during transfer ($offset/$totalSize bytes)")
            }

            val finalSha = fullDigest.digest().joinToString("") { "%02x".format(it) }
            ws.send(
                JSONObject().apply {
                    put("protocolVersion", Protocol.VERSION)
                    put("type", Protocol.DOWNLOAD_COMPLETE)
                    put("requestId", requestId)
                    put("transferId", transferId)
                    put("deviceId", deviceId)
                    put("status", "ok")
                    put("totalSize", totalSize)
                    put("sha256", finalSha)
                }.toString()
            )

            upsertRecord(
                TransferRecordUi(
                    transferId = transferId,
                    direction = "download",
                    fileName = resolved.displayName,
                    volumeKey = volumeKey,
                    bytesTransferred = totalSize,
                    totalSize = totalSize,
                    status = "completed",
                    sha256 = finalSha,
                )
            )
        } finally {
            resolved.cleanupTempFile?.delete()
        }
    }

    private val plainCacheLocks = ConcurrentHashMap<String, Any>()

    private fun prunePlainStreamCache() {
        val dir = File(context.cacheDir, "stream_plain")
        if (!dir.exists()) return
        val cutoff = System.currentTimeMillis() - 30L * 60L * 1000L
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.lastModified() < cutoff) {
                runCatching { f.delete() }
            }
        }
    }

    /**
     * Decrypts .clde locally on the Agent (cached briefly in cacheDir/stream_plain) when sealedKey is
     * supplied, seeks directly to [offset], and sends [length] bytes encrypted per-chunk in transit
     * with the ephemeral ECDH transitKey. Supports instant MP4 moov probes and seeking.
     */
    fun streamRangeDownload(
        transferId: String,
        requestId: String,
        deviceId: String,
        volumeKey: String,
        relPath: String,
        fileId: String,
        offset: Long,
        length: Long,
        clientEphPub: String,
        sealedKey: String,
        chunkSize: Int,
        agentBoxKeyPair: LocalVaultCrypto.BoxKeyPair,
        ws: WebSocket,
    ) {
        prunePlainStreamCache()
        val adapter = adapters[volumeKey] ?: throw IllegalArgumentException("Unknown volume: $volumeKey")
        val effectiveChunk = chunkSize.coerceIn(64 * 1024, 256 * 1024)

        var transitKey: ByteArray? = null
        var fek: ByteArray? = null
        var outboundCleanup: File? = null
        try {
            if (clientEphPub.isNotBlank()) {
                transitKey = LocalVaultCrypto.deriveTransitKey(
                    agentPriv = agentBoxKeyPair.secretKey,
                    agentPub = agentBoxKeyPair.publicKey,
                    clientPubB64 = clientEphPub,
                )
            }

            val sourceFile: File?
            val directDoc: androidx.documentfile.provider.DocumentFile?
            if (sealedKey.isNotBlank()) {
                val tk = transitKey ?: throw IllegalStateException("clientEphPub required for sealedKey")
                val keyInfo = LocalVaultCrypto.decryptSealedKeyPayload(tk, sealedKey, fileId)
                val fekB64 = keyInfo.getString("fekB64")
                val streamHeader = keyInfo.getString("streamHeader")
                val keyVersion = keyInfo.optInt("keyVersion", 1)
                fek = LocalVaultCrypto.fromB64Url(fekB64)

                val plainEntryFirst = if (fileId.isNotBlank()) lookupPlainIndexEntry(fileId) else null
                if (plainEntryFirst != null) {
                    val plainRelPath = plainEntryFirst.getString("plainRelPath")
                    directDoc = adapter.openFileInputStream(plainRelPath).also { it.second.close() }.first
                    sourceFile = null
                } else {
                    val directCipher = runCatching { adapter.openFileInputStream(relPath) }.getOrNull()
                        ?: if (fileId.isNotBlank()) adapter.openVaultFileInputStream(fileId) else null

                    if (directCipher != null) {
                        val doc = directCipher.first
                        val isV2Doc = doc.name?.endsWith(".clde2", ignoreCase = true) == true ||
                            relPath.endsWith(".clde2", ignoreCase = true)
                        val plainDir = File(context.cacheDir, "stream_plain").apply { if (!exists()) mkdirs() }
                        val safeId = fileId.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "vid" }
                        val cachedPlain = File(plainDir, "${safeId}_${doc.length()}.mp4")
                        val lock = plainCacheLocks.getOrPut(cachedPlain.name) { Any() }
                        synchronized(lock) {
                            if (!cachedPlain.exists() || cachedPlain.length() <= 0L) {
                                val tmp = File(plainDir, "${cachedPlain.name}.${System.nanoTime()}.tmp")
                                try {
                                    directCipher.second.use { cIn ->
                                        FileOutputStream(tmp).use { pOut ->
                                            if (isV2Doc || streamHeader.isBlank()) {
                                                LocalVaultCrypto.decryptV2WithFekToStream(
                                                    fek = fek!!,
                                                    fileId = fileId,
                                                    keyVersion = keyVersion,
                                                    cipherIn = cIn,
                                                    plainOut = pOut,
                                                )
                                            } else {
                                                LocalVaultCrypto.decryptCldeWithFekToStream(
                                                    fek = fek!!,
                                                    streamHeaderB64 = streamHeader,
                                                    fileId = fileId,
                                                    keyVersion = keyVersion,
                                                    cipherIn = cIn,
                                                    plainOut = pOut,
                                                )
                                            }
                                        }
                                    }
                                    if (cachedPlain.exists()) cachedPlain.delete()
                                    if (!tmp.renameTo(cachedPlain)) {
                                        tmp.copyTo(cachedPlain, overwrite = true)
                                        tmp.delete()
                                    }
                                } catch (e: Throwable) {
                                    runCatching { tmp.delete() }
                                    throw e
                                }
                            } else {
                                runCatching { directCipher.second.close() }
                            }
                        }
                        sourceFile = cachedPlain
                        directDoc = null
                    } else {
                        throw IllegalStateException("File not found in vault or plaintext index ($relPath)")
                    }
                }
            } else {
                val plainEntry = if (clientEphPub.isNotBlank() && fileId.isNotBlank()) lookupPlainIndexEntry(fileId) else null
                if (plainEntry != null) {
                    val plainRelPath = plainEntry.getString("plainRelPath")
                    directDoc = adapter.openFileInputStream(plainRelPath).also { it.second.close() }.first
                    sourceFile = null
                } else {
                    val outbound = resolveOutboundEncryptedSource(
                        adapter = adapter,
                        volumeKey = volumeKey,
                        relPath = relPath,
                        fileId = fileId,
                        materializeTempFile = true,
                    )
                    runCatching { outbound.inputStream.close() }
                    if (outbound.cleanupTempFile != null) {
                        outboundCleanup = outbound.cleanupTempFile
                        sourceFile = outbound.cleanupTempFile
                        directDoc = null
                    } else {
                        sourceFile = null
                        directDoc = runCatching { adapter.openFileInputStream(relPath).also { it.second.close() }.first }
                            .getOrElse {
                                if (fileId.isNotBlank()) {
                                    adapter.openVaultFileInputStream(fileId)?.also { it.second.close() }?.first
                                        ?: throw it
                                } else {
                                    throw it
                                }
                            }
                    }
                }
            }

            val plainTotal: Long
            var sentBytes = 0L
            var chunkIndex = 0

            val readAndSend: (readAt: (Long, ByteArray, Int) -> Int, totalLen: Long) -> Unit = { readFn, totalLen ->
                val clampedOffset = offset.coerceIn(0L, totalLen)
                val remainingAvail = (totalLen - clampedOffset).coerceAtLeast(0L)
                val toSendTotal = minOf(length.coerceAtLeast(0L), remainingAvail)
                var pos = clampedOffset
                var left = toSendTotal
                val buf = ByteArray(effectiveChunk)

                while (left > 0L) {
                    if (cancelled.contains(transferId)) {
                        throw IllegalStateException("Range download cancelled")
                    }
                    var queueWaitMs = 0L
                    while (ws.queueSize() > 2L * 1024L * 1024L) {
                        if (cancelled.contains(transferId)) throw IllegalStateException("Range download cancelled")
                        if (queueWaitMs >= 60_000L) throw IllegalStateException("WebSocket queue stalled")
                        Thread.sleep(25)
                        queueWaitMs += 25L
                    }

                    val want = minOf(buf.size.toLong(), left).toInt()
                    val n = readFn(pos, buf, want)
                    if (n <= 0) break

                    val payload: ByteArray
                    val payloadLen: Int
                    val tk = transitKey
                    if (tk != null) {
                        val aad = "$transferId|$offset|$chunkIndex"
                        val ct = LocalVaultCrypto.encryptTransitChunk(tk, buf, n, aad)
                        val framed = ByteBuffer.allocate(8 + ct.size).order(ByteOrder.BIG_ENDIAN)
                        framed.putInt(chunkIndex)
                        framed.putInt(ct.size)
                        framed.put(ct)
                        payload = framed.array()
                        payloadLen = payload.size
                    } else {
                        payload = buf
                        payloadLen = n
                    }

                    val header = JSONObject().apply {
                        put("protocolVersion", Protocol.VERSION)
                        put("type", Protocol.DOWNLOAD_CHUNK)
                        put("requestId", requestId)
                        put("transferId", transferId)
                        put("deviceId", deviceId)
                        put("chunkIndex", chunkIndex)
                        put("offset", pos)
                        put("length", payloadLen)
                        put("totalSize", totalLen)
                    }
                    val frame = Protocol.encodeBinaryFrame(header, payload, payloadLen)
                    if (!ws.send(frame.toByteString())) {
                        throw IllegalStateException("WebSocket send failed during range download")
                    }
                    pos += n
                    left -= n
                    sentBytes += n
                    chunkIndex++
                }
            }

            if (sourceFile != null) {
                plainTotal = sourceFile.length()
                RandomAccessFile(sourceFile, "r").use { raf ->
                    readAndSend({ seekPos, dst, want ->
                        raf.seek(seekPos)
                        raf.read(dst, 0, want)
                    }, plainTotal)
                }
            } else {
                val doc = directDoc ?: throw IllegalStateException("No source document for range download")
                plainTotal = doc.length()
                val pfd = context.contentResolver.openFileDescriptor(doc.uri, "r")
                    ?: throw IllegalStateException("Cannot open file descriptor")
                pfd.use { fd ->
                    FileInputStream(fd.fileDescriptor).use { fis ->
                        val ch = fis.channel
                        readAndSend({ seekPos, dst, want ->
                            ch.position(seekPos)
                            val bb = ByteBuffer.wrap(dst, 0, want)
                            var got = 0
                            while (got < want) {
                                val r = ch.read(bb)
                                if (r < 0) break
                                got += r
                            }
                            if (got == 0) -1 else got
                        }, plainTotal)
                    }
                }
            }

            ws.send(
                JSONObject().apply {
                    put("protocolVersion", Protocol.VERSION)
                    put("type", Protocol.DOWNLOAD_COMPLETE)
                    put("requestId", requestId)
                    put("transferId", transferId)
                    put("deviceId", deviceId)
                    put("status", "ok")
                    put("totalSize", plainTotal)
                    put("sentBytes", sentBytes)
                }.toString()
            )
        } finally {
            transitKey?.fill(0)
            fek?.fill(0)
            runCatching { outboundCleanup?.delete() }
        }
    }

    fun stageCipherRangeToB2(
        volumeKey: String,
        relPath: String,
        fileId: String,
        uploadUrl: String,
        startByte: Long,
        endByte: Long,
        wrappedFekHint: String = "",
        keyVersionHint: Int = 1,
        encryptionVersionHint: String = "",
        vaultIdHint: String = "",
        vaultKeyVersionHint: Int = keyVersionHint,
        keyWrapNonceHint: String = "",
        userIdHint: String = "",
    ) {
        val adapter = adapters[volumeKey] ?: throw IllegalArgumentException("Unknown volume: $volumeKey")
        val resolved = resolveOutboundEncryptedSource(
            adapter = adapter,
            volumeKey = volumeKey,
            relPath = relPath,
            fileId = fileId,
            wrappedFekHint = wrappedFekHint,
            keyVersionHint = keyVersionHint,
            encryptionVersionHint = encryptionVersionHint,
            vaultIdHint = vaultIdHint,
            vaultKeyVersionHint = vaultKeyVersionHint,
            keyWrapNonceHint = keyWrapNonceHint,
            userIdHint = userIdHint,
            materializeTempFile = true,
        )
        resolved.inputStream.close()
        val tempReenc: File? = resolved.cleanupTempFile
        val directDoc = if (tempReenc == null) {
            runCatching { adapter.openFileInputStream(relPath).also { it.second.close() }.first }
                .getOrElse {
                    if (fileId.isNotBlank()) {
                        adapter.openVaultFileInputStream(fileId)?.also { it.second.close() }?.first
                    } else {
                        null
                    }
                }
        } else null
        val fileLen = directDoc?.length() ?: tempReenc?.length() ?: throw IllegalStateException("Source file not found")
        val safeStart = startByte.coerceIn(0L, fileLen)
        val safeEnd = if (endByte < 0L || endByte >= fileLen) fileLen - 1L else endByte
        val totalToSend = (safeEnd - safeStart + 1L).coerceAtLeast(0L)
        if (totalToSend <= 0L) {
            tempReenc?.delete()
            return
        }

        val client = okhttp3.OkHttpClient.Builder()
            .connectTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(180, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
            .build()

        val body = object : okhttp3.RequestBody() {
            override fun contentType() = null
            override fun contentLength() = totalToSend
            override fun writeTo(sink: okio.BufferedSink) {
                val pfd = if (directDoc != null) context.contentResolver.openFileDescriptor(directDoc.uri, "r") else null
                if (pfd != null) {
                    pfd.use { fd ->
                        FileInputStream(fd.fileDescriptor).use { stream ->
                            var positioned = false
                            try {
                                stream.channel.position(safeStart)
                                positioned = true
                            } catch (_: Throwable) {
                                // Non-seekable SAF descriptor: fall back below
                            }
                            if (!positioned) {
                                var skipRem = safeStart
                                val skipBuf = ByteArray(64 * 1024)
                                while (skipRem > 0L) {
                                    val sn = stream.read(skipBuf, 0, minOf(skipBuf.size.toLong(), skipRem).toInt())
                                    if (sn < 0) break
                                    skipRem -= sn
                                }
                            }
                            val buf = ByteArray(128 * 1024)
                            var remaining = totalToSend
                            while (remaining > 0L) {
                                val want = minOf(buf.size.toLong(), remaining).toInt()
                                val n = stream.read(buf, 0, want)
                                if (n <= 0) break
                                sink.write(buf, 0, n)
                                remaining -= n
                            }
                            sink.flush()
                        }
                    }
                } else {
                    val fallbackStream = if (directDoc != null) {
                        context.contentResolver.openInputStream(directDoc.uri)
                            ?: throw IllegalStateException("Cannot open input stream for $relPath")
                    } else {
                        FileInputStream(tempReenc!!)
                    }
                    fallbackStream.use { stream ->
                        var skipRem = safeStart
                        val skipBuf = ByteArray(64 * 1024)
                        while (skipRem > 0L) {
                            val sn = stream.read(skipBuf, 0, minOf(skipBuf.size.toLong(), skipRem).toInt())
                            if (sn < 0) break
                            skipRem -= sn
                        }
                        val buf = ByteArray(128 * 1024)
                        var remaining = totalToSend
                        while (remaining > 0L) {
                            val want = minOf(buf.size.toLong(), remaining).toInt()
                            val n = stream.read(buf, 0, want)
                            if (n <= 0) break
                            sink.write(buf, 0, n)
                            remaining -= n
                        }
                        sink.flush()
                    }
                }
            }
        }

        try {
            val req = okhttp3.Request.Builder().url(uploadUrl).put(body).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("B2 stage PUT failed (${resp.code})")
                }
            }
        } finally {
            tempReenc?.delete()
        }
    }

    data class OutboundCipherSource(
        val displayName: String,
        val totalSize: Long,
        val inputStream: java.io.InputStream,
        val cleanupTempFile: File? = null,
        val encryptionVersion: String = "",
        val wasReencrypted: Boolean = false,
    )

    private fun savePlainIndexEntry(
        fileId: String,
        volumeKey: String,
        plainRelPath: String,
        encryptionVersion: String,
        keyVersion: Int,
        wrappedFek: String,
        vaultId: String = "",
        vaultKeyVersion: Int = keyVersion,
        keyWrapNonce: String = "",
        userId: String = "",
    ) {
        PlainIndexStore.save(
            context,
            PlainIndexStore.PlainIndexEntry(
                fileId = fileId,
                volumeKey = volumeKey,
                plainRelPath = plainRelPath,
                encryptionVersion = encryptionVersion,
                keyVersion = keyVersion,
                wrappedFek = wrappedFek,
                vaultId = vaultId,
                vaultKeyVersion = vaultKeyVersion,
                keyWrapNonce = keyWrapNonce,
                userId = userId,
            ),
        )
    }

    private data class CachedPlainOutboundMeta(
        val plainRelPath: String,
        val plainTotal: Long,
        val v2Total: Long,
        val keyVersion: Int,
        val fek: ByteArray,
    )

    private val plainOutboundMetaCache = ConcurrentHashMap<String, CachedPlainOutboundMeta>()

    private fun lookupPlainIndexEntry(fileId: String): JSONObject? =
        PlainIndexStore.lookup(context, fileId)

    fun openDirectCipherSource(
        volumeKey: String,
        fileId: String,
        relPath: String = "",
    ): OutboundCipherSource {
        val adapter = adapters[volumeKey] ?: adapters["internal"]
            ?: throw IllegalStateException("Storage volume unavailable")
        return resolveOutboundEncryptedSource(
            adapter = adapter,
            volumeKey = volumeKey,
            relPath = relPath,
            fileId = fileId,
            materializeTempFile = false,
        )
    }

    /**
     * Resolves an outbound transfer source as ENCRYPTED bytes only:
     * - If the ciphertext blob exists directly in .cloudora-vault/, streams it directly.
     * - If the file is kept in original plaintext format, streams e2ee-v2 encryption on-the-fly
     *   in 1 MiB RAM without creating a duplicate temp file when [materializeTempFile] is false.
     */
    private fun resolveOutboundEncryptedSource(
        adapter: SafStorageAdapter,
        volumeKey: String,
        relPath: String,
        fileId: String,
        wrappedFekHint: String = "",
        keyVersionHint: Int = 1,
        encryptionVersionHint: String = "",
        vaultIdHint: String = "",
        vaultKeyVersionHint: Int = keyVersionHint,
        keyWrapNonceHint: String = "",
        userIdHint: String = "",
        materializeTempFile: Boolean = false,
    ): OutboundCipherSource {
        if (!materializeTempFile && fileId.isNotBlank()) {
            val cachedMeta = plainOutboundMetaCache[fileId]
            if (cachedMeta != null) {
                val opened = runCatching { adapter.openSeekableInputStream(cachedMeta.plainRelPath) }.getOrNull()
                if (opened != null) {
                    val cipherStream = LocalVaultCrypto.openV2EncryptingStreamWithFek(
                        fek = cachedMeta.fek,
                        fileId = fileId,
                        keyVersion = cachedMeta.keyVersion,
                        plainIn = opened.second,
                        knownPlainTotal = cachedMeta.plainTotal,
                    )
                    return OutboundCipherSource(
                        displayName = cachedMeta.plainRelPath.substringAfterLast('/'),
                        totalSize = cachedMeta.v2Total,
                        inputStream = cipherStream,
                        cleanupTempFile = null,
                        encryptionVersion = "e2ee-v2",
                        wasReencrypted = true,
                    )
                }
                plainOutboundMetaCache.remove(fileId)
            }
        }
        val entry = lookupPlainIndexEntry(fileId)
        if (entry != null) {
            val vrk = resolveVrk()
            val plainRelPath = entry.getString("plainRelPath")
            val wrappedFek = entry.getString("wrappedFek")
            val keyVersion = entry.optInt("keyVersion", 1)
            val vId = entry.optString("vaultId", vaultIdHint)
            val vVer = entry.optInt("vaultKeyVersion", vaultKeyVersionHint)
            val kwNonce = entry.optString("keyWrapNonce", keyWrapNonceHint)
            val uid = entry.optString("userId", userIdHint)
            val encVer = entry.optString("encryptionVersion", encryptionVersionHint.ifBlank { "e2ee-v2" })
            val (plainDoc, plainIn) = adapter.openSeekableInputStream(plainRelPath)
            if (!materializeTempFile) {
                val plainTotal = plainDoc.length().takeIf { it >= 0L }
                    ?: runCatching {
                        context.contentResolver.openAssetFileDescriptor(plainDoc.uri, "r")?.use { it.length }
                    }.getOrNull()
                    ?: -1L
                val v2Total = if (plainTotal >= 0L) {
                    val chunks = if (plainTotal == 0L) 1L else (plainTotal + 1_048_575L) / 1_048_576L
                    plainTotal + chunks * 40L
                } else {
                    0L
                }
                val resolvedFek = LocalVaultCrypto.resolveEntryFek(
                    vrk = vrk,
                    wrappedFekB64 = wrappedFek,
                    fileId = fileId,
                    keyVersion = keyVersion,
                    encryptionVersion = encVer,
                    vaultId = vId,
                    keyWrapNonce = kwNonce,
                    vaultKeyVersion = vVer,
                    userIdHint = uid,
                )
                if (plainTotal >= 0L) {
                    if (plainOutboundMetaCache.size >= 64) plainOutboundMetaCache.clear()
                    plainOutboundMetaCache[fileId] = CachedPlainOutboundMeta(
                        plainRelPath = plainRelPath,
                        plainTotal = plainTotal,
                        v2Total = v2Total,
                        keyVersion = keyVersion,
                        fek = resolvedFek.copyOf(),
                    )
                }
                val cipherStream = try {
                    LocalVaultCrypto.openV2EncryptingStreamWithFek(
                        fek = resolvedFek,
                        fileId = fileId,
                        keyVersion = keyVersion,
                        plainIn = plainIn,
                        knownPlainTotal = plainTotal,
                    )
                } finally {
                    resolvedFek.fill(0)
                }
                return OutboundCipherSource(
                    displayName = plainRelPath.substringAfterLast('/'),
                    totalSize = v2Total,
                    inputStream = cipherStream,
                    cleanupTempFile = null,
                    encryptionVersion = "e2ee-v2",
                    wasReencrypted = true,
                )
            }
            val encDir = File(context.cacheDir, "outbound_enc").apply { mkdirs() }
            val outEnc = File(encDir, "${PathSanitizer.sanitizeName(fileId)}_${System.nanoTime()}.clde2")
            plainIn.use { input ->
                FileOutputStream(outEnc).use { out ->
                    LocalVaultCrypto.encryptV2FileStream(
                        vrk = vrk,
                        wrappedFekB64 = wrappedFek,
                        fileId = fileId,
                        keyVersion = keyVersion,
                        plainIn = input,
                        cipherOut = out,
                        vaultId = vId,
                        keyWrapNonce = kwNonce,
                        vaultKeyVersion = vVer,
                        userIdHint = uid,
                        encryptionVersion = encVer,
                    )
                }
            }
            return OutboundCipherSource(
                displayName = plainRelPath.substringAfterLast('/'),
                totalSize = outEnc.length(),
                inputStream = FileInputStream(outEnc),
                cleanupTempFile = outEnc,
                encryptionVersion = "e2ee-v2",
                wasReencrypted = true,
            )
        }

        val direct = if (relPath.startsWith(".cloudora-vault/") || relPath.endsWith(".clde") || relPath.endsWith(".clde2") || relPath.endsWith(".clde3") || fileId.isBlank()) {
            runCatching { adapter.openFileInputStream(relPath) }.getOrNull()
        } else {
            null
        } ?: if (fileId.isNotBlank()) adapter.openVaultFileInputStream(fileId) else null
        if (direct != null) {
            val docSize = direct.first.length().takeIf { it > 0L }
                ?: runCatching {
                    context.contentResolver.openAssetFileDescriptor(direct.first.uri, "r")?.use { it.length }
                }.getOrNull()?.takeIf { it > 0L }
                ?: 0L
            return OutboundCipherSource(
                displayName = direct.first.name ?: relPath.substringAfterLast('/'),
                totalSize = docSize,
                inputStream = direct.second,
            )
        }

        if (wrappedFekHint.isNotBlank() && fileId.isNotBlank() && relPath.isNotBlank()) {
            val plainAttempt = runCatching { adapter.openFileInputStream(relPath) }.getOrNull()
            if (plainAttempt != null) {
                val vrk = resolveVrk()
                val encVer = encryptionVersionHint.ifBlank { "e2ee-v2" }
                if (!materializeTempFile) {
                    val plainTotal = plainAttempt.first.length().takeIf { it >= 0L } ?: -1L
                    val v2Total = if (plainTotal >= 0L) {
                        val chunks = if (plainTotal == 0L) 1L else (plainTotal + 1_048_575L) / 1_048_576L
                        plainTotal + chunks * 40L
                    } else {
                        0L
                    }
                    val cipherStream = LocalVaultCrypto.openV2EncryptingStream(
                        vrk = vrk,
                        wrappedFekB64 = wrappedFekHint,
                        fileId = fileId,
                        keyVersion = keyVersionHint,
                        plainIn = plainAttempt.second,
                        knownPlainTotal = plainTotal,
                        vaultId = vaultIdHint,
                        keyWrapNonce = keyWrapNonceHint,
                        vaultKeyVersion = vaultKeyVersionHint,
                        userIdHint = userIdHint,
                        encryptionVersion = encVer,
                    )
                    savePlainIndexEntry(
                        fileId = fileId,
                        volumeKey = volumeKey,
                        plainRelPath = relPath,
                        encryptionVersion = encVer,
                        keyVersion = keyVersionHint,
                        wrappedFek = wrappedFekHint,
                        vaultId = vaultIdHint,
                        vaultKeyVersion = vaultKeyVersionHint,
                        keyWrapNonce = keyWrapNonceHint,
                        userId = userIdHint,
                    )
                    return OutboundCipherSource(
                        displayName = relPath.substringAfterLast('/'),
                        totalSize = v2Total,
                        inputStream = cipherStream,
                        cleanupTempFile = null,
                        encryptionVersion = "e2ee-v2",
                        wasReencrypted = true,
                    )
                }
                val encDir = File(context.cacheDir, "outbound_enc").apply { mkdirs() }
                val outEnc = File(encDir, "${PathSanitizer.sanitizeName(fileId)}_${System.nanoTime()}.clde2")
                plainAttempt.second.use { input ->
                    FileOutputStream(outEnc).use { out ->
                        LocalVaultCrypto.encryptV2FileStream(
                            vrk = vrk,
                            wrappedFekB64 = wrappedFekHint,
                            fileId = fileId,
                            keyVersion = keyVersionHint,
                            plainIn = input,
                            cipherOut = out,
                            vaultId = vaultIdHint,
                            keyWrapNonce = keyWrapNonceHint,
                            vaultKeyVersion = vaultKeyVersionHint,
                            userIdHint = userIdHint,
                            encryptionVersion = encVer,
                        )
                    }
                }
                savePlainIndexEntry(
                    fileId = fileId,
                    volumeKey = volumeKey,
                    plainRelPath = relPath,
                    encryptionVersion = encVer,
                    keyVersion = keyVersionHint,
                    wrappedFek = wrappedFekHint,
                    vaultId = vaultIdHint,
                    vaultKeyVersion = vaultKeyVersionHint,
                    keyWrapNonce = keyWrapNonceHint,
                    userId = userIdHint,
                )
                return OutboundCipherSource(
                    displayName = relPath.substringAfterLast('/'),
                    totalSize = outEnc.length(),
                    inputStream = FileInputStream(outEnc),
                    cleanupTempFile = outEnc,
                    encryptionVersion = "e2ee-v2",
                    wasReencrypted = true,
                )
            }
        }

        throw IllegalStateException("File not found in vault or plaintext index ($relPath)")
    }

    private fun moveTempDocToTarget(
        adapter: SafStorageAdapter,
        tempDoc: androidx.documentfile.provider.DocumentFile,
        targetDir: androidx.documentfile.provider.DocumentFile,
        finalName: String,
        mimeType: String,
    ): String {
        val expectedLen = tempDoc.length()
        val finalDoc = targetDir.createFile(mimeType, finalName)
            ?: throw IllegalStateException("Cannot create final file $finalName")
        try {
            context.contentResolver.openInputStream(tempDoc.uri)?.use { input ->
                adapter.openOutputStream(finalDoc, append = false).use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                    output.flush()
                }
            } ?: throw IllegalStateException("Failed to finalize file from temp document")
            val writtenLen = finalDoc.length()
            if (expectedLen > 0L && writtenLen > 0L && writtenLen != expectedLen) {
                throw IllegalStateException("Incomplete copy to $finalName ($writtenLen/$expectedLen bytes)")
            }
        } catch (t: Throwable) {
            runCatching { finalDoc.delete() }
            throw t
        }
        runCatching { tempDoc.delete() }
        return finalDoc.name ?: finalName
    }

    private fun resolveTargetFolderFromMeta(meta: JSONObject, fileName: String = ""): String {
        val name = fileName.ifBlank { meta.optString("name", "") }
        val ext = name.substringAfterLast('.', "").lowercase()
        val mime = meta.optString("mimeType", "").lowercase()
        val isMedia = mime.startsWith("image/") || mime.startsWith("video/") ||
            ext in setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp", "dng", "raw", "mp4", "mkv", "mov", "webm", "avi", "m4v", "3gp")
        val devTag = meta.optString("sourceDeviceName", android.os.Build.MODEL ?: "Device")
            .trim()
            .replace(Regex("[^A-Za-z0-9._-]+"), "_")
            .trim('_')
            .ifBlank { "Device" }

        val rawParent = meta.optString("parentPath", "").trim().trim('/')
        val normalizedParent = if (rawParent.isNotBlank()) {
            PathSanitizer.normalizeRelativePath(rawParent).joinToString("/")
        } else ""
        val relPath = meta.optString("relativePath", "").trim().trim('/')
        val derivedParent = if (relPath.contains('/')) {
            val derived = relPath.substringBeforeLast('/', "").trim('/')
            PathSanitizer.normalizeRelativePath(derived).joinToString("/")
        } else ""
        val explicitParent = normalizedParent.ifBlank { derivedParent }
        val genericParents = setOf(
            "", "root", "uploads", "upload", "files", "file",
            "photos", "videos", "media", "dcim", "camera",
            "cloudora", "downloads", "download",
        )
        if (explicitParent.isNotBlank() && explicitParent.lowercase() !in genericParents) {
            return explicitParent
        }
        return when {
            isMedia -> "photos_Videos_$devTag"
            mime.startsWith("audio/") || ext in setOf("mp3", "wav", "m4a", "aac", "flac", "ogg", "opus") -> "Audio"
            ext == "apk" || mime == "application/vnd.android.package-archive" -> "APKs"
            ext in setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz") || mime.contains("zip") || mime.contains("compressed") -> "Archives"
            mime.startsWith("text/") || mime == "application/pdf" || mime.contains("document") || mime.contains("msword") ||
                ext in setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "md", "rtf", "json", "xml") -> "Documents"
            else -> "Others"
        }
    }

    /**
     * Downloads an encrypted staged object directly from Tigris (or B2 emergency fallback),
     * decrypts it locally when the Agent vault key is unlocked, verifies plaintext SHA-256,
     * and atomically saves the original-format file under `cloudora/<Category>/<originalName>`.
     * Outbound transfers from this device always re-encrypt before leaving the device.
     */
    fun downloadStagedObject(
        jobId: String,
        volumeKey: String,
        fileId: String,
        downloadUrl: String,
        encryptionVersion: String = "e2ee-v2",
        keyVersion: Int = 1,
        vaultKeyVersion: Int = keyVersion,
        wrappedFek: String = "",
        keyWrapNonce: String = "",
        vaultId: String = "",
        userId: String = "",
        streamHeader: String = "",
        encryptedMeta: String = "",
        plainSha256: String = "",
        expectedCipherSize: Long = 0L,
        bearerAccessToken: String = "",
    ): String {
        val adapter = adapters[volumeKey] ?: throw IllegalArgumentException("Unknown volume: $volumeKey")
        val status = adapter.probeStatus()
        if (!status.writable) {
            throw IllegalStateException("${adapter.label} is not writable (${status.status})")
        }
        val tmpDir = adapter.getOrCreateTempDir()
        val partName = "${PathSanitizer.sanitizeName(jobId)}.stagepart"
        tmpDir.findFile(partName)?.delete()
        val tempCipherDoc = tmpDir.createFile("application/octet-stream", partName)
            ?: throw IllegalStateException("Cannot create staging temp file")

        val client = okhttp3.OkHttpClient.Builder()
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(180, java.util.concurrent.TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        val notifications = com.pocketcloud.agent.drop.DropNotificationManager(context)
        val notifId = com.pocketcloud.agent.drop.DropNotificationManager.NOTIF_ID + 10
        val notifSub = "Cloudora Delivery"
        var received = 0L
        upsertRecord(
            TransferRecordUi(
                transferId = jobId,
                direction = "download",
                fileName = fileId,
                volumeKey = volumeKey,
                bytesTransferred = 0L,
                totalSize = expectedCipherSize,
                status = "transferring",
            )
        )
        notifications.showProgress(
            title = "Downloading file",
            text = "Starting download...",
            progress = if (expectedCipherSize > 0L) 0 else -1,
            notifId = notifId,
            subText = notifSub,
        )

        try {
            val reqBuilder = okhttp3.Request.Builder()
                .url(downloadUrl)
                .header("Connection", "close")
                .get()
            if (bearerAccessToken.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer $bearerAccessToken")
            }
            val req = reqBuilder.build()
            var lastErr: Throwable? = null
            var downloaded = false
            for (attempt in 0..2) {
                received = 0L
                try {
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            val code = resp.code
                            val msg = "[Cloud Download Failed HTTP $code] Staged file missing or expired on Cloud ($jobId)"
                            if (code == 400 || code == 403 || code == 404 || code == 410) {
                                throw PermanentStagingMissingException(code, msg)
                            }
                            throw java.io.IOException(msg)
                        }
                        val body = resp.body ?: throw java.io.IOException("Empty staging response")
                        val totalBytes = if (expectedCipherSize > 0L) expectedCipherSize else body.contentLength()
                        val buf = ByteArray(128 * 1024)
                        var lastNotifMs = 0L
                        adapter.openOutputStream(tempCipherDoc, append = false).use { out ->
                            body.byteStream().use { input ->
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    received += n
                                    val now = System.currentTimeMillis()
                                    if (now - lastNotifMs >= 450L) {
                                        lastNotifMs = now
                                        val pct = if (totalBytes > 0L) {
                                            ((received * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                        } else -1
                                        val mbDone = received / (1024 * 1024)
                                        val msgText = if (totalBytes > 0L) {
                                            val mbTotal = (totalBytes / (1024 * 1024)).coerceAtLeast(1L)
                                            "$mbDone / $mbTotal MB · $pct%"
                                        } else {
                                            "$mbDone MB downloaded"
                                        }
                                        notifications.showProgress(
                                            title = "Downloading file",
                                            text = msgText,
                                            progress = pct,
                                            notifId = notifId,
                                            subText = notifSub,
                                        )
                                        upsertRecord(
                                            TransferRecordUi(
                                                transferId = jobId,
                                                direction = "download",
                                                fileName = fileId,
                                                volumeKey = volumeKey,
                                                bytesTransferred = received,
                                                totalSize = totalBytes.coerceAtLeast(received),
                                                status = "transferring",
                                            )
                                        )
                                    }
                                }
                                out.flush()
                            }
                        }
                    }
                    if (expectedCipherSize > 0L && received != expectedCipherSize) {
                        throw java.io.IOException("Truncated staging download ($received/$expectedCipherSize bytes)")
                    }
                    downloaded = true
                    break
                } catch (e: PermanentStagingMissingException) {
                    runCatching { tempCipherDoc.delete() }
                    throw e
                } catch (e: java.io.IOException) {
                    lastErr = e
                    if (attempt < 2) Thread.sleep(1000L * (attempt + 1))
                }
            }
            if (!downloaded) {
                runCatching { tempCipherDoc.delete() }
                throw lastErr ?: java.io.IOException("Staging download failed")
            }

            val vrk = resolveVrk()
            if (
                vrk != null &&
                canDecryptHierarchyEntry(encryptionVersion, vaultId, keyWrapNonce, userId) &&
                wrappedFek.isNotBlank() &&
                encryptedMeta.isNotBlank()
            ) {
                val plainPartName = "${PathSanitizer.sanitizeName(jobId)}.plainpart"
                tmpDir.findFile(plainPartName)?.delete()
                val tempPlainDoc = tmpDir.createFile("application/octet-stream", plainPartName)
                    ?: throw IllegalStateException("Cannot create plaintext temp file")

                val decryptedRelPath = runCatching {
                    val meta = LocalVaultCrypto.decryptMetadata(vrk, encryptedMeta, fileId)
                    val originalName = PathSanitizer.sanitizeName(meta.optString("name", fileId), fileId)
                    val targetFolder = resolveTargetFolderFromMeta(meta, originalName)
                    context.contentResolver.openInputStream(tempCipherDoc.uri)?.use { cIn ->
                        adapter.openOutputStream(tempPlainDoc, append = false).use { pOut ->
                            val isSecretStream = streamHeader.isNotBlank() && encryptionVersion != "e2ee-v2"
                            if (isSecretStream) {
                                LocalVaultCrypto.decryptFileStream(
                                    vrk = vrk,
                                    wrappedFekB64 = wrappedFek,
                                    streamHeaderB64 = streamHeader,
                                    fileId = fileId,
                                    keyVersion = keyVersion,
                                    cipherIn = cIn,
                                    plainOut = pOut,
                                    vaultId = vaultId,
                                    keyWrapNonce = keyWrapNonce,
                                    vaultKeyVersion = vaultKeyVersion,
                                    userIdHint = userId,
                                    encryptionVersion = encryptionVersion.ifBlank { LocalVaultCrypto.E2EE_VERSION_V1 },
                                )
                            } else {
                                LocalVaultCrypto.decryptV2FileStream(
                                    vrk = vrk,
                                    wrappedFekB64 = wrappedFek,
                                    fileId = fileId,
                                    keyVersion = keyVersion,
                                    cipherIn = cIn,
                                    plainOut = pOut,
                                    vaultId = vaultId,
                                    keyWrapNonce = keyWrapNonce,
                                    vaultKeyVersion = vaultKeyVersion,
                                    userIdHint = userId,
                                    encryptionVersion = encryptionVersion.ifBlank { LocalVaultCrypto.E2EE_VERSION_V2 },
                                )
                            }
                            pOut.flush()
                        }
                    } ?: throw IllegalStateException("Cannot read downloaded staging ciphertext")

                    val plainDigest = MessageDigest.getInstance("SHA-256")
                    val hBuf = ByteArray(64 * 1024)
                    context.contentResolver.openInputStream(tempPlainDoc.uri)?.use { pIn ->
                        while (true) {
                            val n = pIn.read(hBuf)
                            if (n < 0) break
                            plainDigest.update(hBuf, 0, n)
                        }
                    }
                    val actualPlainSha = plainDigest.digest().joinToString("") { "%02x".format(it) }
                    if (plainSha256.isNotBlank() && !plainSha256.equals(actualPlainSha, ignoreCase = true)) {
                        throw IllegalStateException("Plaintext SHA-256 mismatch after decryption")
                    }

                    val ext = originalName.substringAfterLast('.', "").lowercase()
                    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
                    val destDir = adapter.resolveDirectory(targetFolder)
                    destDir.findFile(originalName)?.delete()
                    val savedName = moveTempDocToTarget(adapter, tempPlainDoc, destDir, originalName, mime)
                    tempCipherDoc.delete()

                    val finalRelPath = if (targetFolder.isBlank()) savedName else "$targetFolder/$savedName"
                    savePlainIndexEntry(
                        fileId = fileId,
                        volumeKey = volumeKey,
                        plainRelPath = finalRelPath,
                        encryptionVersion = encryptionVersion,
                        keyVersion = keyVersion,
                        wrappedFek = wrappedFek,
                        vaultId = vaultId,
                        vaultKeyVersion = vaultKeyVersion,
                        keyWrapNonce = keyWrapNonce,
                        userId = userId.ifBlank { LocalVaultCrypto.activeUserId },
                    )
                    upsertRecord(
                        TransferRecordUi(
                            transferId = jobId,
                            direction = "download",
                            fileName = savedName,
                            volumeKey = volumeKey,
                            bytesTransferred = received,
                            totalSize = received,
                            status = "completed",
                            sha256 = actualPlainSha,
                        )
                    )
                    notifications.clearProgress(notifId)
                    finalRelPath
                }.getOrElse { err ->
                    android.util.Log.w("TransferEngine", "Delivery local plaintext save failed for $fileId: ${err.message}", err)
                    runCatching { tempPlainDoc.delete() }
                    null
                }
                if (decryptedRelPath != null) return decryptedRelPath
            }
            val ext = when (encryptionVersion) {
                "e2ee-v3" -> "clde3"
                "e2ee-v2" -> "clde2"
                else -> "clde"
            }
            val vaultName = "${PathSanitizer.sanitizeName(fileId)}.$ext"
            val vaultDir = adapter.resolveDirectory(".cloudora-vault")
            vaultDir.findFile(vaultName)?.delete()
            moveTempDocToTarget(adapter, tempCipherDoc, vaultDir, vaultName, "application/octet-stream")
            upsertRecord(
                TransferRecordUi(
                    transferId = jobId,
                    direction = "download",
                    fileName = vaultName,
                    volumeKey = volumeKey,
                    bytesTransferred = received,
                    totalSize = received,
                    status = "completed",
                )
            )
            notifications.clearProgress(notifId)
            return ".cloudora-vault/$vaultName"
        } catch (t: Throwable) {
            notifications.clearProgress(notifId)
            runCatching { tempCipherDoc.delete() }
            upsertRecord(
                TransferRecordUi(
                    transferId = jobId,
                    direction = "download",
                    fileName = fileId,
                    volumeKey = volumeKey,
                    bytesTransferred = received,
                    totalSize = expectedCipherSize,
                    status = "failed",
                    error = t.message,
                )
            )
            throw t
        }
    }

    class PermanentStagingMissingException(val code: Int, message: String) : IllegalStateException(message)

    fun stageCipherFileToDriveOnDemand(
        creds: PairedCredentials,
        httpClient: OkHttpClient,
        volumeKey: String,
        fileId: String,
        relPath: String,
        requestId: String,
        driveAccountId: String = "",
        sessionUri: String = "",
        offset: Long = 0L,
        windowLength: Long = 0L,
        isSegmentedWindow: Boolean = false,
        uploadKind: String = "gdrive",
        provider: String = "gdrive",
        uploadUrl: String = "",
        objectKey: String = "",
        forceRestage: Boolean = false,
        wrappedFekHint: String = "",
        keyVersionHint: Int = 1,
        encryptionVersionHint: String = "",
        vaultIdHint: String = "",
        vaultKeyVersionHint: Int = keyVersionHint,
        keyWrapNonceHint: String = "",
        userIdHint: String = "",
    ) {
        val adapter = adapters[volumeKey] ?: throw IllegalArgumentException("Unknown volume: $volumeKey")
        val targetBucket = "$provider:$driveAccountId"
        val stageKey = "$volumeKey:$fileId:$offset:$windowLength:$isSegmentedWindow:$targetBucket"

        while (true) {
            val existingFuture = inFlightStageUploads[stageKey]
            if (existingFuture != null) {
                val res = runCatching { existingFuture.get() }.getOrNull()
                if (res != null && (res.driveFileId.isNotBlank() || res.objectKey.isNotBlank())) {
                    postOnDemandComplete(
                        creds = creds,
                        httpClient = httpClient,
                        volumeKey = volumeKey,
                        fileId = fileId,
                        requestId = requestId,
                        result = res,
                    )
                    return
                }
                // Previous flight failed; retry loop to acquire next single-flight slot cleanly
                continue
            }

            if (!forceRestage) {
                val now = System.currentTimeMillis()
                val recent = synchronized(recentStageLock) {
                    recentStageUploads.entries.removeIf { now - it.value.completedAtMs > 60_000L }
                    recentStageUploads[stageKey]
                }
                if (recent != null && now - recent.completedAtMs <= 20_000L) {
                    postOnDemandComplete(
                        creds = creds,
                        httpClient = httpClient,
                        volumeKey = volumeKey,
                        fileId = fileId,
                        requestId = requestId,
                        result = recent,
                    )
                    return
                }
            } else {
                synchronized(recentStageLock) { recentStageUploads.remove(stageKey) }
            }

            val myFuture = java.util.concurrent.CompletableFuture<StageCloudResult>()
            if (inFlightStageUploads.putIfAbsent(stageKey, myFuture) != null) {
                continue
            }

            var cipherSource: OutboundCipherSource? = null
            try {
                cipherSource = resolveOutboundEncryptedSource(
                    adapter = adapter,
                    volumeKey = volumeKey,
                    relPath = relPath,
                    fileId = fileId,
                    wrappedFekHint = wrappedFekHint,
                    keyVersionHint = keyVersionHint,
                    encryptionVersionHint = encryptionVersionHint,
                    vaultIdHint = vaultIdHint,
                    vaultKeyVersionHint = vaultKeyVersionHint,
                    keyWrapNonceHint = keyWrapNonceHint,
                    userIdHint = userIdHint,
                )
                val uploadedBytes = if (windowLength > 0L) {
                    minOf(windowLength, (cipherSource.totalSize - offset).coerceAtLeast(0L))
                } else {
                    cipherSource.totalSize
                }
                val reencVer = if (cipherSource.wasReencrypted || cipherSource.cleanupTempFile != null) cipherSource.encryptionVersion else ""

                val stageRes = if (uploadKind == "s3" || (uploadUrl.isNotBlank() && sessionUri.isBlank())) {
                    val targetTotal = cipherSource.totalSize
                    val src = cipherSource
                    val putBody = object : okhttp3.RequestBody() {
                        override fun contentType() = "application/octet-stream".toMediaType()
                        override fun contentLength() = targetTotal
                        override fun isOneShot() = true
                        override fun writeTo(sink: okio.BufferedSink) {
                            val buf = ByteArray(64 * 1024)
                            src.inputStream.use { input ->
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    sink.write(buf, 0, n)
                                }
                            }
                        }
                    }
                    val putReq = Request.Builder()
                        .url(uploadUrl)
                        .header("Content-Type", "application/octet-stream")
                        .put(putBody)
                        .build()
                    httpClient.newCall(putReq).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            val err = resp.body?.string() ?: ""
                            throw IllegalStateException("[Agent → S3 Upload Failed (${resp.code})] $provider: ${err.take(120)}")
                        }
                    }
                    StageCloudResult(
                        provider = provider,
                        driveAccountId = "",
                        driveFileId = "",
                        objectKey = objectKey,
                        size = cipherSource.totalSize,
                        isSegmentedWindow = isSegmentedWindow,
                        offset = offset,
                        reencryptedVersion = reencVer,
                        completedAtMs = System.currentTimeMillis(),
                    )
                } else {
                    val driveFileId = cipherSource.inputStream.use { input ->
                        GoogleDriveTransferHelper.uploadEncryptedStreamToDrive(
                            httpClient = httpClient,
                            sessionUri = sessionUri,
                            inputStream = input,
                            totalBytes = cipherSource.totalSize,
                            offset = offset,
                            windowLength = windowLength,
                        )
                    }
                    if (driveFileId.isBlank()) {
                        throw IllegalStateException("Google Drive did not return a fileId for $fileId")
                    }
                    StageCloudResult(
                        provider = "gdrive",
                        driveAccountId = driveAccountId,
                        driveFileId = driveFileId,
                        objectKey = "",
                        size = uploadedBytes,
                        isSegmentedWindow = isSegmentedWindow,
                        offset = offset,
                        reencryptedVersion = reencVer,
                        completedAtMs = System.currentTimeMillis(),
                    )
                }

                postOnDemandComplete(
                    creds = creds,
                    httpClient = httpClient,
                    volumeKey = volumeKey,
                    fileId = fileId,
                    requestId = requestId,
                    result = stageRes,
                )
                synchronized(recentStageLock) {
                    recentStageUploads[stageKey] = stageRes
                }
                myFuture.complete(stageRes)
                return
            } catch (t: Throwable) {
                myFuture.completeExceptionally(t)
                throw t
            } finally {
                inFlightStageUploads.remove(stageKey, myFuture)
                runCatching { cipherSource?.inputStream?.close() }
                runCatching { cipherSource?.cleanupTempFile?.delete() }
            }
        }
    }

    private fun postOnDemandComplete(
        creds: PairedCredentials,
        httpClient: OkHttpClient,
        volumeKey: String,
        fileId: String,
        requestId: String,
        result: StageCloudResult,
    ) {
        val baseUrl = creds.serverUrl.trim().trimEnd('/')
        val bodyJson = JSONObject().apply {
            put("deviceId", creds.deviceId)
            put("volumeKey", volumeKey)
            put("fileId", fileId)
            put("requestId", requestId)
            put("provider", result.provider)
            if (result.driveAccountId.isNotBlank()) put("driveAccountId", result.driveAccountId)
            if (result.driveFileId.isNotBlank()) put("driveFileId", result.driveFileId)
            if (result.objectKey.isNotBlank()) put("objectKey", result.objectKey)
            put("size", result.size)
            put("isSegmentedWindow", result.isSegmentedWindow)
            put("offset", result.offset)
            if (result.reencryptedVersion.isNotBlank()) {
                put("reencryptedVersion", result.reencryptedVersion)
                put("chunkSize", LocalVaultCrypto.V2_PLAIN_CHUNK_SIZE)
            }
        }.toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url("$baseUrl/api/transfers/on-demand-complete")
            .header("x-device-id", creds.deviceId)
            .header("x-device-token", creds.deviceToken)
            .post(bodyJson)
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val err = resp.body?.string() ?: ""
                throw IllegalStateException("on-demand-complete failed (${resp.code}): ${err.take(120)}")
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
