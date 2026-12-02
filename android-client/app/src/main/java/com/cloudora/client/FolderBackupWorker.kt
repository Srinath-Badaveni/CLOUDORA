package com.cloudora.client

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.TimeUnit

class FolderBackupWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private val http = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()

        fun loginAndLoadDevices(
            serverUrl: String,
            email: String,
            password: String,
            totpCode: String?,
        ): kotlin.Result<Pair<String, List<Pair<String, String>>>> {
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

                val cookie = http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val err = runCatching { JSONObject(resp.body?.string() ?: "{}").optString("error") }.getOrNull()
                        throw IllegalStateException(err?.ifBlank { null } ?: "Login failed (${resp.code})")
                    }
                    resp.headers("Set-Cookie")
                        .firstOrNull { it.startsWith("cloudora.sid=") }
                        ?.substringBefore(";")
                        ?: throw IllegalStateException("Missing session cookie")
                }

                val devReq = Request.Builder().url("$base/api/devices").header("Cookie", cookie).get().build()
                val devices = http.newCall(devReq).execute().use { resp ->
                    val body = JSONObject(resp.body?.string() ?: "{}")
                    if (!resp.isSuccessful) throw IllegalStateException(body.optString("error", "Failed to load devices"))
                    val arr = body.optJSONArray("devices")
                    val list = mutableListOf<Pair<String, String>>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val d = arr.getJSONObject(i)
                            if (d.optString("status") != "revoked") {
                                list.add(Pair(d.getString("id"), "${d.getString("deviceName")} (${d.getString("status")})"))
                            }
                        }
                    }
                    list
                }
                Pair(cookie, devices)
            }
        }
    }

    override suspend fun doWork(): Result {
        val prefs = ClientPrefs(applicationContext)
        val base = prefs.getServerUrl().trimEnd('/')
        val cookie = prefs.getCookie() ?: return Result.success()
        val deviceId = prefs.getTargetDevice()
        val volumeKey = prefs.getTargetVolume()
        val rootTargetDir = prefs.getTargetDir().trim('/').ifBlank { "SamsungBackup" }
        val sources = prefs.getSourceUris()

        if (base.isBlank() || deviceId.isBlank() || sources.isEmpty()) return Result.success()

        ensureRemoteFolder(base, cookie, deviceId, volumeKey, "", rootTargetDir)

        var uploaded = 0
        var skipped = 0
        val buf = ByteArray(4 * 1024 * 1024)
        val dirCache = mutableMapOf<String, Map<String, Long>>()

        for (uri in sources) {
            val rootDoc = DocumentFile.fromTreeUri(applicationContext, uri) ?: continue
            if (!rootDoc.exists() || !rootDoc.isDirectory) continue
            val folderName = rootDoc.name ?: "Folder"
            val remoteFolder = "$rootTargetDir/$folderName"
            ensureRemoteFolder(base, cookie, deviceId, volumeKey, rootTargetDir, folderName)

            val stats = syncDirectoryRecursive(
                base = base,
                cookie = cookie,
                deviceId = deviceId,
                volumeKey = volumeKey,
                localDir = rootDoc,
                remoteDirPath = remoteFolder,
                dirCache = dirCache,
                buf = buf,
            )
            uploaded += stats.first
            skipped += stats.second
        }

        prefs.setSummary("Backed up $uploaded new file(s), skipped $skipped (${Instant.now()})")
        return Result.success()
    }

    private fun syncDirectoryRecursive(
        base: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        localDir: DocumentFile,
        remoteDirPath: String,
        dirCache: MutableMap<String, Map<String, Long>>,
        buf: ByteArray,
    ): Pair<Int, Int> {
        var uploaded = 0
        var skipped = 0

        val existing = dirCache.getOrPut(remoteDirPath) {
            fetchRemoteFilesMap(base, cookie, deviceId, volumeKey, remoteDirPath)
        }

        for (child in localDir.listFiles()) {
            val name = child.name ?: continue
            if (name.startsWith(".")) continue

            if (child.isDirectory) {
                val subRemote = "$remoteDirPath/$name"
                ensureRemoteFolder(base, cookie, deviceId, volumeKey, remoteDirPath, name)
                val sub = syncDirectoryRecursive(base, cookie, deviceId, volumeKey, child, subRemote, dirCache, buf)
                uploaded += sub.first
                skipped += sub.second
            } else if (child.isFile) {
                val size = child.length()
                if (existing[name] == size) {
                    skipped++
                    continue
                }
                if (uploadChunked(base, cookie, deviceId, volumeKey, remoteDirPath, name, size, child, buf)) {
                    uploaded++
                }
            }
        }
        return Pair(uploaded, skipped)
    }

    private fun ensureRemoteFolder(
        base: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        parentPath: String,
        name: String,
    ) {
        runCatching {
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
            http.newCall(req).execute().close()
        }
    }

    private fun fetchRemoteFilesMap(
        base: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        remotePath: String,
    ): Map<String, Long> {
        val map = mutableMapOf<String, Long>()
        val url = "$base/api/files/list?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}&path=${enc(remotePath)}&pageSize=500"
        runCatching {
            val req = Request.Builder().url(url).header("Cookie", cookie).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use
                val json = JSONObject(resp.body?.string() ?: "{}")
                val arr = json.optJSONArray("entries") ?: return@use
                for (i in 0 until arr.length()) {
                    val e = arr.getJSONObject(i)
                    if (!e.optBoolean("isDir", false)) {
                        map[e.getString("name")] = e.optLong("size", 0L)
                    }
                }
            }
        }
        return map
    }

    private fun uploadChunked(
        base: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        targetDir: String,
        fileName: String,
        totalSize: Long,
        file: DocumentFile,
        buffer: ByteArray,
    ): Boolean = runCatching {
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

        applicationContext.contentResolver.openInputStream(file.uri)?.use { input ->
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
                    if (!resp.isSuccessful) throw IllegalStateException("Chunk $chunkIdx failed")
                }
                offset += readTotal
                chunkIdx++
            }
        } ?: throw IllegalStateException("Cannot read source file")

        val finishReq = Request.Builder()
            .url("$base/api/transfers/upload/finish")
            .header("Cookie", cookie)
            .post(JSONObject().put("transferId", transferId).toString().toRequestBody("application/json".toMediaType()))
            .build()

        http.newCall(finishReq).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Finish failed")
        }
        true
    }.getOrDefault(false)

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
