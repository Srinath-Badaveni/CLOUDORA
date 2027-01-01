package com.cloudora.client

import android.content.Context
import android.net.Uri
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Direct OkHttp client for Cloudora V3 phone-to-phone LAN transfers over Wi-Fi.
 * Uses persistent HTTP/1.1 connection pooling, bounded-memory streaming, SHA-256 verification,
 * and resumable chunked uploads/downloads.
 */
object LanDirectClient {
    private val lanHttp: OkHttpClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(4, 2, TimeUnit.MINUTES))
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    fun ping(baseUrl: String): Result<JSONObject> = runCatching {
        val base = baseUrl.trimEnd('/')
        val t0 = System.currentTimeMillis()
        val req = Request.Builder().url("$base/v1/ping").get().build()
        lanHttp.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            val dt = System.currentTimeMillis() - t0
            if (!resp.isSuccessful) {
                TransferDiagnosticsLog.record("v1_ping", base, durationMs = dt, ok = false, detail = "HTTP ${resp.code}")
                throw IllegalStateException("LAN ping failed (${resp.code})")
            }
            TransferDiagnosticsLog.record("v1_ping", base, durationMs = dt, ok = true, detail = "OK")
            JSONObject(raw)
        }
    }

    fun getDeviceInfo(baseUrl: String): Result<JSONObject> = runCatching {
        val base = baseUrl.trimEnd('/')
        val req = Request.Builder().url("$base/v1/device/info").get().build()
        lanHttp.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) throw IllegalStateException("Device info failed (${resp.code})")
            JSONObject(raw)
        }
    }

    fun pairWithCode(baseUrl: String, pairingCode: String, clientId: String): Result<String> = runCatching {
        val base = baseUrl.trimEnd('/')
        val body = JSONObject().apply {
            put("pairingCode", pairingCode.trim())
            put("clientId", clientId)
            put("nonce", UUID.randomUUID().toString())
        }
        val req = Request.Builder()
            .url("$base/v1/pair/verify")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        lanHttp.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            val json = runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject()
            if (!resp.isSuccessful) {
                throw IllegalStateException(json.optString("error", "LAN pairing failed (${resp.code})"))
            }
            json.optString("sessionToken").takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Missing LAN sessionToken")
        }
    }

    fun listVolumes(baseUrl: String, sessionToken: String): Result<JSONArray> = runCatching {
        val base = baseUrl.trimEnd('/')
        val req = Request.Builder()
            .url("$base/v1/storage/volumes")
            .header("X-Lan-Session", sessionToken)
            .get()
            .build()
        lanHttp.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) throw IllegalStateException("Volumes failed (${resp.code})")
            JSONObject(raw).optJSONArray("volumes") ?: JSONArray()
        }
    }

    fun listFiles(
        baseUrl: String,
        sessionToken: String,
        volumeKey: String = "internal",
        path: String = "",
        search: String = "",
        page: Int = 1,
    ): Result<JSONObject> = runCatching {
        val base = baseUrl.trimEnd('/')
        val url = "$base/v1/files/list?volumeKey=${enc(volumeKey)}&path=${enc(path)}&search=${enc(search)}&page=$page"
        val req = Request.Builder()
            .url(url)
            .header("X-Lan-Session", sessionToken)
            .get()
            .build()
        lanHttp.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) throw IllegalStateException("List failed (${resp.code})")
            JSONObject(raw)
        }
    }

    fun buildStreamUrl(
        baseUrl: String,
        sessionToken: String,
        fileId: String,
        volumeKey: String = "internal",
        relPath: String = "",
        raw: Boolean = false,
    ): String {
        val base = baseUrl.trimEnd('/')
        val idSeg = enc(fileId.ifBlank { "by-path" })
        return "$base/v1/files/$idSeg/stream?volumeKey=${enc(volumeKey)}&relPath=${enc(relPath)}&token=${enc(sessionToken)}${if (raw) "&raw=1" else ""}"
    }

    fun downloadFileResumable(
        baseUrl: String,
        sessionToken: String,
        volumeKey: String,
        fileId: String,
        relPath: String,
        destFile: File,
        bufferBytes: Int = 256 * 1024,
        shouldCancel: () -> Boolean = { false },
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Result<File> = runCatching {
        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        val existing = if (partFile.exists()) partFile.length() else 0L
        val url = buildStreamUrl(baseUrl, sessionToken, fileId, volumeKey, relPath, raw = relPath.isNotBlank() && fileId.isBlank())
        val reqBuilder = Request.Builder()
            .url(url)
            .header("X-Lan-Session", sessionToken)
        if (existing > 0L) {
            reqBuilder.header("Range", "bytes=$existing-")
        }
        val t0 = System.currentTimeMillis()
        lanHttp.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 206) {
                TransferDiagnosticsLog.record("lan_download", destFile.name, durationMs = System.currentTimeMillis() - t0, ok = false, detail = "HTTP ${resp.code}")
                throw IllegalStateException("LAN download failed (${resp.code})")
            }
            val body = resp.body ?: throw IllegalStateException("Empty download body")
            val isAppend = resp.code == 206 && existing > 0L
            val contentLen = body.contentLength()
            val totalExpected = if (isAppend && contentLen > 0L) existing + contentLen else contentLen
            var written = if (isAppend) existing else 0L
            body.byteStream().use { ins ->
                FileOutputStream(partFile, isAppend).use { fos ->
                    val buf = ByteArray(bufferBytes)
                    while (!shouldCancel()) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        written += n
                        onProgress(written, totalExpected)
                    }
                    fos.flush()
                }
            }
            if (shouldCancel()) throw IllegalStateException("Cancelled")
            if (destFile.exists()) destFile.delete()
            if (!partFile.renameTo(destFile)) {
                partFile.copyTo(destFile, overwrite = true)
                partFile.delete()
            }
            TransferDiagnosticsLog.record("lan_download", destFile.name, bytes = written - existing, durationMs = System.currentTimeMillis() - t0, ok = true, detail = "Complete")
            destFile
        }
    }

    fun uploadFileResumable(
        context: Context,
        baseUrl: String,
        sessionToken: String,
        volumeKey: String,
        parentPath: String,
        sourceUri: Uri,
        fileName: String,
        totalSize: Long,
        partSizeBytes: Int = 4 * 1024 * 1024,
        shouldCancel: () -> Boolean = { false },
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Result<JSONObject> = runCatching {
        val base = baseUrl.trimEnd('/')
        val lastModifiedMs = com.cloudora.client.transfer.UploadCheckpointStore.readSourceLastModified(context, sourceUri)
        val ckptKey = com.cloudora.client.transfer.UploadCheckpointStore.buildKey(
            destinationDeviceId = base,
            volumeKey = volumeKey,
            targetDir = parentPath,
            fileName = fileName,
            totalSize = totalSize,
            lastModifiedMs = lastModifiedMs,
            routeTag = "lan",
        )
        val existingCkpt = com.cloudora.client.transfer.UploadCheckpointStore.getValidForSource(
            context = context,
            checkpointKey = ckptKey,
            expectedSize = totalSize,
            expectedLastModifiedMs = lastModifiedMs,
        )
        val sha256 = existingCkpt?.sha256?.takeIf { it.isNotBlank() } ?: computeUriSha256(context, sourceUri)
        val stableTransferId = existingCkpt?.transferId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()

        fun initOrRevalidateSession(): Pair<Long, Int> {
            val statusReq = Request.Builder()
                .url("$base/v1/transfers/$stableTransferId/status")
                .header("X-Lan-Session", sessionToken)
                .get()
                .build()
            val statusOffset = runCatching {
                lanHttp.newCall(statusReq).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val j = JSONObject(resp.body?.string() ?: "{}")
                    j.optLong("bytesReceived", -1L).takeIf { it >= 0L }
                }
            }.getOrNull()
            if (statusOffset != null) {
                return statusOffset.coerceIn(0L, totalSize) to partSizeBytes.coerceAtLeast(256 * 1024)
            }
            val initBody = JSONObject().apply {
                put("transferId", stableTransferId)
                put("volumeKey", volumeKey)
                put("parentPath", parentPath)
                put("fileName", fileName)
                put("totalSize", totalSize)
                put("sha256", sha256)
            }
            val initReq = Request.Builder()
                .url("$base/v1/transfers/upload")
                .header("X-Lan-Session", sessionToken)
                .post(initBody.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val initJson = lanHttp.newCall(initReq).execute().use { resp ->
                val raw = resp.body?.string() ?: "{}"
                if (!resp.isSuccessful) throw IllegalStateException("Upload init failed (${resp.code})")
                JSONObject(raw)
            }
            val off = initJson.optLong("offset", 0L).coerceIn(0L, totalSize)
            val cSz = initJson.optInt("chunkSize", partSizeBytes).coerceAtLeast(256 * 1024)
            return off to cSz
        }

        var (offset, chunkSz) = initOrRevalidateSession()
        val totalChunks = if (totalSize <= 0L) 1 else ((totalSize + chunkSz - 1L) / chunkSz).toInt()
        var ckpt = (existingCkpt ?: com.cloudora.client.transfer.UploadCheckpoint(
            checkpointKey = ckptKey,
            transferId = stableTransferId,
            sourceUri = sourceUri.toString(),
            fileName = fileName,
            totalSize = totalSize,
            lastModifiedMs = lastModifiedMs,
            sha256 = sha256,
            encryptionSessionId = stableTransferId,
            totalChunks = totalChunks,
            chunkSize = chunkSz,
            destinationDeviceId = base,
            volumeKey = volumeKey,
            targetDir = parentPath,
            provider = "lan_direct",
            providerJobId = stableTransferId,
        )).copy(
            lastAckedByteOffset = offset,
            lastAckedChunkIndex = if (offset > 0L) ((offset - 1L) / chunkSz).toInt() else -1,
            state = if (offset > 0L) com.cloudora.client.transfer.TransferLifecycleState.RESUMING
            else com.cloudora.client.transfer.TransferLifecycleState.UPLOADING,
        )
        com.cloudora.client.transfer.UploadCheckpointStore.save(context, ckpt)
        if (offset > 0L) onProgress(offset, totalSize)

        var reconnectAttempt = 0
        while (offset < totalSize && !shouldCancel()) {
            try {
                context.contentResolver.openInputStream(sourceUri)?.use { ins ->
                    if (offset > 0L) {
                        var skipRem = offset
                        val skipBuf = ByteArray(64 * 1024)
                        while (skipRem > 0L) {
                            val n = ins.read(skipBuf, 0, minOf(skipBuf.size.toLong(), skipRem).toInt())
                            if (n <= 0) break
                            skipRem -= n
                        }
                    }
                    val partBuf = ByteArray(chunkSz)
                    while (offset < totalSize && !shouldCancel()) {
                        var readTotal = 0
                        while (readTotal < partBuf.size) {
                            val n = ins.read(partBuf, readTotal, partBuf.size - readTotal)
                            if (n < 0) break
                            readTotal += n
                        }
                        if (readTotal <= 0) break
                        val body = object : RequestBody() {
                            override fun contentType() = "application/octet-stream".toMediaType()
                            override fun contentLength() = readTotal.toLong()
                            override fun writeTo(sink: BufferedSink) {
                                sink.write(partBuf, 0, readTotal)
                            }
                        }
                        val partReq = Request.Builder()
                            .url("$base/v1/transfers/$stableTransferId/parts")
                            .header("X-Lan-Session", sessionToken)
                            .header("X-Offset", offset.toString())
                            .post(body)
                            .build()
                        val confirmedOffset = lanHttp.newCall(partReq).execute().use { resp ->
                            val raw = resp.body?.string() ?: "{}"
                            if (!resp.isSuccessful) throw java.io.IOException("Part upload failed (${resp.code})")
                            JSONObject(raw).optLong("bytesReceived", offset + readTotal)
                        }
                        offset = confirmedOffset.coerceAtLeast(offset + readTotal)
                        reconnectAttempt = 0
                        ckpt = ckpt.copy(
                            lastAckedByteOffset = offset,
                            lastAckedChunkIndex = ((offset - 1L).coerceAtLeast(0L) / chunkSz).toInt(),
                            state = com.cloudora.client.transfer.TransferLifecycleState.UPLOADING,
                        )
                        com.cloudora.client.transfer.UploadCheckpointStore.save(context, ckpt)
                        onProgress(offset, totalSize)
                    }
                } ?: throw IllegalStateException("Cannot open source URI")
            } catch (ioe: java.io.IOException) {
                if (shouldCancel()) break
                ckpt = ckpt.copy(state = com.cloudora.client.transfer.TransferLifecycleState.PAUSED)
                com.cloudora.client.transfer.UploadCheckpointStore.save(context, ckpt)
                val recovered = com.cloudora.client.transfer.UploadConnectivityMonitor.awaitConnectivity(
                    context = context,
                    attempt = reconnectAttempt++,
                    shouldCancel = shouldCancel,
                )
                if (!recovered) throw ioe
                val (srvOff, srvChunk) = initOrRevalidateSession()
                offset = srvOff
                chunkSz = srvChunk
            }
        }

        if (shouldCancel()) {
            val delReq = Request.Builder()
                .url("$base/v1/transfers/$stableTransferId")
                .header("X-Lan-Session", sessionToken)
                .delete()
                .build()
            runCatching { lanHttp.newCall(delReq).execute().close() }
            com.cloudora.client.transfer.UploadCheckpointStore.remove(context, ckptKey)
            throw IllegalStateException("Upload cancelled")
        }

        val compReq = Request.Builder()
            .url("$base/v1/transfers/$stableTransferId/complete")
            .header("X-Lan-Session", sessionToken)
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        lanHttp.newCall(compReq).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) throw IllegalStateException("Upload complete failed (${resp.code})")
            com.cloudora.client.transfer.UploadCheckpointStore.remove(context, ckptKey)
            JSONObject(raw)
        }
    }

    data class BatchTransferItem(
        val uri: Uri,
        val fileName: String,
        val totalSize: Long,
        val parentPath: String = "",
    )

    /**
     * LocalSend-inspired bounded parallel upload worker pool (default 2 concurrent streams)
     * reusing persistent HTTP/1.1 connection pooling.
     */
    fun uploadFilesConcurrent(
        context: Context,
        baseUrl: String,
        sessionToken: String,
        volumeKey: String,
        items: List<BatchTransferItem>,
        maxConcurrent: Int = 2,
        shouldCancel: () -> Boolean = { false },
        onItemDone: (BatchTransferItem, Result<JSONObject>) -> Unit = { _, _ -> },
    ): List<Pair<BatchTransferItem, Result<JSONObject>>> {
        val workers = maxConcurrent.coerceIn(1, 4)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(workers)
        return try {
            val futures = items.map { item ->
                pool.submit(java.util.concurrent.Callable {
                    val res = uploadFileResumable(
                        context = context,
                        baseUrl = baseUrl,
                        sessionToken = sessionToken,
                        volumeKey = volumeKey,
                        parentPath = item.parentPath,
                        sourceUri = item.uri,
                        fileName = item.fileName,
                        totalSize = item.totalSize,
                        shouldCancel = shouldCancel,
                    )
                    onItemDone(item, res)
                    item to res
                })
            }
            futures.map { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun computeUriSha256(context: Context, uri: Uri): String {
        val md = MessageDigest.getInstance("SHA-256")
        context.contentResolver.openInputStream(uri)?.use { ins ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
