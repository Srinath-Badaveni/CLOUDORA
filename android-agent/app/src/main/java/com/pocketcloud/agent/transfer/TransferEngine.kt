package com.pocketcloud.agent.transfer

import android.content.Context
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.pocketcloud.agent.protocol.Protocol
import com.pocketcloud.agent.security.PathSanitizer
import com.pocketcloud.agent.storage.SafStorageAdapter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.WebSocket
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.OutputStream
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
    )

    private val activeUploads = ConcurrentHashMap<String, ActiveUpload>()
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
        val targetDir = adapter.resolveDirectory(state.targetDirRel)
        val existing = targetDir.listFiles().mapNotNull { it.name }.toSet()
        val finalName = PathSanitizer.uniqueName(existing, state.desiredName)
        val ext = finalName.substringAfterLast('.', "").lowercase()
        val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        val finalDoc = targetDir.createFile(mimeType, finalName)
            ?: throw IllegalStateException("Cannot create final file $finalName")

        // Stream from verified .part file to final SAF destination, then delete .part
        context.contentResolver.openInputStream(state.tempDoc.uri)?.use { input ->
            adapter.openOutputStream(finalDoc, append = false).use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        } ?: throw IllegalStateException("Failed to finalize upload from temp file")

        runCatching { state.tempDoc.delete() }

        val finalRel = if (state.targetDirRel.isEmpty()) finalName else "${state.targetDirRel}/$finalName"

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
        chunkSize: Int,
        ws: WebSocket,
    ) {
        val adapter = adapters[volumeKey] ?: throw IllegalArgumentException("Unknown volume: $volumeKey")
        val (doc, inputStream) = adapter.openFileInputStream(relPath)
        val totalSize = doc.length()
        val effectiveChunk = chunkSize.coerceIn(64 * 1024, 512 * 1024)
        val buffer = ByteArray(effectiveChunk)
        val fullDigest = MessageDigest.getInstance("SHA-256")
        var offset = 0L
        var chunkIndex = 0

        upsertRecord(
            TransferRecordUi(
                transferId = transferId,
                direction = "download",
                fileName = doc.name ?: relPath.substringAfterLast('/'),
                volumeKey = volumeKey,
                bytesTransferred = 0L,
                totalSize = totalSize,
                status = "transferring",
            )
        )

        inputStream.use { stream ->
            while (true) {
                if (cancelled.contains(transferId)) {
                    throw IllegalStateException("Download cancelled")
                }

                // Backpressure: pause if OkHttp send queue exceeds 16 MB (bounded wait + cancel check)
                var queueWaitMs = 0L
                while (ws.queueSize() > 16L * 1024L * 1024L) {
                    if (cancelled.contains(transferId)) {
                        throw IllegalStateException("Download cancelled")
                    }
                    if (queueWaitMs >= 30_000L) {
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
                        fileName = doc.name ?: relPath.substringAfterLast('/'),
                        volumeKey = volumeKey,
                        bytesTransferred = offset,
                        totalSize = totalSize,
                        status = "transferring",
                    )
                )
            }
        }

        if (!doc.exists() || offset != totalSize) {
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
                fileName = doc.name ?: relPath.substringAfterLast('/'),
                volumeKey = volumeKey,
                bytesTransferred = totalSize,
                totalSize = totalSize,
                status = "completed",
                sha256 = finalSha,
            )
        )
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
