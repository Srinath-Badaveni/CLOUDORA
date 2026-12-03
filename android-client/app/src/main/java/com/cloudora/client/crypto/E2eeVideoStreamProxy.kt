package com.cloudora.client.crypto

import com.cloudora.client.CloudApiClient
import okhttp3.Call
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Localhost loopback HTTP proxy that streams an E2EE (or legacy) video
 * chunk-by-chunk from the relay, decrypting each 4 MiB secretstream chunk
 * in-flight so playback starts immediately without downloading the whole file.
 * Calling stop() immediately cancels the active OkHttp network Call, which
 * closes the relay HTTP socket and triggers TRANSFER_CANCEL on the storage agent.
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

    @Volatile
    private var activeCall: Call? = null

    fun start(): String {
        val ss = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        val port = ss.localPort

        thread(isDaemon = true, name = "cloudora-video-proxy-$port") {
            while (!stopped.get() && !ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    client.use { sock ->
                        runCatching {
                            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                            val requestLine = reader.readLine() ?: return@use
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }

                            val isHead = requestLine.startsWith("HEAD ", ignoreCase = true)
                            val out = sock.getOutputStream()

                            if (isHead) {
                                val headers = buildString {
                                    append("HTTP/1.1 200 OK\r\n")
                                    append("Content-Type: video/mp4\r\n")
                                    if (plainSize > 0L) append("Content-Length: $plainSize\r\n")
                                    append("Connection: close\r\n\r\n")
                                }
                                out.write(headers.toByteArray(Charsets.US_ASCII))
                                out.flush()
                                return@use
                            }

                            val base = serverUrl.trim().trimEnd('/')
                            val enc = { s: String -> URLEncoder.encode(s, "UTF-8") }
                            val url = if (encryptionVersion == "e2ee-v1" && entryId.isNotBlank()) {
                                "$base/api/transfers/download?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}&fileId=${enc(entryId)}"
                            } else {
                                "$base/api/transfers/download?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}&path=${enc(path)}&preview=1"
                            }

                            val req = Request.Builder().url(url).header("Cookie", cookie).get().build()
                            val call = CloudApiClient.http.newCall(req)
                            activeCall = call

                            call.execute().use { resp ->
                                if (!resp.isSuccessful) {
                                    out.write("HTTP/1.1 ${resp.code} Error\r\nConnection: close\r\n\r\n".toByteArray())
                                    out.flush()
                                    return@use
                                }
                                val body = resp.body ?: return@use

                                val httpHeaders = buildString {
                                    append("HTTP/1.1 200 OK\r\n")
                                    append("Content-Type: video/mp4\r\n")
                                    if (plainSize > 0L) append("Content-Length: $plainSize\r\n")
                                    append("Connection: close\r\n\r\n")
                                }
                                out.write(httpHeaders.toByteArray(Charsets.US_ASCII))
                                out.flush()

                                val isE2ee = resp.header("X-Cloudora-E2EE") == "e2ee-v1"
                                if (isE2ee) {
                                    val vrk = E2eeCrypto.activeVrk
                                        ?: throw IllegalStateException("E2EE Vault locked")
                                    val fId = resp.header("X-Cloudora-File-Id").orEmpty().ifBlank { entryId }
                                    val wFek = resp.header("X-Cloudora-Wrapped-Fek").orEmpty()
                                    val sHdr = resp.header("X-Cloudora-Stream-Header").orEmpty()
                                    val kVer = resp.header("X-Cloudora-Key-Version")?.toIntOrNull() ?: 1
                                    val decStream = E2eeCrypto.DecryptStream(vrk, wFek, sHdr, fId, kVer)

                                    val maxCipherChunk = E2eeCrypto.PLAIN_CHUNK_SIZE + E2eeCrypto.SECRETSTREAM_ABYTES
                                    val buf = ByteArray(maxCipherChunk)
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
                                            val plain = decStream.decryptChunk(buf, readTotal, chunkIdx)
                                            out.write(plain)
                                            out.flush()
                                            chunkIdx++
                                        }
                                    }
                                } else {
                                    val buf = ByteArray(64 * 1024)
                                    body.byteStream().use { input ->
                                        while (!stopped.get()) {
                                            val n = input.read(buf)
                                            if (n < 0) break
                                            out.write(buf, 0, n)
                                            out.flush()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return "http://127.0.0.1:$port/stream.mp4"
    }

    fun stop() {
        if (stopped.compareAndSet(false, true)) {
            runCatching { activeCall?.cancel() }
            activeCall = null
            runCatching { serverSocket?.close() }
            serverSocket = null
        }
    }
}
