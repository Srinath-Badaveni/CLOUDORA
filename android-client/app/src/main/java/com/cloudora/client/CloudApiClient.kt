package com.cloudora.client

import android.content.Context
import android.net.Uri
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class UploadOutcome(
    val resumedFromBytes: Long = 0L,
    val sha256: String = "",
)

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
    val entryId: String = "",
    val encryptionVersion: String = "legacy",
)

object CloudApiClient {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    // Dedicated HTTP/1.1 client for long-lived binary streams to avoid HTTP/2 RST_STREAM (INTERNAL_ERROR) on proxies
    val streamHttp: OkHttpClient = OkHttpClient.Builder()
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private fun <T> withNetworkRetry(maxAttempts: Int = 3, block: () -> T): T {
        var lastErr: Throwable? = null
        for (attempt in 0 until maxAttempts) {
            try {
                return block()
            } catch (err: IOException) {
                lastErr = err
                if (attempt < maxAttempts - 1) {
                    Thread.sleep(1000L * (attempt + 1))
                }
            }
        }
        throw lastErr ?: IOException("Network request failed")
    }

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

    fun getVaultInitialized(serverUrl: String, cookie: String): Result<Boolean> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val req = Request.Builder().url("$base/api/keys/status").header("Cookie", cookie).get().build()
            http.newCall(req).execute().use { resp ->
                val body = JSONObject(resp.body?.string() ?: "{}")
                if (!resp.isSuccessful) throw IllegalStateException(body.optString("error", "Failed (${resp.code})"))
                body.optBoolean("vaultInitialized", false)
            }
        }
    }

    fun initializeVaultOnClient(
        serverUrl: String,
        cookie: String,
        deviceName: String,
        recoveryPhrase: String,
        prefs: ClientPrefs,
    ): Result<Int> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            require(recoveryPhrase.trim().length >= 6) { "Recovery passphrase must be at least 6 characters" }
            val vrk = com.cloudora.client.crypto.E2eeCrypto.randomBytes(32)
            val boxKp = com.cloudora.client.crypto.E2eeCrypto.generateBoxKeyPair()
            val signPub = com.cloudora.client.crypto.E2eeCrypto.generateSignPublicKeyB64()
            val fpBytes = MessageDigest.getInstance("SHA-256")
                .digest("${boxKp.publicKeyB64}|$signPub".toByteArray(Charsets.UTF_8))
            val fingerprint = fpBytes.joinToString("") { "%02x".format(it) }.take(32)
            val (saltB64, wrappedVrk) = com.cloudora.client.crypto.E2eeCrypto.createRecoveryEnvelope(recoveryPhrase, vrk)
            val clientDeviceId = "android-client-${java.util.UUID.randomUUID().toString().take(8)}"

            val payload = JSONObject().apply {
                put("deviceId", clientDeviceId)
                put("deviceName", deviceName.trim().ifBlank { "Android Client" })
                put("deviceType", "android")
                put("boxPublicKey", boxKp.publicKeyB64)
                put("signPublicKey", signPub)
                put("fingerprint", fingerprint)
                put("initializeVault", true)
                put("recoveryEnvelope", JSONObject().apply {
                    put("saltB64", saltB64)
                    put("wrappedVrk", wrappedVrk)
                })
            }

            val req = Request.Builder()
                .url("$base/api/keys/device/register")
                .header("Cookie", cookie)
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            val keyVersion = http.newCall(req).execute().use { resp ->
                val body = JSONObject(resp.body?.string() ?: "{}")
                if (!resp.isSuccessful) {
                    throw IllegalStateException(body.optString("error", "Vault creation failed (${resp.code})"))
                }
                body.optInt("currentKeyVersion", 1)
            }
            prefs.saveVaultKey(com.cloudora.client.crypto.E2eeCrypto.toB64Url(vrk), keyVersion)
            keyVersion
        }
    }

    fun createPairingCode(
        serverUrl: String,
        cookie: String,
        deviceName: String,
    ): Result<Triple<String, String, String>> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val payload = JSONObject().apply {
                put("deviceName", deviceName.trim().ifBlank { "Redmi Storage Agent" })
            }
            val req = Request.Builder()
                .url("$base/api/devices/pair")
                .header("Cookie", cookie)
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                val body = JSONObject(resp.body?.string() ?: "{}")
                if (!resp.isSuccessful) {
                    throw IllegalStateException(body.optString("error", "Pairing failed (${resp.code})"))
                }
                Triple(
                    body.getString("code"),
                    body.optString("deviceName", deviceName),
                    body.optString("expiresAt", ""),
                )
            }
        }
    }

    fun unlockVaultWithRecovery(
        serverUrl: String,
        cookie: String,
        recoveryPhrase: String,
        prefs: ClientPrefs,
    ): Result<Int> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val req = Request.Builder()
                .url("$base/api/keys/recovery")
                .header("Cookie", cookie)
                .get()
                .build()
            val (saltB64, wrappedVrk, keyVersion) = http.newCall(req).execute().use { resp ->
                val body = JSONObject(resp.body?.string() ?: "{}")
                if (!resp.isSuccessful) {
                    throw IllegalStateException(body.optString("error", "Failed to load recovery envelope (${resp.code})"))
                }
                Triple(
                    body.getString("saltB64"),
                    body.getString("wrappedVrk"),
                    body.optInt("keyVersion", 1),
                )
            }
            val vrk = com.cloudora.client.crypto.E2eeCrypto.unlockWithRecovery(recoveryPhrase, saltB64, wrappedVrk)
            prefs.saveVaultKey(com.cloudora.client.crypto.E2eeCrypto.toB64Url(vrk), keyVersion)
            keyVersion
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
        page: Int = 1,
        pageSize: Int = 200,
    ): Result<Pair<List<RemoteEntryDto>, Boolean>> {
        val base = serverUrl.trim().trimEnd('/')
        val safePage = page.coerceAtLeast(1)
        val safePageSize = pageSize.coerceIn(1, 500)
        val vrk = com.cloudora.client.crypto.E2eeCrypto.activeVrk
        val cleanPath = path.trim('/')
        val parentId = if (cleanPath.isBlank() || vrk == null) {
            "root"
        } else {
            com.cloudora.client.crypto.E2eeCrypto.computeBlindIndex(vrk, cleanPath)
        }
        val url = "$base/api/files/list?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}" +
            "&parentId=${enc(parentId)}&legacyPath=${enc(cleanPath)}" +
            "&recursive=$recursive&forceRefresh=$forceRefresh&page=$safePage&pageSize=$safePageSize"
        return runCatching {
            val cached = if (!forceRefresh) listEtagCache[url] else null
            val reqBuilder = Request.Builder().url(url).header("Cookie", cookie).get()
            if (cached != null) {
                reqBuilder.header("If-None-Match", cached.first)
            }
            val (rawList, stale) = withNetworkRetry {
                http.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 304 && cached != null) {
                        return@use cached.second
                    }
                    val json = JSONObject(resp.body?.string() ?: "{}")
                    if (!resp.isSuccessful) throw IllegalStateException(json.optString("error", "List failed (${resp.code})"))
                    if (json.optBoolean("volumeUnavailable", false)) {
                        throw IllegalStateException(json.optString("volumeError", "Volume unavailable"))
                    }
                    val isStale = json.optBoolean("stale", false)
                    val arr = json.optJSONArray("entries")
                    val list = mutableListOf<RemoteEntryDto>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val e = arr.getJSONObject(i)
                            val encVer = e.optString("encryptionVersion", "legacy")
                            val entryId = e.optString("entryId", "")
                            val encMeta = e.optString("encryptedMeta", "")
                            if (encVer == "e2ee-v1" && encMeta.isNotBlank() && entryId.isNotBlank() && vrk != null) {
                                val meta = runCatching {
                                    com.cloudora.client.crypto.E2eeCrypto.decryptMetadata(vrk, encMeta, entryId)
                                }.getOrNull() ?: continue
                                val name = meta.optString("name", entryId)
                                val rawCat = meta.optString("mimeCategory", "file")
                                val resolvedCat = if (e.optBoolean("isDir", false)) "folder" else if (rawCat == "file") inferCategory(name) else rawCat
                                list.add(
                                    RemoteEntryDto(
                                        name = name,
                                        relativePath = meta.optString("relativePath", entryId),
                                        volumeKey = e.optString("volumeKey", volumeKey),
                                        isDir = e.optBoolean("isDir", false),
                                        size = meta.optLong("size", e.optLong("size", 0L)),
                                        modifiedAt = meta.optString("modifiedAt", e.optString("modifiedAt", "")),
                                        mimeCategory = resolvedCat,
                                        entryId = entryId,
                                        encryptionVersion = encVer,
                                    )
                                )
                            } else if (e.has("name")) {
                                list.add(
                                    RemoteEntryDto(
                                        name = e.getString("name"),
                                        relativePath = e.optString("relativePath", ""),
                                        volumeKey = e.optString("volumeKey", volumeKey),
                                        isDir = e.optBoolean("isDir", false),
                                        size = e.optLong("size", 0L),
                                        modifiedAt = e.optString("modifiedAt", ""),
                                        mimeCategory = e.optString("mimeCategory", "file"),
                                    )
                                )
                            }
                        }
                    }
                    val result = Pair(list, isStale)
                    val etag = resp.header("ETag")
                    if (!etag.isNullOrBlank()) {
                        listEtagCache[url] = Pair(etag, result)
                    }
                    result
                }
            }
            val searchLower = search.trim().lowercase()
            val catLower = category.trim().lowercase()
            val filtered = rawList.filter { item ->
                val matchesSearch = searchLower.isEmpty() || item.name.lowercase().contains(searchLower)
                val matchesCat = when (catLower) {
                    "", "all" -> true
                    "document" -> !item.isDir && item.mimeCategory in setOf("pdf", "text", "document")
                    else -> !item.isDir && item.mimeCategory == catLower
                }
                matchesSearch && matchesCat
            }
            val mult = if (sortOrder.equals("desc", ignoreCase = true)) -1 else 1
            val sorted = filtered.sortedWith { a, b ->
                val dirCmp = (if (a.isDir) 0 else 1) - (if (b.isDir) 0 else 1)
                if (dirCmp != 0) dirCmp
                else when (sortBy) {
                    "size" -> a.size.compareTo(b.size) * mult
                    "modifiedAt", "date" -> a.modifiedAt.compareTo(b.modifiedAt) * mult
                    "type" -> a.mimeCategory.compareTo(b.mimeCategory) * mult
                    else -> a.name.compareTo(b.name, ignoreCase = true) * mult
                }
            }
            Pair(sorted, stale)
        }
    }

    fun listAllEntriesInDir(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        path: String,
    ): Result<List<RemoteEntryDto>> = runCatching {
        val all = mutableListOf<RemoteEntryDto>()
        var page = 1
        while (page <= 25) {
            val (entries, stale) = listFiles(
                serverUrl = serverUrl,
                cookie = cookie,
                deviceId = deviceId,
                volumeKey = volumeKey,
                path = path,
                sortBy = "name",
                sortOrder = "asc",
                forceRefresh = true,
                page = page,
                pageSize = 500,
            ).getOrThrow()
            if (stale) throw IllegalStateException("Agent device is offline or stale")
            all.addAll(entries)
            if (entries.size < 500) break
            page++
        }
        all
    }

    fun ensureFolderExists(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        parentPath: String,
        folderName: String,
    ): Result<Unit> {
        val listRes = listFiles(serverUrl, cookie, deviceId, volumeKey, parentPath, forceRefresh = true)
        val (existing, stale) = listRes.getOrElse { return Result.failure(it) }
        if (stale) {
            return Result.failure(IllegalStateException("Agent device is offline or stale"))
        }
        if (existing.any { it.isDir && it.name == folderName }) return Result.success(Unit)
        val created = createFolder(serverUrl, cookie, deviceId, volumeKey, parentPath, folderName)
        if (created.isFailure) {
            val msg = created.exceptionOrNull()?.message.orEmpty()
            if (msg.contains("already exists", ignoreCase = true) || msg.contains("exists", ignoreCase = true)) {
                return Result.success(Unit)
            }
        }
        return created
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
            val vrk = com.cloudora.client.crypto.E2eeCrypto.activeVrk
                ?: throw IllegalStateException("E2EE Vault locked: unlock your vault before creating folders")
            val cleanParent = parentPath.trim('/')
            val parentId = if (cleanParent.isBlank()) "root" else com.cloudora.client.crypto.E2eeCrypto.computeBlindIndex(vrk, cleanParent)
            val relPath = if (cleanParent.isBlank()) name else "$cleanParent/$name"
            val entryId = com.cloudora.client.crypto.E2eeCrypto.computeBlindIndex(vrk, relPath)
            val encryptedMeta = com.cloudora.client.crypto.E2eeCrypto.encryptMetadata(
                vrk = vrk,
                name = name,
                relativePath = relPath,
                parentPath = cleanParent,
                mimeCategory = "folder",
                size = 0L,
                modifiedAtIso = java.time.Instant.now().toString(),
                entryId = entryId,
            )
            val json = JSONObject().apply {
                put("deviceId", deviceId)
                put("volumeKey", volumeKey)
                put("parentId", parentId)
                put("entryId", entryId)
                put("encryptedMeta", encryptedMeta)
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
            val vrk = com.cloudora.client.crypto.E2eeCrypto.activeVrk
                ?: throw IllegalStateException("E2EE Vault locked")
            val cleanPath = path.trim('/')
            val entryId = com.cloudora.client.crypto.E2eeCrypto.computeBlindIndex(vrk, cleanPath)
            val parentPath = if (cleanPath.contains('/')) cleanPath.substringBeforeLast('/') else ""
            val newRel = if (parentPath.isBlank()) newName else "$parentPath/$newName"
            val encryptedMeta = com.cloudora.client.crypto.E2eeCrypto.encryptMetadata(
                vrk = vrk,
                name = newName,
                relativePath = newRel,
                parentPath = parentPath,
                mimeCategory = "file",
                size = 0L,
                modifiedAtIso = java.time.Instant.now().toString(),
                entryId = entryId,
            )
            val json = JSONObject().apply {
                put("deviceId", deviceId)
                put("volumeKey", volumeKey)
                put("entryId", entryId)
                put("encryptedMeta", encryptedMeta)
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
        entryId: String = "",
        encryptionVersion: String = "legacy",
    ): Result<Unit> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val resolvedEntryId = when {
                entryId.isNotBlank() -> entryId
                encryptionVersion != "e2ee-v1" -> path.trim('/')
                else -> {
                    val vrk = com.cloudora.client.crypto.E2eeCrypto.activeVrk
                        ?: throw IllegalStateException("E2EE Vault locked")
                    com.cloudora.client.crypto.E2eeCrypto.computeBlindIndex(vrk, path.trim('/'))
                }
            }
            val json = JSONObject().apply {
                put("deviceId", deviceId)
                put("volumeKey", volumeKey)
                put("entryId", resolvedEntryId)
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
            streamHttp.newCall(req).execute().use { resp ->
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
        entryId: String = "",
        encryptionVersion: String = "legacy",
    ): Result<ByteArray> {
        val base = serverUrl.trim().trimEnd('/')
        val url = if (encryptionVersion == "e2ee-v1" && entryId.isNotBlank()) {
            "$base/api/transfers/download?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}&fileId=${enc(entryId)}"
        } else {
            "$base/api/transfers/download?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}&path=${enc(path)}&preview=1"
        }
        return runCatching {
            val req = Request.Builder().url(url).header("Cookie", cookie).get().build()
            streamHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Preview failed (${resp.code})")
                val rawBytes = resp.body?.bytes() ?: ByteArray(0)
                if (resp.header("X-Cloudora-E2EE") == "e2ee-v1") {
                    val vrk = com.cloudora.client.crypto.E2eeCrypto.activeVrk
                        ?: throw IllegalStateException("E2EE Vault locked: unlock your vault to preview")
                    val fId = resp.header("X-Cloudora-File-Id").orEmpty().ifBlank { entryId }
                    val wFek = resp.header("X-Cloudora-Wrapped-Fek").orEmpty()
                    val sHdr = resp.header("X-Cloudora-Stream-Header").orEmpty()
                    val kVer = resp.header("X-Cloudora-Key-Version")?.toIntOrNull() ?: 1
                    com.cloudora.client.crypto.E2eeCrypto.decryptFileBytes(
                        vrk = vrk,
                        wrappedFekB64 = wFek,
                        streamHeaderB64 = sHdr,
                        fileId = fId,
                        keyVersion = kVer,
                        cipherBytes = rawBytes,
                    )
                } else {
                    rawBytes
                }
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
        entryId: String = "",
        encryptionVersion: String = "legacy",
    ): Result<Long> {
        val base = serverUrl.trim().trimEnd('/')
        val url = if (encryptionVersion == "e2ee-v1" && entryId.isNotBlank()) {
            "$base/api/transfers/download?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}&fileId=${enc(entryId)}"
        } else {
            "$base/api/transfers/download?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}&path=${enc(path)}"
        }
        return runCatching {
            val req = Request.Builder().url(url).header("Cookie", cookie).get().build()
            streamHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Download failed (${resp.code})")
                val body = resp.body ?: throw IllegalStateException("Empty body")
                if (resp.header("X-Cloudora-E2EE") == "e2ee-v1") {
                    val vrk = com.cloudora.client.crypto.E2eeCrypto.activeVrk
                        ?: throw IllegalStateException("E2EE Vault locked: unlock your vault to download")
                    val fId = resp.header("X-Cloudora-File-Id").orEmpty().ifBlank { entryId }
                    val wFek = resp.header("X-Cloudora-Wrapped-Fek").orEmpty()
                    val sHdr = resp.header("X-Cloudora-Stream-Header").orEmpty()
                    val kVer = resp.header("X-Cloudora-Key-Version")?.toIntOrNull() ?: 1
                    val decStream = com.cloudora.client.crypto.E2eeCrypto.DecryptStream(
                        vrk = vrk,
                        wrappedFekB64 = wFek,
                        streamHeaderB64 = sHdr,
                        fileId = fId,
                        keyVersion = kVer,
                    )
                    val encChunkSize = com.cloudora.client.crypto.E2eeCrypto.PLAIN_CHUNK_SIZE + 17
                    val buf = ByteArray(encChunkSize)
                    var chunkIdx = 0
                    var totalPlain = 0L
                    context.contentResolver.openOutputStream(destUri)?.use { out ->
                        body.byteStream().use { input ->
                            while (true) {
                                var readTotal = 0
                                while (readTotal < buf.size) {
                                    val n = input.read(buf, readTotal, buf.size - readTotal)
                                    if (n < 0) break
                                    readTotal += n
                                }
                                if (readTotal <= 0) break
                                val plain = decStream.decryptChunk(buf, readTotal, chunkIdx)
                                out.write(plain)
                                totalPlain += plain.size
                                chunkIdx++
                            }
                        }
                    } ?: throw IllegalStateException("Cannot write destination file")
                    return@use totalPlain
                }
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

    private fun computeUriSha256AndSize(context: Context, uri: Uri): Pair<String, Long> {
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        val buf = ByteArray(64 * 1024)
        context.contentResolver.openInputStream(uri)?.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
                count += n
            }
        } ?: throw IllegalStateException("Cannot read selected file")
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        return Pair(hex, count)
    }

    private fun skipFully(input: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val discard = ByteArray(64 * 1024)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val n = input.read(discard, 0, minOf(discard.size.toLong(), remaining).toInt())
                if (n < 0) break
                remaining -= n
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
        prefs: ClientPrefs? = null,
        onProgress: (uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Result<UploadOutcome> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        if (base.isBlank()) throw IllegalStateException("Server URL is not configured")
        if (deviceId.isBlank()) throw IllegalStateException("No target storage device selected")
        val safeName = fileName.ifBlank { "upload.bin" }
        val cleanVolume = volumeKey.ifBlank { "internal" }
        val cleanTargetDir = targetDir.trim('/')

        val (vrk, keyVersion) = prefs?.getVaultKey()
            ?: throw IllegalStateException("E2EE Vault locked: unlock or pair your vault key before uploading")

        val (fileSha256, measuredSize) = computeUriSha256AndSize(context, sourceUri)
        val resolvedTotalSize = if (measuredSize > 0L) measuredSize else totalSize.coerceAtLeast(0L)
        val fileId = com.cloudora.client.crypto.E2eeCrypto.toB64Url(
            com.cloudora.client.crypto.E2eeCrypto.randomBytes(16)
        )
        val fek = com.cloudora.client.crypto.E2eeCrypto.generateFileKey()
        val encStream = com.cloudora.client.crypto.E2eeCrypto.EncryptStream(fek, fileId, keyVersion)
        val parentId = if (cleanTargetDir.isBlank()) "root" else com.cloudora.client.crypto.E2eeCrypto.computeBlindIndex(vrk, cleanTargetDir)
        val relPath = if (cleanTargetDir.isBlank()) safeName else "$cleanTargetDir/$safeName"
        val mimeCat = inferCategory(safeName)
        val encryptedMeta = com.cloudora.client.crypto.E2eeCrypto.encryptMetadata(
            vrk = vrk,
            name = safeName,
            relativePath = relPath,
            parentPath = cleanTargetDir,
            mimeCategory = mimeCat,
            size = resolvedTotalSize,
            modifiedAtIso = java.time.Instant.now().toString(),
            entryId = fileId,
        )
        val wrappedFek = com.cloudora.client.crypto.E2eeCrypto.wrapFileKey(vrk, fek, fileId, keyVersion)
        val numChunks = if (resolvedTotalSize == 0L) 1L else (resolvedTotalSize + com.cloudora.client.crypto.E2eeCrypto.PLAIN_CHUNK_SIZE - 1) / com.cloudora.client.crypto.E2eeCrypto.PLAIN_CHUNK_SIZE
        val expectedCipherSize = resolvedTotalSize + numChunks * com.cloudora.client.crypto.E2eeCrypto.SECRETSTREAM_ABYTES

        val transferKey = prefs?.buildTransferKey(
            deviceId = deviceId,
            volumeKey = cleanVolume,
            targetDir = cleanTargetDir,
            fileName = safeName,
            totalSize = resolvedTotalSize,
            sourceUri = sourceUri.toString(),
        )
        val pending = transferKey?.let { prefs.getPendingUpload(it) }
            ?.takeIf { it.sha256.isBlank() || it.sha256.equals(fileSha256, ignoreCase = true) }

        var transferId = ""
        var serverOffset = 0L
        var chunkSize = 4 * 1024 * 1024

        fun callInit(usePending: PendingUploadRecord?): Triple<String, Long, Int> {
            val initJson = JSONObject().apply {
                put("deviceId", deviceId)
                put("volumeKey", cleanVolume)
                put("fileId", fileId)
                put("parentId", parentId)
                put("encryptionVersion", com.cloudora.client.crypto.E2eeCrypto.E2EE_VERSION)
                put("wrappedFek", wrappedFek)
                put("streamHeader", encStream.headerB64)
                put("encryptedMeta", encryptedMeta)
                put("keyVersion", keyVersion)
                put("totalSize", expectedCipherSize)
                if (usePending != null) {
                    put("transferId", usePending.transferId)
                    put("resume", true)
                }
            }
            val initReq = Request.Builder()
                .url("$base/api/transfers/upload/init")
                .header("Cookie", cookie)
                .post(initJson.toString().toRequestBody("application/json".toMediaType()))
                .build()

            return withNetworkRetry {
                http.newCall(initReq).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    val body = runCatching { JSONObject(raw.ifBlank { "{}" }) }.getOrNull() ?: JSONObject()
                    if (!resp.isSuccessful) {
                        throw IllegalStateException(body.optString("error", "Upload init failed (${resp.code})"))
                    }
                    Triple(
                        body.getString("transferId"),
                        body.optLong("offset", 0L).coerceIn(0L, resolvedTotalSize),
                        body.optInt("chunkSize", 4 * 1024 * 1024).coerceAtLeast(64 * 1024),
                    )
                }
            }
        }

        val initTriple = try {
            callInit(pending)
        } catch (err: Throwable) {
            if (pending != null) {
                if (transferKey != null && prefs != null) prefs.clearPendingUpload(transferKey)
                callInit(null)
            } else {
                throw err
            }
        }
        transferId = initTriple.first
        serverOffset = initTriple.second
        chunkSize = initTriple.third

        if (transferKey != null && prefs != null) {
            prefs.savePendingUpload(transferKey, PendingUploadRecord(transferId, serverOffset, fileSha256))
        }
        onProgress(serverOffset, resolvedTotalSize)

        val buffer = ByteArray(com.cloudora.client.crypto.E2eeCrypto.PLAIN_CHUNK_SIZE)
        var uploadedBytes = serverOffset
        context.contentResolver.openInputStream(sourceUri)?.use { input ->
            if (serverOffset > 0L) {
                skipFully(input, serverOffset)
            }
            var plainOffset = 0L
            var offset = serverOffset
            var chunkIdx = 0
            while (true) {
                var readTotal = 0
                while (readTotal < buffer.size) {
                    val n = input.read(buffer, readTotal, buffer.size - readTotal)
                    if (n < 0) break
                    readTotal += n
                }
                if (readTotal <= 0) break
                val isFinal = (plainOffset + readTotal) >= resolvedTotalSize
                val cipherBytes = encStream.encryptChunk(buffer, readTotal, chunkIdx, isFinal)

                val chunkUrl = "$base/api/transfers/upload/chunk?transferId=${enc(transferId)}&offset=$offset&chunkIndex=$chunkIdx"
                val chunkReq = Request.Builder()
                    .url(chunkUrl)
                    .header("Cookie", cookie)
                    .post(cipherBytes.toRequestBody("application/octet-stream".toMediaType(), 0, cipherBytes.size))
                    .build()
                var chunkErr: Throwable? = null
                for (attempt in 0..2) {
                    val ok = runCatching {
                        http.newCall(chunkReq).execute().use { resp ->
                            if (!resp.isSuccessful) {
                                val raw = resp.body?.string().orEmpty()
                                val errMsg = runCatching { JSONObject(raw).optString("error") }.getOrNull()
                                    ?.takeIf { it.isNotBlank() }
                                val msg = errMsg ?: "Chunk $chunkIdx failed (${resp.code})"
                                if (resp.code in 400..499) {
                                    throw IllegalStateException("NO_RETRY:$msg")
                                }
                                throw IllegalStateException(msg)
                            }
                        }
                    }
                    if (ok.isSuccess) {
                        chunkErr = null
                        break
                    }
                    val err = ok.exceptionOrNull()!!
                    val rawMsg = err.message.orEmpty()
                    if (rawMsg.startsWith("NO_RETRY:")) {
                        throw IllegalStateException(rawMsg.removePrefix("NO_RETRY:"))
                    }
                    chunkErr = err
                    if (attempt < 2) {
                        Thread.sleep(700L * (attempt + 1))
                    }
                }
                if (chunkErr != null) throw chunkErr
                plainOffset += readTotal
                offset += cipherBytes.size
                uploadedBytes = plainOffset
                chunkIdx++
                if (transferKey != null && prefs != null) {
                    prefs.savePendingUpload(transferKey, PendingUploadRecord(transferId, offset, fileSha256))
                }
                val effectiveTotal = maxOf(resolvedTotalSize, uploadedBytes)
                onProgress(uploadedBytes, effectiveTotal)
            }
        } ?: throw IllegalStateException("Cannot read selected file")

        val finishReq = Request.Builder()
            .url("$base/api/transfers/upload/finish")
            .header("Cookie", cookie)
            .post(JSONObject().put("transferId", transferId).toString().toRequestBody("application/json".toMediaType()))
            .build()
        withNetworkRetry {
            http.newCall(finishReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val raw = resp.body?.string().orEmpty()
                    val errMsg = runCatching { JSONObject(raw).optString("error") }.getOrNull()
                        ?.takeIf { it.isNotBlank() }
                    if (resp.code in 400..499 && transferKey != null && prefs != null) {
                        prefs.clearPendingUpload(transferKey)
                    }
                    throw IllegalStateException(errMsg ?: "Finish failed (${resp.code})")
                }
            }
        }
        if (mimeCat == "image") {
            runCatching {
                uploadEncryptedImageThumbnail(context, base, cookie, deviceId, cleanVolume, fileId, sourceUri, vrk)
            }
        }
        if (transferKey != null && prefs != null) {
            prefs.clearPendingUpload(transferKey)
            prefs.markFileCommitted(transferKey)
        }
        val finalTotal = maxOf(resolvedTotalSize, uploadedBytes)
        onProgress(finalTotal, finalTotal)
        UploadOutcome(resumedFromBytes = serverOffset, sha256 = fileSha256)
    }

    private fun inferCategory(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "avif" -> "image"
            "mp4", "mkv", "mov", "avi", "webm", "3gp", "m4v" -> "video"
            "mp3", "wav", "flac", "m4a", "ogg", "aac" -> "audio"
            "pdf" -> "pdf"
            "txt", "md", "csv", "json", "log", "xml" -> "text"
            "doc", "docx", "xls", "xlsx", "ppt", "pptx" -> "document"
            "zip", "rar", "7z", "tar", "gz" -> "archive"
            else -> "file"
        }
    }

    private fun uploadEncryptedImageThumbnail(
        context: Context,
        base: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        fileId: String,
        sourceUri: Uri,
        vrk: ByteArray,
    ) {
        val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(sourceUri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, opts)
        }
        var inSample = 1
        while (opts.outWidth / inSample > 480 || opts.outHeight / inSample > 480) {
            inSample *= 2
        }
        val decodeOpts = android.graphics.BitmapFactory.Options().apply { inSampleSize = inSample }
        val bmp = context.contentResolver.openInputStream(sourceUri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, decodeOpts)
        } ?: return
        val maxDim = 240
        val ratio = minOf(1f, maxDim.toFloat() / maxOf(bmp.width, bmp.height).coerceAtLeast(1))
        val nw = (bmp.width * ratio).toInt().coerceAtLeast(1)
        val nh = (bmp.height * ratio).toInt().coerceAtLeast(1)
        val scaled = android.graphics.Bitmap.createScaledBitmap(bmp, nw, nh, true)
        if (scaled != bmp) bmp.recycle()
        val baos = java.io.ByteArrayOutputStream()
        scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 72, baos)
        scaled.recycle()
        val encThumb = com.cloudora.client.crypto.E2eeCrypto.encryptThumbnail(vrk, baos.toByteArray(), fileId)
        val body = JSONObject().apply {
            put("deviceId", deviceId)
            put("volumeKey", volumeKey)
            put("entryId", fileId)
            put("encryptedThumb", encThumb)
        }
        val req = Request.Builder()
            .url("$base/api/files/thumbnail")
            .header("Cookie", cookie)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().close()
    }
}
