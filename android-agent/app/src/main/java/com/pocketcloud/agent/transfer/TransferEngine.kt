package com.pocketcloud.agent.transfer

import android.content.Context
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.pocketcloud.agent.protocol.Protocol
import com.pocketcloud.agent.security.LocalVaultCrypto
import com.pocketcloud.agent.security.PathSanitizer
import com.pocketcloud.agent.storage.SafStorageAdapter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
        val doc = runCatching { adapter.openFileInputStream(relPath).also { it.second.close() }.first }
            .getOrElse {
                if (fileId.isNotBlank()) {
                    adapter.openVaultFileInputStream(fileId)?.also { it.second.close() }?.first
                        ?: throw it
                } else {
                    throw it
                }
            }
        val effectiveChunk = chunkSize.coerceIn(64 * 1024, 512 * 1024)

        var transitKey: ByteArray? = null
        var fek: ByteArray? = null
        try {
            if (clientEphPub.isNotBlank()) {
                transitKey = LocalVaultCrypto.deriveTransitKey(
                    agentPriv = agentBoxKeyPair.secretKey,
                    agentPub = agentBoxKeyPair.publicKey,
                    clientPubB64 = clientEphPub,
                )
            }

            val sourceFile: File?
            if (sealedKey.isNotBlank()) {
                val tk = transitKey ?: throw IllegalStateException("clientEphPub required for sealedKey")
                val keyInfo = LocalVaultCrypto.decryptSealedKeyPayload(tk, sealedKey, fileId)
                val fekB64 = keyInfo.getString("fekB64")
                val streamHeader = keyInfo.getString("streamHeader")
                val keyVersion = keyInfo.optInt("keyVersion", 1)
                fek = LocalVaultCrypto.fromB64Url(fekB64)

                val plainDir = File(context.cacheDir, "stream_plain").apply { if (!exists()) mkdirs() }
                val safeId = fileId.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "vid" }
                val cachedPlain = File(plainDir, "${safeId}_${doc.length()}.mp4")
                val lock = plainCacheLocks.getOrPut(cachedPlain.name) { Any() }
                synchronized(lock) {
                    if (!cachedPlain.exists() || cachedPlain.length() <= 0L) {
                        val tmp = File(plainDir, "${cachedPlain.name}.${System.nanoTime()}.tmp")
                        try {
                            val (_, cipherStream) = runCatching { adapter.openFileInputStream(relPath) }
                                .getOrElse {
                                    if (fileId.isNotBlank()) {
                                        adapter.openVaultFileInputStream(fileId) ?: throw it
                                    } else {
                                        throw it
                                    }
                                }
                            cipherStream.use { cIn ->
                                FileOutputStream(tmp).use { pOut ->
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
                            if (cachedPlain.exists()) cachedPlain.delete()
                            if (!tmp.renameTo(cachedPlain)) {
                                tmp.copyTo(cachedPlain, overwrite = true)
                                tmp.delete()
                            }
                        } catch (e: Throwable) {
                            runCatching { tmp.delete() }
                            throw e
                        }
                    }
                }
                sourceFile = cachedPlain
            } else {
                sourceFile = null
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
                    while (ws.queueSize() > 16L * 1024L * 1024L) {
                        if (cancelled.contains(transferId)) throw IllegalStateException("Range download cancelled")
                        if (queueWaitMs >= 30_000L) throw IllegalStateException("WebSocket queue stalled")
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
        }
    }

    fun stageCipherRangeToB2(
        volumeKey: String,
        relPath: String,
        fileId: String,
        uploadUrl: String,
        startByte: Long,
        endByte: Long,
    ) {
        val adapter = adapters[volumeKey] ?: throw IllegalArgumentException("Unknown volume: $volumeKey")
        val doc = runCatching { adapter.openFileInputStream(relPath).also { it.second.close() }.first }
            .getOrElse {
                if (fileId.isNotBlank()) {
                    adapter.openVaultFileInputStream(fileId)?.also { it.second.close() }?.first ?: throw it
                } else {
                    throw it
                }
            }
        val fileLen = doc.length()
        val safeStart = startByte.coerceIn(0L, fileLen)
        val safeEnd = if (endByte < 0L || endByte >= fileLen) fileLen - 1L else endByte
        val totalToSend = (safeEnd - safeStart + 1L).coerceAtLeast(0L)
        if (totalToSend <= 0L) return

        val client = okhttp3.OkHttpClient.Builder()
            .connectTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(180, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
            .build()

        val body = object : okhttp3.RequestBody() {
            override fun contentType() = null
            override fun contentLength() = totalToSend
            override fun writeTo(sink: okio.BufferedSink) {
                val pfd = context.contentResolver.openFileDescriptor(doc.uri, "r")
                    ?: throw IllegalStateException("Cannot open file descriptor")
                pfd.use { fd ->
                    FileInputStream(fd.fileDescriptor).use { fis ->
                        val ch = fis.channel
                        ch.position(safeStart)
                        val buf = ByteArray(128 * 1024)
                        val bb = ByteBuffer.wrap(buf)
                        var remaining = totalToSend
                        while (remaining > 0L) {
                            bb.clear()
                            val want = minOf(buf.size.toLong(), remaining).toInt()
                            bb.limit(want)
                            val n = ch.read(bb)
                            if (n <= 0) break
                            sink.write(buf, 0, n)
                            remaining -= n
                        }
                        sink.flush()
                    }
                }
            }
        }

        val req = okhttp3.Request.Builder().url(uploadUrl).put(body).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("B2 stage PUT failed (${resp.code})")
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
