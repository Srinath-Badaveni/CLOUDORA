package com.pocketcloud.agent.service

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.pocketcloud.agent.security.CredentialStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.TimeUnit

data class RemoteFileItem(
    val name: String,
    val relativePath: String,
    val isDir: Boolean,
    val size: Long,
    val mimeCategory: String,
)

class ClientSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private val http = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()

        fun loginAndFetchDevices(
            serverUrl: String,
            email: String,
            password: String,
            totpCode: String?,
        ): kotlin.Result<Pair<String, List<Pair<String, String>>>> {
            val base = serverUrl.trim().trimEnd('/')
            return runCatching {
                val loginJson = JSONObject().apply {
                    put("email", email.trim())
                    put("password", password)
                    if (!totpCode.isNullOrBlank()) put("totpCode", totpCode.trim())
                }
                val req = Request.Builder()
                    .url("$base/api/auth/login")
                    .post(loginJson.toString().toRequestBody("application/json".toMediaType()))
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

                val devReq = Request.Builder()
                    .url("$base/api/devices")
                    .header("Cookie", cookie)
                    .get()
                    .build()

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

        fun listRemoteFiles(
            serverUrl: String,
            cookie: String,
            deviceId: String,
            volumeKey: String,
            path: String,
        ): kotlin.Result<List<RemoteFileItem>> {
            val base = serverUrl.trim().trimEnd('/')
            val url = "$base/api/files/list?deviceId=${URLEncoder.encode(deviceId, "UTF-8")}" +
                "&volumeKey=${URLEncoder.encode(volumeKey, "UTF-8")}" +
                "&path=${URLEncoder.encode(path, "UTF-8")}&pageSize=200"
            return runCatching {
                val req = Request.Builder().url(url).header("Cookie", cookie).get().build()
                http.newCall(req).execute().use { resp ->
                    val json = JSONObject(resp.body?.string() ?: "{}")
                    if (!resp.isSuccessful) throw IllegalStateException(json.optString("error", "List failed (${resp.code})"))
                    val arr = json.optJSONArray("entries")
                    val out = mutableListOf<RemoteFileItem>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val e = arr.getJSONObject(i)
                            out.add(
                                RemoteFileItem(
                                    name = e.getString("name"),
                                    relativePath = e.getString("relativePath"),
                                    isDir = e.optBoolean("isDir", false),
                                    size = e.optLong("size", 0L),
                                    mimeCategory = e.optString("mimeCategory", "file"),
                                )
                            )
                        }
                    }
                    out
                }
            }
        }

        fun downloadRemoteFile(
            context: Context,
            serverUrl: String,
            cookie: String,
            deviceId: String,
            volumeKey: String,
            relativePath: String,
            destUri: Uri,
        ): kotlin.Result<Long> {
            val base = serverUrl.trim().trimEnd('/')
            val url = "$base/api/transfers/download?deviceId=${URLEncoder.encode(deviceId, "UTF-8")}" +
                "&volumeKey=${URLEncoder.encode(volumeKey, "UTF-8")}" +
                "&path=${URLEncoder.encode(relativePath, "UTF-8")}"
            return runCatching {
                val req = Request.Builder().url(url).header("Cookie", cookie).get().build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("Download failed (${resp.code})")
                    val body = resp.body ?: throw IllegalStateException("Empty download body")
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
    }

    override suspend fun doWork(): Result {
        val creds = CredentialStore(applicationContext)
        val base = creds.getServerUrl().trimEnd('/')
        val cookie = creds.getClientCookie() ?: return Result.success()
        val deviceId = creds.getClientTargetDevice()
        val volumeKey = creds.getClientTargetVolume()
        val targetDir = creds.getClientTargetDir().trim('/').ifBlank { "SamsungBackup" }
        val sources = creds.getClientSourceUris()

        if (base.isBlank() || deviceId.isBlank() || sources.isEmpty()) {
            return Result.success()
        }

        // Ensure destination folder exists on Redmi (best-effort)
        runCatching {
            val createJson = JSONObject().apply {
                put("deviceId", deviceId)
                put("volumeKey", volumeKey)
                put("parentPath", "")
                put("name", targetDir)
            }
            val req = Request.Builder()
                .url("$base/api/files/folder")
                .header("Cookie", cookie)
                .post(createJson.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().close()
        }

        // Fetch existing files in targetDir on Redmi
        val existingFiles = mutableMapOf<String, Long>()
        val listUrl = "$base/api/files/list?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}&path=${enc(targetDir)}&pageSize=500"
        val listOk = runCatching {
            val req = Request.Builder().url(listUrl).header("Cookie", cookie).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("List failed (${resp.code})")
                val json = JSONObject(resp.body?.string() ?: "{}")
                if (json.optBoolean("stale", false)) {
                    throw IllegalStateException("Redmi is offline")
                }
                val arr = json.optJSONArray("entries")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val e = arr.getJSONObject(i)
                        if (!e.optBoolean("isDir", false)) {
                            existingFiles[e.getString("name")] = e.optLong("size", 0L)
                        }
                    }
                }
                true
            }
        }.getOrElse { err ->
            creds.saveClientSyncSummary("Paused: ${err.message}")
            return Result.retry()
        }
        if (!listOk) return Result.retry()

        var uploaded = 0
        var skipped = 0
        val chunkBuf = ByteArray(4 * 1024 * 1024)

        for (srcUri in sources) {
            val dir = DocumentFile.fromTreeUri(applicationContext, srcUri) ?: continue
            if (!dir.exists() || !dir.isDirectory) continue

            for (file in dir.listFiles()) {
                if (!file.isFile) continue
                val name = file.name ?: continue
                if (name.startsWith(".")) continue
                val totalSize = file.length()
                if (existingFiles[name] == totalSize) {
                    skipped++
                    continue
                }

                val ok = uploadFileInChunks(base, cookie, deviceId, volumeKey, targetDir, name, totalSize, file, chunkBuf)
                if (ok) {
                    uploaded++
                    existingFiles[name] = totalSize
                }
            }
        }

        creds.saveClientSyncSummary("Uploaded $uploaded new file(s) to Redmi, skipped $skipped (${Instant.now()})")
        return Result.success()
    }

    private fun uploadFileInChunks(
        base: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        targetDir: String,
        fileName: String,
        totalSize: Long,
        file: DocumentFile,
        buffer: ByteArray,
    ): Boolean {
        return runCatching {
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
                var chunkIndex = 0
                while (true) {
                    var readTotal = 0
                    while (readTotal < buffer.size) {
                        val n = input.read(buffer, readTotal, buffer.size - readTotal)
                        if (n < 0) break
                        readTotal += n
                    }
                    if (readTotal <= 0) break

                    val chunkUrl = "$base/api/transfers/upload/chunk?transferId=${enc(transferId)}&offset=$offset&chunkIndex=$chunkIndex"
                    val chunkReq = Request.Builder()
                        .url(chunkUrl)
                        .header("Cookie", cookie)
                        .post(buffer.toRequestBody("application/octet-stream".toMediaType(), 0, readTotal))
                        .build()

                    http.newCall(chunkReq).execute().use { resp ->
                        if (!resp.isSuccessful) throw IllegalStateException("Chunk $chunkIndex failed (${resp.code})")
                    }
                    offset += readTotal
                    chunkIndex++
                }
            } ?: throw IllegalStateException("Cannot open source file")

            val finishReq = Request.Builder()
                .url("$base/api/transfers/upload/finish")
                .header("Cookie", cookie)
                .post(JSONObject().put("transferId", transferId).toString().toRequestBody("application/json".toMediaType()))
                .build()

            http.newCall(finishReq).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Finish failed (${resp.code})")
            }
            true
        }.getOrDefault(false)
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
