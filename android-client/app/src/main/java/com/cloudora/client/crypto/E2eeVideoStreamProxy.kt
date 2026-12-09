package com.cloudora.client.crypto

import com.cloudora.client.CloudApiClient
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Localhost loopback HTTP proxy supporting:
 * 1) Range-based Transit E2EE (Agent decrypts .clde locally -> ECDH X25519 + XChaCha20-Poly1305
 *    per 512 KiB chunk over /api/transfers/range), enabling instant MP4 moov probes and seeking.
 * 2) Automatic fallback to sequential /api/transfers/download when talking to an older Agent.
 * Calling stop() immediately cancels active OkHttp calls, closes the local socket, and deletes temp files.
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
    private val quality: String = "standard",
) {
    private var serverSocket: ServerSocket? = null
    private val stopped = AtomicBoolean(false)
    private val upstreamDone = AtomicBoolean(false)
    private val writtenBytes = AtomicLong(0L)
    private val totalPlainSize = AtomicLong(if (plainSize > 0L) plainSize else -1L)
    private val upstreamError = AtomicReference<String?>(null)
    private val dataLock = Object()
    private val fileWriteLock = Any()

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var streamFile: File? = null

    @Volatile
    private var onCompletedCallback: ((File) -> Unit)? = null

    // Range-mode state
    private val rangeMode = AtomicBoolean(false)
    private val b2Mode = AtomicBoolean(false)
    private var blockSize = 512 * 1024
    private val blocksPresent = ConcurrentHashMap<Int, Boolean>()
    private val rangeFetchLock = Any()
    private var b2DownloadUrl: String = ""
    private var b2StageAccessToken: String = ""
    private var b2StageStartChunk: Int = 0
    private var b2Fek: ByteArray? = null
    private var b2KeyVersion: Int = 1
    private var b2CipherSize: Long = 0L
    private var b2UsedStaging: Boolean = false
    private var transitKey: ByteArray? = null
    private var clientEphPubB64: String = ""
    private var sealedKeyB64: String = ""
    private var resolvedStoragePath: String = path
    private var resolvedFileId: String = entryId
    private val promoted = AtomicBoolean(false)
    private val partialPreview = AtomicBoolean(false)

    fun getWrittenBytes(): Long = writtenBytes.get()
    fun getTotalBytes(): Long = totalPlainSize.get()
    fun isUpstreamDone(): Boolean = upstreamDone.get()
    fun isPartialPreview(): Boolean = partialPreview.get()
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

    private fun parseServerError(code: Int, errBody: String): String {
        val errJson = runCatching { JSONObject(errBody) }.getOrNull()
        val serverCode = errJson?.optString("code")?.takeIf { it.isNotBlank() }
        val serverMsg = errJson?.optString("error")?.takeIf { it.isNotBlank() }
        return when (serverCode) {
            "DEVICE_HEARTBEAT_TIMEOUT" -> "Agent heartbeat timed out (503)"
            "DEVICE_NOT_CONNECTED" -> "Agent device is offline (503)"
            "RATE_LIMIT_EXCEEDED" -> "Relay busy; too many concurrent transfers (429)"
            "SOURCE_FILE_NOT_FOUND" -> "Encrypted file not found on agent (404)"
            "TRANSFER_TIMEOUT" -> "Transfer timed out waiting for agent (504)"
            else -> when (code) {
                401, 403 -> "Permission denied or session expired ($code)"
                404 -> "File not found ($code)"
                in 500..599 -> serverMsg?.let { "$it ($code)" } ?: "Backend unavailable ($code)"
                else -> serverMsg?.let { "$it ($code)" } ?: "HTTP $code"
            }
        }
    }

    private fun startUpstreamProducer(file: File, port: Int) {
        thread(isDaemon = true, name = "cloudora-video-upstream-$port") {
            try {
                val base = serverUrl.trimEnd('/')
                val encDevice = URLEncoder.encode(deviceId, "UTF-8")
                val encVol = URLEncoder.encode(volumeKey.ifBlank { "internal" }, "UTF-8")
                val encPath = URLEncoder.encode(path, "UTF-8")
                val encEntryId = URLEncoder.encode(entryId, "UTF-8")

                // Tier 1: Play directly from Cloud (or stage Agent -> agent_retrieve Cloud -> Client)
                val isE2eeEntry = encryptionVersion in setOf("e2ee-v1", E2eeCrypto.E2EE_VERSION_V2, E2eeCrypto.E2EE_VERSION_V3) && entryId.isNotBlank()
                if (isE2eeEntry) {
                    val streamFromCloudTicket = { t: CloudApiClient.DirectCloudTicket ->
                        val cloudPlan = t.plan
                        val cUrl = t.downloadUrl
                        val cToken = t.accessToken
                        val cEncVer = cloudPlan.optString("encryptionVersion", encryptionVersion)
                        val cWrappedFek = cloudPlan.optString("wrappedFek", "")
                        val cKeyVer = cloudPlan.optInt("keyVersion", 1)
                        val cVkVer = cloudPlan.optInt("vaultKeyVersion", cKeyVer)
                        val cVaultId = cloudPlan.optString("vaultId", "")
                        val cWrapNonce = cloudPlan.optString("keyWrapNonce", "")
                        val cStreamHdr = cloudPlan.optString("streamHeader", "")
                        val rawFrame = cloudPlan.optInt("frameSize", 0)
                        val useV2 = cEncVer == E2eeCrypto.E2EE_VERSION_V2 || cStreamHdr.isBlank()
                        val cFrameSize = rawFrame.takeIf { it > 0 } ?: if (useV2) E2eeCrypto.V2_PLAIN_CHUNK_SIZE else E2eeCrypto.PLAIN_CHUNK_SIZE
                        val fek = E2eeCrypto.resolveEntryFek(cWrappedFek, entryId, cKeyVer, cEncVer, cVaultId, cWrapNonce, cVkVer)
                        try {
                            val dReq = Request.Builder()
                                .url(cUrl)
                                .apply { if (cToken.isNotBlank()) header("Authorization", "Bearer $cToken") }
                                .build()
                            val dCall = CloudApiClient.streamHttp.newCall(dReq)
                            activeCall = dCall
                            dCall.execute().use { resp ->
                                if (!resp.isSuccessful) throw IllegalStateException("Cloud video download failed (${resp.code})")
                                val body = resp.body ?: throw IllegalStateException("Empty cloud video response")
                                FileOutputStream(file).use { fos ->
                                    if (useV2) {
                                        val buf = ByteArray(cFrameSize + E2eeCrypto.V2_OVERHEAD_BYTES)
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
                                                val plain = E2eeCrypto.decryptV2Chunk(fek, entryId, cKeyVer, chunkIdx, buf.copyOf(readTotal))
                                                fos.write(plain)
                                                fos.flush()
                                                writtenBytes.addAndGet(plain.size.toLong())
                                                synchronized(dataLock) { dataLock.notifyAll() }
                                                chunkIdx++
                                            }
                                        }
                                    } else {
                                        val decStream = E2eeCrypto.DecryptStream.fromFek(fek, cStreamHdr, entryId, cKeyVer)
                                        val buf = ByteArray(cFrameSize + com.goterl.lazysodium.interfaces.SecretStream.ABYTES)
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
                                                fos.write(plain)
                                                fos.flush()
                                                writtenBytes.addAndGet(plain.size.toLong())
                                                synchronized(dataLock) { dataLock.notifyAll() }
                                                chunkIdx++
                                            }
                                        }
                                    }
                                }
                            }
                        } finally {
                            fek.fill(0)
                        }
                    }

                    val initialTicket = runCatching {
                        CloudApiClient.resolveOrStageDirectDownload(
                            base = base,
                            cookie = cookie,
                            deviceId = deviceId,
                            volumeKey = volumeKey.ifBlank { "internal" },
                            entryId = entryId,
                            shouldCancel = { stopped.get() },
                            maxWaitAttempts = 60,
                        )
                    }.getOrNull()

                    val cloudOk = if (initialTicket != null) {
                        val firstAttempt = runCatching { streamFromCloudTicket(initialTicket) }
                        if (firstAttempt.isSuccess) {
                            true
                        } else if (!stopped.get() && writtenBytes.get() == 0L) {
                            runCatching { file.delete() }
                            val firstMsg = firstAttempt.exceptionOrNull()?.message ?: ""
                            val missingOnCloud = firstMsg.contains("(404)") || firstMsg.contains("(410)") || firstMsg.contains("Truncated")
                            val retryTicket = runCatching {
                                CloudApiClient.resolveOrStageDirectDownload(
                                    base = base,
                                    cookie = cookie,
                                    deviceId = deviceId,
                                    volumeKey = volumeKey.ifBlank { "internal" },
                                    entryId = entryId,
                                    shouldCancel = { stopped.get() },
                                    maxWaitAttempts = 60,
                                    skipCloudCache = missingOnCloud,
                                    forceRestage = missingOnCloud,
                                )
                            }.getOrNull()
                            retryTicket != null && runCatching { streamFromCloudTicket(retryTicket) }.isSuccess
                        } else {
                            false
                        }
                    } else false

                    if (cloudOk) {
                        if (!stopped.get() && upstreamError.get() == null && writtenBytes.get() > 0L) {
                            totalPlainSize.set(writtenBytes.get())
                            onCompletedCallback?.invoke(file)
                        }
                        return@thread
                    } else if (writtenBytes.get() == 0L) {
                        runCatching { file.delete() }
                    }
                }

                // Hybrid e2ee-v2 mode (videos only): Head+Tail from Video Cache + middle chunks staged dynamically
                val extLower = path.substringAfterLast('.', "").lowercase()
                val isVideoEntry = extLower in setOf("mp4", "mkv", "mov", "avi", "webm", "3gp", "m4v")
                val planOrNull = if (isVideoEntry && (encryptionVersion == E2eeCrypto.E2EE_VERSION_V2 || encryptionVersion == E2eeCrypto.E2EE_VERSION_V3) && entryId.isNotBlank()) {
                    runCatching {
                        CloudApiClient.fetchB2StreamPlan(serverUrl, cookie, deviceId, volumeKey.ifBlank { "internal" }, entryId, quality = quality)
                    }.getOrNull()
                } else null
                if (planOrNull != null && planOrNull.optString("stageStatus") != "direct_agent_fallback") {
                    val plan = planOrNull
                    b2KeyVersion = plan.optInt("keyVersion", 1)
                    val b2VaultId = plan.optString("vaultId", "")
                    val b2VaultKeyVer = plan.optInt("vaultKeyVersion", b2KeyVersion)
                    val b2WrapNonce = plan.optString("keyWrapNonce", "")
                    val b2EncVer = plan.optString("encryptionVersion", E2eeCrypto.E2EE_VERSION_V2)
                    val isPreview = plan.optBoolean("isPreview", false)
                    val cacheOnly = plan.optString("mode", "") == "preview_only" || plan.optBoolean("cacheOnly", false)
                    partialPreview.set(plan.optBoolean("isPartialPreview", false))
                    val htFileId = if (isPreview) "prev_$entryId" else entryId
                    b2Fek = E2eeCrypto.resolveEntryFek(
                        wrappedFekB64 = plan.getString("wrappedFek"),
                        fileId = entryId,
                        keyVersion = b2KeyVersion,
                        encryptionVersion = b2EncVer,
                        vaultId = b2VaultId,
                        keyWrapNonce = b2WrapNonce,
                        vaultKeyVersion = b2VaultKeyVer,
                    )
                    b2CipherSize = plan.optLong("cipherSize", 0L)
                    val pSize = if (isPreview || cacheOnly) -1L else plan.optLong("plainSize", plainSize)
                    if (pSize > 0L) {
                        totalPlainSize.set(pSize)
                        synchronized(fileWriteLock) {
                            RandomAccessFile(file, "rw").use { raf ->
                                if (raf.length() < pSize) raf.setLength(pSize)
                            }
                        }
                    } else if (isPreview || cacheOnly) {
                        totalPlainSize.set(-1L)
                    }
                    blockSize = plan.optInt("chunkPlainSize", E2eeCrypto.V2_PLAIN_CHUNK_SIZE)
                    val headTailUrl = plan.optString("headTailUrl", "")
                    val headAccessToken = plan.optString("headAccessToken", "")
                    b2DownloadUrl = plan.optString("stageUrl", "")
                    b2StageAccessToken = plan.optString("stageAccessToken", "")
                    val stageStatus = plan.optString("stageStatus", "not_needed")
                    b2StageStartChunk = plan.optInt("stageStartChunk", 0).coerceAtLeast(0)
                    b2UsedStaging = stageStatus == "staging" && b2DownloadUrl.isNotBlank()

                    if (headTailUrl.isBlank() && stageStatus == "agent_offline") {
                        throw IllegalStateException("Archived on your Redmi Agent, which is offline (503)")
                    }

                    b2Mode.set(true)
                    rangeMode.set(true)

                    // 1. Fetch 360p preview or Head+Tail directly from Video Cache (Drive or S3/B2) -> instant <1s startup
                    var headTailFailed = false
                    if (headTailUrl.isNotBlank()) {
                        val htReq = Request.Builder()
                            .url(headTailUrl)
                            .apply { if (headAccessToken.isNotBlank()) header("Authorization", "Bearer $headAccessToken") }
                            .build()
                        val htCall = CloudApiClient.streamHttp.newCall(htReq)
                        activeCall = htCall
                        val htRes = runCatching {
                            htCall.execute().use { resp ->
                                if (!resp.isSuccessful) throw IllegalStateException("B2 Head+Tail fetch failed (${resp.code})")
                                val htBody = resp.body ?: throw IllegalStateException("Empty Head+Tail response")
                                val dis = DataInputStream(htBody.byteStream())
                                val count = dis.readInt()
                                for (i in 0 until count) {
                                    if (stopped.get()) break
                                    val cIdx = dis.readInt()
                                    val cLen = dis.readInt()
                                    val cBytes = ByteArray(cLen)
                                    dis.readFully(cBytes)
                                    val plain = E2eeCrypto.decryptV2Chunk(b2Fek!!, htFileId, b2KeyVersion, cIdx, cBytes)
                                    val writePos = cIdx.toLong() * blockSize
                                    synchronized(fileWriteLock) {
                                        RandomAccessFile(file, "rw").use { raf ->
                                            raf.seek(writePos)
                                            raf.write(plain)
                                        }
                                    }
                                    blocksPresent[cIdx] = true
                                    writtenBytes.addAndGet(plain.size.toLong())
                                    synchronized(dataLock) { dataLock.notifyAll() }
                                }
                            }
                            if ((isPreview || cacheOnly) && !stopped.get()) {
                                totalPlainSize.set(writtenBytes.get())
                            }
                        }
                        if (htRes.isFailure) {
                            headTailFailed = true
                        }
                    } else if (stageStatus == "agent_offline") {
                        throw IllegalStateException("Redmi Agent is offline (503)")
                    }
                    if (headTailFailed) {
                        b2Mode.set(false)
                        rangeMode.set(false)
                        runSequentialDownload(file, base, encDevice, encVol, encPath, encEntryId)
                        return@thread
                    }

                    // If backend returned cacheOnly (mode=preview_only), stop here and show ONLY the video_cache file
                    if (cacheOnly && writtenBytes.get() > 0L) {
                        totalPlainSize.set(writtenBytes.get())
                        upstreamDone.set(true)
                        synchronized(dataLock) { dataLock.notifyAll() }
                        if (!isPreview && !partialPreview.get()) {
                            checkAndPromoteFullFile(file)
                        }
                        return@thread
                    }

                    // 2. Prefetch middle chunks from B2 stageUrl (or full file if headTail was evicted)
                    // If Agent is offline after B2 Head+Tail/preview chunks loaded, play the B2 chunks we have!
                    if (stageStatus == "agent_offline" && writtenBytes.get() > 0L) {
                        totalPlainSize.set(writtenBytes.get())
                        partialPreview.set(true)
                        upstreamDone.set(true)
                        synchronized(dataLock) { dataLock.notifyAll() }
                        return@thread
                    }
                    val total = totalPlainSize.get()
                    val numChunks = if (total <= 0L) 1 else ((total + blockSize - 1) / blockSize).toInt()
                    for (idx in 0 until numChunks) {
                        if (stopped.get() || upstreamError.get() != null) break
                        if (!blocksPresent.containsKey(idx)) {
                            if (b2DownloadUrl.isBlank()) {
                                if (writtenBytes.get() > 0L) {
                                    totalPlainSize.set(writtenBytes.get())
                                    partialPreview.set(true)
                                    break
                                }
                                if (stageStatus == "agent_offline") {
                                    throw IllegalStateException("Redmi Agent is offline for remaining chunks (503)")
                                }
                                break
                            }
                            fetchB2Chunk(file, idx)
                        }
                    }
                    checkAndPromoteFullFile(file)
                    if (b2UsedStaging) {
                        CloudApiClient.notifyB2StageDone(serverUrl, cookie, deviceId, volumeKey.ifBlank { "internal" }, entryId)
                    }
                    return@thread
                }

                // Ensure full original video is also persisted in background into 'agent_retrieve' cloud while Agent streams via Range
                if (isE2eeEntry && (quality == "original" || encryptionVersion == E2eeCrypto.E2EE_VERSION_V2 || encryptionVersion == E2eeCrypto.E2EE_VERSION_V3)) {
                    thread(isDaemon = true, name = "cloudora-agent-retrieve-bg-$port") {
                        CloudApiClient.triggerBackgroundAgentRetrieveStage(base, cookie, deviceId, volumeKey.ifBlank { "internal" }, entryId)
                    }
                }

                // Probe /api/transfers/e2ee-meta to see if Agent supports Range + Transit ECDH
                val metaUrl = "$base/api/transfers/e2ee-meta?deviceId=$encDevice&volumeKey=$encVol&fileId=$encEntryId&path=$encPath"
                val metaReq = Request.Builder().url(metaUrl).header("Cookie", cookie).build()
                val metaCall = CloudApiClient.http.newCall(metaReq)
                activeCall = metaCall
                var agentBoxPub = ""
                var metaEncVer = encryptionVersion
                var metaWrappedFek = ""
                var metaStreamHeader = ""
                var metaKeyVer = 1
                var metaVaultKeyVer = 1
                var metaVaultId = ""
                var metaKeyWrapNonce = ""

                metaCall.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val errBody = runCatching { resp.body?.string() }.getOrNull().orEmpty()
                        upstreamError.set(parseServerError(resp.code, errBody))
                        return@thread
                    }
                    val j = JSONObject(resp.body?.string() ?: "{}")
                    agentBoxPub = j.optString("agentBoxPub", "")
                    resolvedStoragePath = j.optString("storagePath", path).ifBlank { path }
                    resolvedFileId = j.optString("fileId", entryId).ifBlank { entryId }
                    metaEncVer = j.optString("encryptionVersion", encryptionVersion)
                    metaWrappedFek = j.optString("wrappedFek", "")
                    metaStreamHeader = j.optString("streamHeader", "")
                    metaKeyVer = j.optInt("keyVersion", 1)
                    metaVaultKeyVer = j.optInt("vaultKeyVersion", metaKeyVer)
                    metaVaultId = j.optString("vaultId", "")
                    metaKeyWrapNonce = j.optString("keyWrapNonce", "")
                }

                if (agentBoxPub.isNotBlank() && !stopped.get()) {
                    val clientEph = E2eeCrypto.generateBoxKeyPair()
                    val tk = E2eeCrypto.deriveTransitKey(clientEph.secretKey, clientEph.publicKey, agentBoxPub)
                    transitKey = tk
                    clientEphPubB64 = clientEph.publicKeyB64
                    if (metaEncVer == "e2ee-v1" && metaWrappedFek.isNotBlank()) {
                        val fek = E2eeCrypto.resolveEntryFek(
                            wrappedFekB64 = metaWrappedFek,
                            fileId = resolvedFileId,
                            keyVersion = metaKeyVer,
                            encryptionVersion = metaEncVer,
                            vaultId = metaVaultId,
                            keyWrapNonce = metaKeyWrapNonce,
                            vaultKeyVersion = metaVaultKeyVer,
                        )
                        try {
                            sealedKeyB64 = E2eeCrypto.sealKeyPayloadForAgent(
                                transitKey = tk,
                                fek = fek,
                                streamHeaderB64 = metaStreamHeader,
                                fileId = resolvedFileId,
                                keyVersion = metaKeyVer,
                            )
                        } finally {
                            fek.fill(0)
                        }
                    }
                    rangeMode.set(true)
                    // Fetch initial 1 MiB window so VideoView starts immediately
                    fetchRangeWindow(file, 0L, 1024L * 1024L)
                    // Continue sequential background prefetch so full-view 7-day cache populates smoothly
                    val total = totalPlainSize.get()
                    var nextPos = 1024L * 1024L
                    while (!stopped.get() && upstreamError.get() == null && (total <= 0L || nextPos < total)) {
                        val blk = (nextPos / blockSize).toInt()
                        if (!blocksPresent.containsKey(blk)) {
                            fetchRangeWindow(file, nextPos, 1024L * 1024L)
                        }
                        nextPos += 1024L * 1024L
                        if (totalPlainSize.get() > 0L && nextPos >= totalPlainSize.get()) break
                    }
                    checkAndPromoteFullFile(file)
                    return@thread
                }

                // Fallback: sequential /api/transfers/download for older Agents
                runSequentialDownload(file, base, encDevice, encVol, encPath, encEntryId)
            } catch (e: Throwable) {
                if (!stopped.get()) {
                    val msg = e.message ?: "Stream error"
                    val formatted = when {
                        msg.contains("ENCRYPTED_STREAM_TRUNCATED") -> "Encrypted stream was truncated"
                        msg.contains("INVALID_FRAME_LENGTH") -> "Invalid encrypted frame length"
                        msg.contains("authentication failed", ignoreCase = true) -> "Decryption failed ($msg)"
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

    private fun fetchB2Chunk(file: File, chunkIndex: Int) {
        if (stopped.get()) return
        synchronized(rangeFetchLock) {
            if (stopped.get() || blocksPresent.containsKey(chunkIndex)) return
            val fek = b2Fek ?: throw IllegalStateException("Missing B2 FEK")
            if (b2DownloadUrl.isBlank()) throw IllegalStateException("Agent device is offline for middle chunks (503)")

            val relIndex = (chunkIndex - b2StageStartChunk).coerceAtLeast(0)
            val cStart = relIndex.toLong() * E2eeCrypto.V2_CIPHER_CHUNK_SIZE
            val cEnd = cStart + E2eeCrypto.V2_CIPHER_CHUNK_SIZE - 1L

            // Poll briefly on 404 while Redmi Agent finishes uploading the staged middle chunks to B2
            var attempts = 0
            while (!stopped.get() && attempts < 45) {
                attempts++
                val req = Request.Builder()
                    .url(b2DownloadUrl)
                    .apply { if (b2StageAccessToken.isNotBlank()) header("Authorization", "Bearer $b2StageAccessToken") }
                    .header("Range", "bytes=$cStart-$cEnd")
                    .build()
                val call = CloudApiClient.streamHttp.newCall(req)
                activeCall = call
                var shouldWait = false
                call.execute().use { resp ->
                    if (resp.code == 404 && b2UsedStaging && attempts < 45) {
                        shouldWait = true
                        return@use
                    }
                    if (!resp.isSuccessful && resp.code != 206) {
                        throw IllegalStateException("B2 range fetch failed (${resp.code})")
                    }
                    val cipherBytes = resp.body?.bytes() ?: throw IllegalStateException("Empty B2 chunk")
                    val plain = E2eeCrypto.decryptV2Chunk(fek, entryId, b2KeyVersion, chunkIndex, cipherBytes)
                    val writePos = chunkIndex.toLong() * blockSize
                    synchronized(fileWriteLock) {
                        RandomAccessFile(file, "rw").use { raf ->
                            raf.seek(writePos)
                            raf.write(plain)
                        }
                    }
                    blocksPresent[chunkIndex] = true
                    writtenBytes.addAndGet(plain.size.toLong())
                    synchronized(dataLock) { dataLock.notifyAll() }
                }
                if (shouldWait) {
                    Thread.sleep(1000)
                    continue
                }
                break
            }
            checkAndPromoteFullFile(file)
        }
    }

    private fun fetchRangeWindow(file: File, offset: Long, length: Long) {
        if (b2Mode.get()) {
            fetchB2Chunk(file, (offset / blockSize).toInt())
            return
        }
        if (stopped.get()) return
        synchronized(rangeFetchLock) {
            if (stopped.get()) return
            val base = serverUrl.trimEnd('/')
            val encDevice = URLEncoder.encode(deviceId, "UTF-8")
            val encVol = URLEncoder.encode(volumeKey.ifBlank { "internal" }, "UTF-8")
            val encPath = URLEncoder.encode(resolvedStoragePath, "UTF-8")
            val encFileId = URLEncoder.encode(resolvedFileId, "UTF-8")
            val encEph = URLEncoder.encode(clientEphPubB64, "UTF-8")
            val encSeal = URLEncoder.encode(sealedKeyB64, "UTF-8")

            val url = "$base/api/transfers/range?deviceId=$encDevice&volumeKey=$encVol" +
                "&fileId=$encFileId&path=$encPath&offset=$offset&length=$length" +
                "&clientEphPub=$encEph&sealedKey=$encSeal"

            val req = Request.Builder().url(url).header("Cookie", cookie).build()
            val call = CloudApiClient.streamHttp.newCall(req)
            activeCall = call

            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errBody = runCatching { resp.body?.string() }.getOrNull().orEmpty()
                    throw IllegalStateException(parseServerError(resp.code, errBody))
                }
                val body = resp.body ?: throw IllegalStateException("Empty range response")
                val transferId = resp.header("X-Cloudora-Transfer-Id").orEmpty()
                val plainTotalHdr = resp.header("X-Cloudora-Plain-Total")?.toLongOrNull()
                if (plainTotalHdr != null && plainTotalHdr > 0L) {
                    totalPlainSize.set(plainTotalHdr)
                    synchronized(fileWriteLock) {
                        RandomAccessFile(file, "rw").use { raf ->
                            if (raf.length() < plainTotalHdr) raf.setLength(plainTotalHdr)
                        }
                    }
                }

                val tk = transitKey
                val isTransitE2ee = resp.header("X-Cloudora-Transit-E2EE") == "transit-e2ee-v1" && tk != null
                var writePos = offset

                if (isTransitE2ee) {
                    val dis = DataInputStream(body.byteStream())
                    val hdrBuf = ByteArray(8)
                    while (!stopped.get()) {
                        val readHdr = runCatching {
                            dis.readFully(hdrBuf)
                            true
                        }.getOrElse { false }
                        if (!readHdr) break
                        val bb = ByteBuffer.wrap(hdrBuf).order(ByteOrder.BIG_ENDIAN)
                        val chunkIndex = bb.int
                        val cipherLen = bb.int
                        if (cipherLen <= 0 || cipherLen > 4 * 1024 * 1024) {
                            throw IllegalStateException("INVALID_FRAME_LENGTH: $cipherLen")
                        }
                        val cipherBytes = ByteArray(cipherLen)
                        dis.readFully(cipherBytes)
                        val aad = "$transferId|$offset|$chunkIndex"
                        val plain = E2eeCrypto.decryptTransitChunk(tk!!, cipherBytes, aad)
                        synchronized(fileWriteLock) {
                            RandomAccessFile(file, "rw").use { raf ->
                                raf.seek(writePos)
                                raf.write(plain)
                            }
                        }
                        val startBlk = (writePos / blockSize).toInt()
                        val endBlk = ((writePos + plain.size - 1).coerceAtLeast(writePos) / blockSize).toInt()
                        for (b in startBlk..endBlk) blocksPresent[b] = true
                        writePos += plain.size
                        writtenBytes.addAndGet(plain.size.toLong())
                        synchronized(dataLock) { dataLock.notifyAll() }
                    }
                } else {
                    val buf = ByteArray(64 * 1024)
                    body.byteStream().use { input ->
                        while (!stopped.get()) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            synchronized(fileWriteLock) {
                                RandomAccessFile(file, "rw").use { raf ->
                                    raf.seek(writePos)
                                    raf.write(buf, 0, n)
                                }
                            }
                            val startBlk = (writePos / blockSize).toInt()
                            val endBlk = ((writePos + n - 1).coerceAtLeast(writePos) / blockSize).toInt()
                            for (b in startBlk..endBlk) blocksPresent[b] = true
                            writePos += n
                            writtenBytes.addAndGet(n.toLong())
                            synchronized(dataLock) { dataLock.notifyAll() }
                        }
                    }
                }
            }
            checkAndPromoteFullFile(file)
        }
    }

    private fun checkAndPromoteFullFile(file: File) {
        if (stopped.get() || upstreamError.get() != null || promoted.get() || partialPreview.get()) return
        val total = totalPlainSize.get()
        if (total <= 0L) return
        val totalBlocks = ((total + blockSize - 1) / blockSize).toInt()
        if (blocksPresent.size >= totalBlocks && (0 until totalBlocks).all { blocksPresent.containsKey(it) }) {
            if (promoted.compareAndSet(false, true)) {
                onCompletedCallback?.invoke(file)
            }
        }
    }

    private fun runSequentialDownload(
        file: File,
        base: String,
        encDevice: String,
        encVol: String,
        encPath: String,
        encEntryId: String,
    ) {
        val remoteUrl = if (encryptionVersion in setOf("e2ee-v1", E2eeCrypto.E2EE_VERSION_V2, E2eeCrypto.E2EE_VERSION_V3) && entryId.isNotBlank()) {
            "$base/api/transfers/download?deviceId=$encDevice&volumeKey=$encVol&fileId=$encEntryId"
        } else {
            "$base/api/transfers/download?deviceId=$encDevice&volumeKey=$encVol&path=$encPath"
        }
        var attempt = 0
        val maxAttempts = 3
        while (!stopped.get() && attempt < maxAttempts) {
            attempt++
            try {
                val req = Request.Builder().url(remoteUrl).header("Cookie", cookie).build()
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
                        upstreamError.set(parseServerError(resp.code, errBody))
                        return@use
                    }
                    val body = resp.body ?: run {
                        upstreamError.set("Empty response body")
                        return@use
                    }
                    val e2eeHeader = resp.header("X-Cloudora-E2EE").orEmpty().ifBlank { encryptionVersion }
                    val isV2 = e2eeHeader == E2eeCrypto.E2EE_VERSION_V2
                    val isE2ee = e2eeHeader == "e2ee-v1" || e2eeHeader == E2eeCrypto.E2EE_VERSION_V3 || isV2
                    val fId = resp.header("X-Cloudora-File-Id").orEmpty().ifBlank { entryId }
                    val wrappedFek = resp.header("X-Cloudora-Wrapped-Fek").orEmpty()
                    val streamHeaderB64 = resp.header("X-Cloudora-Stream-Header").orEmpty()
                    val keyVersion = resp.header("X-Cloudora-Key-Version")?.toIntOrNull() ?: 1
                    val vaultKeyVersion = resp.header("X-Cloudora-Vault-Key-Version")?.toIntOrNull() ?: keyVersion
                    val vaultId = resp.header("X-Cloudora-Vault-Id").orEmpty()
                    val keyWrapNonce = resp.header("X-Cloudora-Key-Wrap-Nonce").orEmpty()

                    FileOutputStream(file).use { fos ->
                        if (isV2 && wrappedFek.isNotBlank()) {
                            val fek = E2eeCrypto.resolveEntryFek(
                                wrappedFekB64 = wrappedFek,
                                fileId = fId,
                                keyVersion = keyVersion,
                                encryptionVersion = e2eeHeader,
                                vaultId = vaultId,
                                keyWrapNonce = keyWrapNonce,
                                vaultKeyVersion = vaultKeyVersion,
                            )
                            try {
                                val buf = ByteArray(E2eeCrypto.V2_PLAIN_CHUNK_SIZE + E2eeCrypto.V2_OVERHEAD_BYTES)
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
                                        val plain = E2eeCrypto.decryptV2Chunk(fek, fId, keyVersion, chunkIdx, buf.copyOf(readTotal))
                                        fos.write(plain)
                                        fos.flush()
                                        writtenBytes.addAndGet(plain.size.toLong())
                                        synchronized(dataLock) { dataLock.notifyAll() }
                                        chunkIdx++
                                    }
                                }
                            } finally {
                                fek.fill(0)
                            }
                        } else if (isE2ee && wrappedFek.isNotBlank() && streamHeaderB64.isNotBlank()) {
                            val fek = E2eeCrypto.resolveEntryFek(
                                wrappedFekB64 = wrappedFek,
                                fileId = fId,
                                keyVersion = keyVersion,
                                encryptionVersion = e2eeHeader,
                                vaultId = vaultId,
                                keyWrapNonce = keyWrapNonce,
                                vaultKeyVersion = vaultKeyVersion,
                            )
                            try {
                                val decStream = E2eeCrypto.DecryptStream.fromFek(fek, streamHeaderB64, fId, keyVersion)
                                val buf = ByteArray(E2eeCrypto.PLAIN_CHUNK_SIZE + 17)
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
                                        if (readTotal <= 17) throw IllegalStateException("INVALID_FRAME_LENGTH: $readTotal")
                                        val plain = decStream.decryptChunk(buf, readTotal, chunkIdx)
                                        fos.write(plain)
                                        fos.flush()
                                        writtenBytes.addAndGet(plain.size.toLong())
                                        synchronized(dataLock) { dataLock.notifyAll() }
                                        chunkIdx++
                                    }
                                }
                                if (!stopped.get() && !decStream.finalized) {
                                    throw IllegalStateException("ENCRYPTED_STREAM_TRUNCATED")
                                }
                            } finally {
                                fek.fill(0)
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
                if (stopped.get() || writtenBytes.get() > 0L || attempt >= maxAttempts) throw ioe
                Thread.sleep(1500)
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

                                    if (rangeMode.get()) {
                                        val blk = (pos / blockSize).toInt()
                                        if (!blocksPresent.containsKey(blk)) {
                                            val alignedOffset = blk.toLong() * blockSize
                                            fetchRangeWindow(file, alignedOffset, 1024L * 1024L)
                                        }
                                        val curTotal = totalPlainSize.get()
                                        if (curTotal > 0L && pos >= curTotal) break
                                        val blkEnd = ((blk.toLong() + 1L) * blockSize) - 1L
                                        val maxPos = listOfNotNull(
                                            if (rangeEnd >= 0L) rangeEnd else null,
                                            if (curTotal > 0L) curTotal - 1L else null,
                                            blkEnd,
                                        ).minOrNull() ?: pos
                                        val toRead = minOf(buf.size.toLong(), maxPos - pos + 1L).toInt()
                                        if (toRead <= 0) break
                                        val n = synchronized(fileWriteLock) {
                                            raf.seek(pos)
                                            raf.read(buf, 0, toRead)
                                        }
                                        if (n <= 0) break
                                        out.write(buf, 0, n)
                                        out.flush()
                                        pos += n
                                    } else {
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
    }

    fun stop() {
        if (stopped.compareAndSet(false, true)) {
            runCatching { activeCall?.cancel() }
            activeCall = null
            runCatching { serverSocket?.close() }
            serverSocket = null
            if (b2UsedStaging && entryId.isNotBlank()) {
                b2UsedStaging = false
                thread(isDaemon = true) {
                    CloudApiClient.notifyB2StageDone(serverUrl, cookie, deviceId, volumeKey.ifBlank { "internal" }, entryId)
                }
            }
            transitKey?.fill(0)
            transitKey = null
            b2Fek?.fill(0)
            b2Fek = null
            synchronized(dataLock) { dataLock.notifyAll() }
            runCatching { streamFile?.delete() }
            streamFile = null
        }
    }
}
