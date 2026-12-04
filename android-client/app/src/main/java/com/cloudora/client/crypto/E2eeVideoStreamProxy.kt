package com.cloudora.client.crypto

import com.cloudora.client.CloudApiClient
import okhttp3.Call
import okhttp3.Request
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Localhost loopback HTTP proxy that streams an E2EE (or legacy) video
 * chunk-by-chunk from the relay using a single upstream download Call.
 * Decrypted plaintext bytes are appended sequentially to a temporary stream file
 * while serving HTTP Range / 206 Partial Content requests to VideoView/MediaPlayer.
 * Calling stop() immediately cancels the active OkHttp Call (triggering
 * TRANSFER_CANCEL on the storage agent) and deletes the temporary stream file.
 */
class E2eeVideoStreamProxy(
    private val serverUrl: String,
    private val cookie: String,
    private val deviceId: String,
    private val volumeKey: String,
    private val path: String,
    private val entryId: String,
    private val encryptionVersion: String,
    private val plainSize: Long,
) {
    private var serverSocket: ServerSocket? = null
    private val stopped = AtomicBoolean(false)
    private val upstreamDone = AtomicBoolean(false)
    private val writtenBytes = AtomicLong(0L)
    private val totalPlainSize = AtomicLong(if (plainSize > 0L) plainSize else -1L)
    private val upstreamError = AtomicReference<String?>(null)
    private val dataLock = Object()

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var streamFile: File? = null

    @Volatile
    private var onCompletedCallback: ((File) -> Unit)? = null

    fun getWrittenBytes(): Long = writtenBytes.get()
    fun getTotalBytes(): Long = totalPlainSize.get()
    fun isUpstreamDone(): Boolean = upstreamDone.get()
    fun getError(): String? = upstreamError.get()

    fun start(cacheDir: File, onCompleted: ((File) -> Unit)? = null): String {
        onCompletedCallback = onCompleted
        val dir = File(cacheDir, "stream_cache").apply { mkdirs() }
        val safeId = entryId.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "vid" }
        val file = File(dir, "${safeId}_${System.nanoTime()}.mp4")
        file.createNewFile()
        streamFile = file

        val ss = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        val port = ss.localPort

        startUpstreamProducer(file, port)
        startHttpServer(ss, file, port)

        return "http://127.0.0.1:$port/video.mp4"
    }

    private fun startUpstreamProducer(file: File, port: Int) {
        thread(isDaemon = true, name = "cloudora-video-upstream-$port") {
            try {
                val base = serverUrl.trimEnd('/')
                val encodedDeviceId = URLEncoder.encode(deviceId, "UTF-8")
                val encodedVolume = URLEncoder.encode(volumeKey.ifBlank { "internal" }, "UTF-8")
                val encodedPath = URLEncoder.encode(path, "UTF-8")
                val encodedEntryId = URLEncoder.encode(entryId, "UTF-8")
                val remoteUrl = if (encryptionVersion == "e2ee-v1" && entryId.isNotBlank()) {
                    "$base/api/transfers/download?deviceId=$encodedDeviceId&volumeKey=$encodedVolume&fileId=$encodedEntryId"
                } else {
                    "$base/api/transfers/download?deviceId=$encodedDeviceId&volumeKey=$encodedVolume&path=$encodedPath"
                }

                var attempt = 0
                val maxAttempts = 3
                while (!stopped.get() && attempt < maxAttempts) {
                    attempt++
                    try {
                        val req = Request.Builder()
                            .url(remoteUrl)
                            .header("Cookie", cookie)
                            .build()

                        val call = CloudApiClient.streamHttp.newCall(req)
                        activeCall = call

                        var shouldRetry = false
                        call.execute().use { resp ->
                            if (!resp.isSuccessful) {
                                if ((resp.code == 502 || resp.code == 503) && attempt < maxAttempts && writtenBytes.get() == 0L && !stopped.get()) {
                                    shouldRetry = true
                                    return@use
                                }
                                val errBody = runCatching { resp.body?.string() }.getOrNull().orEmpty()
                                val errJson = runCatching { org.json.JSONObject(errBody) }.getOrNull()
                                val serverCode = errJson?.optString("code")?.takeIf { it.isNotBlank() }
                                val serverMsg = errJson?.optString("error")?.takeIf { it.isNotBlank() }
                                val friendly = when (serverCode) {
                                    "DEVICE_HEARTBEAT_TIMEOUT" -> "Agent heartbeat timed out (503)"
                                    "DEVICE_NOT_CONNECTED" -> "Agent device is offline (503)"
                                    "RATE_LIMIT_EXCEEDED" -> "Relay busy; too many concurrent transfers (429)"
                                    "SOURCE_FILE_NOT_FOUND" -> "Encrypted file not found on agent (404)"
                                    "TRANSFER_TIMEOUT" -> "Transfer timed out waiting for agent (504)"
                                    else -> when (resp.code) {
                                        401, 403 -> "Permission denied or session expired (${resp.code})"
                                        404 -> "File not found (${resp.code})"
                                        in 500..599 -> serverMsg?.let { "$it (${resp.code})" } ?: "Backend unavailable (${resp.code})"
                                        else -> serverMsg?.let { "$it (${resp.code})" } ?: "HTTP ${resp.code}"
                                    }
                                }
                                upstreamError.set(friendly)
                                return@use
                            }
                            val body = resp.body ?: run {
                                upstreamError.set("Empty response body")
                                return@use
                            }

                            val isE2ee = resp.header("X-Cloudora-E2EE") == "e2ee-v1" ||
                                encryptionVersion == "e2ee-v1"
                            val fId = resp.header("X-Cloudora-File-Id").orEmpty().ifBlank { entryId }
                            val wrappedFek = resp.header("X-Cloudora-Wrapped-Fek").orEmpty()
                            val streamHeaderB64 = resp.header("X-Cloudora-Stream-Header").orEmpty()
                            val keyVersion = resp.header("X-Cloudora-Key-Version")?.toIntOrNull() ?: 1

                            FileOutputStream(file).use { fos ->
                                if (isE2ee && wrappedFek.isNotBlank() && streamHeaderB64.isNotBlank()) {
                                    val vrk = E2eeCrypto.activeVrk
                                        ?: throw IllegalStateException("Vault is locked")
                                    val decStream = E2eeCrypto.DecryptStream(
                                        vrk = vrk,
                                        wrappedFekB64 = wrappedFek,
                                        streamHeaderB64 = streamHeaderB64,
                                        fileId = fId,
                                        keyVersion = keyVersion,
                                    )
                                    val encChunkSize = E2eeCrypto.PLAIN_CHUNK_SIZE + 17
                                    val buf = ByteArray(encChunkSize)
                                    var chunkIdx = 0

                                    body.byteStream().use { input ->
                                        while (!stopped.get()) {
                                            var readTotal = 0
                                            while (readTotal < buf.size && !stopped.get()) {
                                                val n = input.read(buf, readTotal, buf.size - readTotal)
                                                if (n < 0) break
                                                readTotal += n
                                            }
                                            if (readTotal <= 0 || stopped.get()) break
                                            if (readTotal <= 17) {
                                                throw IllegalStateException("INVALID_FRAME_LENGTH: $readTotal bytes")
                                            }
                                            val plain = decStream.decryptChunk(buf, readTotal, chunkIdx)
                                            fos.write(plain)
                                            fos.flush()
                                            writtenBytes.addAndGet(plain.size.toLong())
                                            synchronized(dataLock) { dataLock.notifyAll() }
                                            chunkIdx++
                                        }
                                    }
                                    if (!stopped.get() && !decStream.finalized) {
                                        throw IllegalStateException("ENCRYPTED_STREAM_TRUNCATED: missing TAG_FINAL")
                                    }
                                } else {
                                    val buf = ByteArray(64 * 1024)
                                    body.byteStream().use { input ->
                                        while (!stopped.get()) {
                                            val n = input.read(buf)
                                            if (n <= 0) break
                                            fos.write(buf, 0, n)
                                            fos.flush()
                                            writtenBytes.addAndGet(n.toLong())
                                            synchronized(dataLock) { dataLock.notifyAll() }
                                        }
                                    }
                                }
                            }

                            if (!stopped.get() && upstreamError.get() == null && writtenBytes.get() > 0L) {
                                totalPlainSize.set(writtenBytes.get())
                                onCompletedCallback?.invoke(file)
                            }
                        }
                        if (shouldRetry) {
                            Thread.sleep(1500)
                            continue
                        }
                        break
                    } catch (ioe: java.io.IOException) {
                        if (stopped.get() || writtenBytes.get() > 0L || attempt >= maxAttempts) {
                            throw ioe
                        }
                        Thread.sleep(1500)
                    }
                }
            } catch (e: Throwable) {
                if (!stopped.get()) {
                    val msg = e.message ?: "Stream error"
                    val formatted = when {
                        msg.contains("ENCRYPTED_STREAM_TRUNCATED") -> "Encrypted stream was truncated"
                        msg.contains("INVALID_FRAME_LENGTH") -> "Invalid encrypted frame length"
                        msg.contains("authentication failed", ignoreCase = true) -> "Decryption failed: integrity check failed"
                        e is java.io.IOException -> "Network transfer interrupted ($msg)"
                        else -> msg
                    }
                    upstreamError.set(formatted)
                }
            } finally {
                upstreamDone.set(true)
                synchronized(dataLock) { dataLock.notifyAll() }
                if (stopped.get() || upstreamError.get() != null) {
                    runCatching { file.delete() }
                }
            }
        }
    }

    private fun startHttpServer(ss: ServerSocket, file: File, port: Int) {
        thread(isDaemon = true, name = "cloudora-video-proxy-$port") {
            while (!stopped.get() && !ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    client.use { sock ->
                        runCatching {
                            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                            val requestLine = reader.readLine() ?: return@use
                            var rangeHeader: String? = null
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                if (line.startsWith("Range:", ignoreCase = true)) {
                                    rangeHeader = line.substringAfter(':').trim()
                                }
                            }

                            val isHead = requestLine.startsWith("HEAD ", ignoreCase = true)
                            val out = sock.getOutputStream()
                            val knownTotal = totalPlainSize.get()

                            if (isHead) {
                                val headers = buildString {
                                    append("HTTP/1.1 200 OK\r\n")
                                    append("Accept-Ranges: bytes\r\n")
                                    append("Content-Type: video/mp4\r\n")
                                    if (knownTotal > 0L) append("Content-Length: $knownTotal\r\n")
                                    append("Connection: close\r\n\r\n")
                                }
                                out.write(headers.toByteArray(Charsets.US_ASCII))
                                out.flush()
                                return@use
                            }

                            var rangeStart = 0L
                            var rangeEnd = if (knownTotal > 0L) knownTotal - 1L else -1L
                            var isPartial = false

                            if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=", ignoreCase = true)) {
                                val spec = rangeHeader.substring(6).trim().substringBefore(',')
                                val dashIdx = spec.indexOf('-')
                                if (dashIdx >= 0) {
                                    val startStr = spec.substring(0, dashIdx).trim()
                                    val endStr = spec.substring(dashIdx + 1).trim()
                                    if (startStr.isNotEmpty()) {
                                        rangeStart = startStr.toLongOrNull() ?: 0L
                                        val parsedEnd = endStr.toLongOrNull()
                                        if (parsedEnd != null) {
                                            rangeEnd = if (knownTotal > 0L) minOf(parsedEnd, knownTotal - 1L) else parsedEnd
                                        }
                                        isPartial = true
                                    } else if (endStr.isNotEmpty() && knownTotal > 0L) {
                                        val suffix = endStr.toLongOrNull() ?: 0L
                                        rangeStart = (knownTotal - suffix).coerceAtLeast(0L)
                                        rangeEnd = knownTotal - 1L
                                        isPartial = true
                                    }
                                }
                            }

                            if (knownTotal > 0L && rangeStart >= knownTotal) {
                                val headers = buildString {
                                    append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                                    append("Content-Range: bytes */$knownTotal\r\n")
                                    append("Connection: close\r\n\r\n")
                                }
                                out.write(headers.toByteArray(Charsets.US_ASCII))
                                out.flush()
                                return@use
                            }

                            val headers = buildString {
                                if (isPartial && rangeEnd >= rangeStart && knownTotal > 0L) {
                                    val contentLen = rangeEnd - rangeStart + 1L
                                    append("HTTP/1.1 206 Partial Content\r\n")
                                    append("Accept-Ranges: bytes\r\n")
                                    append("Content-Type: video/mp4\r\n")
                                    append("Content-Range: bytes $rangeStart-$rangeEnd/$knownTotal\r\n")
                                    append("Content-Length: $contentLen\r\n")
                                } else {
                                    append("HTTP/1.1 200 OK\r\n")
                                    append("Accept-Ranges: bytes\r\n")
                                    append("Content-Type: video/mp4\r\n")
                                    if (knownTotal > 0L) append("Content-Length: $knownTotal\r\n")
                                }
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(headers.toByteArray(Charsets.US_ASCII))
                            out.flush()

                            RandomAccessFile(file, "r").use { raf ->
                                val buf = ByteArray(32 * 1024)
                                var pos = rangeStart
                                while (!stopped.get()) {
                                    if (rangeEnd >= 0L && pos > rangeEnd) break

                                    var avail = writtenBytes.get()
                                    if (pos >= avail) {
                                        if (upstreamDone.get() || stopped.get()) break
                                        synchronized(dataLock) {
                                            while (pos >= writtenBytes.get() && !upstreamDone.get() && !stopped.get()) {
                                                dataLock.wait(250)
                                            }
                                        }
                                        avail = writtenBytes.get()
                                        if (pos >= avail) {
                                            if (upstreamDone.get() || stopped.get()) break
                                            continue
                                        }
                                    }

                                    val remainingInRange = if (rangeEnd >= 0L) rangeEnd - pos + 1L else Long.MAX_VALUE
                                    val toRead = minOf(buf.size.toLong(), avail - pos, remainingInRange).toInt()
                                    if (toRead <= 0) break

                                    raf.seek(pos)
                                    val n = raf.read(buf, 0, toRead)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                    out.flush()
                                    pos += n
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun stop() {
        if (stopped.compareAndSet(false, true)) {
            runCatching { activeCall?.cancel() }
            activeCall = null
            runCatching { serverSocket?.close() }
            serverSocket = null
            synchronized(dataLock) { dataLock.notifyAll() }
            runCatching { streamFile?.delete() }
            streamFile = null
        }
    }
}
