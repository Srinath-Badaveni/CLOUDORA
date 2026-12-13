package com.pocketcloud.agent.network

import android.util.Log
import com.pocketcloud.agent.transfer.TransferEngine
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Lightweight zero-dependency HTTP/1.1 LAN file server for direct Agent -> Client transfers
 * on the same Wi-Fi network (0 bytes relayed through Render or Google Drive).
 * Only serves encrypted bytes authenticated via short-lived HMAC tokens issued by the backend.
 */
class LanDirectServer(
    private val transferEngine: TransferEngine,
) {
    private val running = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null

    @Volatile
    var port: Int = 0
        private set

    @Volatile
    private var directSecret: String = ""

    fun start(): Int {
        if (running.get() && port > 0) return port
        return runCatching {
            val ss = runCatching { ServerSocket(8765) }.getOrElse { ServerSocket(0) }
            serverSocket = ss
            port = ss.localPort
            running.set(true)
            executor.submit {
                while (running.get() && !ss.isClosed) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    executor.submit { handleClient(client) }
                }
            }
            Log.i(TAG, "LAN direct server listening on port $port")
            port
        }.getOrElse { err ->
            Log.w(TAG, "Failed starting LAN direct server: ${err.message}")
            0
        }
    }

    fun updateSecret(secret: String) {
        directSecret = secret
    }

    fun buildDirectUrl(): String? {
        val p = port
        if (p <= 0 || !running.get()) return null
        val ip = detectLocalIpv4() ?: return null
        return "http://$ip:$p"
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        port = 0
    }

    private fun verifyToken(token: String, fileId: String, volumeKey: String): Boolean {
        val sec = directSecret
        if (sec.isBlank() || token.isBlank()) return false
        val dot = token.indexOf('.')
        if (dot <= 0) return false
        val expStr = token.substring(0, dot)
        val sig = token.substring(dot + 1)
        val exp = expStr.toLongOrNull() ?: return false
        if (System.currentTimeMillis() > exp) return false
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(sec.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val expected = mac.doFinal("$fileId:$volumeKey:$expStr".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return expected.equals(sig, ignoreCase = true)
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 30_000
            sock.tcpNoDelay = true
            val rawIn = BufferedInputStream(sock.getInputStream())
            val out = BufferedOutputStream(sock.getOutputStream())
            val reqLine = readLineAscii(rawIn) ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val fullTarget = parts[1]

            var rangeHeader: String? = null
            while (true) {
                val h = readLineAscii(rawIn) ?: break
                if (h.isEmpty()) break
                if (h.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = h.substringAfter(':').trim()
                }
            }

            if (method == "OPTIONS") {
                sendHeaders(out, 204, "No Content", 0L, null)
                out.flush()
                return
            }

            val pathOnly = fullTarget.substringBefore('?')
            val queryMap = parseQuery(fullTarget.substringAfter('?', ""))

            if (pathOnly == "/direct/ping") {
                val body = """{"ok":true}""".toByteArray(Charsets.UTF_8)
                sendHeaders(out, 200, "OK", body.size.toLong(), null, "application/json")
                out.write(body)
                out.flush()
                return
            }

            if (method != "GET" || pathOnly != "/direct/file") {
                sendSimpleError(out, 404, "Not Found")
                return
            }

            val fileId = queryMap["fileId"].orEmpty()
            val volumeKey = queryMap["volumeKey"].orEmpty().ifBlank { "internal" }
            val relPath = queryMap["relPath"].orEmpty()
            val token = queryMap["token"].orEmpty()

            if (fileId.isBlank() || !verifyToken(token, fileId, volumeKey)) {
                sendSimpleError(out, 403, "Forbidden")
                return
            }

            val source = runCatching {
                transferEngine.openDirectCipherSource(volumeKey, fileId, relPath)
            }.getOrNull() ?: run {
                sendSimpleError(out, 404, "File Not Found")
                return
            }

            try {
                val totalSize = source.totalSize
                val parsedRange = parseRange(rangeHeader, totalSize)
                if (parsedRange != null && totalSize > 0L) {
                    val (start, end) = parsedRange
                    val contentLen = (end - start) + 1L
                    skipFully(source.inputStream, start)
                    sendHeaders(
                        out,
                        206,
                        "Partial Content",
                        contentLen,
                        "bytes $start-$end/$totalSize",
                    )
                    copyBounded(source.inputStream, out, contentLen)
                } else {
                    sendHeaders(
                        out,
                        200,
                        "OK",
                        if (totalSize > 0L) totalSize else -1L,
                        null,
                    )
                    source.inputStream.copyTo(out, 64 * 1024)
                }
                out.flush()
            } finally {
                runCatching { source.inputStream.close() }
                runCatching { source.cleanupTempFile?.delete() }
            }
        }
    }

    private fun parseRange(header: String?, totalSize: Long): Pair<Long, Long>? {
        if (header.isNullOrBlank() || !header.startsWith("bytes=") || totalSize <= 0L) return null
        val spec = header.removePrefix("bytes=").substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val left = spec.substring(0, dash).trim()
        val right = spec.substring(dash + 1).trim()
        val start = left.toLongOrNull() ?: return null
        val end = (right.toLongOrNull() ?: (totalSize - 1L)).coerceAtMost(totalSize - 1L)
        if (start < 0L || end < start) return null
        return start to end
    }

    private fun skipFully(input: InputStream, bytes: Long) {
        var remaining = bytes
        val buf = ByteArray(16 * 1024)
        while (remaining > 0L) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n <= 0) break
            remaining -= n
        }
    }

    private fun copyBounded(input: InputStream, out: BufferedOutputStream, count: Long) {
        var remaining = count
        val buf = ByteArray(64 * 1024)
        while (remaining > 0L) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val n = input.read(buf, 0, toRead)
            if (n <= 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
    }

    private fun sendHeaders(
        out: BufferedOutputStream,
        code: Int,
        reason: String,
        contentLength: Long,
        contentRange: String?,
        contentType: String = "application/octet-stream",
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        if (contentLength >= 0L) sb.append("Content-Length: ").append(contentLength).append("\r\n")
        if (!contentRange.isNullOrBlank()) sb.append("Content-Range: ").append(contentRange).append("\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Access-Control-Allow-Headers: Range, Content-Type\r\n")
        sb.append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
    }

    private fun sendSimpleError(out: BufferedOutputStream, code: Int, msg: String) {
        val body = msg.toByteArray(Charsets.UTF_8)
        sendHeaders(out, code, msg, body.size.toLong(), null, "text/plain")
        out.write(body)
        out.flush()
    }

    private fun readLineAscii(input: InputStream): String? {
        val sb = StringBuilder()
        var prevCr = false
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (prevCr && sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            prevCr = b == '\r'.code
            sb.append(b.toChar())
            if (sb.length > 8192) return sb.toString()
        }
    }

    private fun parseQuery(qs: String): Map<String, String> {
        if (qs.isBlank()) return emptyMap()
        return qs.split('&').mapNotNull { pair ->
            val eq = pair.indexOf('=')
            if (eq <= 0) null
            else {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                k to v
            }
        }.toMap()
    }

    companion object {
        private const val TAG = "LanDirectServer"

        fun detectLocalIpv4(): String? = runCatching {
            var best192: String? = null
            var fallbackRfc1918: String? = null
            var fallbackTailscale: String? = null
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val ifaceName = iface.name?.lowercase() ?: ""
                if (ifaceName.startsWith("rmnet") || ifaceName.startsWith("ccmni") || ifaceName.startsWith("pdp")) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val b = addr.address
                        val b0 = b[0].toInt() and 0xFF
                        val b1 = b[1].toInt() and 0xFF
                        val ip = addr.hostAddress ?: continue
                        if (b0 == 192 && b1 == 168) {
                            if (ifaceName.startsWith("wlan")) return@runCatching ip
                            if (best192 == null) best192 = ip
                        } else if (b0 == 10 || (b0 == 172 && b1 in 16..31)) {
                            if (fallbackRfc1918 == null) fallbackRfc1918 = ip
                        } else if (b0 == 100 && (b1 and 0xC0) == 64 && fallbackTailscale == null) {
                            fallbackTailscale = ip
                        }
                    }
                }
            }
            best192 ?: fallbackRfc1918 ?: fallbackTailscale
        }.getOrNull()
    }
}
