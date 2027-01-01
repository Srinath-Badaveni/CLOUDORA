package com.pocketcloud.agent.network

import android.content.Context
import android.os.Build
import android.util.Log
import com.pocketcloud.agent.security.CredentialStore
import com.pocketcloud.agent.security.PathSanitizer
import com.pocketcloud.agent.storage.SafStorageAdapter
import com.pocketcloud.agent.transfer.TransferEngine
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Cloudora V3 Local LAN HTTP/1.1 Server.
 * - Preserves /direct/ping and /direct/file for Render-coordinated HMAC direct downloads/streaming.
 * - Adds /v1/ endpoints for direct phone-to-phone browsing, metadata, HTTP Range streaming,
 *   resumable chunked uploads with SHA-256 verification, and LAN pairing/session auth.
 * - Uses bounded-memory streaming (never loads large files into RAM).
 */
class LanDirectServer(
    private val transferEngine: TransferEngine,
    private val context: Context? = null,
    private val adapters: Map<String, SafStorageAdapter> = emptyMap(),
) {
    private val running = AtomicBoolean(false)
    private val executor = Executors.newFixedThreadPool(16)
    private var serverSocket: ServerSocket? = null
    private val secureRandom = SecureRandom()

    private data class LanUploadSession(
        val transferId: String,
        val volumeKey: String,
        val parentRelPath: String,
        val fileName: String,
        val totalSize: Long,
        val expectedSha256: String,
        val tempFile: File,
        @Volatile var bytesReceived: Long = 0L,
        @Volatile var status: String = "in_progress",
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    private data class LanSessionInfo(
        val token: String,
        val clientId: String,
        val expiresAtMs: Long,
    )

    private val uploadSessions = ConcurrentHashMap<String, LanUploadSession>()
    private val activeLanSessions = ConcurrentHashMap<String, LanSessionInfo>()
    private val revokedClientIds = ConcurrentHashMap.newKeySet<String>()
    private val usedNonces = ConcurrentHashMap<String, Long>()

    @Volatile
    private var activePairingCode: String = ""

    @Volatile
    private var activePairingExpiresMs: Long = 0L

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
                runCatching {
                    val tmpDir = File(context?.cacheDir ?: File(System.getProperty("java.io.tmpdir", "/tmp")), "lan_uploads")
                    if (tmpDir.isDirectory) {
                        val cutoff = System.currentTimeMillis() - 7L * 24L * 60L * 60L * 1000L
                        tmpDir.listFiles()?.forEach { f ->
                            if (f.isFile && f.lastModified() < cutoff) f.delete()
                        }
                    }
                }
            }
            executor.submit {
                while (running.get() && !ss.isClosed) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    runCatching { client.soTimeout = 60_000 }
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

    fun generateLocalPairingCode(ttlMs: Long = 5 * 60 * 1000L): String {
        val code = "%06d".format(secureRandom.nextInt(1_000_000))
        activePairingCode = code
        activePairingExpiresMs = System.currentTimeMillis() + ttlMs
        return code
    }

    fun revokeLanClient(clientId: String) {
        revokedClientIds.add(clientId)
        activeLanSessions.entries.removeIf { it.value.clientId == clientId }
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
        uploadSessions.clear()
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

    private fun verifyLanAuth(headers: Map<String, String>, queryMap: Map<String, String>): Boolean {
        val authHdr = headers["authorization"].orEmpty()
        val lanHdr = headers["x-lan-session"].orEmpty()
        val candidate = when {
            lanHdr.isNotBlank() -> lanHdr.trim()
            authHdr.startsWith("Bearer ", ignoreCase = true) -> authHdr.substring(7).trim()
            else -> queryMap["token"].orEmpty().trim()
        }
        if (candidate.isBlank()) return false
        val sess = activeLanSessions[candidate]
        if (sess != null) {
            if (System.currentTimeMillis() > sess.expiresAtMs || revokedClientIds.contains(sess.clientId)) {
                activeLanSessions.remove(candidate)
                return false
            }
            return true
        }
        return verifyToken(candidate, "lan", "*")
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 30_000
            sock.tcpNoDelay = true
            val rawIn = BufferedInputStream(sock.getInputStream())
            val out = BufferedOutputStream(sock.getOutputStream())
            while (running.get() && !sock.isClosed) {
                val reqLine = readLineAscii(rawIn) ?: return
                if (reqLine.isBlank()) continue
                val parts = reqLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val fullTarget = parts[1]

                val headers = mutableMapOf<String, String>()
                while (true) {
                    val h = readLineAscii(rawIn) ?: return
                    if (h.isEmpty()) break
                    val idx = h.indexOf(':')
                    if (idx > 0) {
                        headers[h.substring(0, idx).trim().lowercase()] = h.substring(idx + 1).trim()
                    }
                }
                val rangeHeader = headers["range"]
                val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
                val wantKeepAlive = !headers["connection"].equals("close", ignoreCase = true)

                if (method == "OPTIONS") {
                    sendHeaders(out, 204, "No Content", 0L, null, keepAlive = wantKeepAlive)
                    out.flush()
                    if (!wantKeepAlive) return else continue
                }

                val pathOnly = fullTarget.substringBefore('?')
                val queryMap = parseQuery(fullTarget.substringAfter('?', ""))

                if (pathOnly == "/direct/ping" || pathOnly == "/v1/ping") {
                    sendJson(out, 200, JSONObject().apply {
                        put("ok", true)
                        put("proto", 3)
                        put("port", port)
                    }, keepAlive = wantKeepAlive)
                    if (!wantKeepAlive) return else continue
                }

                // Legacy /direct/file endpoint (HMAC per-file token)
                if (method == "GET" && pathOnly == "/direct/file") {
                    val fileId = queryMap["fileId"].orEmpty()
                    val volumeKey = queryMap["volumeKey"].orEmpty().ifBlank { "internal" }
                    val relPath = queryMap["relPath"].orEmpty()
                    val token = queryMap["token"].orEmpty()
                    if (fileId.isBlank() || !verifyToken(token, fileId, volumeKey)) {
                        sendSimpleError(out, 403, "Forbidden")
                        return
                    }
                    serveCipherSource(out, volumeKey, fileId, relPath, rangeHeader, keepAlive = false)
                    return
                }

                // Public device info + LAN pairing verification
                if (method == "GET" && pathOnly == "/v1/device/info") {
                    val devId = context?.let { CredentialStore(it).getCredentials()?.deviceId } ?: ""
                    sendJson(out, 200, JSONObject().apply {
                        put("ok", true)
                        put("deviceId", devId)
                        put("deviceName", Build.MODEL ?: "Cloudora Agent")
                        put("protocolVersion", 3)
                        put("port", port)
                        put("capabilities", JSONArray(listOf("browse", "range", "upload", "resume", "stream", "e2ee-v2", "e2ee-v3")))
                    })
                    return
                }

                if (method == "POST" && pathOnly == "/v1/pair/verify") {
                    val bodyBytes = readBoundedJsonBody(rawIn, contentLength)
                    val reqJson = runCatching { JSONObject(String(bodyBytes, Charsets.UTF_8)) }.getOrNull()
                    if (reqJson == null) {
                        sendSimpleError(out, 400, "Invalid JSON")
                        return
                    }
                    val code = reqJson.optString("pairingCode", "").trim()
                    val clientId = reqJson.optString("clientId", "").trim().ifBlank { UUID.randomUUID().toString() }
                    val nonce = reqJson.optString("nonce", "").trim()
                    if (nonce.isNotBlank()) {
                        val now = System.currentTimeMillis()
                        usedNonces.entries.removeIf { now - it.value > 10 * 60 * 1000L }
                        if (usedNonces.putIfAbsent(nonce, now) != null) {
                            sendSimpleError(out, 409, "Replay detected")
                            return
                        }
                    }
                    if (revokedClientIds.contains(clientId)) {
                        sendSimpleError(out, 403, "Device revoked")
                        return
                    }
                    val validCode = activePairingCode.isNotBlank() &&
                        System.currentTimeMillis() <= activePairingExpiresMs &&
                        code == activePairingCode
                    val validHmac = verifyToken(reqJson.optString("lanToken", ""), "lan", "*")
                    if (!validCode && !validHmac) {
                        sendSimpleError(out, 403, "Invalid or expired pairing code")
                        return
                    }
                    val tokBytes = ByteArray(24).also { secureRandom.nextBytes(it) }
                    val sessionTok = tokBytes.joinToString("") { "%02x".format(it) }
                    val exp = System.currentTimeMillis() + 12 * 60 * 60 * 1000L
                    activeLanSessions[sessionTok] = LanSessionInfo(sessionTok, clientId, exp)
                    sendJson(out, 200, JSONObject().apply {
                        put("ok", true)
                        put("sessionToken", sessionTok)
                        put("expiresAtMs", exp)
                        put("clientId", clientId)
                    })
                    return
                }

                // All other /v1/ routes require authenticated LAN session or HMAC token
                if (pathOnly.startsWith("/v1/")) {
                    if (!verifyLanAuth(headers, queryMap)) {
                        sendSimpleError(out, 401, "Unauthorized")
                        return
                    }
                    handleV1Authenticated(method, pathOnly, queryMap, headers, rangeHeader, contentLength, rawIn, out)
                    return
                }

                sendSimpleError(out, 404, "Not Found")
                return
            }
        }
    }

    private fun handleV1Authenticated(
        method: String,
        pathOnly: String,
        queryMap: Map<String, String>,
        headers: Map<String, String>,
        rangeHeader: String?,
        contentLength: Long,
        rawIn: InputStream,
        out: BufferedOutputStream,
    ) {
        when {
            method == "GET" && pathOnly == "/v1/storage/volumes" -> {
                val arr = JSONArray()
                adapters.values.forEach { arr.put(it.probeStatus().toJson()) }
                sendJson(out, 200, JSONObject().apply {
                    put("ok", true)
                    put("volumes", arr)
                })
            }

            method == "GET" && pathOnly == "/v1/files/list" -> {
                val vol = queryMap["volumeKey"].orEmpty().ifBlank { "internal" }
                val rel = queryMap["path"].orEmpty()
                val search = queryMap["search"].orEmpty()
                val page = queryMap["page"]?.toIntOrNull() ?: 1
                val pageSize = (queryMap["pageSize"]?.toIntOrNull() ?: 100).coerceIn(1, 500)
                val adapter = adapters[vol] ?: adapters["internal"]
                if (adapter == null) {
                    sendSimpleError(out, 404, "Volume not found")
                    return
                }
                val res = runCatching {
                    adapter.listFiles(relPath = rel, search = search, page = page, pageSize = pageSize)
                }.getOrElse {
                    sendSimpleError(out, 400, it.message ?: "List failed")
                    return
                }
                sendJson(out, 200, res)
            }

            method == "GET" && pathOnly == "/v1/files/metadata" -> {
                val vol = queryMap["volumeKey"].orEmpty().ifBlank { "internal" }
                val fileId = queryMap["fileId"].orEmpty()
                val relPath = queryMap["relPath"].orEmpty()
                val src = runCatching {
                    transferEngine.openDirectCipherSource(vol, fileId, relPath)
                }.getOrNull()
                if (src != null) {
                    val sz = src.totalSize
                    runCatching { src.inputStream.close() }
                    runCatching { src.cleanupTempFile?.delete() }
                    sendJson(out, 200, JSONObject().apply {
                        put("ok", true)
                        put("volumeKey", vol)
                        put("fileId", fileId)
                        put("relPath", relPath)
                        put("size", sz)
                        put("supportsRange", sz > 0L)
                    })
                } else {
                    sendSimpleError(out, 404, "File not found")
                }
            }

            method == "GET" && pathOnly.startsWith("/v1/files/") -> {
                val tail = pathOnly.removePrefix("/v1/files/")
                val fileId = tail.removeSuffix("/stream").trim('/')
                val vol = queryMap["volumeKey"].orEmpty().ifBlank { "internal" }
                val relPath = queryMap["relPath"].orEmpty()
                if (fileId.isBlank() && relPath.isBlank()) {
                    sendSimpleError(out, 400, "Missing fileId or relPath")
                    return
                }
                if (relPath.isNotBlank() && queryMap["raw"] == "1") {
                    val adapter = adapters[vol] ?: adapters["internal"]
                    if (adapter == null) {
                        sendSimpleError(out, 404, "Volume not found")
                        return
                    }
                    val opened = runCatching { adapter.openFileInputStream(relPath) }.getOrNull()
                    if (opened == null) {
                        sendSimpleError(out, 404, "File not found")
                        return
                    }
                    val (doc, stream) = opened
                    try {
                        serveStreamWithRange(out, stream, doc.length(), rangeHeader)
                    } finally {
                        runCatching { stream.close() }
                    }
                } else {
                    serveCipherSource(out, vol, fileId, relPath, rangeHeader)
                }
            }

            method == "POST" && pathOnly == "/v1/transfers/upload" -> {
                val body = runCatching {
                    JSONObject(String(readBoundedJsonBody(rawIn, contentLength), Charsets.UTF_8))
                }.getOrNull()
                if (body == null) {
                    sendSimpleError(out, 400, "Invalid JSON")
                    return
                }
                val vol = body.optString("volumeKey", "internal").ifBlank { "internal" }
                val parentPath = body.optString("parentPath", "")
                val fileName = PathSanitizer.sanitizeName(body.optString("fileName", ""))
                val totalSize = body.optLong("totalSize", 0L)
                val expectedSha256 = body.optString("sha256", "").trim().lowercase()
                val requestedId = body.optString("transferId", "").ifBlank { UUID.randomUUID().toString() }
                if (fileName.isBlank() || totalSize < 0L) {
                    sendSimpleError(out, 400, "Invalid fileName or totalSize")
                    return
                }
                val tmpDir = File(context?.cacheDir ?: File(System.getProperty("java.io.tmpdir", "/tmp")), "lan_uploads").apply { mkdirs() }
                val tmpFile = File(tmpDir, "$requestedId.part")
                val metaFile = File(tmpDir, "$requestedId.meta.json")
                fun persistSessionMeta(s: LanUploadSession) {
                    runCatching {
                        metaFile.writeText(
                            JSONObject().apply {
                                put("transferId", s.transferId)
                                put("volumeKey", s.volumeKey)
                                put("parentRelPath", s.parentRelPath)
                                put("fileName", s.fileName)
                                put("totalSize", s.totalSize)
                                put("expectedSha256", s.expectedSha256)
                            }.toString()
                        )
                    }
                }
                val existing = uploadSessions[requestedId] ?: if (metaFile.isFile && tmpFile.isFile) {
                    runCatching {
                        val m = JSONObject(metaFile.readText())
                        if (m.optString("fileName") == fileName && m.optLong("totalSize", -1L) == totalSize) {
                            LanUploadSession(
                                transferId = requestedId,
                                volumeKey = m.optString("volumeKey", vol),
                                parentRelPath = m.optString("parentRelPath", parentPath),
                                fileName = fileName,
                                totalSize = totalSize,
                                expectedSha256 = m.optString("expectedSha256", expectedSha256),
                                tempFile = tmpFile,
                                bytesReceived = tmpFile.length().coerceAtMost(if (totalSize > 0L) totalSize else Long.MAX_VALUE),
                            ).also { uploadSessions[requestedId] = it }
                        } else null
                    }.getOrNull()
                } else null
                val session = if (existing != null && existing.totalSize == totalSize && existing.fileName == fileName) {
                    existing
                } else {
                    runCatching { tmpFile.delete() }
                    LanUploadSession(
                        transferId = requestedId,
                        volumeKey = vol,
                        parentRelPath = parentPath,
                        fileName = fileName,
                        totalSize = totalSize,
                        expectedSha256 = expectedSha256,
                        tempFile = tmpFile,
                        bytesReceived = 0L,
                    ).also {
                        uploadSessions[requestedId] = it
                        persistSessionMeta(it)
                    }
                }
                sendJson(out, 200, JSONObject().apply {
                    put("ok", true)
                    put("transferId", session.transferId)
                    put("offset", session.bytesReceived)
                    put("chunkSize", 4 * 1024 * 1024)
                })
            }

            method == "POST" && pathOnly.startsWith("/v1/transfers/") && pathOnly.endsWith("/parts") -> {
                val transferId = pathOnly.removePrefix("/v1/transfers/").removeSuffix("/parts").trim('/')
                val tmpDir = File(context?.cacheDir ?: File(System.getProperty("java.io.tmpdir", "/tmp")), "lan_uploads")
                val session = uploadSessions[transferId] ?: runCatching {
                    val mf = File(tmpDir, "$transferId.meta.json")
                    val pf = File(tmpDir, "$transferId.part")
                    if (mf.isFile && pf.isFile) {
                        val m = JSONObject(mf.readText())
                        LanUploadSession(
                            transferId = transferId,
                            volumeKey = m.optString("volumeKey", "internal"),
                            parentRelPath = m.optString("parentRelPath", ""),
                            fileName = m.optString("fileName", "upload.bin"),
                            totalSize = m.optLong("totalSize", 0L),
                            expectedSha256 = m.optString("expectedSha256", ""),
                            tempFile = pf,
                            bytesReceived = pf.length(),
                        ).also { uploadSessions[transferId] = it }
                    } else null
                }.getOrNull()
                if (session == null) {
                    sendSimpleError(out, 404, "Transfer not found")
                    return
                }
                val offset = headers["x-offset"]?.toLongOrNull()
                    ?: queryMap["offset"]?.toLongOrNull()
                    ?: session.bytesReceived
                if (contentLength <= 0L) {
                    sendSimpleError(out, 400, "Content-Length required")
                    return
                }
                if (offset > session.bytesReceived) {
                    sendSimpleError(out, 409, "Offset gap: expected <= ${session.bytesReceived}, got $offset")
                    return
                }
                // Idempotent duplicate chunk handling: already durably persisted
                if (offset + contentLength <= session.bytesReceived && session.tempFile.length() >= offset + contentLength) {
                    val skipBuf = ByteArray(64 * 1024)
                    var rem = contentLength
                    while (rem > 0L) {
                        val n = rawIn.read(skipBuf, 0, minOf(skipBuf.size.toLong(), rem).toInt())
                        if (n <= 0) break
                        rem -= n
                    }
                    sendJson(out, 200, JSONObject().apply {
                        put("ok", true)
                        put("transferId", transferId)
                        put("bytesReceived", session.bytesReceived)
                        put("duplicate", true)
                    })
                    return
                }
                val prevLen = session.bytesReceived
                var remaining = contentLength
                RandomAccessFile(session.tempFile, "rw").use { raf ->
                    raf.seek(offset)
                    val buf = ByteArray(256 * 1024)
                    while (remaining > 0L) {
                        val n = rawIn.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                        if (n <= 0) break
                        raf.write(buf, 0, n)
                        remaining -= n
                    }
                    if (remaining > 0L) {
                        raf.setLength(prevLen)
                        session.bytesReceived = prevLen
                    } else {
                        raf.fd.sync()
                        session.bytesReceived = raf.length()
                    }
                }
                if (remaining > 0L) {
                    sendSimpleError(out, 400, "Incomplete chunk: missing $remaining bytes")
                    return
                }
                sendJson(out, 200, JSONObject().apply {
                    put("ok", true)
                    put("transferId", transferId)
                    put("bytesReceived", session.bytesReceived)
                })
            }

            method == "GET" && pathOnly.startsWith("/v1/transfers/") && pathOnly.endsWith("/status") -> {
                val transferId = pathOnly.removePrefix("/v1/transfers/").removeSuffix("/status").trim('/')
                val tmpDir = File(context?.cacheDir ?: File(System.getProperty("java.io.tmpdir", "/tmp")), "lan_uploads")
                val session = uploadSessions[transferId] ?: runCatching {
                    val mf = File(tmpDir, "$transferId.meta.json")
                    val pf = File(tmpDir, "$transferId.part")
                    if (mf.isFile && pf.isFile) {
                        val m = JSONObject(mf.readText())
                        LanUploadSession(
                            transferId = transferId,
                            volumeKey = m.optString("volumeKey", "internal"),
                            parentRelPath = m.optString("parentRelPath", ""),
                            fileName = m.optString("fileName", "upload.bin"),
                            totalSize = m.optLong("totalSize", 0L),
                            expectedSha256 = m.optString("expectedSha256", ""),
                            tempFile = pf,
                            bytesReceived = pf.length(),
                        ).also { uploadSessions[transferId] = it }
                    } else null
                }.getOrNull()
                if (session == null) {
                    sendSimpleError(out, 404, "Transfer not found")
                    return
                }
                sendJson(out, 200, JSONObject().apply {
                    put("ok", true)
                    put("transferId", session.transferId)
                    put("status", session.status)
                    put("bytesReceived", session.bytesReceived)
                    put("totalSize", session.totalSize)
                })
            }

            method == "POST" && pathOnly.startsWith("/v1/transfers/") && pathOnly.endsWith("/complete") -> {
                val transferId = pathOnly.removePrefix("/v1/transfers/").removeSuffix("/complete").trim('/')
                val session = uploadSessions[transferId]
                if (session == null) {
                    sendSimpleError(out, 404, "Transfer not found")
                    return
                }
                if (session.totalSize > 0L && session.bytesReceived != session.totalSize) {
                    sendSimpleError(out, 409, "Incomplete upload: ${session.bytesReceived}/${session.totalSize}")
                    return
                }
                val actualSha = computeFileSha256(session.tempFile)
                if (session.expectedSha256.isNotBlank() && !actualSha.equals(session.expectedSha256, ignoreCase = true)) {
                    sendSimpleError(out, 422, "SHA-256 checksum mismatch")
                    return
                }
                val adapter = adapters[session.volumeKey] ?: adapters["internal"]
                if (adapter == null) {
                    sendSimpleError(out, 500, "Storage adapter unavailable")
                    return
                }
                val targetDir = runCatching { adapter.resolveDirectory(session.parentRelPath) }.getOrNull()
                if (targetDir == null || !targetDir.isDirectory) {
                    sendSimpleError(out, 400, "Target folder unavailable")
                    return
                }
                val existingDoc = targetDir.findFile(session.fileName)
                val destDoc = existingDoc ?: targetDir.createFile("application/octet-stream", session.fileName)
                if (destDoc == null) {
                    sendSimpleError(out, 500, "Cannot create destination file")
                    return
                }
                FileInputStream(session.tempFile).use { fin ->
                    adapter.openOutputStream(destDoc, append = false).use { fout ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            val n = fin.read(buf)
                            if (n <= 0) break
                            fout.write(buf, 0, n)
                        }
                        fout.flush()
                    }
                }
                runCatching { session.tempFile.delete() }
                runCatching { File(session.tempFile.parentFile, "${session.transferId}.meta.json").delete() }
                session.status = "completed"
                uploadSessions.remove(transferId)
                val relPath = if (session.parentRelPath.isBlank()) session.fileName else "${session.parentRelPath}/${session.fileName}"
                sendJson(out, 200, JSONObject().apply {
                    put("ok", true)
                    put("transferId", transferId)
                    put("sha256", actualSha)
                    put("relativePath", relPath)
                    put("bytesReceived", session.bytesReceived)
                })
            }

            method == "DELETE" && pathOnly.startsWith("/v1/transfers/") -> {
                val transferId = pathOnly.removePrefix("/v1/transfers/").trim('/')
                val session = uploadSessions.remove(transferId)
                if (session != null) {
                    runCatching { session.tempFile.delete() }
                    runCatching { File(session.tempFile.parentFile, "${session.transferId}.meta.json").delete() }
                    sendJson(out, 200, JSONObject().apply { put("ok", true) })
                } else {
                    sendSimpleError(out, 404, "Transfer not found")
                }
            }

            else -> sendSimpleError(out, 404, "Not Found")
        }
    }

    private fun serveCipherSource(
        out: BufferedOutputStream,
        volumeKey: String,
        fileId: String,
        relPath: String,
        rangeHeader: String?,
        keepAlive: Boolean = false,
    ) {
        val openStartNs = System.nanoTime()
        val source = runCatching {
            transferEngine.openDirectCipherSource(volumeKey, fileId, relPath)
        }.getOrNull() ?: run {
            sendSimpleError(out, 404, "File Not Found")
            return
        }
        val openMs = (System.nanoTime() - openStartNs) / 1_000_000L
        try {
            serveStreamWithRange(out, source.inputStream, source.totalSize, rangeHeader, keepAlive = keepAlive, openMs = openMs)
        } finally {
            runCatching { source.inputStream.close() }
            runCatching { source.cleanupTempFile?.delete() }
        }
    }

    private fun serveStreamWithRange(
        out: BufferedOutputStream,
        inputStream: InputStream,
        totalSize: Long,
        rangeHeader: String?,
        keepAlive: Boolean = false,
        openMs: Long = 0L,
    ) {
        val parsedRange = parseRange(rangeHeader, totalSize)
        if (parsedRange != null && totalSize > 0L) {
            val (start, end) = parsedRange
            val contentLen = (end - start) + 1L
            val seekStartNs = System.nanoTime()
            skipFully(inputStream, start)
            val seekMs = (System.nanoTime() - seekStartNs) / 1_000_000L
            sendHeaders(
                out,
                206,
                "Partial Content",
                contentLen,
                "bytes $start-$end/$totalSize",
                keepAlive = keepAlive,
                extraTiming = "open=${openMs}ms;seek=${seekMs}ms",
            )
            copyBounded(inputStream, out, contentLen)
        } else {
            val canKeepAlive = keepAlive && totalSize > 0L
            sendHeaders(out, 200, "OK", if (totalSize > 0L) totalSize else -1L, null, keepAlive = canKeepAlive, extraTiming = "open=${openMs}ms")
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = inputStream.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
        }
        out.flush()
    }

    private fun readBoundedJsonBody(input: InputStream, contentLength: Long): ByteArray {
        val len = contentLength.coerceIn(0L, 1024L * 1024L).toInt()
        if (len == 0) return ByteArray(0)
        val buf = ByteArray(len)
        var offset = 0
        while (offset < len) {
            val n = input.read(buf, offset, len - offset)
            if (n <= 0) break
            offset += n
        }
        return if (offset == len) buf else buf.copyOf(offset)
    }

    private fun computeFileSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sendJson(out: BufferedOutputStream, code: Int, json: JSONObject, keepAlive: Boolean = false) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        val reason = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "OK"
        }
        sendHeaders(out, code, reason, bytes.size.toLong(), null, "application/json", keepAlive = keepAlive)
        out.write(bytes)
        out.flush()
    }

    private fun parseRange(header: String?, totalSize: Long): Pair<Long, Long>? {
        if (header.isNullOrBlank() || !header.startsWith("bytes=") || totalSize <= 0L) return null
        val spec = header.removePrefix("bytes=").substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val left = spec.substring(0, dash).trim()
        val right = spec.substring(dash + 1).trim()
        val start: Long
        val end: Long
        if (left.isEmpty()) {
            val suffix = right.toLongOrNull() ?: return null
            if (suffix <= 0L) return null
            start = maxOf(0L, totalSize - suffix)
            end = totalSize - 1L
        } else {
            start = left.toLongOrNull() ?: return null
            end = if (right.isEmpty()) totalSize - 1L else minOf(totalSize - 1L, right.toLongOrNull() ?: return null)
        }
        if (start < 0L || start > end || start >= totalSize) return null
        return start to end
    }

    private fun skipFully(input: InputStream, bytes: Long) {
        if (bytes <= 0L) return
        if (input is FileInputStream) {
            input.channel.position(bytes)
            return
        }
        var remaining = bytes
        val buf = ByteArray(64 * 1024)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
                continue
            }
            val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n <= 0) break
            remaining -= n
        }
    }

    private fun copyBounded(input: InputStream, out: BufferedOutputStream, count: Long) {
        var remaining = count
        val buf = ByteArray(512 * 1024)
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
        keepAlive: Boolean = false,
        extraTiming: String? = null,
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        if (contentLength >= 0L) sb.append("Content-Length: ").append(contentLength).append("\r\n")
        if (!contentRange.isNullOrBlank()) sb.append("Content-Range: ").append(contentRange).append("\r\n")
        if (!extraTiming.isNullOrBlank()) sb.append("X-Agent-Timing: ").append(extraTiming).append("\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Access-Control-Allow-Headers: Range, Content-Type, Authorization, X-Lan-Session, X-Offset\r\n")
        sb.append("Connection: ").append(if (keepAlive && contentLength >= 0L) "keep-alive" else "close").append("\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
    }

    private fun sendSimpleError(out: BufferedOutputStream, code: Int, message: String) {
        val body = message.toByteArray(Charsets.UTF_8)
        sendHeaders(out, code, message, body.size.toLong(), null, "text/plain")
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
