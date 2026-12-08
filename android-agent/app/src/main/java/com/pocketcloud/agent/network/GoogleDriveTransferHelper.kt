package com.pocketcloud.agent.network

import com.pocketcloud.agent.security.PairedCredentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Handles direct encrypted transfers between Agent Phone <-> Google Drive (0 file bytes on Render)
 * and Tailscale mesh IP advertisement for cross-network direct P2P access.
 */
object GoogleDriveTransferHelper {
    private const val DRIVE_CHUNK_SIZE = 4 * 1024 * 1024 // Exact multiple of 256 KiB required by Google Drive

    fun detectTailscaleIpv4(): String? {
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val b = addr.address
                        // Tailscale CGNAT carrier space: 100.64.0.0/10 (second octet 64..127)
                        if ((b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64) {
                            return@runCatching addr.hostAddress
                        }
                    }
                }
            }
            null
        }.getOrNull()
    }

    /**
     * Streams encrypted bytes (or an exact byte-range sliding window) directly to Google Drive's
     * resumable session URI using 256 KiB-aligned chunks. Returns the created Drive file ID.
     */
    fun uploadEncryptedStreamToDrive(
        httpClient: OkHttpClient,
        sessionUri: String,
        inputStream: InputStream,
        totalBytes: Long,
        offset: Long = 0L,
        windowLength: Long = 0L,
    ): String {
        if (offset > 0L) {
            var remainingSkip = offset
            val skipBuf = ByteArray(64 * 1024)
            while (remainingSkip > 0L) {
                val n = inputStream.read(skipBuf, 0, minOf(skipBuf.size.toLong(), remainingSkip).toInt())
                if (n < 0) break
                remainingSkip -= n
            }
        }

        var targetTotal = if (windowLength > 0L) {
            minOf(windowLength, (totalBytes - offset).coerceAtLeast(0L))
        } else {
            (totalBytes - offset).coerceAtLeast(0L)
        }

        if (targetTotal == 0L) {
            val req = Request.Builder()
                .url(sessionUri)
                .header("Content-Type", "application/octet-stream")
                .header("Content-Length", "0")
                .put(ByteArray(0).toRequestBody("application/octet-stream".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string() ?: "{}"
                if (!resp.isSuccessful) throw IllegalStateException("Drive empty upload failed (${resp.code})")
                return JSONObject(raw).optString("id", "")
            }
        }

        val buf = ByteArray(DRIVE_CHUNK_SIZE)
        var sent = 0L
        while (sent < targetTotal) {
            val maxRead = minOf(buf.size.toLong(), targetTotal - sent).toInt()
            var readTotal = 0
            while (readTotal < maxRead) {
                val n = inputStream.read(buf, readTotal, maxRead - readTotal)
                if (n < 0) break
                readTotal += n
            }
            if (readTotal <= 0) {
                if (sent == 0L) {
                    throw IllegalStateException("Source encrypted stream is empty at offset $offset (expected $targetTotal bytes)")
                }
                break
            }

            // If EOF arrived within the very first chunk (< maxRead), lock total to actual bytes read so Content-Range stays exact
            if (sent == 0L && readTotal < maxRead) {
                targetTotal = readTotal.toLong()
            }

            val chunkStart = sent
            val chunkEnd = chunkStart + readTotal - 1
            var uploadedFileId: String? = null
            var lastChunkErr: Throwable? = null
            var chunkCompleted = false
            for (attempt in 1..3) {
                if (attempt > 1) {
                    val status = queryCommittedRange(httpClient, sessionUri, targetTotal)
                    if (status?.second?.isNotBlank() == true) {
                        return status.second!!
                    }
                    val committed = status?.first
                    if (committed != null) {
                        if (committed >= chunkStart + readTotal) {
                            sent = committed
                            chunkCompleted = true
                            break
                        } else if (committed > sent) {
                            sent = committed
                        }
                    }
                }

                val sliceOffset = (sent - chunkStart).toInt().coerceIn(0, readTotal)
                val bodyBytes = if (sliceOffset == 0 && readTotal == buf.size) {
                    buf.copyOf(readTotal)
                } else {
                    buf.copyOfRange(sliceOffset, readTotal)
                }
                val rangeStr = "bytes $sent-$chunkEnd/$targetTotal"

                try {
                    val req = Request.Builder()
                        .url(sessionUri)
                        .header("Content-Type", "application/octet-stream")
                        .header("Content-Range", rangeStr)
                        .put(bodyBytes.toRequestBody("application/octet-stream".toMediaType()))
                        .build()

                    var retryableStatus = false
                    httpClient.newCall(req).execute().use { resp ->
                        val code = resp.code
                        val raw = resp.body?.string() ?: "{}"
                        when {
                            code == 308 -> {
                                val rangeHdr = resp.header("Range")
                                val committedEnd = rangeHdr?.substringAfter('-', "")?.toLongOrNull()
                                sent = if (committedEnd != null && committedEnd + 1L > sent) {
                                    committedEnd + 1L
                                } else {
                                    chunkEnd + 1L
                                }
                                lastChunkErr = null
                                chunkCompleted = sent >= chunkEnd + 1L
                            }
                            resp.isSuccessful -> {
                                uploadedFileId = JSONObject(raw).optString("id", "")
                            }
                            code == 429 || code in 500..599 -> {
                                retryableStatus = true
                                lastChunkErr = IllegalStateException("Google Drive chunk upload failed ($code) [$rangeStr]: ${raw.take(240)}")
                            }
                            else -> {
                                throw IllegalStateException("Google Drive chunk upload failed ($code) [$rangeStr]: ${raw.take(240)}")
                            }
                        }
                    }
                    if (uploadedFileId != null) return uploadedFileId!!
                    if (chunkCompleted || !retryableStatus) break
                } catch (e: java.io.IOException) {
                    lastChunkErr = e
                }
                if (attempt < 3) {
                    Thread.sleep(750L * attempt)
                }
            }
            if (lastChunkErr != null) throw lastChunkErr!!
        }
        throw IllegalStateException("Google Drive upload finished without file ID")
    }

    private fun queryCommittedRange(
        httpClient: OkHttpClient,
        sessionUri: String,
        targetTotal: Long,
    ): Pair<Long, String?>? {
        return runCatching {
            val req = Request.Builder()
                .url(sessionUri)
                .header("Content-Length", "0")
                .header("Content-Range", "bytes */$targetTotal")
                .put(ByteArray(0).toRequestBody("application/octet-stream".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string() ?: "{}"
                when {
                    resp.isSuccessful -> Pair(-1L, JSONObject(raw).optString("id", ""))
                    resp.code == 308 -> {
                        val endByte = resp.header("Range")?.substringAfter('-', "")?.toLongOrNull()
                        Pair(if (endByte != null) endByte + 1L else 0L, null)
                    }
                    else -> null
                }
            }
        }.getOrNull()
    }

    /**
     * Packs a batch of encrypted thumbnail strings into one `.cldt` blob, uploads directly to
     * Google Drive (if a Drive account is linked), and commits byte offsets to MongoDB.
     * Returns true if committed to Google Drive, false if caller should fall back to MongoDB.
     */
    fun uploadEncryptedThumbPackToDrive(
        httpClient: OkHttpClient,
        baseUrl: String,
        creds: PairedCredentials,
        volumeKey: String,
        items: List<Pair<String, String>>, // (entryId, encryptedThumb)
    ): Boolean {
        if (items.isEmpty()) return false
        val baos = ByteArrayOutputStream()
        val offsets = mutableListOf<Triple<String, Int, Int>>()
        for ((entryId, thumbStr) in items) {
            val b = thumbStr.toByteArray(Charsets.UTF_8)
            val start = baos.size()
            baos.write(b)
            offsets.add(Triple(entryId, start, b.size))
        }
        val packBytes = baos.toByteArray()

        val ticketBody = JSONObject().apply {
            put("deviceId", creds.deviceId)
            put("volumeKey", volumeKey)
            put("fileName", "thumb_pack_${System.currentTimeMillis()}.cldt")
            put("encryptedSize", packBytes.size)
        }.toString().toRequestBody("application/json".toMediaType())

        val ticketReq = Request.Builder()
            .url("$baseUrl/api/files/thumbnail/ticket")
            .header("x-device-id", creds.deviceId)
            .header("x-device-token", creds.deviceToken)
            .post(ticketBody)
            .build()

        val ticket = httpClient.newCall(ticketReq).execute().use { resp ->
            if (!resp.isSuccessful) return false
            JSONObject(resp.body?.string() ?: "{}")
        }
        if (ticket.optString("provider") != "gdrive") return false
        val sessionUri = ticket.optString("sessionUri", "")
        val accountId = ticket.optString("accountId", "")
        if (sessionUri.isBlank() || accountId.isBlank()) return false

        val driveFileId = packBytes.inputStream().use { input ->
            uploadEncryptedStreamToDrive(httpClient, sessionUri, input, packBytes.size.toLong())
        }
        if (driveFileId.isBlank()) return false

        val packItemsArr = JSONArray()
        for ((entryId, off, len) in offsets) {
            packItemsArr.put(
                JSONObject().apply {
                    put("entryId", entryId)
                    put("offset", off)
                    put("length", len)
                }
            )
        }
        val commitBody = JSONObject().apply {
            put("deviceId", creds.deviceId)
            put("volumeKey", volumeKey)
            put("driveAccountId", accountId)
            put("thumbPackDriveId", driveFileId)
            put("packSize", packBytes.size)
            put("packItems", packItemsArr)
        }.toString().toRequestBody("application/json".toMediaType())

        val commitReq = Request.Builder()
            .url("$baseUrl/api/files/thumbnail")
            .header("x-device-id", creds.deviceId)
            .header("x-device-token", creds.deviceToken)
            .post(commitBody)
            .build()
        httpClient.newCall(commitReq).execute().use { resp ->
            return resp.isSuccessful
        }
    }
}
