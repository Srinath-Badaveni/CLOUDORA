package com.cloudora.client

import android.content.Context
import android.net.Uri
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class VolumeDto(
    val volumeKey: String,
    val label: String,
    val status: String,
    val totalBytes: Long,
    val usedBytes: Long,
    val availableBytes: Long,
)

data class DeviceDto(
    val id: String,
    val deviceName: String,
    val status: String,
    val volumes: List<VolumeDto>,
)

data class RemoteEntryDto(
    val name: String,
    val relativePath: String,
    val volumeKey: String,
    val isDir: Boolean,
    val size: Long,
    val modifiedAt: String,
    val mimeCategory: String,
)

object CloudApiClient {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val listEtagCache = ConcurrentHashMap<String, Pair<String, Pair<List<RemoteEntryDto>, Boolean>>>()

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    fun login(serverUrl: String, email: String, password: String, totpCode: String?): Result<String> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val json = JSONObject().apply {
                put("email", email.trim())
                put("password", password)
                if (!totpCode.isNullOrBlank()) put("totpCode", totpCode.trim())
            }
            val req = Request.Builder()
                .url("$base/api/auth/login")
                .post(json.toString().toRequestBody("application/json".toMediaType()))
                .build()

            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string() ?: "{}"
                if (!resp.isSuccessful) {
                    val j = runCatching { JSONObject(raw) }.getOrNull()
                    if (j?.optBoolean("requires2fa", false) == true) {
                        throw IllegalStateException("2FA_REQUIRED:${j.optString("error", "2FA code required")}")
                    }
                    throw IllegalStateException(j?.optString("error")?.ifBlank { null } ?: "Login failed (${resp.code})")
                }
                resp.headers("Set-Cookie")
                    .firstOrNull { it.startsWith("cloudora.sid=") }
                    ?.substringBefore(";")
                    ?: throw IllegalStateException("Missing session cookie")
            }
        }
    }

    fun getDevices(serverUrl: String, cookie: String): Result<List<DeviceDto>> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val req = Request.Builder().url("$base/api/devices").header("Cookie", cookie).get().build()
            http.newCall(req).execute().use { resp ->
                val body = JSONObject(resp.body?.string() ?: "{}")
                if (!resp.isSuccessful) throw IllegalStateException(body.optString("error", "Failed (${resp.code})"))
                val arr = body.optJSONArray("devices") ?: return@use emptyList()
                val out = mutableListOf<DeviceDto>()
                for (i in 0 until arr.length()) {
                    val d = arr.getJSONObject(i)
                    if (d.optString("status") == "revoked") continue
                    val vols = mutableListOf<VolumeDto>()
                    val vArr = d.optJSONArray("volumes")
                    if (vArr != null) {
                        for (j in 0 until vArr.length()) {
                            val v = vArr.getJSONObject(j)
                            vols.add(
                                VolumeDto(
                                    volumeKey = v.getString("volumeKey"),
                                    label = v.optString("label", v.getString("volumeKey")),
                                    status = v.optString("status", "unknown"),
                                    totalBytes = v.optLong("totalBytes", 0L),
                                    usedBytes = v.optLong("usedBytes", 0L),
                                    availableBytes = v.optLong("availableBytes", 0L),
                                )
                            )
                        }
                    }
                    out.add(DeviceDto(d.getString("id"), d.getString("deviceName"), d.getString("status"), vols))
                }
                out
            }
        }
    }

    fun listFiles(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        path: String,
        search: String = "",
        sortBy: String = "modifiedAt",
        sortOrder: String = "desc",
        recursive: Boolean = false,
        category: String = "all",
        forceRefresh: Boolean = false,
    ): Result<Pair<List<RemoteEntryDto>, Boolean>> {
        val base = serverUrl.trim().trimEnd('/')
        val url = "$base/api/files/list?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}" +
            "&path=${enc(path)}&search=${enc(search)}&sortBy=${enc(sortBy)}&sortOrder=${enc(sortOrder)}" +
            "&recursive=$recursive&category=${enc(category)}&forceRefresh=$forceRefresh&pageSize=200"
        return runCatching {
            val cached = if (!forceRefresh) listEtagCache[url] else null
            val reqBuilder = Request.Builder().url(url).header("Cookie", cookie).get()
            if (cached != null) {
                reqBuilder.header("If-None-Match", cached.first)
            }
            http.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 304 && cached != null) {
                    return@runCatching cached.second
                }
                val json = JSONObject(resp.body?.string() ?: "{}")
                if (!resp.isSuccessful) throw IllegalStateException(json.optString("error", "List failed (${resp.code})"))
                if (json.optBoolean("volumeUnavailable", false)) {
                    throw IllegalStateException(json.optString("volumeError", "Volume unavailable"))
                }
                val stale = json.optBoolean("stale", false)
                val arr = json.optJSONArray("entries")
                val list = mutableListOf<RemoteEntryDto>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val e = arr.getJSONObject(i)
                        list.add(
                            RemoteEntryDto(
                                name = e.getString("name"),
                                relativePath = e.getString("relativePath"),
                                volumeKey = e.optString("volumeKey", volumeKey),
                                isDir = e.optBoolean("isDir", false),
                                size = e.optLong("size", 0L),
                                modifiedAt = e.optString("modifiedAt", ""),
                                mimeCategory = e.optString("mimeCategory", "file"),
                            )
                        )
                    }
                }
                val result = Pair(list, stale)
                val etag = resp.header("ETag")
                if (!etag.isNullOrBlank()) {
                    listEtagCache[url] = Pair(etag, result)
                }
                result
            }
        }
    }

    fun ensureFolderExists(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        parentPath: String,
        folderName: String,
    ): Result<Unit> {
        val listRes = listFiles(serverUrl, cookie, deviceId, volumeKey, parentPath)
        val (existing, stale) = listRes.getOrElse { return Result.failure(it) }
        if (stale) {
            return Result.failure(IllegalStateException("Agent device is offline or stale"))
        }
        if (existing.any { it.isDir && it.name == folderName }) return Result.success(Unit)
        return createFolder(serverUrl, cookie, deviceId, volumeKey, parentPath, folderName)
    }

    fun createFolder(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        parentPath: String,
        name: String,
    ): Result<Unit> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val json = JSONObject().apply {
                put("deviceId", deviceId)
                put("volumeKey", volumeKey)
                put("parentPath", parentPath)
                put("name", name)
            }
            val req = Request.Builder()
                .url("$base/api/files/folder")
                .header("Cookie", cookie)
                .post(json.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = runCatching { JSONObject(resp.body?.string() ?: "{}").optString("error") }.getOrNull()
                    throw IllegalStateException(err ?: "Create folder failed")
                }
            }
        }
    }

    fun renameEntry(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        path: String,
        newName: String,
    ): Result<Unit> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val json = JSONObject().apply {
                put("deviceId", deviceId)
                put("volumeKey", volumeKey)
                put("path", path)
                put("newName", newName)
            }
            val req = Request.Builder()
                .url("$base/api/files/rename")
                .header("Cookie", cookie)
                .post(json.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Rename failed (${resp.code})")
            }
        }
    }

    fun deleteEntry(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        path: String,
    ): Result<Unit> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val json = JSONObject().apply {
                put("deviceId", deviceId)
                put("volumeKey", volumeKey)
                put("path", path)
            }
            val req = Request.Builder()
                .url("$base/api/files")
                .header("Cookie", cookie)
                .delete(json.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Delete failed (${resp.code})")
            }
        }
    }

    fun createEncryptedShare(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        path: String,
        fileName: String,
    ): Result<Pair<String, String>> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val json = JSONObject().apply {
                put("deviceId", deviceId)
                put("volumeKey", volumeKey)
                put("path", path)
                put("fileName", fileName)
                put("expiresInHours", 24)
            }
            val req = Request.Builder()
                .url("$base/api/files/share")
                .header("Cookie", cookie)
                .post(json.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                val body = JSONObject(resp.body?.string() ?: "{}")
                if (!resp.isSuccessful) throw IllegalStateException(body.optString("error", "Share failed"))
                Pair("$base/api/share/${body.getString("token")}", body.getString("passcode"))
            }
        }
    }

    fun fetchThumbnailBytes(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        path: String,
    ): Result<ByteArray> {
        val base = serverUrl.trim().trimEnd('/')
        val url = "$base/api/files/thumbnail?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}&path=${enc(path)}"
        return runCatching {
            val req = Request.Builder().url(url).header("Cookie", cookie).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Thumbnail failed (${resp.code})")
                resp.body?.bytes() ?: ByteArray(0)
            }
        }
    }

    fun fetchPreviewBytes(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        path: String,
    ): Result<ByteArray> {
        val base = serverUrl.trim().trimEnd('/')
        val url = "$base/api/transfers/download?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}&path=${enc(path)}&preview=1"
        return runCatching {
            val req = Request.Builder().url(url).header("Cookie", cookie).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Preview failed (${resp.code})")
                resp.body?.bytes() ?: ByteArray(0)
            }
        }
    }

    fun downloadToUri(
        context: Context,
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        path: String,
        destUri: Uri,
    ): Result<Long> {
        val base = serverUrl.trim().trimEnd('/')
        val url = "$base/api/transfers/download?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}&path=${enc(path)}"
        return runCatching {
            val req = Request.Builder().url(url).header("Cookie", cookie).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Download failed (${resp.code})")
                val body = resp.body ?: throw IllegalStateException("Empty body")
                var total = 0L
                context.contentResolver.openOutputStream(destUri)?.use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            total += n
                        }
                    }
                } ?: throw IllegalStateException("Cannot write destination file")
                total
            }
        }
    }

    fun uploadUriInChunks(
        context: Context,
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        targetDir: String,
        fileName: String,
        totalSize: Long,
        sourceUri: Uri,
    ): Result<Unit> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val initJson = JSONObject().apply {
            put("deviceId", deviceId)
            put("volumeKey", volumeKey)
            put("targetDir", targetDir)
            put("fileName", fileName)
            put("totalSize", totalSize)
        }
        val initReq = Request.Builder()
            .url("$base/api/transfers/upload/init")
            .header("Cookie", cookie)
            .post(initJson.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val transferId = http.newCall(initReq).execute().use { resp ->
            val body = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(body.optString("error", "Init failed"))
            body.getString("transferId")
        }

        val buffer = ByteArray(4 * 1024 * 1024)
        context.contentResolver.openInputStream(sourceUri)?.use { input ->
            var offset = 0L
            var chunkIdx = 0
            while (true) {
                var readTotal = 0
                while (readTotal < buffer.size) {
                    val n = input.read(buffer, readTotal, buffer.size - readTotal)
                    if (n < 0) break
                    readTotal += n
                }
                if (readTotal <= 0) break

                val chunkUrl = "$base/api/transfers/upload/chunk?transferId=${enc(transferId)}&offset=$offset&chunkIndex=$chunkIdx"
                val chunkReq = Request.Builder()
                    .url(chunkUrl)
                    .header("Cookie", cookie)
                    .post(buffer.toRequestBody("application/octet-stream".toMediaType(), 0, readTotal))
                    .build()
                http.newCall(chunkReq).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("Chunk $chunkIdx failed (${resp.code})")
                }
                offset += readTotal
                chunkIdx++
            }
        } ?: throw IllegalStateException("Cannot read selected file")

        val finishReq = Request.Builder()
            .url("$base/api/transfers/upload/finish")
            .header("Cookie", cookie)
            .post(JSONObject().put("transferId", transferId).toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(finishReq).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Finish failed (${resp.code})")
        }
    }
}
