package com.cloudora.client

import android.content.Context
import android.net.Uri
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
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
    val storageBackend: String = "agent",
    val pinnedImportant: Boolean = false,
    val inDrive: Boolean = false,
    val inCloudCache: Boolean = false,
    val cloudCacheProvider: String = "",
    val deviceId: String = "",
    val mediaKind: String = "",
    val takenAt: String = "",
    val uploadedAt: String = "",
    val isFavorite: Boolean = false,
    val isArchived: Boolean = false,
    val isDeleted: Boolean = false,
    val isScreenshot: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val durationMs: Long = 0L,
    val cameraMake: String = "",
    val cameraModel: String = "",
    val gpsLat: Double? = null,
    val gpsLon: Double? = null,
    val locationLabel: String = "",
    val blurDataUrl: String = "",
    val hasVideoCache: Boolean = false,
    val videoCacheProvider: String = "",
    val onAgent: Boolean = true,
    val thumbPackDriveId: String = "",
    val thumbOffset: Long = 0L,
    val thumbLength: Long = 0L,
    val vaultId: String = "",
    val keyVersion: Int = 1,
    val vaultKeyVersion: Int = 1,
)

object CloudApiClient {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile
    var lanDiscoveryProvider: (() -> List<DiscoveredLanDevice>)? = null

    fun resolveHealthyServerUrl(primaryUrl: String, backupUrls: List<String>): String {
        val candidates = (listOf(primaryUrl) + backupUrls)
            .map { it.trim().trimEnd('/') }
            .filter { it.startsWith("http") }
            .distinct()
        for (base in candidates) {
            val ok = runCatching {
                val req = Request.Builder().url("$base/api/health").get().build()
                lanProbeHttp.newCall(req).execute().use { it.isSuccessful }
            }.getOrDefault(false)
            if (ok) return base
        }
        return primaryUrl.trim().trimEnd('/')
    }

    private val lanProbeHttp: OkHttpClient = OkHttpClient.Builder()
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
        .connectTimeout(350, TimeUnit.MILLISECONDS)
        .readTimeout(500, TimeUnit.MILLISECONDS)
        .build()

    // Dedicated HTTP/1.1 client for long-lived binary streams to avoid HTTP/2 RST_STREAM (INTERNAL_ERROR) on proxies
    val streamHttp: OkHttpClient = OkHttpClient.Builder()
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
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

    fun fetchGoogleLoginUrl(serverUrl: String, @Suppress("UNUSED_PARAMETER") loginHint: String = ""): Result<String> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val url = "$base/api/auth/google/url?platform=android&origin=${enc(base)}"
            val req = Request.Builder().url(url).get().build()
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string() ?: "{}"
                val json = runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject()
                if (!resp.isSuccessful) {
                    throw IllegalStateException(json.optString("error", "Google Sign-In unavailable (${resp.code})"))
                }
                val authUrl = json.optString("authUrl", "")
                if (authUrl.isBlank()) throw IllegalStateException("Server did not return a Google Sign-In URL")
                authUrl
            }
        }
    }

    fun exchangeGoogleLoginCode(serverUrl: String, code: String): Result<Pair<String, String>> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val body = JSONObject().apply { put("code", code.trim()) }
            val req = Request.Builder()
                .url("$base/api/auth/google/exchange")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string() ?: "{}"
                val json = runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject()
                if (!resp.isSuccessful) {
                    throw IllegalStateException(json.optString("error", "Google Sign-In exchange failed (${resp.code})"))
                }
                val cookie = resp.headers("Set-Cookie")
                    .firstOrNull { it.startsWith("cloudora.sid=") }
                    ?.substringBefore(";")
                    ?: throw IllegalStateException("Missing session cookie")
                val email = json.optJSONObject("user")?.optString("email", "") ?: ""
                Pair(cookie, email)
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

            // Also initialize e2ee-v3 hierarchy (ARK + 4 compartment Vault Keys + Argon2id password backup)
            // if the account does not already have one on the server.
            runCatching {
                val meta = fetchEncryptionMetadata(base, cookie).getOrNull()
                if (meta != null && !meta.optBoolean("initialized", false)) {
                    val userId = meta.optString("userId", "")
                    if (userId.isNotBlank()) {
                        val ark = com.cloudora.client.crypto.E2eeCrypto.randomBytes(32)
                        val recoverySecret = com.cloudora.client.crypto.E2eeCrypto.randomBytes(32)
                        val devId = prefs.getOrCreateClientV3DeviceIdentity()
                        val vaultsPayload = JSONArray()
                        val vaultKeysMap = mutableMapOf<String, Pair<ByteArray, Int>>()
                        for (vt in listOf("photos", "videos", "documents", "other")) {
                            val vId = com.cloudora.client.crypto.E2eeCrypto.defaultVaultIdForType(vt)
                            val vk = com.cloudora.client.crypto.E2eeCrypto.randomBytes(32)
                            val (wrappedVk, nonceVk) = com.cloudora.client.crypto.E2eeCrypto.wrapVaultKeyWithArk(ark, vk, userId, vId, 1)
                            vaultKeysMap[vId] = vk to 1
                            vaultsPayload.put(JSONObject().apply {
                                put("vaultId", vId)
                                put("vaultType", vt)
                                put("keyVersion", 1)
                                put("wrappedVaultKey", wrappedVk)
                                put("wrappingNonce", nonceVk)
                            })
                        }
                        val backupsArr = JSONArray().apply {
                            put(com.cloudora.client.crypto.E2eeCrypto.createArkRecoverySecretBackup(ark, recoverySecret, userId, 1))
                            put(com.cloudora.client.crypto.E2eeCrypto.createArkPasswordBackup(ark, recoveryPhrase, userId, 1))
                        }
                        val masterLock = if (recoveryPhrase.trim().length >= 12) {
                            runCatching {
                                com.cloudora.client.crypto.E2eeCrypto.createMasterRsaLock(
                                    masterPassword = recoveryPhrase,
                                    userId = userId,
                                    ark = ark,
                                    arkVersion = 1,
                                    vrk = vrk,
                                    vrkVersion = keyVersion,
                                )
                            }.getOrNull()
                        } else null
                        val v3InitBody = JSONObject().apply {
                            put("arkVersion", 1)
                            put("vaults", vaultsPayload)
                            put("recoveryBackups", backupsArr)
                            if (masterLock != null) put("masterLock", masterLock)
                            val rsaPub = runCatching { com.cloudora.client.crypto.KeystoreManager.getRsaPublicKeySpkiB64() }.getOrNull()
                            put("device", JSONObject().apply {
                                put("deviceId", devId.deviceId)
                                put("deviceName", deviceName.trim().ifBlank { "Android Client" })
                                put("platform", "android")
                                put("publicKeyBox", devId.boxPublicKey)
                                put("publicKeySign", devId.signPublicKey)
                                if (!rsaPub.isNullOrBlank()) {
                                    put("publicKeyRsa", rsaPub)
                                    put("keyWrapAlgorithm", "rsa-oaep-2048+x25519")
                                }
                                put("fingerprint", devId.fingerprint)
                                put("hardwareSecurityLevel", com.cloudora.client.crypto.KeystoreManager.hardwareSecurityLevel())
                            })
                        }
                        val v3Req = Request.Builder()
                            .url("$base/api/encryption/initialize")
                            .header("Cookie", cookie)
                            .post(v3InitBody.toString().toRequestBody("application/json".toMediaType()))
                            .build()
                        http.newCall(v3Req).execute().use { r ->
                            if (r.isSuccessful) {
                                prefs.saveV3Hierarchy(userId, ark, 1, vaultKeysMap)
                            }
                        }
                        ark.fill(0)
                        recoverySecret.fill(0)
                        vaultKeysMap.values.forEach { it.first.fill(0) }
                        devId.boxSecretKey.fill(0)
                    }
                }
            }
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
            // Also attempt e2ee-v3 unlock with the same input if configured as password or secret
            if (recoverArkHierarchy(prefs, base, cookie, password = recoveryPhrase).isFailure) {
                recoverArkHierarchy(prefs, base, cookie, recoverySecretB64 = recoveryPhrase)
            }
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

    fun approveDevice(serverUrl: String, cookie: String, deviceId: String): Result<Unit> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val empty = "{}".toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url("$base/api/devices/${enc(deviceId)}/approve").header("Cookie", cookie).post(empty).build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val body = JSONObject(resp.body?.string() ?: "{}")
                    throw IllegalStateException(body.optString("error", "Approve failed (${resp.code})"))
                }
            }
        }
    }

    fun revokeDevice(serverUrl: String, cookie: String, deviceId: String): Result<Unit> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val empty = "{}".toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url("$base/api/devices/${enc(deviceId)}/revoke").header("Cookie", cookie).post(empty).build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val body = JSONObject(resp.body?.string() ?: "{}")
                    throw IllegalStateException(body.optString("error", "Revoke failed (${resp.code})"))
                }
            }
        }
    }

    fun deleteDevice(serverUrl: String, cookie: String, deviceId: String): Result<Unit> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val req = Request.Builder().url("$base/api/devices/${enc(deviceId)}").header("Cookie", cookie).delete().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val body = JSONObject(resp.body?.string() ?: "{}")
                    throw IllegalStateException(body.optString("error", "Delete failed (${resp.code})"))
                }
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
                            if ((encVer == "e2ee-v1" || encVer == "e2ee-v2" || encVer == "e2ee-v3") && encMeta.isNotBlank() && entryId.isNotBlank() && vrk != null) {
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
                                        size = meta.optLong("size", e.optLong("plainSize", e.optLong("size", 0L))),
                                        modifiedAt = meta.optString("modifiedAt", e.optString("modifiedAt", "")),
                                        mimeCategory = resolvedCat,
                                        entryId = entryId,
                                        encryptionVersion = encVer,
                                        storageBackend = e.optString("storageBackend", "agent"),
                                        pinnedImportant = e.optBoolean("pinnedImportant", false),
                                        inDrive = e.optBoolean("inDrive", false),
                                        inCloudCache = e.optBoolean("inCloudCache", false),
                                        cloudCacheProvider = if (e.isNull("cloudCacheProvider")) "" else e.optString("cloudCacheProvider", ""),
                                        thumbPackDriveId = if (e.isNull("thumbPackDriveId")) "" else e.optString("thumbPackDriveId", ""),
                                        thumbOffset = e.optLong("thumbOffset", 0L),
                                        thumbLength = e.optLong("thumbLength", 0L),
                                        vaultId = if (e.isNull("vaultId")) "" else e.optString("vaultId", ""),
                                        keyVersion = e.optInt("keyVersion", 1),
                                        vaultKeyVersion = e.optInt("vaultKeyVersion", e.optInt("keyVersion", 1)),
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
            val (entries, _) = listFiles(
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
        val existing = listRes.getOrNull()?.first.orEmpty()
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
                encryptionVersion !in setOf("e2ee-v1", "e2ee-v2", "e2ee-v3") -> path.trim('/')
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
            listEtagCache.clear()
        }
    }

    fun deleteEntriesBatch(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        entries: List<RemoteEntryDto>,
    ): Result<Int> {
        val base = serverUrl.trim().trimEnd('/')
        if (entries.isEmpty()) return Result.success(0)
        return runCatching {
            var totalDeleted = 0
            for (chunk in entries.chunked(2000)) {
                val arr = JSONArray()
                for (item in chunk) {
                    val obj = JSONObject()
                    val resolvedId = when {
                        item.entryId.isNotBlank() -> item.entryId
                        item.encryptionVersion !in setOf("e2ee-v1", "e2ee-v2", "e2ee-v3") -> item.relativePath.trim('/')
                        else -> {
                            val vrk = com.cloudora.client.crypto.E2eeCrypto.activeVrk
                                ?: throw IllegalStateException("E2EE Vault locked")
                            com.cloudora.client.crypto.E2eeCrypto.computeBlindIndex(vrk, item.relativePath.trim('/'))
                        }
                    }
                    if (resolvedId.isNotBlank() && item.entryId.isNotBlank()) {
                        obj.put("entryId", resolvedId)
                    } else if (item.encryptionVersion in setOf("e2ee-v1", "e2ee-v2", "e2ee-v3")) {
                        obj.put("entryId", resolvedId)
                    } else {
                        obj.put("path", resolvedId)
                    }
                    arr.put(obj)
                }
                val body = JSONObject().apply {
                    put("deviceId", deviceId)
                    put("volumeKey", volumeKey)
                    put("items", arr)
                }
                val req = Request.Builder()
                    .url("$base/api/files/delete-batch")
                    .header("Cookie", cookie)
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) throw IllegalStateException("Batch delete failed (${resp.code})")
                    totalDeleted += JSONObject(raw.ifBlank { "{}" }).optInt("deletedCount", chunk.size)
                }
            }
            listEtagCache.clear()
            totalDeleted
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

    fun fetchB2StreamPlan(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        fileId: String,
        quality: String = "standard",
    ): JSONObject {
        val base = serverUrl.trim().trimEnd('/')
        val url = "$base/api/transfers/video-cache/stream-plan?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}&fileId=${enc(fileId)}&quality=${enc(quality)}"
        val req = Request.Builder().url(url).header("Cookie", cookie).get().build()
        return http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            val j = JSONObject(raw)
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Stream plan failed (${resp.code})"))
            j
        }
    }

    fun notifyB2StageDone(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        fileId: String,
    ) {
        val base = serverUrl.trim().trimEnd('/')
        val payload = JSONObject().apply {
            put("deviceId", deviceId)
            put("volumeKey", volumeKey)
            put("fileId", fileId)
        }
        val req = Request.Builder()
            .url("$base/api/transfers/video-cache/stage-done")
            .header("Cookie", cookie)
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()
        runCatching { http.newCall(req).execute().close() }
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

    private fun uploadVideoHeadTailBundle(
        base: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        fileId: String,
        items: List<Pair<Int, ByteArray>>,
        headChunkCount: Int,
        tailChunkIndex: Int,
        isPreview: Boolean = false,
        isPartialPreview: Boolean = false,
    ) {
        val htBaos = java.io.ByteArrayOutputStream()
        val dos = java.io.DataOutputStream(htBaos)
        dos.writeInt(items.size)
        for ((idx, bytes) in items) {
            dos.writeInt(idx)
            dos.writeInt(bytes.size)
            dos.write(bytes)
        }
        dos.flush()
        val htBytes = htBaos.toByteArray()

        val htInitReq = Request.Builder()
            .url("$base/api/transfers/video-cache/headtail-init")
            .header("Cookie", cookie)
            .post(
                JSONObject().apply {
                    put("deviceId", deviceId)
                    put("volumeKey", volumeKey)
                    put("fileId", fileId)
                    put("headTailSize", htBytes.size)
                }.toString().toRequestBody("application/json".toMediaType())
            )
            .build()
        val initJson = http.newCall(htInitReq).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "HeadTail init failed"))
            j
        }
        if (initJson.optBoolean("alreadyExists", false)) return

        val prov = initJson.optString("provider", "")
        if (prov == "gdrive") {
            val sessionUri = initJson.optString("sessionUri", "").ifBlank { initJson.optString("uploadUrl", "") }
            val accId = initJson.optString("accountId", "")
            var dFileId = initJson.optString("driveFileId", "")
            if (sessionUri.isNotBlank() && accId.isNotBlank()) {
                val tot = htBytes.size
                val putReq = Request.Builder()
                    .url(sessionUri)
                    .header("Content-Type", "application/octet-stream")
                    .apply { if (tot > 0) header("Content-Range", "bytes 0-${tot - 1}/$tot") }
                    .put(htBytes.toRequestBody("application/octet-stream".toMediaType()))
                    .build()
                val uploadedId = streamHttp.newCall(putReq).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("Drive HeadTail PUT failed (${resp.code})")
                    JSONObject(resp.body?.string() ?: "{}").optString("id", "")
                }
                if (uploadedId.isNotBlank()) dFileId = uploadedId
                if (dFileId.isBlank()) throw IllegalStateException("Missing Drive file ID for video cache")
                val compReq = Request.Builder()
                    .url("$base/api/transfers/video-cache/headtail-complete")
                    .header("Cookie", cookie)
                    .post(
                        JSONObject().apply {
                            put("deviceId", deviceId)
                            put("volumeKey", volumeKey)
                            put("fileId", fileId)
                            put("provider", "gdrive")
                            put("driveAccountId", accId)
                            put("driveFileId", dFileId)
                            put("headSize", htBytes.size)
                            put("headChunkCount", headChunkCount)
                            put("tailChunkIndex", tailChunkIndex)
                            put("isPreview", isPreview)
                            put("isPartialPreview", isPartialPreview)
                        }.toString().toRequestBody("application/json".toMediaType())
                    )
                    .build()
                http.newCall(compReq).execute().use { compResp ->
                    if (!compResp.isSuccessful) {
                        throw IllegalStateException("Drive video cache complete failed (${compResp.code})")
                    }
                }
            }
            return
        }

        val headKey = initJson.optString("headKey", "")
        val headPutUrl = initJson.optString("uploadUrl", "")
        if (headPutUrl.isNotBlank() && headKey.isNotBlank()) {
            val putHtReq = Request.Builder()
                .url(headPutUrl)
                .put(htBytes.toRequestBody("application/octet-stream".toMediaType()))
                .build()
            streamHttp.newCall(putHtReq).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("HeadTail PUT failed (${resp.code})")
            }
            val htCompReq = Request.Builder()
                .url("$base/api/transfers/video-cache/headtail-complete")
                .header("Cookie", cookie)
                .post(
                    JSONObject().apply {
                        put("deviceId", deviceId)
                        put("volumeKey", volumeKey)
                        put("fileId", fileId)
                        put("provider", prov.ifBlank { "b2_emergency" })
                        put("headKey", headKey)
                        put("headSize", htBytes.size)
                        put("headChunkCount", headChunkCount)
                        put("tailChunkIndex", tailChunkIndex)
                        put("isPreview", isPreview)
                        put("isPartialPreview", isPartialPreview)
                    }.toString().toRequestBody("application/json".toMediaType())
                )
                .build()
            http.newCall(htCompReq).execute().use { compResp ->
                if (!compResp.isSuccessful) {
                    throw IllegalStateException("Video cache complete failed (${compResp.code})")
                }
            }
        }
    }

    private fun uploadBestVideoCacheForUri(
        context: Context,
        base: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        fileId: String,
        sourceUri: Uri,
        fek: ByteArray,
        keyVersion: Int,
        plainChunkSize: Int,
        keepFullOriginalChunks: Boolean,
        headChunks: List<Pair<Int, ByteArray>>,
        tailChunk: Pair<Int, ByteArray>?,
    ) {
        val vcStatus = getB2Status(base, cookie)
        if (!vcStatus.first || headChunks.isEmpty()) return
        runCatching {
            val previewTmp = java.io.File(context.cacheDir, "prev_${fileId}.mp4")
            var uploadIsPreview = false
            var previewChunkCount = 0
            val durationMs = com.cloudora.client.crypto.VideoTranscoder.getVideoDurationMs(context, sourceUri)
            val clipPartial = durationMs > com.cloudora.client.crypto.VideoTranscoder.PREVIEW_CLIP_DURATION_MS
            val clipMs = if (clipPartial) com.cloudora.client.crypto.VideoTranscoder.PREVIEW_CLIP_DURATION_MS else 0L
            val items: List<Pair<Int, ByteArray>> = try {
                val transcoded = com.cloudora.client.crypto.VideoTranscoder.transcodeTo360p(
                    context = context,
                    sourceUri = sourceUri,
                    outFile = previewTmp,
                    maxDurationMs = clipMs,
                )
                if (transcoded && previewTmp.length() > 0L) {
                    val list = mutableListOf<Pair<Int, ByteArray>>()
                    val pBuf = ByteArray(plainChunkSize)
                    var pIdx = 0
                    previewTmp.inputStream().use { pIn ->
                        while (true) {
                            var rTotal = 0
                            while (rTotal < pBuf.size) {
                                val n = pIn.read(pBuf, rTotal, pBuf.size - rTotal)
                                if (n < 0) break
                                rTotal += n
                            }
                            if (rTotal <= 0) break
                            val ct = com.cloudora.client.crypto.E2eeCrypto.encryptV2Chunk(
                                fek = fek,
                                fileId = "prev_$fileId",
                                keyVersion = keyVersion,
                                chunkIndex = pIdx,
                                plain = pBuf,
                                plainLen = rTotal,
                            )
                            list.add(pIdx to ct)
                            pIdx++
                        }
                    }
                    uploadIsPreview = list.isNotEmpty()
                    previewChunkCount = list.size
                    list
                } else {
                    mutableListOf<Pair<Int, ByteArray>>().apply {
                        addAll(headChunks)
                        tailChunk?.let { add(it) }
                    }
                }
            } finally {
                runCatching { previewTmp.delete() }
            }
            val fullFallback = !uploadIsPreview && keepFullOriginalChunks && tailChunk == null
            uploadVideoHeadTailBundle(
                base = base,
                cookie = cookie,
                deviceId = deviceId,
                volumeKey = volumeKey,
                fileId = fileId,
                items = items,
                headChunkCount = if (uploadIsPreview) previewChunkCount else headChunks.size,
                tailChunkIndex = if (uploadIsPreview || fullFallback) -1 else (tailChunk?.first ?: -1),
                isPreview = uploadIsPreview,
                isPartialPreview = if (uploadIsPreview) clipPartial else !fullFallback,
            )
        }
    }

    fun getB2Status(serverUrl: String, cookie: String): Triple<Boolean, Long, Long> {
        val base = serverUrl.trim().trimEnd('/')
        val req = Request.Builder().url("$base/api/transfers/video-cache/status").header("Cookie", cookie).get().build()
        return runCatching {
            http.newCall(req).execute().use { resp ->
                val j = JSONObject(resp.body?.string() ?: "{}")
                Triple(
                    j.optBoolean("enabled", false) && j.optBoolean("videoCacheAllowed", false),
                    j.optLong("usedBytes", 0L),
                    j.optLong("quotaBytes", 0L)
                )
            }
        }.getOrElse { Triple(false, 0L, 0L) }
    }

    fun fetchB2DownloadInfo(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        fileId: String,
    ): JSONObject {
        val base = serverUrl.trim().trimEnd('/')
        val url = "$base/api/transfers/b2/download-url?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}&fileId=${enc(fileId)}"
        val req = Request.Builder().url(url).header("Cookie", cookie).get().build()
        return http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            val j = JSONObject(raw)
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "B2 download URL failed (${resp.code})"))
            j
        }
    }

    private fun tryDecryptV2Bytes(
        rawBytes: ByteArray,
        fek: ByteArray,
        fId: String,
        keyVersions: List<Int>,
        frameSizes: List<Int>,
    ): ByteArray? {
        val overhead = com.cloudora.client.crypto.E2eeCrypto.V2_CIPHER_CHUNK_SIZE - (1024 * 1024)
        for (kv in keyVersions) {
            for (plainSize in frameSizes) {
                if (plainSize <= 0) continue
                val maxChunk = plainSize + overhead
                val attempt = runCatching {
                    val out = java.io.ByteArrayOutputStream()
                    var off = 0
                    var idx = 0
                    while (off < rawBytes.size) {
                        val end = minOf(rawBytes.size, off + maxChunk)
                        val pt = com.cloudora.client.crypto.E2eeCrypto.decryptV2Chunk(
                            fek, fId, kv, idx, rawBytes.copyOfRange(off, end)
                        )
                        out.write(pt)
                        off = end
                        idx++
                    }
                    out.toByteArray()
                }.getOrNull()
                if (attempt != null) return attempt
            }
        }
        return null
    }

    private fun decryptFetchedE2eeBytes(
        rawBytes: ByteArray,
        e2eeVer: String,
        fId: String,
        wFek: String,
        sHdr: String,
        kVer: Int,
        vId: String,
        wrapNonce: String,
        vkVer: Int,
        frameSize: Int = 0,
    ): ByteArray {
        if (e2eeVer !in setOf("e2ee-v1", "e2ee-v2", "e2ee-v3")) return rawBytes
        val fek = com.cloudora.client.crypto.E2eeCrypto.resolveEntryFek(wFek, fId, kVer, e2eeVer, vId, wrapNonce, vkVer)
        val kvCandidates = listOf(kVer, vkVer, 1).distinct()
        val v2FrameCandidates = listOf(1024 * 1024, frameSize, com.cloudora.client.crypto.E2eeCrypto.PLAIN_CHUNK_SIZE).filter { it > 0 }.distinct()
        val streamFrameCandidates = listOf(frameSize, com.cloudora.client.crypto.E2eeCrypto.PLAIN_CHUNK_SIZE, 1024 * 1024).filter { it > 0 }.distinct()
        try {
            if (e2eeVer == "e2ee-v2" || (e2eeVer == "e2ee-v3" && sHdr.isBlank())) {
                tryDecryptV2Bytes(rawBytes, fek, fId, kvCandidates, v2FrameCandidates)?.let { return it }
            }
            if (sHdr.isNotBlank()) {
                for (kv in kvCandidates) {
                    for (fs in streamFrameCandidates) {
                        val ss = runCatching {
                            com.cloudora.client.crypto.E2eeCrypto.decryptFileBytesWithFek(
                                fek = fek,
                                streamHeaderB64 = sHdr,
                                fileId = fId,
                                keyVersion = kv,
                                cipherBytes = rawBytes,
                                framePlainSize = fs,
                            )
                        }.getOrNull()
                        if (ss != null) return ss
                    }
                }
            }
            if (e2eeVer != "e2ee-v2" && sHdr.isNotBlank()) {
                tryDecryptV2Bytes(rawBytes, fek, fId, kvCandidates, v2FrameCandidates)?.let { return it }
            }
            throw IllegalStateException("Ciphertext cannot be decrypted using active vault keys")
        } finally {
            fek.fill(0)
        }
    }

    internal data class DirectCloudTicket(
        val plan: JSONObject,
        val mode: String,
        val downloadUrl: String,
        val accessToken: String,
    )

    private fun postResolveSource(
        base: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        entryId: String,
        skipCloudCache: Boolean = false,
    ): JSONObject? {
        val resReq = Request.Builder()
            .url("$base/api/transfers/resolve-source")
            .header("Cookie", cookie)
            .post(
                JSONObject().apply {
                    put("deviceId", deviceId)
                    put("volumeKey", volumeKey)
                    put("fileId", entryId)
                    if (skipCloudCache) put("skipCloudCache", true)
                }.toString().toRequestBody("application/json".toMediaType())
            )
            .build()
        return http.newCall(resReq).execute().use { r ->
            if (r.isSuccessful) JSONObject(r.body?.string() ?: "{}") else null
        }
    }

    private val inFlightStageTickets = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<DirectCloudTicket?>>()

    internal fun triggerBackgroundAgentRetrieveStage(
        base: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        entryId: String,
    ) {
        if (base.isBlank() || deviceId.isBlank() || entryId.isBlank()) return
        runCatching {
            val req = Request.Builder()
                .url("$base/api/transfers/on-demand-stage")
                .header("Cookie", cookie)
                .post(
                    JSONObject().apply {
                        put("deviceId", deviceId)
                        put("volumeKey", volumeKey.ifBlank { "internal" })
                        put("fileId", entryId)
                        put("purpose", "agent_retrieve")
                    }.toString().toRequestBody("application/json".toMediaType())
                )
                .build()
            http.newCall(req).execute().close()
        }
    }

    internal fun resolveOrStageDirectDownload(
        base: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        entryId: String,
        shouldCancel: () -> Boolean = { false },
        maxWaitAttempts: Int = 60,
        skipCloudCache: Boolean = false,
        forceRestage: Boolean = false,
        onDiagnostic: ((String) -> Unit)? = null,
    ): DirectCloudTicket? {
        val flightKey = "$deviceId:$volumeKey:$entryId:$forceRestage"
        val existing = inFlightStageTickets[flightKey]
        if (existing != null && !shouldCancel()) {
            return runCatching { existing.get() }.getOrNull()
        }
        val myFuture = java.util.concurrent.CompletableFuture<DirectCloudTicket?>()
        val raced = inFlightStageTickets.putIfAbsent(flightKey, myFuture)
        if (raced != null && !shouldCancel()) {
            return runCatching { raced.get() }.getOrNull()
        }
        try {
            val resolved = resolveOrStageDirectDownloadInternal(
                base = base,
                cookie = cookie,
                deviceId = deviceId,
                volumeKey = volumeKey,
                entryId = entryId,
                shouldCancel = shouldCancel,
                maxWaitAttempts = maxWaitAttempts,
                skipCloudCache = skipCloudCache,
                forceRestage = forceRestage,
                onDiagnostic = onDiagnostic,
            )
            myFuture.complete(resolved)
            return resolved
        } catch (t: Throwable) {
            myFuture.completeExceptionally(t)
            throw t
        } finally {
            inFlightStageTickets.remove(flightKey, myFuture)
        }
    }

    private fun resolveOrStageDirectDownloadInternal(
        base: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        entryId: String,
        shouldCancel: () -> Boolean,
        maxWaitAttempts: Int,
        skipCloudCache: Boolean,
        forceRestage: Boolean,
        onDiagnostic: ((String) -> Unit)?,
    ): DirectCloudTicket? {
        val plan = postResolveSource(base, cookie, deviceId, volumeKey, entryId, skipCloudCache = skipCloudCache) ?: run {
            onDiagnostic?.invoke("Source resolve failed or unreachable")
            return null
        }
        val pMode = plan.optString("mode", "")
        val pUrl = plan.optString("downloadUrl", "")
        val pToken = plan.optString("accessToken", "")
        if (pUrl.isNotBlank() && (pMode == "s3_direct" || (pMode == "gdrive_direct" && pToken.isNotBlank()))) {
            return DirectCloudTicket(plan, pMode, pUrl, pToken)
        }
        if (pMode == "offline_unavail") {
            onDiagnostic?.invoke(plan.optString("message", "Agent offline and file not in Cloud cache"))
            return null
        }
        if (pMode == "agent_online" && !skipCloudCache) {
            val dUrl = plan.optString("directUrl", "").trim().trimEnd('/').takeIf { !it.equals("null", ignoreCase = true) }.orEmpty()
            val dTok = plan.optString("directToken", "").trim().takeIf { !it.equals("null", ignoreCase = true) }.orEmpty()
            if (dTok.isNotBlank()) {
                val tsIp = plan.optString("tailscaleIp", "").trim().takeIf { !it.equals("null", ignoreCase = true) }.orEmpty()
                val nsdUrls = lanDiscoveryProvider?.invoke().orEmpty()
                    .filter { it.deviceId == deviceId || it.deviceId.isBlank() || it.host.isNotBlank() }
                    .map { it.baseUrl }
                val candidates = buildList {
                    if (dUrl.isNotBlank()) add(dUrl)
                    addAll(nsdUrls)
                    if (tsIp.isNotBlank()) add("http://$tsIp:8765")
                    add("http://192.168.49.1:8765")
                }.distinct()
                val reachableBase = candidates.firstOrNull { candidate ->
                    val t0Ns = System.nanoTime()
                    val ok = runCatching {
                        val pingReq = Request.Builder().url("$candidate/direct/ping").get().build()
                        lanProbeHttp.newCall(pingReq).execute().use { it.isSuccessful }
                    }.getOrDefault(false)
                    val dtMs = (System.nanoTime() - t0Ns) / 1_000_000L
                    TransferDiagnosticsLog.record(
                        mode = "lan_probe",
                        target = candidate,
                        durationMs = dtMs,
                        ok = ok,
                        detail = if (ok) "Reachable" else "Unreachable / timeout",
                    )
                    ok
                }
                if (reachableBase != null) {
                    if (plan.optBoolean("canStageToDrive", false)) {
                        val plainSz = plan.optLong("plainSize", 0L)
                        Thread {
                            runCatching {
                                // Prevent background Drive upload from competing with initial video playback
                                if (plainSz > 10L * 1024L * 1024L) {
                                    Thread.sleep(20_000L)
                                }
                                val bgStageReq = Request.Builder()
                                    .url("$base/api/transfers/on-demand-stage")
                                    .header("Cookie", cookie)
                                    .post(
                                        JSONObject().apply {
                                            put("deviceId", deviceId)
                                            put("volumeKey", volumeKey)
                                            put("fileId", entryId)
                                            put("purpose", "agent_retrieve")
                                        }.toString().toRequestBody("application/json".toMediaType())
                                    )
                                    .build()
                                http.newCall(bgStageReq).execute().close()
                            }
                        }.start()
                    }
                    return DirectCloudTicket(
                        plan = plan,
                        mode = "agent_lan_direct",
                        downloadUrl = "$reachableBase/direct/file?fileId=${enc(entryId)}&volumeKey=${enc(volumeKey)}&token=${enc(dTok)}",
                        accessToken = "",
                    )
                }
            }
        }
        if (pMode == "agent_online" && !plan.optBoolean("canStageToDrive", false)) {
            onDiagnostic?.invoke("Cloud storage unavailable or full for staging — trying Agent WS relay")
            return null
        }
        if (pMode == "agent_online" && plan.optBoolean("canStageToDrive", false) && !shouldCancel()) {
            val stageInitReq = Request.Builder()
                .url("$base/api/transfers/on-demand-stage")
                .header("Cookie", cookie)
                .post(
                    JSONObject().apply {
                        put("deviceId", deviceId)
                        put("volumeKey", volumeKey)
                        put("fileId", entryId)
                        put("purpose", "agent_retrieve")
                        if (forceRestage) {
                            put("forceRestage", true)
                            put("missingOnCloud", true)
                        }
                    }.toString().toRequestBody("application/json".toMediaType())
                )
                .build()
            val initJson = runCatching {
                http.newCall(stageInitReq).execute().use { r ->
                    val raw = r.body?.string() ?: "{}"
                    if (r.isSuccessful) JSONObject(raw) else {
                        onDiagnostic?.invoke(formatHttpDiagnostic("Cloud Stage Init", r.code, raw))
                        null
                    }
                }
            }.getOrElse {
                onDiagnostic?.invoke("Cloud stage request failed: ${it.message ?: "network error"}")
                null
            } ?: return null
            if (initJson.optBoolean("alreadyReady", false)) {
                val iUrl = initJson.optString("downloadUrl", "")
                val iTok = initJson.optString("accessToken", "")
                val iMode = initJson.optString("mode", "gdrive_direct")
                if (iUrl.isNotBlank() && (iMode == "s3_direct" || iTok.isNotBlank())) {
                    return DirectCloudTicket(plan, iMode, iUrl, iTok)
                }
            }
            if (initJson.optBoolean("isSegmentedWindow", false)) {
                onDiagnostic?.invoke("File exceeds full cloud slot (segmented window)")
                return null
            }
            val requestId = initJson.optString("requestId", "")
            val delaysMs = longArrayOf(150L, 200L, 300L, 450L, 700L, 900L)
            for (attempt in 0 until maxWaitAttempts) {
                if (shouldCancel()) return null
                val waitMs = delaysMs[minOf(attempt, delaysMs.lastIndex)]
                Thread.sleep(waitMs)
                if (shouldCancel()) return null
                if (requestId.isNotBlank()) {
                    val stJson = runCatching {
                        val stReq = Request.Builder()
                            .url("$base/api/transfers/on-demand-status?requestId=${enc(requestId)}")
                            .header("Cookie", cookie)
                            .get()
                            .build()
                        http.newCall(stReq).execute().use { r ->
                            if (r.isSuccessful) JSONObject(r.body?.string() ?: "{}") else null
                        }
                    }.getOrNull()
                    val stStatus = stJson?.optString("status", "").orEmpty()
                    if (stStatus == "error") {
                        onDiagnostic?.invoke("[Agent Stage Error] ${stJson?.optString("error", "Upload to Cloud failed")}")
                        return null
                    }
                    if (stStatus == "ready" && stJson != null) {
                        val sUrl = stJson.optString("downloadUrl", "")
                        val sTok = stJson.optString("accessToken", "")
                        val sMode = stJson.optString("mode", "gdrive_direct")
                        if (sUrl.isNotBlank() && (sMode == "s3_direct" || sTok.isNotBlank())) {
                            val hasEnvelope = stJson.optString("wrappedFek", "").isNotBlank() || stJson.optString("encryptionVersion", "").isNotBlank()
                            val readyPlan = if (hasEnvelope) {
                                JSONObject(plan.toString()).apply {
                                    for (k in listOf("encryptionVersion", "wrappedFek", "keyVersion", "vaultId", "keyWrapNonce", "vaultKeyVersion", "frameSize", "streamHeader")) {
                                        if (stJson.has(k)) put(k, stJson.get(k))
                                    }
                                }
                            } else {
                                runCatching { postResolveSource(base, cookie, deviceId, volumeKey, entryId) }.getOrNull() ?: plan
                            }
                            return DirectCloudTicket(readyPlan, sMode, sUrl, sTok)
                        }
                    }
                } else {
                    val pollJson = runCatching {
                        postResolveSource(base, cookie, deviceId, volumeKey, entryId)
                    }.getOrNull()
                    val pollMode = pollJson?.optString("mode", "").orEmpty()
                    if (pollMode == "gdrive_direct" || pollMode == "s3_direct") {
                        val dUrl = pollJson?.optString("downloadUrl", "").orEmpty()
                        val dTok = pollJson?.optString("accessToken", "").orEmpty()
                        if (dUrl.isNotBlank() && (pollMode == "s3_direct" || dTok.isNotBlank())) {
                            return DirectCloudTicket(pollJson!!, pollMode, dUrl, dTok)
                        }
                    }
                }
            }
            onDiagnostic?.invoke("[Cloud Stage Timeout (${maxWaitAttempts}s)] Agent did not finish cloud push in time")
        }
        return null
    }

    private fun formatHttpDiagnostic(prefix: String, code: Int, bodyStr: String): String {
        val j = runCatching { JSONObject(bodyStr) }.getOrNull()
        val srvCode = j?.optString("code", "").orEmpty()
        val srvMsg = j?.optString("error", "").orEmpty()
        val tag = when {
            srvCode == "DEVICE_NOT_CONNECTED" -> "Agent Offline ($code)"
            srvCode == "DEVICE_HEARTBEAT_TIMEOUT" -> "Agent Heartbeat Lost ($code)"
            srvCode == "INSUFFICIENT_CLOUD_STORAGE" || code == 507 -> "Cloud Role Full ($code)"
            srvCode == "SOURCE_FILE_NOT_FOUND" || code == 404 -> "File Missing on Agent ($code)"
            srvCode == "TRANSFER_TIMEOUT" || code == 504 -> "Transfer Timed Out ($code)"
            code == 401 -> "Session Expired ($code)"
            code == 403 -> "Access Denied ($code)"
            code == 503 -> "Device/Cloud Unavailable ($code)"
            else -> "$prefix ($code)"
        }
        return if (srvMsg.isNotBlank()) "[$tag] $srvMsg" else "[$tag]"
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
        var cloudDiagnostic: String? = null
        if (encryptionVersion != "legacy" && entryId.isNotBlank()) {
            val fetchPreviewFromTicket: (DirectCloudTicket) -> ByteArray = { t ->
                val dReq = Request.Builder()
                    .url(t.downloadUrl)
                    .apply { if (t.accessToken.isNotBlank()) header("Authorization", "Bearer ${t.accessToken}") }
                    .get()
                    .build()
                val rawBytes = streamHttp.newCall(dReq).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val errRaw = runCatching { resp.body?.string() }.getOrNull().orEmpty()
                        throw IllegalStateException(formatHttpDiagnostic("Cloud Preview Failed (${t.mode})", resp.code, errRaw))
                    }
                    resp.body?.bytes() ?: ByteArray(0)
                }
                val encVer = t.plan.optString("encryptionVersion", encryptionVersion)
                val kVer = t.plan.optInt("keyVersion", 1)
                decryptFetchedE2eeBytes(
                    rawBytes = rawBytes,
                    e2eeVer = encVer,
                    fId = entryId,
                    wFek = t.plan.optString("wrappedFek", ""),
                    sHdr = t.plan.optString("streamHeader", ""),
                    kVer = kVer,
                    vId = t.plan.optString("vaultId", ""),
                    wrapNonce = t.plan.optString("keyWrapNonce", ""),
                    vkVer = t.plan.optInt("vaultKeyVersion", kVer),
                    frameSize = t.plan.optInt("frameSize", 0),
                )
            }
            val resolvedRes = runCatching {
                val ticket = resolveOrStageDirectDownload(
                    base = base,
                    cookie = cookie,
                    deviceId = deviceId,
                    volumeKey = volumeKey,
                    entryId = entryId,
                    maxWaitAttempts = 60,
                    onDiagnostic = { diag -> cloudDiagnostic = diag },
                ) ?: return@runCatching null
                runCatching { fetchPreviewFromTicket(ticket) }.getOrElse { firstErr ->
                    val errMsg = firstErr.message ?: ""
                    val missingOnCloud = errMsg.contains("(404)") || errMsg.contains("(410)")
                    if (missingOnCloud) {
                        val restageTicket = resolveOrStageDirectDownload(
                            base = base,
                            cookie = cookie,
                            deviceId = deviceId,
                            volumeKey = volumeKey,
                            entryId = entryId,
                            maxWaitAttempts = 60,
                            skipCloudCache = true,
                            forceRestage = true,
                            onDiagnostic = { diag -> cloudDiagnostic = diag },
                        ) ?: throw firstErr
                        fetchPreviewFromTicket(restageTicket)
                    } else {
                        throw firstErr
                    }
                }
            }
            resolvedRes.onSuccess { bytes ->
                if (bytes != null) return Result.success(bytes)
            }.onFailure { err ->
                cloudDiagnostic = err.message ?: "Cloud retrieval failed"
            }
        }
        val url = if (encryptionVersion != "legacy" && entryId.isNotBlank()) {
            "$base/api/transfers/download?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}&fileId=${enc(entryId)}"
        } else {
            "$base/api/transfers/download?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}&path=${enc(path)}&preview=1"
        }
        return runCatching {
            val req = Request.Builder().url(url).header("Cookie", cookie).get().build()
            var lastResp: okhttp3.Response? = null
            for (attempt in 0..1) {
                val resp = streamHttp.newCall(req).execute()
                if (resp.code == 503 && attempt == 0) {
                    resp.close()
                    Thread.sleep(1500L)
                    continue
                }
                lastResp = resp
                break
            }
            (lastResp ?: throw IllegalStateException("[Agent Offline (503)] Device unreachable after retry")).use { resp ->
                if (!resp.isSuccessful) {
                    val errRaw = runCatching { resp.body?.string() }.getOrNull().orEmpty()
                    val baseErr = formatHttpDiagnostic("Preview Failed", resp.code, errRaw)
                    val fullMsg = if (!cloudDiagnostic.isNullOrBlank()) "$baseErr · Cloud: $cloudDiagnostic" else baseErr
                    throw IllegalStateException(fullMsg)
                }
                val rawBytes = resp.body?.bytes() ?: ByteArray(0)
                val e2eeHdr = resp.header("X-Cloudora-E2EE").orEmpty()
                val kVer = resp.header("X-Cloudora-Key-Version")?.toIntOrNull() ?: 1
                try {
                    decryptFetchedE2eeBytes(
                        rawBytes = rawBytes,
                        e2eeVer = e2eeHdr,
                        fId = resp.header("X-Cloudora-File-Id").orEmpty().ifBlank { entryId },
                        wFek = resp.header("X-Cloudora-Wrapped-Fek").orEmpty(),
                        sHdr = resp.header("X-Cloudora-Stream-Header").orEmpty(),
                        kVer = kVer,
                        vId = resp.header("X-Cloudora-Vault-Id").orEmpty(),
                        wrapNonce = resp.header("X-Cloudora-Key-Wrap-Nonce").orEmpty(),
                        vkVer = resp.header("X-Cloudora-Vault-Key-Version")?.toIntOrNull() ?: kVer,
                        frameSize = resp.header("X-Cloudora-Frame-Size")?.toIntOrNull() ?: 0,
                    )
                } catch (decErr: Throwable) {
                    throw IllegalStateException("[Decrypt Failed] ${decErr.message ?: "Unlock Vault in Library → Settings"}", decErr)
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
        quality: String = "original",
    ): Result<Long> {
        val base = serverUrl.trim().trimEnd('/')
        if (encryptionVersion in setOf("e2ee-v1", "e2ee-v2", "e2ee-v3") && entryId.isNotBlank()) {
            val cloudDownloadRes = runCatching {
                var ticket = resolveOrStageDirectDownload(base, cookie, deviceId, volumeKey, entryId)
                    ?: throw IllegalStateException("No direct cloud source available")
                val fetchAndDecryptFromTicket = { t: DirectCloudTicket ->
                    val resolvedPlan = t.plan
                    val directDownloadUrl = t.downloadUrl
                    val directBearerToken = t.accessToken
                    val dReq = Request.Builder()
                        .url(directDownloadUrl)
                        .apply {
                            if (directBearerToken.isNotBlank()) header("Authorization", "Bearer $directBearerToken")
                        }
                        .get()
                        .build()
                    streamHttp.newCall(dReq).execute().use { resp ->
                        if (!resp.isSuccessful) throw IllegalStateException("Cloud download failed (${resp.code})")
                        val body = resp.body ?: throw IllegalStateException("Empty cloud response body")
                        val encVer = resolvedPlan.optString("encryptionVersion", encryptionVersion)
                        val wFek = resolvedPlan.optString("wrappedFek", "")
                        val kVer = resolvedPlan.optInt("keyVersion", 1)
                        val vkVer = resolvedPlan.optInt("vaultKeyVersion", kVer)
                        val vId = resolvedPlan.optString("vaultId", "")
                        val wrapNonce = resolvedPlan.optString("keyWrapNonce", "")
                        val sHdr = resolvedPlan.optString("streamHeader", "")
                        val pFrame = resolvedPlan.optInt("frameSize", 0)
                        val fek = com.cloudora.client.crypto.E2eeCrypto.resolveEntryFek(wFek, entryId, kVer, encVer, vId, wrapNonce, vkVer)
                        try {
                            var totalPlain = 0L
                            context.contentResolver.openOutputStream(destUri)?.use { out ->
                                if (encVer == "e2ee-v2" || sHdr.isBlank()) {
                                    val v2PlainSz = pFrame.takeIf { it > 0 } ?: com.cloudora.client.crypto.E2eeCrypto.V2_PLAIN_CHUNK_SIZE
                                    val buf = ByteArray(v2PlainSz + com.cloudora.client.crypto.E2eeCrypto.V2_OVERHEAD_BYTES)
                                    var cIdx = 0
                                    body.byteStream().use { input ->
                                        while (true) {
                                            var rTot = 0
                                            while (rTot < buf.size) {
                                                val n = input.read(buf, rTot, buf.size - rTot)
                                                if (n < 0) break
                                                rTot += n
                                            }
                                            if (rTot <= 0) break
                                            val plain = com.cloudora.client.crypto.E2eeCrypto.decryptV2Chunk(fek, entryId, kVer, cIdx, buf, rTot)
                                            out.write(plain)
                                            totalPlain += plain.size
                                            cIdx++
                                        }
                                    }
                                } else {
                                    val decStream = com.cloudora.client.crypto.E2eeCrypto.DecryptStream.fromFek(fek, sHdr, entryId, kVer)
                                    val v3PlainSz = pFrame.takeIf { it > 0 } ?: com.cloudora.client.crypto.E2eeCrypto.PLAIN_CHUNK_SIZE
                                    val buf = ByteArray(v3PlainSz + com.cloudora.client.crypto.E2eeCrypto.SECRETSTREAM_ABYTES)
                                    var cIdx = 0
                                    body.byteStream().use { input ->
                                        while (true) {
                                            var rTot = 0
                                            while (rTot < buf.size) {
                                                val n = input.read(buf, rTot, buf.size - rTot)
                                                if (n < 0) break
                                                rTot += n
                                            }
                                            if (rTot <= 0) break
                                            val plain = decStream.decryptChunk(buf, rTot, cIdx)
                                            out.write(plain)
                                            totalPlain += plain.size
                                            cIdx++
                                        }
                                    }
                                    check(decStream.finalized) { "Truncated $encVer stream: missing TAG_FINAL" }
                                }
                            } ?: throw IllegalStateException("Cannot write destination file")
                            totalPlain
                        } finally {
                            fek.fill(0)
                        }
                    }
                }
                runCatching { fetchAndDecryptFromTicket(ticket) }.getOrElse { err ->
                    val msg = err.message ?: ""
                    val missingOnCloud = msg.contains("(404)") || msg.contains("(410)") || msg.contains("Truncated")
                    val freshTicket = resolveOrStageDirectDownload(
                        base = base,
                        cookie = cookie,
                        deviceId = deviceId,
                        volumeKey = volumeKey,
                        entryId = entryId,
                        skipCloudCache = missingOnCloud,
                        forceRestage = missingOnCloud,
                    ) ?: throw err
                    fetchAndDecryptFromTicket(freshTicket)
                }
            }
            if (cloudDownloadRes.isSuccess) return cloudDownloadRes
        }
        if ((encryptionVersion == "e2ee-v2" || encryptionVersion == "e2ee-v3") && entryId.isNotBlank() && inferCategory(path) == "video") {
            val b2Plan = runCatching {
                fetchB2StreamPlan(serverUrl, cookie, deviceId, volumeKey, entryId, quality)
            }.getOrNull()
            if (b2Plan != null && b2Plan.optString("stageStatus") != "direct_agent_fallback") {
                return runCatching {
                    val plan = b2Plan
                val kVer = plan.optInt("keyVersion", 1)
                val vkVer = plan.optInt("vaultKeyVersion", kVer)
                val vId = plan.optString("vaultId", "")
                val wrapNonce = plan.optString("keyWrapNonce", "")
                val encVer = plan.optString("encryptionVersion", com.cloudora.client.crypto.E2eeCrypto.E2EE_VERSION_V2)
                val isPreview = plan.optBoolean("isPreview", false)
                val htFileId = if (isPreview) "prev_$entryId" else entryId
                val fek = com.cloudora.client.crypto.E2eeCrypto.resolveEntryFek(
                    wrappedFekB64 = plan.getString("wrappedFek"),
                    fileId = entryId,
                    keyVersion = kVer,
                    encryptionVersion = encVer,
                    vaultId = vId,
                    keyWrapNonce = wrapNonce,
                    vaultKeyVersion = vkVer,
                )
                val headTailUrl = plan.optString("headTailUrl", "")
                val headAccessToken = plan.optString("headAccessToken", "")
                val stageUrl = plan.optString("stageUrl", "")
                val stageStatus = plan.optString("stageStatus", "not_needed")
                val stageStart = plan.optInt("stageStartChunk", 0).coerceAtLeast(0)
                val totalChunks = plan.optInt("totalChunks", 1)

                try {
                    val headMap = HashMap<Int, ByteArray>()
                    if (headTailUrl.isNotBlank()) {
                        val htReq = Request.Builder()
                            .url(headTailUrl)
                            .apply { if (headAccessToken.isNotBlank()) header("Authorization", "Bearer $headAccessToken") }
                            .get()
                            .build()
                        streamHttp.newCall(htReq).execute().use { resp ->
                            if (!resp.isSuccessful) throw IllegalStateException("Video Head+Tail failed (${resp.code})")
                            val dis = java.io.DataInputStream(resp.body!!.byteStream())
                            val count = dis.readInt()
                            for (i in 0 until count) {
                                val cIdx = dis.readInt()
                                val cLen = dis.readInt()
                                val cBytes = ByteArray(cLen)
                                dis.readFully(cBytes)
                                headMap[cIdx] = com.cloudora.client.crypto.E2eeCrypto.decryptV2Chunk(fek, htFileId, kVer, cIdx, cBytes)
                            }
                        }
                    }

                    var totalPlain = 0L
                    context.contentResolver.openOutputStream(destUri)?.use { out ->
                        // Stream middle/staged chunks in order when needed
                        var stageInput: java.io.InputStream? = null
                        var stageResp: okhttp3.Response? = null
                        var stageCurIdx = stageStart
                        if (stageUrl.isNotBlank() && (headMap.size < totalChunks)) {
                            if (stageStatus == "agent_offline") {
                                throw IllegalStateException("Archived on Redmi Agent, which is offline")
                            }
                            var attempts = 0
                            while (attempts < 45) {
                                attempts++
                                val sReq = Request.Builder().url(stageUrl).get().build()
                                val r = streamHttp.newCall(sReq).execute()
                                if (r.code == 404 && stageStatus == "staging" && attempts < 45) {
                                    r.close()
                                    Thread.sleep(1000)
                                    continue
                                }
                                if (!r.isSuccessful) {
                                    val c = r.code
                                    r.close()
                                    throw IllegalStateException("B2 download failed ($c)")
                                }
                                stageResp = r
                                stageInput = r.body?.byteStream()
                                break
                            }
                        }
                        try {
                            val buf = ByteArray(com.cloudora.client.crypto.E2eeCrypto.V2_CIPHER_CHUNK_SIZE)
                            for (idx in 0 until totalChunks) {
                                val plain = headMap[idx] ?: run {
                                    val sIn = stageInput ?: throw IllegalStateException("Missing stage stream at chunk $idx")
                                    var readTotal = 0
                                    while (readTotal < buf.size) {
                                        val n = sIn.read(buf, readTotal, buf.size - readTotal)
                                        if (n < 0) break
                                        readTotal += n
                                    }
                                    if (readTotal <= 0) throw IllegalStateException("Truncated stage stream at chunk $idx")
                                    stageCurIdx++
                                    com.cloudora.client.crypto.E2eeCrypto.decryptV2Chunk(fek, entryId, kVer, idx, buf, readTotal)
                                }
                                out.write(plain)
                                totalPlain += plain.size
                            }
                        } finally {
                            runCatching { stageInput?.close() }
                            runCatching { stageResp?.close() }
                            if (stageStatus == "staging") {
                                notifyB2StageDone(serverUrl, cookie, deviceId, volumeKey, entryId)
                            }
                        }
                    } ?: throw IllegalStateException("Cannot write destination file")
                    totalPlain
                } finally {
                    fek.fill(0)
                }
            }
            }
        }
        val url = if (encryptionVersion in setOf("e2ee-v1", "e2ee-v2", "e2ee-v3") && entryId.isNotBlank()) {
            "$base/api/transfers/download?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}&fileId=${enc(entryId)}"
        } else {
            "$base/api/transfers/download?deviceId=${enc(deviceId)}&volumeKey=${enc(volumeKey)}&path=${enc(path)}"
        }
        return runCatching {
            val req = Request.Builder().url(url).header("Cookie", cookie).get().build()
            streamHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Download failed (${resp.code})")
                val body = resp.body ?: throw IllegalStateException("Empty body")
                val e2eeHdr = resp.header("X-Cloudora-E2EE").orEmpty()
                val sHdrHdr = resp.header("X-Cloudora-Stream-Header").orEmpty()
                if (e2eeHdr == "e2ee-v2" || (e2eeHdr == "e2ee-v3" && sHdrHdr.isBlank())) {
                    val fId = resp.header("X-Cloudora-File-Id").orEmpty().ifBlank { entryId }
                    val wFek = resp.header("X-Cloudora-Wrapped-Fek").orEmpty()
                    val kVer = resp.header("X-Cloudora-Key-Version")?.toIntOrNull() ?: 1
                    val vkVer = resp.header("X-Cloudora-Vault-Key-Version")?.toIntOrNull() ?: kVer
                    val vId = resp.header("X-Cloudora-Vault-Id").orEmpty()
                    val wrapNonce = resp.header("X-Cloudora-Key-Wrap-Nonce").orEmpty()
                    val fek = com.cloudora.client.crypto.E2eeCrypto.resolveEntryFek(wFek, fId, kVer, e2eeHdr, vId, wrapNonce, vkVer)
                    try {
                        val buf = ByteArray(com.cloudora.client.crypto.E2eeCrypto.V2_CIPHER_CHUNK_SIZE)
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
                                    val plain = com.cloudora.client.crypto.E2eeCrypto.decryptV2Chunk(fek, fId, kVer, chunkIdx, buf, readTotal)
                                    out.write(plain)
                                    totalPlain += plain.size
                                    chunkIdx++
                                }
                            }
                        } ?: throw IllegalStateException("Cannot write destination file")
                        return@use totalPlain
                    } finally {
                        fek.fill(0)
                    }
                }
                if (e2eeHdr == "e2ee-v1" || e2eeHdr == "e2ee-v3") {
                    val fId = resp.header("X-Cloudora-File-Id").orEmpty().ifBlank { entryId }
                    val wFek = resp.header("X-Cloudora-Wrapped-Fek").orEmpty()
                    val sHdr = resp.header("X-Cloudora-Stream-Header").orEmpty()
                    val kVer = resp.header("X-Cloudora-Key-Version")?.toIntOrNull() ?: 1
                    val vkVer = resp.header("X-Cloudora-Vault-Key-Version")?.toIntOrNull() ?: kVer
                    val vId = resp.header("X-Cloudora-Vault-Id").orEmpty()
                    val wrapNonce = resp.header("X-Cloudora-Key-Wrap-Nonce").orEmpty()
                    val fek = com.cloudora.client.crypto.E2eeCrypto.resolveEntryFek(wFek, fId, kVer, e2eeHdr, vId, wrapNonce, vkVer)
                    try {
                        val decStream = com.cloudora.client.crypto.E2eeCrypto.DecryptStream.fromFek(
                            fek = fek,
                            streamHeaderB64 = sHdr,
                            fileId = fId,
                            keyVersion = kVer,
                        )
                        val encChunkSize = com.cloudora.client.crypto.E2eeCrypto.PLAIN_CHUNK_SIZE + com.cloudora.client.crypto.E2eeCrypto.SECRETSTREAM_ABYTES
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
                        check(decStream.finalized) { "Truncated $e2eeHdr stream: missing TAG_FINAL" }
                        return@use totalPlain
                    } finally {
                        fek.fill(0)
                    }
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

    private fun queryUriSizeFast(context: Context, uri: Uri): Long {
        runCatching {
            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                if (idx >= 0 && c.moveToFirst()) {
                    val sz = c.getLong(idx)
                    if (sz > 0L) return sz
                }
            }
        }
        return runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        }.getOrDefault(-1L)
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

        val skipEncryption = prefs?.isSkipEncryptionEnabled() == true
        val (vrk, keyVersion) = if (skipEncryption) {
            ByteArray(0) to 1
        } else {
            prefs?.getVaultKey()
                ?: throw IllegalStateException("E2EE Vault locked: unlock or pair your vault key before uploading")
        }

        val fastSize = if (totalSize > 0L) totalSize else queryUriSizeFast(context, sourceUri)
        val hasV3Active = !skipEncryption && com.cloudora.client.crypto.E2eeCrypto.activeUserId.isNotBlank() &&
            com.cloudora.client.crypto.E2eeCrypto.activeVaultKeys.isNotEmpty()
        val (fileSha256, measuredSize) = if (fastSize > 0L && (skipEncryption || !hasV3Active)) {
            "" to fastSize
        } else {
            computeUriSha256AndSize(context, sourceUri)
        }
        val resolvedTotalSize = if (measuredSize > 0L) measuredSize else totalSize.coerceAtLeast(0L)
        val fileId = com.cloudora.client.crypto.E2eeCrypto.toB64Url(
            com.cloudora.client.crypto.E2eeCrypto.randomBytes(16)
        )
        val fek = com.cloudora.client.crypto.E2eeCrypto.generateFileKey()
        val parentId = if (cleanTargetDir.isBlank()) "root" else com.cloudora.client.crypto.E2eeCrypto.computeBlindIndex(vrk, cleanTargetDir)
        val relPath = if (cleanTargetDir.isBlank()) safeName else "$cleanTargetDir/$safeName"
        val mimeCat = inferCategory(safeName)
        val exifMeta = if (mimeCat == "image" || (mimeCat == "video" && resolvedTotalSize <= 25L * 1024L * 1024L)) {
            PhotosMetadataHelper.extractExifAndBlur(context, sourceUri, safeName, isVideo = mimeCat == "video")
        } else {
            ExifExtractResult()
        }
        val extraJson = JSONObject().apply {
            exifMeta.takenAt?.let { put("takenAt", it) }
            put("uploadedAt", java.time.Instant.now().toString())
            put("sourceDeviceName", android.os.Build.MODEL ?: "Device")
            if (exifMeta.width > 0) put("width", exifMeta.width)
            if (exifMeta.height > 0) put("height", exifMeta.height)
            if (exifMeta.cameraMake.isNotBlank()) put("cameraMake", exifMeta.cameraMake)
            if (exifMeta.cameraModel.isNotBlank()) put("cameraModel", exifMeta.cameraModel)
            if (exifMeta.gpsLat != null && exifMeta.gpsLon != null) {
                put("gpsLat", exifMeta.gpsLat)
                put("gpsLon", exifMeta.gpsLon)
            }
            if (exifMeta.locationLabel.isNotBlank()) put("locationLabel", exifMeta.locationLabel)
            if (exifMeta.blurDataUrl.isNotBlank()) put("blurDataUrl", exifMeta.blurDataUrl)
            if (exifMeta.isScreenshot) put("isScreenshot", true)
        }
        val encryptedMeta = if (skipEncryption) {
            ""
        } else {
            com.cloudora.client.crypto.E2eeCrypto.encryptMetadata(
                vrk = vrk,
                name = safeName,
                relativePath = relPath,
                parentPath = cleanTargetDir,
                mimeCategory = mimeCat,
                size = resolvedTotalSize,
                modifiedAtIso = java.time.Instant.now().toString(),
                entryId = fileId,
                extraMeta = extraJson,
            )
        }
        val legacyWrappedFek = if (skipEncryption) "" else com.cloudora.client.crypto.E2eeCrypto.wrapFileKey(vrk, fek, fileId, keyVersion)

        val vType = com.cloudora.client.crypto.E2eeCrypto.categoryToVaultType(mimeCat)
        val vIdCandidate = com.cloudora.client.crypto.E2eeCrypto.defaultVaultIdForType(vType)
        val vKeyEntry = if (skipEncryption) null else com.cloudora.client.crypto.E2eeCrypto.activeVaultKeys[vIdCandidate]
        val vUid = if (skipEncryption) "" else com.cloudora.client.crypto.E2eeCrypto.activeUserId
        val hasV3Vault = !skipEncryption && vUid.isNotBlank() && vKeyEntry != null

        val useV3 = !skipEncryption && hasV3Vault && mimeCat != "video"
        val vaultKeyVerForFile = if (hasV3Vault) vKeyEntry!!.second else keyVersion
        val effectiveEncVer = when {
            skipEncryption -> "plain"
            hasV3Vault -> com.cloudora.client.crypto.E2eeCrypto.E2EE_VERSION_V3
            else -> com.cloudora.client.crypto.E2eeCrypto.E2EE_VERSION_V2
        }
        val effectiveKeyVersion = if (hasV3Vault) vaultKeyVerForFile else keyVersion
        val encStream = if (skipEncryption) null else com.cloudora.client.crypto.E2eeCrypto.EncryptStream(fek, fileId, effectiveKeyVersion)

        val (wrappedFek, keyWrapNonce) = if (hasV3Vault) {
            com.cloudora.client.crypto.E2eeCrypto.wrapFekWithVaultKey(
                vaultKey = vKeyEntry!!.first,
                fek = fek,
                userId = vUid,
                vaultId = vIdCandidate,
                fileId = fileId,
                keyVersion = vaultKeyVerForFile,
                encryptionVersion = effectiveEncVer,
            )
        } else {
            legacyWrappedFek to ""
        }
        val effectiveVaultId = if (hasV3Vault) vIdCandidate else ""

        fun tryStageViaCloud(onlineFallback: Boolean): Pair<Boolean, Long> {
            val lastModifiedMs = com.cloudora.client.transfer.UploadCheckpointStore.readSourceLastModified(context, sourceUri)
            val stageCkptKey = com.cloudora.client.transfer.UploadCheckpointStore.buildKey(
                destinationDeviceId = deviceId,
                volumeKey = cleanVolume,
                targetDir = cleanTargetDir,
                fileName = safeName,
                totalSize = resolvedTotalSize,
                lastModifiedMs = lastModifiedMs,
                routeTag = "cloud_stage",
            )
            val existingStageCkpt = com.cloudora.client.transfer.UploadCheckpointStore.getValidForSource(
                context = context,
                checkpointKey = stageCkptKey,
                expectedSize = resolvedTotalSize,
                expectedLastModifiedMs = lastModifiedMs,
                requireCipherFile = true,
            )
            val stageDir = File(context.filesDir, "upload_stage").apply { mkdirs() }
            val cipherFile = if (existingStageCkpt != null) {
                File(existingStageCkpt.cipherFilePath)
            } else {
                File(stageDir, "stage_${fileId}.enc")
            }
            val stagePlainChunk = if (useV3) com.cloudora.client.crypto.E2eeCrypto.PLAIN_CHUNK_SIZE else com.cloudora.client.crypto.E2eeCrypto.V2_PLAIN_CHUNK_SIZE
            val headChunks = mutableListOf<Pair<Int, ByteArray>>()
            var tailChunk: Pair<Int, ByteArray>? = null
            val effectiveFileIdForStage = existingStageCkpt?.encryptionSessionId ?: fileId
            val effectiveEncVerForStage = existingStageCkpt?.encryptionVersion?.ifBlank { effectiveEncVer } ?: effectiveEncVer
            val effectiveKeyVerForStage = existingStageCkpt?.keyVersion ?: effectiveKeyVersion
            val effectiveWrappedFekForStage = existingStageCkpt?.wrappedFek?.ifBlank { wrappedFek } ?: wrappedFek
            var effectiveStreamHdrForStage = existingStageCkpt?.streamHeader ?: ""
            val effectiveMetaForStage = existingStageCkpt?.encryptedMeta?.ifBlank { encryptedMeta } ?: encryptedMeta
            val effectiveVaultIdForStage = existingStageCkpt?.vaultId ?: effectiveVaultId
            val effectiveVaultKeyVerForStage = existingStageCkpt?.vaultKeyVersion ?: vaultKeyVerForFile
            val effectiveWrapNonceForStage = existingStageCkpt?.keyWrapNonce ?: keyWrapNonce

            var stageSucceeded = false
            try {
                if (existingStageCkpt == null) {
                    val stageStream = if (useV3) com.cloudora.client.crypto.E2eeCrypto.EncryptStream(fek, fileId, effectiveKeyVersion) else null
                    effectiveStreamHdrForStage = stageStream?.headerB64 ?: ""
                    val plainBuf = ByteArray(stagePlainChunk)
                    BufferedOutputStream(FileOutputStream(cipherFile)).use { cipherOutput ->
                        context.contentResolver.openInputStream(sourceUri)?.use { input ->
                            var plainOff = 0L
                            var cIdx = 0
                            while (true) {
                                var readTotal = 0
                                while (readTotal < plainBuf.size) {
                                    val n = input.read(plainBuf, readTotal, plainBuf.size - readTotal)
                                    if (n < 0) break
                                    readTotal += n
                                }
                                if (readTotal <= 0 && cIdx > 0) break
                                val isFinal = resolvedTotalSize == 0L || (plainOff + readTotal >= resolvedTotalSize)
                                val ct = if (stageStream != null) {
                                    stageStream.encryptChunk(plainBuf, readTotal, cIdx, isFinal)
                                } else {
                                    com.cloudora.client.crypto.E2eeCrypto.encryptV2Chunk(
                                        fek = fek,
                                        fileId = fileId,
                                        keyVersion = effectiveKeyVersion,
                                        chunkIndex = cIdx,
                                        plain = plainBuf,
                                        plainLen = readTotal,
                                    )
                                }
                                if (mimeCat == "video") {
                                    if (resolvedTotalSize <= 40L * 1024L * 1024L || cIdx < 4) headChunks.add(cIdx to ct) else tailChunk = cIdx to ct
                                }
                                cipherOutput.write(ct)
                                plainOff += readTotal
                                cIdx++
                                onProgress((plainOff * 15L / 100L).coerceAtMost(resolvedTotalSize), resolvedTotalSize)
                                if (resolvedTotalSize == 0L || readTotal <= 0) break
                            }
                        } ?: throw IllegalStateException("Cannot read selected file")
                    }
                    com.cloudora.client.transfer.UploadCheckpointStore.save(
                        context,
                        com.cloudora.client.transfer.UploadCheckpoint(
                            checkpointKey = stageCkptKey,
                            transferId = "stage_$effectiveFileIdForStage",
                            sourceUri = sourceUri.toString(),
                            fileName = safeName,
                            totalSize = resolvedTotalSize,
                            lastModifiedMs = lastModifiedMs,
                            sha256 = fileSha256,
                            encryptionSessionId = effectiveFileIdForStage,
                            encryptionVersion = effectiveEncVerForStage,
                            keyVersion = effectiveKeyVerForStage,
                            vaultKeyVersion = effectiveVaultKeyVerForStage,
                            vaultId = effectiveVaultIdForStage,
                            keyWrapNonce = effectiveWrapNonceForStage,
                            wrappedFek = effectiveWrappedFekForStage,
                            streamHeader = effectiveStreamHdrForStage,
                            encryptedMeta = effectiveMetaForStage,
                            cipherFilePath = cipherFile.absolutePath,
                            cipherSize = cipherFile.length(),
                            totalChunks = ((cipherFile.length() + (4L * 1024L * 1024L) - 1L) / (4L * 1024L * 1024L)).toInt().coerceAtLeast(1),
                            chunkSize = 4 * 1024 * 1024,
                            destinationDeviceId = deviceId,
                            volumeKey = cleanVolume,
                            targetDir = cleanTargetDir,
                            provider = "cloud_staging",
                            state = com.cloudora.client.transfer.TransferLifecycleState.UPLOADING,
                        )
                    )
                } else if (existingStageCkpt.lastAckedByteOffset > 0L) {
                    val approxPlain = ((existingStageCkpt.lastAckedByteOffset.toDouble() / existingStageCkpt.cipherSize.coerceAtLeast(1L)) * resolvedTotalSize).toLong()
                    onProgress(approxPlain.coerceIn(0L, resolvedTotalSize), resolvedTotalSize)
                }

                val resumedCipherBytes = existingStageCkpt?.lastAckedByteOffset ?: 0L
                val stagedJobId = stageEncryptedFileForOfflineDelivery(
                    serverUrl = base,
                    cookie = cookie,
                    destDeviceId = deviceId,
                    volumeKey = cleanVolume,
                    fileId = effectiveFileIdForStage,
                    parentId = parentId,
                    encryptionVersion = effectiveEncVerForStage,
                    keyVersion = effectiveKeyVerForStage,
                    wrappedFek = effectiveWrappedFekForStage,
                    streamHeader = effectiveStreamHdrForStage,
                    encryptedMeta = effectiveMetaForStage,
                    plainSize = resolvedTotalSize,
                    plainSha256 = fileSha256,
                    mimeCategory = mimeCat,
                    cipherFile = cipherFile,
                    idempotencyKey = "$deviceId:$cleanVolume:$relPath:$resolvedTotalSize",
                    vaultId = effectiveVaultIdForStage,
                    vaultKeyVersion = effectiveVaultKeyVerForStage,
                    keyWrapNonce = effectiveWrapNonceForStage,
                    frameSize = stagePlainChunk,
                    integrityHash = fileSha256,
                    onlineDirectProbe = onlineFallback,
                    exifMeta = exifMeta,
                    context = context,
                    checkpointKey = stageCkptKey,
                    onBytesProgress = { doneCipher, totCipher ->
                        val approxPlain = if (totCipher > 0L) {
                            ((doneCipher.toDouble() / totCipher.toDouble()) * resolvedTotalSize).toLong()
                        } else resolvedTotalSize
                        onProgress(approxPlain.coerceIn(0L, resolvedTotalSize), resolvedTotalSize)
                    },
                ).getOrThrow()
                if (stagedJobId.isBlank()) {
                    return false to 0L
                }

                if (mimeCat == "image" || mimeCat == "video") {
                    runCatching {
                        uploadEncryptedMediaThumbnail(context, base, cookie, deviceId, cleanVolume, effectiveFileIdForStage, sourceUri, vrk, isVideo = mimeCat == "video")
                    }
                }
                if (mimeCat == "video" && headChunks.isNotEmpty()) {
                    uploadBestVideoCacheForUri(
                        context = context,
                        base = base,
                        cookie = cookie,
                        deviceId = deviceId,
                        volumeKey = cleanVolume,
                        fileId = effectiveFileIdForStage,
                        sourceUri = sourceUri,
                        fek = fek,
                        keyVersion = effectiveKeyVerForStage,
                        plainChunkSize = com.cloudora.client.crypto.E2eeCrypto.V2_PLAIN_CHUNK_SIZE,
                        keepFullOriginalChunks = resolvedTotalSize <= 40L * 1024L * 1024L,
                        headChunks = headChunks,
                        tailChunk = tailChunk,
                    )
                }
                stageSucceeded = true
                com.cloudora.client.transfer.UploadCheckpointStore.remove(context, stageCkptKey, deleteCipherFile = true)
                onProgress(resolvedTotalSize, resolvedTotalSize)
                listEtagCache.clear()
                return true to resumedCipherBytes
            } finally {
                if (stageSucceeded) {
                    runCatching { cipherFile.delete() }
                }
            }
        }

        fun stageUriOffline(): UploadOutcome {
            val (ok, resumedBytes) = tryStageViaCloud(onlineFallback = false)
            if (!ok) {
                throw IllegalStateException("Direct cloud staging could not be completed; no file was uploaded.")
            }
            return UploadOutcome(resumedFromBytes = resumedBytes, sha256 = fileSha256)
        }

        // Option 2: Zero-Render Online Uploads -> upload to Cloud first only when explicitly enabled
        val useCloudStage = runCatching {
            val uReq = Request.Builder().url("$base/api/delivery/usage").header("Cookie", cookie).get().build()
            http.newCall(uReq).execute().use { resp ->
                if (!resp.isSuccessful) true
                else {
                    val rt = JSONObject(resp.body?.string() ?: "{}").optJSONObject("routing")
                    rt?.optBoolean("zeroRenderOnlineUploads", true) ?: true
                }
            }
        }.getOrDefault(true)
        if (useCloudStage) {
            val (directOk, resumedBytes) = tryStageViaCloud(onlineFallback = true)
            if (directOk) {
                fek.fill(0)
                return@runCatching UploadOutcome(resumedFromBytes = resumedBytes, sha256 = fileSha256)
            }
            throw IllegalStateException("Direct cloud upload could not be completed. Render file relay is disabled; check cloud-provider configuration and retry.")
        }

        // Videos use e2ee-v2 (1 MiB independent chunks) stored permanently on Redmi Agent,
        // plus only a ~5 MB Head+Tail cache (chunks 0..3 + last chunk) in Backblaze B2 for <1s startup.
        if (mimeCat == "video") {
            val v2ChunkPlain = com.cloudora.client.crypto.E2eeCrypto.V2_PLAIN_CHUNK_SIZE
            val v2NumChunks = if (resolvedTotalSize == 0L) 1L else (resolvedTotalSize + v2ChunkPlain - 1) / v2ChunkPlain
            val v2CipherSize = resolvedTotalSize + v2NumChunks * com.cloudora.client.crypto.E2eeCrypto.V2_OVERHEAD_BYTES

            val initJson = JSONObject().apply {
                put("deviceId", deviceId)
                put("volumeKey", cleanVolume)
                put("fileId", fileId)
                put("parentId", parentId)
                put("encryptionVersion", effectiveEncVer)
                put("wrappedFek", wrappedFek)
                put("streamHeader", "")
                put("encryptedMeta", encryptedMeta)
                put("keyVersion", effectiveKeyVersion)
                if (effectiveVaultId.isNotBlank()) {
                    put("vaultId", effectiveVaultId)
                    put("vaultKeyVersion", vaultKeyVerForFile)
                    put("keyWrapNonce", keyWrapNonce)
                }
                put("frameSize", v2ChunkPlain)
                put("totalSize", v2CipherSize)
                put("plainSize", resolvedTotalSize)
                put("chunkSize", v2ChunkPlain)
            }
            val initReq = Request.Builder()
                .url("$base/api/transfers/upload/init")
                .header("Cookie", cookie)
                .post(initJson.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val v2TransferId = try {
                withNetworkRetry {
                    http.newCall(initReq).execute().use { resp ->
                        val body = JSONObject(resp.body?.string() ?: "{}")
                        if (resp.code == 503) throw IllegalStateException("OFFLINE_STAGE")
                        if (!resp.isSuccessful) throw IllegalStateException(body.optString("error", "Video upload init failed (${resp.code})"))
                        body.getString("transferId")
                    }
                }
            } catch (e: IllegalStateException) {
                if (e.message == "OFFLINE_STAGE") return@runCatching stageUriOffline()
                throw e
            }
            onProgress(0L, resolvedTotalSize)

            val headChunks = mutableListOf<Pair<Int, ByteArray>>()
            var tailChunk: Pair<Int, ByteArray>? = null
            val keepFullInB2 = resolvedTotalSize <= 40L * 1024L * 1024L

            val buf = ByteArray(v2ChunkPlain)
            var v2ChunkIdx = 0
            var plainUploaded = 0L
            var cipherOffset = 0L
            var httpBatchIdx = 0
            val batchOut = java.io.ByteArrayOutputStream()

            fun flushBatchToAgent() {
                if (batchOut.size() == 0) return
                val batchBytes = batchOut.toByteArray()
                batchOut.reset()
                val chunkUrl = "$base/api/transfers/upload/chunk?transferId=${enc(v2TransferId)}&offset=$cipherOffset&chunkIndex=$httpBatchIdx"
                val chunkReq = Request.Builder()
                    .url(chunkUrl)
                    .header("Cookie", cookie)
                    .post(batchBytes.toRequestBody("application/octet-stream".toMediaType(), 0, batchBytes.size))
                    .build()
                var chunkErr: Throwable? = null
                for (attempt in 0..2) {
                    val ok = runCatching {
                        http.newCall(chunkReq).execute().use { resp ->
                            if (!resp.isSuccessful) {
                                val raw = resp.body?.string().orEmpty()
                                val msg = runCatching { JSONObject(raw).optString("error") }.getOrNull()?.takeIf { it.isNotBlank() }
                                    ?: "Video chunk $httpBatchIdx failed (${resp.code})"
                                if (resp.code in 400..499) throw IllegalStateException("NO_RETRY:$msg")
                                throw IllegalStateException(msg)
                            }
                        }
                    }
                    if (ok.isSuccess) { chunkErr = null; break }
                    val err = ok.exceptionOrNull()!!
                    val rawMsg = err.message.orEmpty()
                    if (rawMsg.startsWith("NO_RETRY:")) throw IllegalStateException(rawMsg.removePrefix("NO_RETRY:"))
                    chunkErr = err
                    if (attempt < 2) Thread.sleep(700L * (attempt + 1))
                }
                if (chunkErr != null) throw chunkErr
                cipherOffset += batchBytes.size
                httpBatchIdx++
            }

            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                while (true) {
                    var readTotal = 0
                    while (readTotal < buf.size) {
                        val n = input.read(buf, readTotal, buf.size - readTotal)
                        if (n < 0) break
                        readTotal += n
                    }
                    if (readTotal <= 0) break
                    val ct = com.cloudora.client.crypto.E2eeCrypto.encryptV2Chunk(
                        fek = fek,
                        fileId = fileId,
                        keyVersion = effectiveKeyVersion,
                        chunkIndex = v2ChunkIdx,
                        plain = buf,
                        plainLen = readTotal,
                    )
                    if (keepFullInB2 || v2ChunkIdx < 4) {
                        headChunks.add(v2ChunkIdx to ct)
                    } else {
                        tailChunk = v2ChunkIdx to ct
                    }
                    batchOut.write(ct)
                    plainUploaded += readTotal
                    v2ChunkIdx++
                    if (v2ChunkIdx % 4 == 0) {
                        flushBatchToAgent()
                    }
                    onProgress(plainUploaded, resolvedTotalSize)
                }
                flushBatchToAgent()
            } ?: throw IllegalStateException("Cannot read selected video")

            val finishReq = Request.Builder()
                .url("$base/api/transfers/upload/finish")
                .header("Cookie", cookie)
                .post(JSONObject().put("transferId", v2TransferId).toString().toRequestBody("application/json".toMediaType()))
                .build()
            val finishSha = http.newCall(finishReq).execute().use { resp ->
                val j = JSONObject(resp.body?.string() ?: "{}")
                if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Video upload finish failed (${resp.code})"))
                j.optString("sha256", fileSha256)
            }

            // Upload compact 360p preview or full/Head+Tail bundle into configured 'video_cache' role storage
            if (headChunks.isNotEmpty()) {
                uploadBestVideoCacheForUri(
                    context = context,
                    base = base,
                    cookie = cookie,
                    deviceId = deviceId,
                    volumeKey = cleanVolume,
                    fileId = fileId,
                    sourceUri = sourceUri,
                    fek = fek,
                    keyVersion = effectiveKeyVersion,
                    plainChunkSize = v2ChunkPlain,
                    keepFullOriginalChunks = keepFullInB2,
                    headChunks = headChunks,
                    tailChunk = tailChunk,
                )
            }

            runCatching {
                uploadEncryptedMediaThumbnail(context, base, cookie, deviceId, cleanVolume, fileId, sourceUri, vrk, isVideo = true)
            }

            fek.fill(0)
            return@runCatching UploadOutcome(
                resumedFromBytes = 0L,
                sha256 = finishSha,
            )
        }

        val numChunks = if (resolvedTotalSize == 0L) 1L else (resolvedTotalSize + com.cloudora.client.crypto.E2eeCrypto.V2_PLAIN_CHUNK_SIZE - 1) / com.cloudora.client.crypto.E2eeCrypto.V2_PLAIN_CHUNK_SIZE
        val expectedCipherSize = resolvedTotalSize + numChunks * com.cloudora.client.crypto.E2eeCrypto.V2_OVERHEAD_BYTES

        val nonVideoPlainChunk = if (useV3) com.cloudora.client.crypto.E2eeCrypto.PLAIN_CHUNK_SIZE else com.cloudora.client.crypto.E2eeCrypto.V2_PLAIN_CHUNK_SIZE
        val nonVideoNumChunks = if (resolvedTotalSize == 0L) 1L else (resolvedTotalSize + nonVideoPlainChunk - 1) / nonVideoPlainChunk
        val nonVideoCipherSize = if (useV3) {
            resolvedTotalSize + nonVideoNumChunks * com.cloudora.client.crypto.E2eeCrypto.SECRETSTREAM_ABYTES
        } else {
            expectedCipherSize
        }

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
                put("encryptionVersion", effectiveEncVer)
                put("wrappedFek", wrappedFek)
                put("streamHeader", if (useV3 && encStream != null) encStream.headerB64 else "")
                put("encryptedMeta", encryptedMeta)
                if (skipEncryption) {
                    put("name", safeName)
                    put("relativePath", relPath)
                    put("mimeCategory", mimeCat)
                }
                put("keyVersion", effectiveKeyVersion)
                if (effectiveVaultId.isNotBlank()) {
                    put("vaultId", effectiveVaultId)
                    put("vaultKeyVersion", vaultKeyVerForFile)
                    put("keyWrapNonce", keyWrapNonce)
                    put("frameSize", nonVideoPlainChunk)
                    put("integrityHash", fileSha256)
                }
                put("totalSize", nonVideoCipherSize)
                put("plainSize", resolvedTotalSize)
                put("chunkSize", nonVideoPlainChunk)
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
                    if (resp.code == 503) throw IllegalStateException("OFFLINE_STAGE")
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

        // Sequential secretstream (e2ee-v1) cannot resume mid-stream with a new EncryptStream header;
        // always start a clean transferId so chunks 0..N match streamHeader and TAG_FINAL.
        val initTriple = try {
            callInit(null)
        } catch (e: IllegalStateException) {
            if (e.message == "OFFLINE_STAGE") return@runCatching stageUriOffline()
            throw e
        }
        transferId = initTriple.first
        serverOffset = 0L
        chunkSize = initTriple.third

        onProgress(0L, resolvedTotalSize)

        val buffer = ByteArray(nonVideoPlainChunk)
        var uploadedBytes = 0L
        context.contentResolver.openInputStream(sourceUri)?.use { input ->
            var plainOffset = 0L
            var offset = 0L
            var chunkIdx = 0
            while (true) {
                var readTotal = 0
                while (readTotal < buffer.size) {
                    val n = input.read(buffer, readTotal, buffer.size - readTotal)
                    if (n < 0) break
                    readTotal += n
                }
                if (readTotal <= 0 && chunkIdx > 0) break
                val isFinal = resolvedTotalSize == 0L || (plainOffset + readTotal >= resolvedTotalSize)
                val cipherBytes = when {
                    skipEncryption -> buffer.copyOf(readTotal)
                    useV3 && encStream != null -> encStream.encryptChunk(buffer, readTotal, chunkIdx, isFinal)
                    else -> com.cloudora.client.crypto.E2eeCrypto.encryptV2Chunk(
                        fek = fek,
                        fileId = fileId,
                        keyVersion = keyVersion,
                        chunkIndex = chunkIdx,
                        plain = buffer,
                        plainLen = readTotal,
                    )
                }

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
                if (resolvedTotalSize == 0L || readTotal <= 0) break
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
                uploadEncryptedMediaThumbnail(context, base, cookie, deviceId, cleanVolume, fileId, sourceUri, vrk, isVideo = false)
            }
        }
        fek.fill(0)
        if (transferKey != null && prefs != null) {
            prefs.clearPendingUpload(transferKey)
            prefs.markFileCommitted(transferKey)
        }
        val finalTotal = maxOf(resolvedTotalSize, uploadedBytes)
        onProgress(finalTotal, finalTotal)
        listEtagCache.clear()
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

    private fun uploadEncryptedMediaThumbnail(
        context: Context,
        base: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        fileId: String,
        sourceUri: Uri,
        vrk: ByteArray,
        isVideo: Boolean,
    ) {
        val bmp: android.graphics.Bitmap = if (isVideo) {
            val mmr = android.media.MediaMetadataRetriever()
            try {
                mmr.setDataSource(context, sourceUri)
                mmr.getFrameAtTime(1_000_000L) ?: mmr.frameAtTime
            } finally {
                runCatching { mmr.release() }
            }
        } else {
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(sourceUri)?.use {
                android.graphics.BitmapFactory.decodeStream(it, null, opts)
            }
            var inSample = 1
            while (opts.outWidth / inSample > 480 || opts.outHeight / inSample > 480) {
                inSample *= 2
            }
            val decodeOpts = android.graphics.BitmapFactory.Options().apply { inSampleSize = inSample }
            context.contentResolver.openInputStream(sourceUri)?.use {
                android.graphics.BitmapFactory.decodeStream(it, null, decodeOpts)
            }
        } ?: return

        val maxDim = 240
        val ratio = minOf(1f, maxDim.toFloat() / maxOf(bmp.width, bmp.height).coerceAtLeast(1))
        val nw = (bmp.width * ratio).toInt().coerceAtLeast(1)
        val nh = (bmp.height * ratio).toInt().coerceAtLeast(1)
        val scaled = android.graphics.Bitmap.createScaledBitmap(bmp, nw, nh, true)
        if (scaled != bmp) bmp.recycle()
        val baos = java.io.ByteArrayOutputStream()
        scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, baos)
        scaled.recycle()
        val encThumb = com.cloudora.client.crypto.E2eeCrypto.encryptThumbnail(vrk, baos.toByteArray(), fileId)
        enqueueThumbForBatch(base, cookie, deviceId, volumeKey, fileId, encThumb)
    }

    private val thumbBatchDepth = java.util.concurrent.atomic.AtomicInteger(0)
    private val pendingThumbQueues = ConcurrentHashMap<String, MutableList<Pair<String, String>>>()

    fun beginThumbBatch() {
        thumbBatchDepth.incrementAndGet()
    }

    fun endThumbBatch(serverUrl: String, cookie: String, deviceId: String, volumeKey: String) {
        val rem = thumbBatchDepth.updateAndGet { cur -> if (cur > 0) cur - 1 else 0 }
        if (rem == 0) {
            runCatching { flushThumbPackBatch(serverUrl, cookie, deviceId, volumeKey) }
        }
    }

    fun flushThumbPackBatch(serverUrl: String, cookie: String, deviceId: String, volumeKey: String) {
        val base = serverUrl.trim().trimEnd('/')
        val cleanVol = volumeKey.ifBlank { "internal" }
        val key = "$deviceId:$cleanVol"
        val queue = pendingThumbQueues[key] ?: return
        val items: List<Pair<String, String>> = synchronized(queue) {
            if (queue.isEmpty()) emptyList()
            else queue.toList().also { queue.clear() }
        }
        if (items.isEmpty()) return

        val baos = java.io.ByteArrayOutputStream()
        val packItemsArr = JSONArray()
        val thumbItemsArr = JSONArray()
        for ((eid, encT) in items) {
            val b = encT.toByteArray(Charsets.UTF_8)
            val start = baos.size()
            baos.write(b)
            packItemsArr.put(JSONObject().apply {
                put("entryId", eid)
                put("offset", start)
                put("length", b.size)
            })
            thumbItemsArr.put(JSONObject().apply {
                put("entryId", eid)
                put("encryptedThumb", encT)
            })
        }
        val packBytes = baos.toByteArray()
        var driveAccountId = ""
        var thumbPackDriveId = ""
        if (packBytes.isNotEmpty()) {
            val ticketBody = JSONObject().apply {
                put("deviceId", deviceId)
                put("volumeKey", cleanVol)
                put("fileName", "thumb_pack_client_${System.currentTimeMillis()}.cldt")
                put("encryptedSize", packBytes.size)
            }.toString().toRequestBody("application/json".toMediaType())
            val ticketReq = Request.Builder()
                .url("$base/api/files/thumbnail/ticket")
                .header("Cookie", cookie)
                .post(ticketBody)
                .build()
            val ticketJson = runCatching {
                http.newCall(ticketReq).execute().use { tResp ->
                    if (!tResp.isSuccessful) null
                    else JSONObject(tResp.body?.string().orEmpty().ifBlank { "{}" })
                }
            }.getOrNull()
            if (ticketJson != null && ticketJson.optString("provider") == "gdrive") {
                val sessionUri = ticketJson.optString("sessionUri", "")
                val accountId = ticketJson.optString("accountId", "")
                if (sessionUri.isNotBlank() && accountId.isNotBlank()) {
                    val putReq = Request.Builder()
                        .url(sessionUri)
                        .put(packBytes.toRequestBody("application/octet-stream".toMediaType()))
                        .header("Content-Range", "bytes 0-${packBytes.size - 1}/${packBytes.size}")
                        .build()
                    val uploadedId = runCatching {
                        http.newCall(putReq).execute().use { upResp ->
                            if (!upResp.isSuccessful) ""
                            else JSONObject(upResp.body?.string().orEmpty().ifBlank { "{}" }).optString("id", "")
                        }
                    }.getOrDefault("")
                    if (uploadedId.isNotBlank()) {
                        driveAccountId = accountId
                        thumbPackDriveId = uploadedId
                    }
                }
            }
        }

        val commitBody = JSONObject().apply {
            put("deviceId", deviceId)
            put("volumeKey", cleanVol)
            if (driveAccountId.isNotBlank() && thumbPackDriveId.isNotBlank()) {
                put("driveAccountId", driveAccountId)
                put("thumbPackDriveId", thumbPackDriveId)
                put("packSize", packBytes.size)
                put("packItems", packItemsArr)
            } else {
                put("thumbItems", thumbItemsArr)
            }
        }
        val commitReq = Request.Builder()
            .url("$base/api/files/thumbnail")
            .header("Cookie", cookie)
            .post(commitBody.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(commitReq).execute().close()
    }

    private fun enqueueThumbForBatch(
        base: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        fileId: String,
        encThumb: String,
    ) {
        val cleanVol = volumeKey.ifBlank { "internal" }
        val key = "$deviceId:$cleanVol"
        val list = pendingThumbQueues.computeIfAbsent(key) { mutableListOf() }
        var shouldFlush = false
        synchronized(list) {
            list.add(fileId to encThumb)
            if (thumbBatchDepth.get() == 0 || list.size >= 25) {
                shouldFlush = true
            }
        }
        if (shouldFlush) {
            flushThumbPackBatch(base, cookie, deviceId, cleanVol)
        }
    }

    /**
     * Creates an offline-first encrypted delivery job on the V3 control plane (Tigris primary staging,
     * with B2 emergency fallback only if enabled on the server) and uploads ciphertext directly to the
     * presigned object-storage URL without routing file bodies through Render.
     */
    fun stageEncryptedFileForOfflineDelivery(
        serverUrl: String,
        cookie: String,
        destDeviceId: String,
        volumeKey: String,
        fileId: String,
        parentId: String,
        encryptionVersion: String,
        keyVersion: Int,
        wrappedFek: String,
        streamHeader: String,
        encryptedMeta: String,
        plainSize: Long,
        plainSha256: String,
        mimeCategory: String,
        cipherFile: File,
        idempotencyKey: String = "",
        vaultId: String = "",
        vaultKeyVersion: Int = keyVersion,
        keyWrapNonce: String = "",
        frameSize: Int = 0,
        integrityHash: String = "",
        onlineDirectProbe: Boolean = false,
        exifMeta: ExifExtractResult? = null,
        context: Context? = null,
        checkpointKey: String = "",
        onBytesProgress: (Long, Long) -> Unit = { _, _ -> },
        shouldCancel: () -> Boolean = { false },
    ): Result<String> = runCatching {
        if (!cipherFile.isFile) throw IllegalArgumentException("Encrypted staging file is missing")
        val encryptedSize = cipherFile.length()
        val base = serverUrl.trim().trimEnd('/')
        val multipartPartSize = 5L * 1024L * 1024L
        val requestedMultipartParts = if (encryptedSize > 8L * 1024L * 1024L) {
            ((encryptedSize + multipartPartSize - 1L) / multipartPartSize).toInt().coerceIn(2, 1000)
        } else 1
        val createJson = JSONObject().apply {
            put("sourceDeviceId", "android-client")
            put("destDeviceId", destDeviceId)
            put("volumeKey", volumeKey)
            put("fileId", fileId)
            put("parentId", parentId)
            if (idempotencyKey.isNotBlank()) put("idempotencyKey", idempotencyKey)
            if (requestedMultipartParts > 1) put("multipartParts", requestedMultipartParts)
            put("encryptionVersion", encryptionVersion)
            put("keyVersion", keyVersion)
            put("vaultKeyVersion", vaultKeyVersion)
            put("wrappedFek", wrappedFek)
            put("streamHeader", streamHeader)
            put("encryptedMeta", encryptedMeta)
            if (vaultId.isNotBlank()) put("vaultId", vaultId)
            if (keyWrapNonce.isNotBlank()) put("keyWrapNonce", keyWrapNonce)
            if (frameSize > 0) put("frameSize", frameSize)
            if (integrityHash.isNotBlank()) put("integrityHash", integrityHash)
            if (onlineDirectProbe) put("onlineDirectProbe", true)
            put("plainSize", plainSize)
            put("encryptedSize", encryptedSize)
            put("plainSha256", plainSha256)
            put("mimeCategory", mimeCategory)
            put("mediaKind", when (mimeCategory) {
                "image" -> "photo"
                "video" -> "video"
                "document" -> "document"
                else -> "other"
            })
            if (exifMeta != null) {
                exifMeta.takenAt?.let { put("takenAt", it) }
                if (exifMeta.isScreenshot) put("isScreenshot", true)
                if (exifMeta.width > 0) put("width", exifMeta.width)
                if (exifMeta.height > 0) put("height", exifMeta.height)
            }
        }
        val createReq = Request.Builder()
            .url("$base/api/delivery/jobs")
            .header("Cookie", cookie)
            .post(createJson.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val createRespJson = http.newCall(createReq).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Delivery init failed (${resp.code})"))
            j
        }
        val jobObj = createRespJson.optJSONObject("job") ?: JSONObject()
        val jobId = jobObj.optString("id", "")
        var uploadUrl = createRespJson.optString("uploadUrl", "").ifBlank { jobObj.optString("uploadUrl", "") }
        val waitingReason = createRespJson.optString("reason", "").ifBlank { jobObj.optString("reason", "") }
        val jobStatus = createRespJson.optString("status", "").ifBlank { jobObj.optString("status", "") }
        val chosenProvider = createRespJson.optString("provider", "").ifBlank { jobObj.optString("provider", "") }
        val multipartUploadId = createRespJson.optString("multipartUploadId", "").ifBlank { jobObj.optString("multipart_upload_id", "") }
        val partUrlsArr = createRespJson.optJSONArray("partUrls")
        if (uploadUrl.isBlank() && multipartUploadId.isBlank()) {
            if (jobId.isNotBlank() && jobStatus in setOf("STAGED", "WAITING_FOR_AGENT", "AGENT_CONNECTED", "DELIVERING", "VERIFYING", "DELIVERED")) {
                return@runCatching jobId
            }
            if (onlineDirectProbe) {
                if (waitingReason.isNotBlank()) {
                    throw IllegalStateException("Direct cloud upload could not be completed: $waitingReason. Render file relay is disabled; check cloud-provider configuration and retry.")
                }
                return@runCatching ""
            }
            throw IllegalStateException(waitingReason.ifBlank { "Staging storage unavailable; queued waiting for storage" })
        }

        val existingCkpt = if (context != null && checkpointKey.isNotBlank()) {
            com.cloudora.client.transfer.UploadCheckpointStore.get(context, checkpointKey)
        } else null

        var uploadedDriveFileId = ""
        if (chosenProvider == "gdrive") {
            if (existingCkpt != null && existingCkpt.providerJobId == jobId && existingCkpt.providerSessionUri.isNotBlank()) {
                uploadUrl = existingCkpt.providerSessionUri
            }
            if (context != null && existingCkpt != null) {
                com.cloudora.client.transfer.UploadCheckpointStore.save(
                    context,
                    existingCkpt.copy(
                        provider = "gdrive",
                        providerJobId = jobId,
                        providerSessionUri = uploadUrl,
                    ),
                )
            }
            fun queryDriveResumedOffset(sessionUri: String, tot: Long): Pair<Long, String> {
                val probeReq = Request.Builder()
                    .url(sessionUri)
                    .header("Content-Range", "bytes */$tot")
                    .header("Content-Length", "0")
                    .put(ByteArray(0).toRequestBody(null))
                    .build()
                return streamHttp.newCall(probeReq).execute().use { resp ->
                    val raw = resp.body?.string() ?: "{}"
                    when {
                        resp.code == 308 -> {
                            val rangeHdr = resp.header("Range").orEmpty()
                            val m = Regex("bytes=0-(\\d+)").find(rangeHdr)
                            val nextOff = if (m != null) (m.groupValues[1].toLong() + 1L) else 0L
                            nextOff.coerceIn(0L, tot) to ""
                        }
                        resp.isSuccessful -> {
                            tot to JSONObject(raw).optString("id", "")
                        }
                        resp.code == 404 || resp.code == 410 -> -1L to ""
                        else -> throw java.io.IOException("Drive status query failed (${resp.code})")
                    }
                }
            }

            val chunkSize = 4 * 1024 * 1024 // Exact 256 KiB multiple required by Google Drive resumable upload
            val tot = encryptedSize
            if (tot == 0L) {
                val emptyReq = Request.Builder()
                    .url(uploadUrl)
                    .header("Content-Type", "application/octet-stream")
                    .header("Content-Length", "0")
                    .put(ByteArray(0).toRequestBody("application/octet-stream".toMediaType()))
                    .build()
                streamHttp.newCall(emptyReq).execute().use { resp ->
                    val raw = resp.body?.string() ?: "{}"
                    if (!resp.isSuccessful) throw IllegalStateException("Google Drive empty PUT failed (${resp.code})")
                    uploadedDriveFileId = JSONObject(raw).optString("id", "")
                }
            } else {
                var off = if (existingCkpt != null && existingCkpt.providerJobId == jobId) {
                    val (qOff, qDriveId) = runCatching { queryDriveResumedOffset(uploadUrl, tot) }.getOrElse { 0L to "" }
                    if (qDriveId.isNotBlank()) uploadedDriveFileId = qDriveId
                    if (qOff >= 0L) qOff else 0L
                } else 0L
                if (off > 0L) onBytesProgress(off, tot)

                var reconnectAttempt = 0
                while (off < tot && !shouldCancel()) {
                    val end = minOf(tot, off + chunkSize)
                    val slice = ByteArray((end - off).toInt())
                    FileInputStream(cipherFile).use { input ->
                        skipFully(input, off)
                        var read = 0
                        while (read < slice.size) {
                            val count = input.read(slice, read, slice.size - read)
                            if (count < 0) throw IOException("Unexpected end of encrypted staging file")
                            read += count
                        }
                    }
                    val rangeReq = Request.Builder()
                        .url(uploadUrl)
                        .header("Content-Type", "application/octet-stream")
                        .header("Content-Range", "bytes $off-${end - 1}/$tot")
                        .put(slice.toRequestBody("application/octet-stream".toMediaType()))
                        .build()
                    try {
                        streamHttp.newCall(rangeReq).execute().use { resp ->
                            val raw = resp.body?.string() ?: "{}"
                            if (resp.code == 308) {
                                val rangeHdr = resp.header("Range").orEmpty()
                                val m = Regex("bytes=0-(\\d+)").find(rangeHdr)
                                off = if (m != null) (m.groupValues[1].toLong() + 1L).coerceAtMost(tot) else end
                                reconnectAttempt = 0
                            } else if (resp.isSuccessful) {
                                uploadedDriveFileId = JSONObject(raw).optString("id", "")
                                off = tot
                                reconnectAttempt = 0
                            } else if (resp.code >= 500 || resp.code == 429) {
                                throw java.io.IOException("Google Drive transient HTTP ${resp.code}")
                            } else {
                                throw IllegalStateException("Google Drive upload failed (${resp.code}): ${raw.take(140)}")
                            }
                        }
                        if (context != null && checkpointKey.isNotBlank()) {
                            com.cloudora.client.transfer.UploadCheckpointStore.get(context, checkpointKey)?.let { cur ->
                                com.cloudora.client.transfer.UploadCheckpointStore.save(
                                    context,
                                    cur.copy(
                                        lastAckedByteOffset = off,
                                        lastAckedChunkIndex = ((off - 1L).coerceAtLeast(0L) / chunkSize).toInt(),
                                        providerSessionUri = uploadUrl,
                                        state = com.cloudora.client.transfer.TransferLifecycleState.UPLOADING,
                                    ),
                                )
                            }
                        }
                        onBytesProgress(off, tot)
                    } catch (ioe: java.io.IOException) {
                        if (shouldCancel() || context == null) throw ioe
                        com.cloudora.client.transfer.UploadCheckpointStore.get(context, checkpointKey)?.let { cur ->
                            com.cloudora.client.transfer.UploadCheckpointStore.save(
                                context,
                                cur.copy(state = com.cloudora.client.transfer.TransferLifecycleState.PAUSED),
                            )
                        }
                        val recovered = com.cloudora.client.transfer.UploadConnectivityMonitor.awaitConnectivity(
                            context = context,
                            attempt = reconnectAttempt++,
                            shouldCancel = shouldCancel,
                        )
                        if (!recovered) throw ioe
                        val (qOff, qDriveId) = queryDriveResumedOffset(uploadUrl, tot)
                        if (qDriveId.isNotBlank()) uploadedDriveFileId = qDriveId
                        if (qOff < 0L) {
                            throw IllegalStateException("Google Drive resumable session expired")
                        }
                        off = qOff
                        onBytesProgress(off, tot)
                    }
                }
                if (shouldCancel()) throw IllegalStateException("Upload cancelled")
            }
        } else if (multipartUploadId.isNotBlank() && partUrlsArr != null && partUrlsArr.length() > 0) {
            val totalParts = partUrlsArr.length()
            val ackedParts = mutableMapOf<Int, String>()
            existingCkpt?.takeIf { it.multipartUploadId == multipartUploadId }?.completedParts?.forEach { p ->
                if (p.partNumber >= 1 && p.etag.isNotBlank()) ackedParts[p.partNumber] = p.etag
            }
            var pendingPartUrls = mutableListOf<Pair<Int, String>>()
            for (i in 0 until totalParts) {
                val po = partUrlsArr.optJSONObject(i) ?: continue
                val pNum = po.optInt("partNumber", 0)
                val pUrl = po.optString("uploadUrl", "")
                if (pNum >= 1 && pUrl.isNotBlank() && !ackedParts.containsKey(pNum)) {
                    pendingPartUrls.add(pNum to pUrl)
                }
            }
            if (context != null && existingCkpt != null) {
                com.cloudora.client.transfer.UploadCheckpointStore.save(
                    context,
                    existingCkpt.copy(
                        provider = chosenProvider,
                        providerJobId = jobId,
                        multipartUploadId = multipartUploadId,
                        totalChunks = totalParts,
                    ),
                )
            }
            fun refreshResumeStateFromServer() {
                val rsReq = Request.Builder()
                    .url("$base/api/delivery/jobs/$jobId/resume-state")
                    .header("Cookie", cookie)
                    .get()
                    .build()
                http.newCall(rsReq).execute().use { resp ->
                    if (!resp.isSuccessful) throw java.io.IOException("Resume state check failed (${resp.code})")
                    val rs = JSONObject(resp.body?.string() ?: "{}")
                    val cp = rs.optJSONArray("completedParts")
                    if (cp != null) {
                        for (i in 0 until cp.length()) {
                            val o = cp.optJSONObject(i) ?: continue
                            val pn = o.optInt("partNumber", 0)
                            val et = o.optString("etag", "")
                            if (pn >= 1 && et.isNotBlank()) ackedParts[pn] = et
                        }
                    }
                    val pu = rs.optJSONArray("partUrls")
                    val refreshed = mutableListOf<Pair<Int, String>>()
                    if (pu != null) {
                        for (i in 0 until pu.length()) {
                            val o = pu.optJSONObject(i) ?: continue
                            val pn = o.optInt("partNumber", 0)
                            val u = o.optString("uploadUrl", "")
                            if (pn >= 1 && u.isNotBlank() && !ackedParts.containsKey(pn)) {
                                refreshed.add(pn to u)
                            }
                        }
                    }
                    pendingPartUrls = refreshed
                }
            }

            var reconnectAttempt = 0
            while (pendingPartUrls.isNotEmpty() && !shouldCancel()) {
                val (partNum, partUrl) = pendingPartUrls.first()
                val partStart = (partNum - 1).toLong() * multipartPartSize
                val partEnd = minOf(encryptedSize, partStart + multipartPartSize)
                val partLen = (partEnd - partStart).toInt()
                val slice = ByteArray(partLen)
                FileInputStream(cipherFile).use { input ->
                    skipFully(input, partStart)
                    var read = 0
                    while (read < slice.size) {
                        val count = input.read(slice, read, slice.size - read)
                        if (count < 0) throw IOException("Unexpected end of encrypted staging file")
                        read += count
                    }
                }
                try {
                    val partPut = Request.Builder()
                        .url(partUrl)
                        .header("Connection", "close")
                        .put(slice.toRequestBody("application/octet-stream".toMediaType()))
                        .build()
                    val etag = streamHttp.newCall(partPut).execute().use { resp ->
                        if (!resp.isSuccessful) throw java.io.IOException("Part $partNum failed (${resp.code})")
                        resp.header("ETag")?.trim('"')?.ifBlank { "part-$partNum" } ?: "part-$partNum"
                    }
                    val ackReq = Request.Builder()
                        .url("$base/api/delivery/jobs/$jobId/multipart-part-ack")
                        .header("Cookie", cookie)
                        .post(
                            JSONObject().apply {
                                put("partNumber", partNum)
                                put("etag", etag)
                            }.toString().toRequestBody("application/json".toMediaType())
                        )
                        .build()
                    http.newCall(ackReq).execute().close()
                    ackedParts[partNum] = etag
                    pendingPartUrls.removeAt(0)
                    reconnectAttempt = 0

                    val doneBytes = minOf(encryptedSize, ackedParts.size.toLong() * multipartPartSize)
                    if (context != null && checkpointKey.isNotBlank()) {
                        com.cloudora.client.transfer.UploadCheckpointStore.get(context, checkpointKey)?.let { cur ->
                            com.cloudora.client.transfer.UploadCheckpointStore.save(
                                context,
                                cur.copy(
                                    lastAckedByteOffset = doneBytes,
                                    lastAckedChunkIndex = partNum - 1,
                                    completedParts = ackedParts.entries.sortedBy { it.key }.map {
                                        com.cloudora.client.transfer.CompletedPartInfo(it.key, it.value, multipartPartSize)
                                    },
                                    state = com.cloudora.client.transfer.TransferLifecycleState.UPLOADING,
                                ),
                            )
                        }
                    }
                    onBytesProgress(doneBytes, encryptedSize)
                } catch (ioe: java.io.IOException) {
                    if (shouldCancel() || context == null) throw ioe
                    val recovered = com.cloudora.client.transfer.UploadConnectivityMonitor.awaitConnectivity(
                        context = context,
                        attempt = reconnectAttempt++,
                        shouldCancel = shouldCancel,
                    )
                    if (!recovered) throw ioe
                    refreshResumeStateFromServer()
                }
            }
            if (shouldCancel()) throw IllegalStateException("Upload cancelled")
            val compPartsArr = org.json.JSONArray().apply {
                ackedParts.entries.sortedBy { it.key }.forEach { (pn, et) ->
                    put(JSONObject().apply {
                        put("partNumber", pn)
                        put("etag", et)
                    })
                }
            }
            val compReq = Request.Builder()
                .url("$base/api/delivery/jobs/$jobId/complete-multipart")
                .header("Cookie", cookie)
                .post(JSONObject().put("parts", compPartsArr).toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(compReq).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Multipart complete failed (${resp.code})")
            }
        } else {
            val putBody = cipherFile.asRequestBody(null)
            val putReq = Request.Builder()
                .url(uploadUrl)
                .header("Connection", "close")
                .header("Content-Type", "text/plain")
                .put(putBody)
                .build()
            val directOk = runCatching {
                withNetworkRetry(maxAttempts = 2) {
                    streamHttp.newCall(putReq).execute().use { resp ->
                        if (!resp.isSuccessful) throw IllegalStateException("Direct PUT failed (${resp.code})")
                    }
                }
            }.isSuccess
            if (!directOk) {
                if (onlineDirectProbe) return@runCatching ""
                val proxyReq = Request.Builder()
                    .url("$base/api/delivery/jobs/$jobId/proxy-upload")
                    .header("Cookie", cookie)
                    .header("Connection", "close")
                    .header("Content-Type", "text/plain")
                    .put(cipherFile.asRequestBody(null))
                    .build()
                withNetworkRetry(maxAttempts = 2) {
                    streamHttp.newCall(proxyReq).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            val errTxt = runCatching { resp.body?.string() }.getOrNull().orEmpty()
                            throw IllegalStateException("Staging upload failed (${resp.code}): $errTxt")
                        }
                    }
                }
            }
        }
        val stagedBody = JSONObject().apply {
            if (uploadedDriveFileId.isNotBlank()) put("driveFileId", uploadedDriveFileId)
        }.toString().toRequestBody("application/json".toMediaType())
        val stagedReq = Request.Builder()
            .url("$base/api/delivery/jobs/$jobId/staged")
            .header("Cookie", cookie)
            .post(stagedBody)
            .build()
        http.newCall(stagedReq).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Mark staged failed (${resp.code})")
        }
        jobId
    }

    fun toggleImportantPin(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        entryId: String,
        pinnedImportant: Boolean,
    ): Result<Boolean> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val body = JSONObject().apply {
            put("deviceId", deviceId)
            put("volumeKey", volumeKey)
            put("pinnedImportant", pinnedImportant)
        }.toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url("$base/api/files/${enc(entryId)}/pin")
            .header("Cookie", cookie)
            .patch(body)
            .build()
        http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Pin update failed"))
            j.optBoolean("pinnedImportant", pinnedImportant)
        }
    }

    fun toggleImportantPinAndSync(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        entryId: String,
        pinnedImportant: Boolean,
    ): Result<String> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val body = JSONObject().apply {
            put("deviceId", deviceId)
            put("volumeKey", volumeKey)
            put("pinnedImportant", pinnedImportant)
        }.toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url("$base/api/files/${enc(entryId)}/pin")
            .header("Cookie", cookie)
            .patch(body)
            .build()
        val (nowPinned, status, provider) = http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Pin update failed"))
            Triple(
                j.optBoolean("pinnedImportant", pinnedImportant),
                j.optString("status", ""),
                j.optString("provider", ""),
            )
        }
        val provLabel = provider.ifBlank { "cloud" }
        when {
            !nowPinned -> "Unpinned Important (LRU-eligible)"
            status == "syncing_to_cloud" -> "Pinned Important — syncing to $provLabel"
            status == "stored_in_cloud" || status == "already_in_cloud" -> "Pinned Important (Protected in $provLabel)"
            status == "queued_for_agent" -> "Pinned Important — queued for $provLabel on reconnect"
            else -> "Pinned Important"
        }
    }

    fun saveFilesToCloudLru(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        items: List<RemoteEntryDto>,
    ): Result<String> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val files = items.filter { !it.isDir && it.entryId.isNotBlank() }
        if (files.isEmpty()) throw IllegalStateException("No saveable files selected")
        val arr = org.json.JSONArray()
        for (f in files) {
            arr.put(
                JSONObject().apply {
                    put("entryId", f.entryId)
                    put("volumeKey", f.volumeKey.ifBlank { volumeKey })
                }
            )
        }
        val body = JSONObject().apply {
            put("deviceId", deviceId)
            put("volumeKey", volumeKey)
            put("items", arr)
        }.toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url("$base/api/files/save-cloud-lru")
            .header("Cookie", cookie)
            .post(body)
            .build()
        http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Save to Cloud LRU failed (${resp.code})"))
            val results = j.optJSONArray("results") ?: org.json.JSONArray()
            var syncing = 0
            var stored = 0
            var queued = 0
            var prov = ""
            for (i in 0 until results.length()) {
                val r = results.getJSONObject(i)
                val st = r.optString("status", "")
                if (prov.isBlank()) prov = r.optString("provider", "")
                when (st) {
                    "syncing_to_cloud" -> syncing++
                    "stored_in_cloud", "already_in_cloud" -> stored++
                    "queued_for_agent" -> queued++
                }
            }
            val label = prov.ifBlank { "Cloud LRU" }
            when {
                syncing > 0 -> "Syncing $syncing file(s) to $label LRU (0 Render)"
                stored > 0 -> "Saved $stored file(s) to $label LRU"
                queued > 0 -> "Queued $queued file(s) for $label LRU on reconnect"
                else -> "Saved to $label LRU"
            }
        }
    }

    private fun uploadToFilebaseLruCache(
        base: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        fileId: String,
        cipherBytes: ByteArray,
    ) {
        val initBody = JSONObject().apply {
            put("deviceId", deviceId)
            put("volumeKey", volumeKey)
            put("fileId", fileId)
            put("encryptedSize", cipherBytes.size.toLong())
        }.toString().toRequestBody("application/json".toMediaType())
        val initReq = Request.Builder().url("$base/api/delivery/filebase/cache-init").header("Cookie", cookie).post(initBody).build()
        val (objKey, uploadUrl) = http.newCall(initReq).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Filebase init failed (${resp.code})"))
            j.getString("objectKey") to j.getString("uploadUrl")
        }
        val putReq = Request.Builder()
            .url(uploadUrl)
            .header("Connection", "close")
            .header("Content-Type", "text/plain")
            .put(cipherBytes.toRequestBody(null))
            .build()
        val directOk = runCatching {
            streamHttp.newCall(putReq).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Direct Filebase PUT failed (${resp.code})")
            }
        }.isSuccess
        if (!directOk) {
            val proxyReq = Request.Builder()
                .url("$base/api/delivery/filebase/proxy-upload?objectKey=${enc(objKey)}")
                .header("Cookie", cookie)
                .header("Connection", "close")
                .header("Content-Type", "text/plain")
                .put(cipherBytes.toRequestBody(null))
                .build()
            streamHttp.newCall(proxyReq).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Filebase proxy upload failed (${resp.code})")
            }
        }
        val compBody = JSONObject().apply {
            put("deviceId", deviceId)
            put("volumeKey", volumeKey)
            put("fileId", fileId)
            put("objectKey", objKey)
            put("encryptedSize", cipherBytes.size.toLong())
        }.toString().toRequestBody("application/json".toMediaType())
        val compReq = Request.Builder().url("$base/api/delivery/filebase/cache-complete").header("Cookie", cookie).post(compBody).build()
        http.newCall(compReq).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Filebase complete failed (${resp.code})")
        }
    }

    data class CloudProviderUsage(
        val key: String,
        val controlKey: String,
        val label: String,
        val configured: Boolean,
        val enabled: Boolean,
        val mode: String,
        val priority: Int,
        val activeBytes: Long,
        val budgetBytes: Long,
        val remainingBytes: Long,
        val activeJobs: Int,
        val cachedObjects: Int,
        val classARequests: Long,
        val classALimit: Long,
        val classBRequests: Long,
        val classBLimit: Long,
    )

    data class GoogleDriveAccountItem(
        val id: String,
        val email: String,
        val label: String,
        val enabled: Boolean,
        val mode: String,
        val status: String,
        val limitBytes: Long,
        val pinnedBytes: Long,
        val pinnedCount: Int,
        val lruBytes: Long,
        val lruCount: Int,
        val freeUsableBytes: Long,
    )

    data class GoogleDrivePoolSummary(
        val accountCount: Int,
        val activeAccountCount: Int,
        val totalLimitBytes: Long,
        val totalPinnedBytes: Long,
        val totalLruBytes: Long,
        val totalFreeBytes: Long,
        val accounts: List<GoogleDriveAccountItem>,
    )

    data class CloudJobItem(
        val id: String,
        val provider: String,
        val status: String,
        val encryptedSize: Long,
        val destDeviceId: String,
        val lastError: String,
    )

    data class FilebasePinItem(
        val id: String,
        val deviceId: String,
        val volumeKey: String,
        val fileId: String,
        val name: String,
        val size: Long,
        val objectKey: String,
        val lastAccessedAt: String,
        val pinRequested: Boolean,
    )

    data class CloudServicesSnapshot(
        val primaryProvider: String,
        val zeroRenderOnlineUploads: Boolean,
        val nextOfflineProvider: String,
        val totalIndexedFiles: Int,
        val gdrive: GoogleDrivePoolSummary,
        val providers: List<CloudProviderUsage>,
        val jobs: List<CloudJobItem>,
        val fbItems: List<FilebasePinItem>,
        val warnings: List<String>,
    )

    fun fetchCloudServicesState(serverUrl: String, cookie: String): Result<CloudServicesSnapshot> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        fun getJson(path: String): JSONObject {
            val req = Request.Builder().url("$base$path").header("Cookie", cookie).get().build()
            return http.newCall(req).execute().use { resp ->
                val j = JSONObject(resp.body?.string() ?: "{}")
                if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Request failed (${resp.code})"))
                j
            }
        }
        val usageJson = getJson("/api/cloud/overview")
        val jobsJson = getJson("/api/delivery/jobs")
        val fbJson = getJson("/api/delivery/filebase/cached")

        val routing = usageJson.optJSONObject("routing") ?: JSONObject()
        val primaryProvider = routing.optString("primaryProvider", "tigris")
        val zeroRenderOnlineUploads = routing.optBoolean("zeroRenderOnlineUploads", true)
        val nextOffline = routing.optString("nextOfflineProvider", "")
        val totalIndexed = routing.optInt("totalIndexedFiles", 0)
        val controls = usageJson.optJSONObject("providerControls") ?: JSONObject()

        fun parseProv(key: String, controlKey: String, label: String, obj: JSONObject?): CloudProviderUsage {
            val o = obj ?: JSONObject()
            val ctrl = controls.optJSONObject(controlKey) ?: JSONObject()
            return CloudProviderUsage(
                key = key,
                controlKey = controlKey,
                label = label,
                configured = o.optBoolean("configured", false),
                enabled = ctrl.optBoolean("enabled", o.optBoolean("configured", false)),
                mode = ctrl.optString("mode", if (key == "filebase") "lru_cache" else if (key == "b2") "emergency" else "staging"),
                priority = ctrl.optInt("priority", 9),
                activeBytes = o.optLong("activeBytes", 0L),
                budgetBytes = o.optLong("budgetBytes", 0L),
                remainingBytes = o.optLong("remainingBytes", 0L),
                activeJobs = o.optInt("activeJobs", 0),
                cachedObjects = o.optInt("cachedObjects", 0),
                classARequests = o.optLong("classARequests", 0L),
                classALimit = o.optLong("classALimit", 0L),
                classBRequests = o.optLong("classBRequests", 0L),
                classBLimit = o.optLong("classBLimit", 0L),
            )
        }

        val providers = listOf(
            parseProv("tigris", "tigris", "Tigris", usageJson.optJSONObject("tigris")),
            parseProv("dbbyte", "dbbyte", "DBByte", usageJson.optJSONObject("dbbyte")),
            parseProv("filebase", "filebase", "Filebase", usageJson.optJSONObject("filebase")),
            parseProv("b2", "b2_emergency", "Backblaze B2", usageJson.optJSONObject("b2")),
        )

        val gdJson = usageJson.optJSONObject("gdrive") ?: JSONObject()
        val gdAccountsArr = gdJson.optJSONArray("accounts") ?: JSONArray()
        val gdAccounts = (0 until gdAccountsArr.length()).map { idx ->
            val o = gdAccountsArr.getJSONObject(idx)
            GoogleDriveAccountItem(
                id = o.optString("id", ""),
                email = o.optString("email", ""),
                label = o.optString("label", ""),
                enabled = o.optBoolean("enabled", true),
                mode = o.optString("mode", "lru_cache"),
                status = o.optString("status", "connected"),
                limitBytes = o.optLong("limitBytes", 0L),
                pinnedBytes = o.optLong("pinnedBytes", 0L),
                pinnedCount = o.optInt("pinnedCount", 0),
                lruBytes = o.optLong("lruBytes", 0L),
                lruCount = o.optInt("lruCount", 0),
                freeUsableBytes = o.optLong("freeUsableBytes", 0L),
            )
        }
        val gdrive = GoogleDrivePoolSummary(
            accountCount = gdJson.optInt("accountCount", gdAccounts.size),
            activeAccountCount = gdJson.optInt("activeAccountCount", gdAccounts.count { it.enabled }),
            totalLimitBytes = gdJson.optLong("totalLimitBytes", 0L),
            totalPinnedBytes = gdJson.optLong("totalPinnedBytes", 0L),
            totalLruBytes = gdJson.optLong("totalLruBytes", 0L),
            totalFreeBytes = gdJson.optLong("totalFreeBytes", 0L),
            accounts = gdAccounts,
        )

        val jobsArr = jobsJson.optJSONArray("jobs") ?: JSONArray()
        val jobs = (0 until minOf(jobsArr.length(), 40)).map { idx ->
            val o = jobsArr.getJSONObject(idx)
            CloudJobItem(
                id = o.optString("id", ""),
                provider = if (o.isNull("provider")) "" else o.optString("provider", ""),
                status = o.optString("status", ""),
                encryptedSize = o.optLong("encrypted_size", 0L),
                destDeviceId = o.optString("dest_device_id", ""),
                lastError = if (o.isNull("last_error")) "" else o.optString("last_error", ""),
            )
        }

        val fbArr = fbJson.optJSONArray("items") ?: JSONArray()
        val fbItems = (0 until fbArr.length()).map { idx ->
            val o = fbArr.getJSONObject(idx)
            val rawObjKey = if (o.isNull("objectKey")) "" else o.optString("objectKey", "")
            val rawLastAcc = if (o.isNull("lastAccessedAt")) "" else o.optString("lastAccessedAt", "")
            FilebasePinItem(
                id = o.optString("id", ""),
                deviceId = o.optString("deviceId", ""),
                volumeKey = o.optString("volumeKey", "internal"),
                fileId = o.optString("fileId", ""),
                name = o.optString("name", o.optString("fileId", "")),
                size = o.optLong("size", 0L),
                objectKey = if (rawObjKey == "null") "" else rawObjKey,
                lastAccessedAt = if (rawLastAcc == "null") "" else rawLastAcc,
                pinRequested = o.optBoolean("pinRequested", false),
            )
        }

        val warnArr = usageJson.optJSONArray("warnings") ?: JSONArray()
        val warnings = (0 until warnArr.length()).map { warnArr.optString(it, "") }.filter { it.isNotBlank() }

        CloudServicesSnapshot(
            primaryProvider = primaryProvider,
            zeroRenderOnlineUploads = zeroRenderOnlineUploads,
            nextOfflineProvider = nextOffline,
            totalIndexedFiles = totalIndexed,
            gdrive = gdrive,
            providers = providers,
            jobs = jobs,
            fbItems = fbItems,
            warnings = warnings,
        )
    }

    fun fetchGoogleDriveAuthUrl(serverUrl: String, cookie: String): Result<String> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val req = Request.Builder()
            .url("$base/api/cloud/google-drive/auth-url?origin=${enc(base)}")
            .header("Cookie", cookie)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "OAuth URL failed (${resp.code})"))
            j.optString("authUrl", "")
        }
    }

    data class MintedDriveToken(
        val accountId: String,
        val email: String,
        val accessToken: String,
        val expiresInSec: Long,
    )

    fun mintGoogleDriveAccountToken(serverUrl: String, cookie: String, accountId: String): Result<MintedDriveToken> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val emptyBody = "{}".toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url("$base/api/cloud/google-drive/accounts/${enc(accountId)}/token")
            .header("Cookie", cookie)
            .post(emptyBody)
            .build()
        http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Drive token mint failed (${resp.code})"))
            val token = j.optString("accessToken", "")
            if (token.isBlank()) throw IllegalStateException("Backend returned empty Google Drive access token")
            MintedDriveToken(
                accountId = j.optString("accountId", accountId),
                email = j.optString("email", ""),
                accessToken = token,
                expiresInSec = j.optLong("expiresInSec", 3000L),
            )
        }
    }

    fun checkDropDuplicates(
        serverUrl: String,
        cookie: String,
        receiverDeviceId: String,
        hashes: List<String>,
    ): Result<Set<String>> = runCatching {
        if (!serverUrl.startsWith("http") || cookie.isBlank() || receiverDeviceId.isBlank() || hashes.isEmpty()) {
            throw IllegalStateException("Backend unavailable for duplicate check")
        }
        val base = serverUrl.trim().trimEnd('/')
        val body = JSONObject().apply {
            put("receiverDeviceId", receiverDeviceId)
            put("hashes", org.json.JSONArray(hashes))
        }.toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url("$base/api/devices/drop-check-duplicates")
            .header("Cookie", cookie)
            .post(body)
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Duplicate check failed (${resp.code})")
            val arr = JSONObject(resp.body?.string() ?: "{}").optJSONArray("existingHashes") ?: return@use emptySet()
            buildSet {
                for (i in 0 until arr.length()) {
                    val h = arr.optString(i, "").trim().lowercase()
                    if (h.isNotBlank()) add(h)
                }
            }
        }
    }

    fun dispatchDropTransfer(
        serverUrl: String,
        cookie: String,
        receiverDeviceId: String,
        accountId: String,
        transferId: String,
        manifestJson: JSONObject,
    ): Result<Int> = runCatching {
        if (!serverUrl.startsWith("http") || cookie.isBlank()) {
            throw IllegalStateException("Not signed in to Cloudora backend")
        }
        val base = serverUrl.trim().trimEnd('/')
        val body = JSONObject().apply {
            put("receiverDeviceId", receiverDeviceId)
            put("accountId", accountId)
            put("transferId", transferId)
            put("manifest", manifestJson)
        }.toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url("$base/api/devices/drop-dispatch")
            .header("Cookie", cookie)
            .post(body)
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            val j = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
            if (!resp.isSuccessful) {
                throw IllegalStateException(j.optString("error", "Dispatch failed (${resp.code})"))
            }
            j.optInt("notified", 0)
        }
    }

    fun notifyAgentDropSync(serverUrl: String, cookie: String, accountId: String = ""): Result<Int> = runCatching {
        if (!serverUrl.startsWith("http") || cookie.isBlank()) {
            throw IllegalStateException("Not signed in to Cloudora backend")
        }
        val base = serverUrl.trim().trimEnd('/')
        val body = JSONObject().apply {
            if (accountId.isNotBlank()) put("accountId", accountId)
        }.toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url("$base/api/devices/drop-notify")
            .header("Cookie", cookie)
            .post(body)
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            val j = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
            if (!resp.isSuccessful) {
                throw IllegalStateException(j.optString("error", "Wakeup failed (${resp.code})"))
            }
            j.optInt("notified", 0)
        }
    }

    fun updateProviderControl(serverUrl: String, cookie: String, controlKey: String, mode: String? = null, enabled: Boolean? = null): Result<Unit> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val payload = JSONObject().apply {
            if (mode != null) put("mode", mode)
            if (enabled != null) put("enabled", enabled)
        }.toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url("$base/api/cloud/providers/${enc(controlKey)}").header("Cookie", cookie).patch(payload).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val j = JSONObject(resp.body?.string() ?: "{}")
                throw IllegalStateException(j.optString("error", "Update failed (${resp.code})"))
            }
        }
    }

    fun testProviderConnection(serverUrl: String, cookie: String, controlKey: String): Result<String> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val empty = "{}".toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url("$base/api/cloud/providers/${enc(controlKey)}/test").header("Cookie", cookie).post(empty).build()
        http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Probe failed (${resp.code})"))
            "$controlKey reachable & verified"
        }
    }

    fun updateDriveAccount(serverUrl: String, cookie: String, accountId: String, mode: String? = null, enabled: Boolean? = null): Result<Unit> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val payload = JSONObject().apply {
            if (mode != null) put("mode", mode)
            if (enabled != null) put("enabled", enabled)
        }.toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url("$base/api/cloud/google-drive/accounts/${enc(accountId)}").header("Cookie", cookie).patch(payload).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val j = JSONObject(resp.body?.string() ?: "{}")
                throw IllegalStateException(j.optString("error", "Update failed (${resp.code})"))
            }
        }
    }

    fun refreshDriveQuota(serverUrl: String, cookie: String, accountId: String): Result<Unit> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val empty = "{}".toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url("$base/api/cloud/google-drive/accounts/${enc(accountId)}/refresh-quota").header("Cookie", cookie).post(empty).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val j = JSONObject(resp.body?.string() ?: "{}")
                throw IllegalStateException(j.optString("error", "Quota refresh failed (${resp.code})"))
            }
        }
    }

    fun evictDriveLru(serverUrl: String, cookie: String, accountId: String, bytesToFree: Long = 512L * 1024L * 1024L): Result<String> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val body = JSONObject().put("bytesToFree", bytesToFree).toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url("$base/api/cloud/google-drive/accounts/${enc(accountId)}/evict").header("Cookie", cookie).post(body).build()
        http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Evict failed (${resp.code})"))
            "LRU evicted ${j.optInt("evictedCount", 0)} file(s)"
        }
    }

    fun disconnectDriveAccount(serverUrl: String, cookie: String, accountId: String): Result<Unit> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val req = Request.Builder().url("$base/api/cloud/google-drive/accounts/${enc(accountId)}").header("Cookie", cookie).delete().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val j = JSONObject(resp.body?.string() ?: "{}")
                throw IllegalStateException(j.optString("error", "Disconnect failed (${resp.code})"))
            }
        }
    }

    fun purgeProviderData(serverUrl: String, cookie: String, provider: String): Result<String> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val req = Request.Builder()
            .url("$base/api/cloud/providers/${enc(provider)}/purge")
            .header("Cookie", cookie)
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Delete failed (${resp.code})"))
            "Deleted ${j.optInt("deletedCount", 0)} object(s)"
        }
    }

    fun purgeDriveAccountData(serverUrl: String, cookie: String, accountId: String): Result<String> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val req = Request.Builder()
            .url("$base/api/cloud/google-drive/accounts/${enc(accountId)}/purge")
            .header("Cookie", cookie)
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Delete failed (${resp.code})"))
            "Deleted ${j.optInt("deletedCount", 0)} file(s)"
        }
    }

    data class FlowLogItem(
        val id: String,
        val direction: String,
        val stage: String,
        val provider: String,
        val accountLabel: String,
        val role: String,
        val deviceId: String,
        val fileId: String,
        val sizeBytes: Long,
        val durationMs: Long,
        val status: String,
        val detail: String,
        val createdAt: String,
    )

    fun fetchFlowLogs(serverUrl: String, cookie: String, limit: Int = 80): Result<List<FlowLogItem>> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val req = Request.Builder().url("$base/api/cloud/flow-logs?limit=$limit").header("Cookie", cookie).get().build()
        http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Flow logs failed (${resp.code})"))
            val arr = j.optJSONArray("logs")
            val out = mutableListOf<FlowLogItem>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    out.add(
                        FlowLogItem(
                            id = o.optString("id", ""),
                            direction = o.optString("direction", ""),
                            stage = o.optString("stage", ""),
                            provider = o.optString("provider", ""),
                            accountLabel = o.optString("account_label", ""),
                            role = o.optString("role", ""),
                            deviceId = o.optString("device_id", ""),
                            fileId = o.optString("file_id", ""),
                            sizeBytes = o.optLong("size_bytes", 0L),
                            durationMs = o.optLong("duration_ms", 0L),
                            status = o.optString("status", "ok"),
                            detail = o.optString("detail", ""),
                            createdAt = o.optString("created_at", ""),
                        )
                    )
                }
            }
            out
        }
    }

    fun clearFlowLogs(serverUrl: String, cookie: String): Result<Int> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val req = Request.Builder().url("$base/api/cloud/flow-logs").header("Cookie", cookie).delete().build()
        http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Clear logs failed (${resp.code})"))
            j.optInt("deletedCount", 0)
        }
    }

    fun switchPrimaryCloudProvider(serverUrl: String, cookie: String, primaryProvider: String): Result<String> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val body = JSONObject().put("primaryProvider", primaryProvider)
            .toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url("$base/api/delivery/routing/primary").header("Cookie", cookie).post(body).build()
        http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Switch failed (${resp.code})"))
            j.optString("primaryProvider", primaryProvider)
        }
    }

    fun setZeroRenderOnlineUploads(serverUrl: String, cookie: String, enabled: Boolean): Result<Boolean> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val body = JSONObject().put("zeroRenderOnlineUploads", enabled)
            .toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url("$base/api/delivery/routing/primary").header("Cookie", cookie).post(body).build()
        http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Update failed (${resp.code})"))
            j.optBoolean("zeroRenderOnlineUploads", enabled)
        }
    }

    fun runCloudCleanup(serverUrl: String, cookie: String, purgeFailed: Boolean): Result<String> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val body = JSONObject().put("purgeFailed", purgeFailed)
            .toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url("$base/api/delivery/cleanup").header("Cookie", cookie).post(body).build()
        http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Cleanup failed (${resp.code})"))
            if (purgeFailed) {
                "Cleared ${j.optInt("purgedFailed", 0)} failed/stuck job(s)"
            } else {
                val total = j.optInt("cleanedDelivered", 0) + j.optInt("cleanedExpired", 0)
                "Cleaned $total expired/delivered object(s)"
            }
        }
    }

    fun evictFilebaseItem(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        fileId: String,
    ): Result<Unit> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val req = Request.Builder()
            .url("$base/api/delivery/filebase/cached/${enc(deviceId)}/${enc(volumeKey)}/${enc(fileId)}")
            .header("Cookie", cookie)
            .delete()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val j = JSONObject(resp.body?.string() ?: "{}")
                throw IllegalStateException(j.optString("error", "Evict failed (${resp.code})"))
            }
        }
    }

    fun syncFilebasePinItem(serverUrl: String, cookie: String, item: FilebasePinItem): Result<Boolean> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val dlReq = Request.Builder()
            .url("$base/api/transfers/download?deviceId=${enc(item.deviceId)}&volumeKey=${enc(item.volumeKey)}&fileId=${enc(item.fileId)}")
            .header("Cookie", cookie)
            .get()
            .build()
        val cipherBytes = streamHttp.newCall(dlReq).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching false
            resp.body?.bytes() ?: return@runCatching false
        }
        uploadToFilebaseLruCache(base, cookie, item.deviceId, item.volumeKey, item.fileId, cipherBytes)
        true
    }

    fun pinAndSyncFilesToFilebase(
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        items: List<RemoteEntryDto>,
    ): Result<Pair<Int, Int>> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val files = items.filter { !it.isDir }
        if (files.isEmpty()) return@runCatching 0 to 0
        val arr = JSONArray()
        for (f in files) {
            arr.put(JSONObject().apply {
                put("deviceId", deviceId)
                put("volumeKey", f.volumeKey.ifBlank { volumeKey })
                put("fileId", f.entryId.ifBlank { f.relativePath })
                put("name", f.name)
                put("size", f.size)
            })
        }
        val pinBody = JSONObject().apply {
            put("items", arr)
            put("pinned", true)
        }.toString().toRequestBody("application/json".toMediaType())
        val pinReq = Request.Builder().url("$base/api/delivery/filebase/pin").header("Cookie", cookie).post(pinBody).build()
        http.newCall(pinReq).execute().use { resp ->
            if (!resp.isSuccessful) {
                val j = JSONObject(resp.body?.string() ?: "{}")
                throw IllegalStateException(j.optString("error", "Pin failed (${resp.code})"))
            }
        }
        var synced = 0
        for (f in files) {
            val pinItem = FilebasePinItem(
                id = "$deviceId:${f.volumeKey.ifBlank { volumeKey }}:${f.entryId.ifBlank { f.relativePath }}",
                deviceId = deviceId,
                volumeKey = f.volumeKey.ifBlank { volumeKey },
                fileId = f.entryId.ifBlank { f.relativePath },
                name = f.name,
                size = f.size,
                objectKey = "",
                lastAccessedAt = "",
                pinRequested = true,
            )
            if (syncFilebasePinItem(serverUrl, cookie, pinItem).getOrDefault(false)) {
                synced++
            }
        }
        synced to files.size
    }

    fun fetchEncryptionMetadata(serverUrl: String, cookie: String): Result<JSONObject> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val req = Request.Builder()
            .url("$base/api/encryption/metadata")
            .header("Cookie", cookie)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Metadata fetch failed (${resp.code})"))
            j
        }
    }

    /**
     * Recovers and unlocks the user's v3 ARK and category Vault Keys on Android Client
     * using either a 256-bit Recovery Secret or the recovery Password (Argon2id),
     * then persists them sealed by AndroidKeyStore AES-256-GCM.
     */
    fun recoverArkHierarchy(
        prefs: ClientPrefs,
        serverUrl: String,
        cookie: String,
        recoverySecretB64: String? = null,
        password: String? = null,
    ): Result<String> = runCatching {
        val meta = fetchEncryptionMetadata(serverUrl, cookie).getOrThrow()
        if (!meta.optBoolean("initialized", false)) {
            throw IllegalStateException("V3 security hierarchy is not initialized on this account")
        }
        val userId = meta.optString("userId", "")
        if (userId.isBlank()) throw IllegalStateException("Missing userId in encryption metadata")
        val arkVersion = meta.optInt("arkVersion", 1)
        val backups = meta.optJSONArray("recoveryBackups")
            ?: throw IllegalStateException("No recovery backups found")

        var ark: ByteArray? = null
        if (!recoverySecretB64.isNullOrBlank()) {
            for (i in 0 until backups.length()) {
                val b = backups.optJSONObject(i) ?: continue
                if (b.optString("method") == "recovery_secret") {
                    ark = com.cloudora.client.crypto.E2eeCrypto.unlockArkWithRecoverySecret(
                        secretB64 = recoverySecretB64,
                        encryptedArkBackup = b.getString("encryptedArkBackup"),
                        recoveryNonce = b.getString("recoveryNonce"),
                        userId = userId,
                        arkVersion = b.optInt("arkVersion", arkVersion),
                    )
                    break
                }
            }
        } else if (!password.isNullOrBlank()) {
            for (i in 0 until backups.length()) {
                val b = backups.optJSONObject(i) ?: continue
                if (b.optString("method") == "password") {
                    val kdf = b.optJSONObject("kdfParameters")
                    val ops = kdf?.optLong("opsLimit", 2L) ?: 2L
                    val mem = kdf?.optLong("memLimit", 67108864L) ?: 67108864L
                    ark = com.cloudora.client.crypto.E2eeCrypto.unlockArkWithPassword(
                        password = password,
                        encryptedArkBackup = b.getString("encryptedArkBackup"),
                        recoveryNonce = b.getString("recoveryNonce"),
                        recoverySalt = b.getString("recoverySalt"),
                        opsLimit = ops,
                        memLimit = mem,
                        userId = userId,
                        arkVersion = b.optInt("arkVersion", arkVersion),
                    )
                    break
                }
            }
        } else {
            throw IllegalArgumentException("Provide recoverySecretB64 or password")
        }

        val resolvedArk = ark ?: throw IllegalStateException("Matching active recovery backup not found")
        val vaultKeys = mutableMapOf<String, Pair<ByteArray, Int>>()
        val vaults = meta.optJSONArray("vaults")
        if (vaults != null) {
            for (i in 0 until vaults.length()) {
                val v = vaults.optJSONObject(i) ?: continue
                val status = v.optString("status", "active")
                if (status != "active" && status != "rotated") continue
                val vId = v.optString("vaultId", "")
                val vVer = v.optInt("keyVersion", 1)
                val wrapped = v.optString("wrappedVaultKey", "")
                val nonce = v.optString("wrappingNonce", "")
                if (vId.isNotBlank() && wrapped.isNotBlank() && nonce.isNotBlank()) {
                    val unwrapped = com.cloudora.client.crypto.E2eeCrypto.unwrapVaultKeyWithArk(
                        ark = resolvedArk,
                        wrappedVaultKey = wrapped,
                        wrappingNonce = nonce,
                        userId = userId,
                        vaultId = vId,
                        keyVersion = vVer,
                    )
                    val existing = vaultKeys[vId]
                    if (existing == null || vVer > existing.second) {
                        existing?.first?.fill(0)
                        vaultKeys[vId] = unwrapped to vVer
                    } else {
                        unwrapped.fill(0)
                    }
                }
            }
        }
        prefs.saveV3Hierarchy(userId, resolvedArk, arkVersion, vaultKeys)
        resolvedArk.fill(0)
        vaultKeys.values.forEach { it.first.fill(0) }
        com.cloudora.client.crypto.KeystoreManager.hardwareSecurityLevel()
    }

    /**
     * Unlocks an approved Master RSA-2048 shared packet (or account masterLock) using the user's
     * Long Master Password: Argon2id -> Master RSA-2048 Private Key -> decrypts { ARK, VRK }
     * and saves ARK, 4 Vault Keys, and VRK locally in encrypted AndroidKeyStore storage.
     */
    fun unlockWithMasterPassword(
        prefs: ClientPrefs,
        serverUrl: String,
        cookie: String,
        masterPassword: String,
    ): Result<String> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val meta = fetchEncryptionMetadata(base, cookie).getOrThrow()
        val userId = meta.optString("userId", "")
        if (userId.isBlank()) throw IllegalStateException("Missing userId in encryption metadata")
        val arkVersion = meta.optInt("arkVersion", 1)

        val serverMasterLock = meta.optJSONObject("masterLock")
        val pendingJson = prefs.getPendingMasterPacket()?.let { runCatching { JSONObject(it) }.getOrNull() }
        val lockCandidates = listOfNotNull(serverMasterLock, pendingJson)
        val pwCandidates = listOf(masterPassword, masterPassword.trim()).distinct().filter { it.isNotEmpty() }

        var unlockedPair: Triple<ByteArray, Int, Pair<ByteArray, Int>?>? = null

        for (lockObj in lockCandidates) {
            for (pw in pwCandidates) {
                val res = runCatching {
                    com.cloudora.client.crypto.E2eeCrypto.unlockMasterRsaLock(
                        masterPassword = pw,
                        userId = userId,
                        masterLock = lockObj,
                    )
                }.getOrNull()
                if (res != null) {
                    val arkB = com.cloudora.client.crypto.E2eeCrypto.fromB64Url(res.getString("arkB64"))
                    val arkV = res.optInt("arkVersion", arkVersion)
                    val vrkB = res.optString("vrkB64", "").takeIf { it.isNotBlank() }?.let {
                        com.cloudora.client.crypto.E2eeCrypto.fromB64Url(it)
                    }
                    val vrkV = res.optInt("vrkVersion", 1)
                    unlockedPair = Triple(arkB, arkV, vrkB?.let { it to vrkV })
                    break
                }
            }
            if (unlockedPair != null) break
        }

        // Fallback to ARK recovery backups (password / 256-bit recovery_secret) if masterLock failed or absent
        if (unlockedPair == null) {
            val backups = meta.optJSONArray("recoveryBackups")
            if (backups != null) {
                for (i in 0 until backups.length()) {
                    val b = backups.optJSONObject(i) ?: continue
                    val method = b.optString("method", "")
                    val encArk = b.optString("encryptedArkBackup", "")
                    val nonce = b.optString("recoveryNonce", "")
                    val bVer = b.optInt("arkVersion", arkVersion)
                    if (encArk.isBlank() || nonce.isBlank()) continue
                    for (pw in pwCandidates) {
                        val arkAttempt = when (method) {
                            "password" -> {
                                val salt = b.optString("recoverySalt", "")
                                val kdf = b.optJSONObject("kdfParameters")
                                val ops = kdf?.optLong("opsLimit", 2L) ?: 2L
                                val mem = kdf?.optLong("memLimit", 67108864L) ?: 67108864L
                                if (salt.isNotBlank()) {
                                    runCatching {
                                        com.cloudora.client.crypto.E2eeCrypto.unlockArkWithPassword(
                                            password = pw,
                                            encryptedArkBackup = encArk,
                                            recoveryNonce = nonce,
                                            recoverySalt = salt,
                                            opsLimit = ops,
                                            memLimit = mem,
                                            userId = userId,
                                            arkVersion = bVer,
                                        )
                                    }.getOrNull()
                                } else null
                            }
                            "recovery_secret" -> runCatching {
                                com.cloudora.client.crypto.E2eeCrypto.unlockArkWithRecoverySecret(
                                    secretB64 = pw,
                                    encryptedArkBackup = encArk,
                                    recoveryNonce = nonce,
                                    userId = userId,
                                    arkVersion = bVer,
                                )
                            }.getOrNull()
                            else -> null
                        }
                        if (arkAttempt != null) {
                            val legacyVrk = pwCandidates.firstNotNullOfOrNull { p ->
                                runCatching {
                                    val recReq = Request.Builder().url("$base/api/keys/recovery").header("Cookie", cookie).get().build()
                                    http.newCall(recReq).execute().use { resp ->
                                        if (!resp.isSuccessful) return@use null
                                        val j = JSONObject(resp.body?.string() ?: "{}")
                                        val sB64 = j.optString("saltB64", "")
                                        val wVrk = j.optString("wrappedVrk", "")
                                        val kVer = j.optInt("keyVersion", 1)
                                        if (sB64.isNotBlank() && wVrk.isNotBlank()) {
                                            com.cloudora.client.crypto.E2eeCrypto.unlockWithRecovery(p, sB64, wVrk) to kVer
                                        } else null
                                    }
                                }.getOrNull()
                            }
                            unlockedPair = Triple(arkAttempt, bVer, legacyVrk)
                            break
                        }
                    }
                    if (unlockedPair != null) break
                }
            }
        }

        val resolved = unlockedPair
            ?: throw IllegalStateException("Decryption failed: Long Master Password or Recovery Key does not match this account.")

        val resolvedArk = resolved.first
        val arkVer = resolved.second
        val resolvedVrkPair = resolved.third
        val vaultKeys = mutableMapOf<String, Pair<ByteArray, Int>>()
        val vaults = meta.optJSONArray("vaults")
        if (vaults != null) {
            for (i in 0 until vaults.length()) {
                val v = vaults.optJSONObject(i) ?: continue
                val status = v.optString("status", "active")
                if (status != "active" && status != "rotated") continue
                val vId = v.optString("vaultId", "")
                val vVer = v.optInt("keyVersion", 1)
                val wrapped = v.optString("wrappedVaultKey", "")
                val nonce = v.optString("wrappingNonce", "")
                if (vId.isNotBlank() && wrapped.isNotBlank() && nonce.isNotBlank()) {
                    runCatching {
                        com.cloudora.client.crypto.E2eeCrypto.unwrapVaultKeyWithArk(
                            ark = resolvedArk,
                            wrappedVaultKey = wrapped,
                            wrappingNonce = nonce,
                            userId = userId,
                            vaultId = vId,
                            keyVersion = vVer,
                        )
                    }.onSuccess { unwrapped ->
                        val existing = vaultKeys[vId]
                        if (existing == null || vVer > existing.second) {
                            existing?.first?.fill(0)
                            vaultKeys[vId] = unwrapped to vVer
                        } else {
                            unwrapped.fill(0)
                        }
                    }
                }
            }
        }
        if (resolvedVrkPair != null) {
            prefs.saveVaultKey(com.cloudora.client.crypto.E2eeCrypto.toB64Url(resolvedVrkPair.first), resolvedVrkPair.second)
            resolvedVrkPair.first.fill(0)
        }
        prefs.saveV3Hierarchy(userId, resolvedArk, arkVer, vaultKeys)
        prefs.clearPendingMasterPacket()
        resolvedArk.fill(0)
        vaultKeys.values.forEach { it.first.fill(0) }
        com.cloudora.client.crypto.KeystoreManager.hardwareSecurityLevel()
    }

    /**
     * Enrolls this Android client device's RSA-2048 / X25519 / Ed25519 identity in `/api/encryption/device/enroll`
     * and unwraps any approved sync packet (`encryptedKeyEnvelope`).
     * Returns "SYNCED", "AWAITING_MASTER_PASSWORD", "PENDING_APPROVAL", or "NOT_INITIALIZED".
     */
    fun enrollAndSyncWithWebApproval(
        prefs: ClientPrefs,
        serverUrl: String,
        cookie: String,
    ): Result<String> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val devId = prefs.getOrCreateClientV3DeviceIdentity()
        try {
            val meta = fetchEncryptionMetadata(base, cookie).getOrThrow()
            if (!meta.optBoolean("initialized", false)) {
                prefs.clearVaultKey()
                prefs.clearV3Hierarchy()
                return@runCatching "NOT_INITIALIZED"
            }
            val userId = meta.optString("userId", "")
            val arkVersion = meta.optInt("arkVersion", 1)
            val staleMismatch = com.cloudora.client.crypto.E2eeCrypto.activeUserId.isNotBlank() &&
                (com.cloudora.client.crypto.E2eeCrypto.activeUserId != userId ||
                    com.cloudora.client.crypto.E2eeCrypto.activeArkVersion != arkVersion)
            if (staleMismatch) {
                prefs.clearVaultKey()
                prefs.clearV3Hierarchy()
            }
            if (!staleMismatch && prefs.getVaultKey() != null && com.cloudora.client.crypto.E2eeCrypto.activeVaultKeys.isNotEmpty()) {
                return@runCatching "SYNCED"
            }
            val devices = meta.optJSONArray("devices")
            var enrolledObj: JSONObject? = null
            if (devices != null) {
                for (i in 0 until devices.length()) {
                    val d = devices.optJSONObject(i) ?: continue
                    if (d.optString("deviceId") == devId.deviceId) {
                        enrolledObj = d
                        break
                    }
                }
            }
            val rsaPub = runCatching { com.cloudora.client.crypto.KeystoreManager.getRsaPublicKeySpkiB64() }.getOrNull()
            if (enrolledObj == null || (!rsaPub.isNullOrBlank() && enrolledObj.optString("rsaPublicKey", "").isBlank())) {
                prefs.clearPendingMasterPacket()
                val enrollBody = JSONObject().apply {
                    put("deviceId", devId.deviceId)
                    put("deviceName", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim().ifBlank { "Android Client" })
                    put("platform", "android")
                    put("publicKeyBox", devId.boxPublicKey)
                    put("publicKeySign", devId.signPublicKey)
                    if (!rsaPub.isNullOrBlank()) {
                        put("publicKeyRsa", rsaPub)
                        put("keyWrapAlgorithm", "rsa-oaep-2048+x25519")
                    }
                    put("fingerprint", devId.fingerprint)
                    put("hardwareSecurityLevel", com.cloudora.client.crypto.KeystoreManager.hardwareSecurityLevel())
                    put("arkVersion", arkVersion)
                    put("markEnrolled", false)
                }
                val req = Request.Builder()
                    .url("$base/api/encryption/device/enroll")
                    .header("Cookie", cookie)
                    .post(enrollBody.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                http.newCall(req).execute().close()
                if (enrolledObj == null) return@runCatching "PENDING_APPROVAL"
            }

            if (enrolledObj.optString("enrollmentStatus") == "revoked") {
                prefs.clearVaultKey()
                prefs.clearV3Hierarchy()
                throw IllegalStateException("This Android device was revoked")
            }

            val pendingStr = prefs.getPendingMasterPacket()
            if (!pendingStr.isNullOrBlank()) {
                val pArkVer = runCatching { JSONObject(pendingStr).optInt("arkVersion", -1) }.getOrDefault(-1)
                if (pArkVer == arkVersion) {
                    return@runCatching "AWAITING_MASTER_PASSWORD"
                } else {
                    prefs.clearPendingMasterPacket()
                }
            }

            val envStr = enrolledObj.optString("encryptedKeyEnvelope", "")
            if (envStr.isBlank() || envStr == "null") {
                return@runCatching "PENDING_APPROVAL"
            }

            val envJson = JSONObject(envStr)
            var syncJson: JSONObject? = null
            val rsaEnv = envJson.optJSONObject("rsaEnvelope")
            if (rsaEnv != null) {
                syncJson = runCatching {
                    val plainBytes = com.cloudora.client.crypto.KeystoreManager.rsaUnwrapHybrid(
                        rsaWrappedKeyB64 = rsaEnv.getString("rsaWrappedKeyB64"),
                        payloadIvB64 = rsaEnv.getString("payloadIvB64"),
                        payloadCipherB64 = rsaEnv.getString("payloadCipherB64"),
                    )
                    val parsed = JSONObject(String(plainBytes, Charsets.UTF_8))
                    plainBytes.fill(0)
                    parsed
                }.getOrNull()
            }
            if (syncJson == null) {
                val myBoxPubBytes = com.cloudora.client.crypto.E2eeCrypto.fromB64Url(devId.boxPublicKey)
                syncJson = com.cloudora.client.crypto.E2eeCrypto.decryptDeviceSyncPayload(
                    envelopeJson = envStr,
                    myBoxPriv = devId.boxSecretKey,
                    myBoxPub = myBoxPubBytes,
                    myDeviceId = devId.deviceId,
                )
            }

            // If packet is locked with Master RSA-2048, save the locked packet and require user's Long Master Password!
            val packetMasterLock = syncJson.optJSONObject("masterLock") ?: meta.optJSONObject("masterLock")
            if (syncJson.optString("packetType") == "master-rsa-2048-locked" || packetMasterLock != null) {
                if (packetMasterLock != null) {
                    prefs.savePendingMasterPacket(packetMasterLock.toString())
                }
                return@runCatching "AWAITING_MASTER_PASSWORD"
            }

            val vrkB64 = syncJson.optString("vrkB64", "")
            val vrkVer = syncJson.optInt("vrkVersion", 1)
            if (vrkB64.isNotBlank()) {
                prefs.saveVaultKey(vrkB64, vrkVer)
            }
            val arkB64 = syncJson.optString("arkB64", "")
            val syncedArkVer = syncJson.optInt("arkVersion", arkVersion)
            if (arkB64.isNotBlank() && userId.isNotBlank()) {
                val resolvedArk = com.cloudora.client.crypto.E2eeCrypto.fromB64Url(arkB64)
                val vaultKeys = mutableMapOf<String, Pair<ByteArray, Int>>()
                val vaults = meta.optJSONArray("vaults")
                if (vaults != null) {
                    for (i in 0 until vaults.length()) {
                        val v = vaults.optJSONObject(i) ?: continue
                        val status = v.optString("status", "active")
                        if (status != "active" && status != "rotated") continue
                        val vId = v.optString("vaultId", "")
                        val vVer = v.optInt("keyVersion", 1)
                        val wrapped = v.optString("wrappedVaultKey", "")
                        val nonce = v.optString("wrappingNonce", "")
                        if (vId.isNotBlank() && wrapped.isNotBlank() && nonce.isNotBlank()) {
                            runCatching {
                                com.cloudora.client.crypto.E2eeCrypto.unwrapVaultKeyWithArk(
                                    ark = resolvedArk,
                                    wrappedVaultKey = wrapped,
                                    wrappingNonce = nonce,
                                    userId = userId,
                                    vaultId = vId,
                                    keyVersion = vVer,
                                )
                            }.onSuccess { unwrapped ->
                                val existing = vaultKeys[vId]
                                if (existing == null || vVer > existing.second) {
                                    existing?.first?.fill(0)
                                    vaultKeys[vId] = unwrapped to vVer
                                } else {
                                    unwrapped.fill(0)
                                }
                            }
                        }
                    }
                }
                prefs.saveV3Hierarchy(userId, resolvedArk, syncedArkVer, vaultKeys)
                resolvedArk.fill(0)
                vaultKeys.values.forEach { it.first.fill(0) }
            }
            "SYNCED"
        } finally {
            devId.boxSecretKey.fill(0)
        }
    }

    /**
     * Recursively uploads a user-selected SAF directory tree directly into [targetParentDir],
     * creating all nested subfolders and uploading every file inside without truncation.
     */
    fun uploadTreeUriRecursive(
        context: Context,
        serverUrl: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        targetParentDir: String,
        treeUri: Uri,
        prefs: ClientPrefs,
        onProgress: (doneFiles: Int, totalFiles: Int, currentName: String, uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _, _, _, _ -> },
    ): Triple<Int, Int, Int> {
        val rootDoc = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IllegalStateException("Cannot open selected folder")
        val cleanParent = targetParentDir.trim('/')
        val rootName = rootDoc.name?.takeIf { it.isNotBlank() } ?: "UploadedFolder"
        ensureFolderExists(serverUrl, cookie, deviceId, volumeKey, cleanParent, rootName).getOrThrow()
        val rootRemotePath = if (cleanParent.isBlank()) rootName else "$cleanParent/$rootName"

        val collected = mutableListOf<Triple<androidx.documentfile.provider.DocumentFile, String, String>>()
        val dirsToEnsure = mutableListOf<Pair<String, String>>()

        fun walk(dir: androidx.documentfile.provider.DocumentFile, remoteDir: String) {
            for (child in dir.listFiles()) {
                val cName = child.name ?: continue
                if (cName.startsWith(".")) continue
                if (child.isDirectory) {
                    val subRemote = "$remoteDir/$cName"
                    dirsToEnsure.add(remoteDir to cName)
                    walk(child, subRemote)
                } else if (child.isFile) {
                    collected.add(Triple(child, remoteDir, cName))
                }
            }
        }
        walk(rootDoc, rootRemotePath)

        for ((pDir, fName) in dirsToEnsure) {
            ensureFolderExists(serverUrl, cookie, deviceId, volumeKey, pDir, fName)
        }

        val totalFiles = collected.size
        val totalAllBytes = collected.sumOf { it.first.length().coerceAtLeast(0L) }
        val trackerEntries = collected.map { (doc, remoteDir, name) ->
            UploadFileEntry(
                id = doc.uri.toString(),
                name = name,
                relativePath = "$remoteDir/$name",
                totalBytes = doc.length().coerceAtLeast(0L),
                status = UploadFileStatus.PENDING,
            )
        }
        UploadProgressTracker.startSession(
            mode = "Folder Upload",
            totalFiles = totalFiles,
            totalBytes = totalAllBytes,
            files = trackerEntries,
        )
        val dirExistingCache = mutableMapOf<String, Map<String, Long>>()
        var uploaded = 0
        var skipped = 0
        var failed = 0
        var completedBytes = 0L

        beginThumbBatch()
        try {
            for ((idx, entry) in collected.withIndex()) {
                val (doc, remoteDir, name) = entry
                val docId = doc.uri.toString()
                val size = doc.length().coerceAtLeast(0L)
                val bytesBefore = completedBytes
                val existing = dirExistingCache[remoteDir] ?: (
                    listAllEntriesInDir(serverUrl, cookie, deviceId, volumeKey, remoteDir)
                        .getOrNull()
                        ?.filter { !it.isDir }
                        ?.associate { it.name to it.size }
                        ?: emptyMap()
                    ).also { dirExistingCache[remoteDir] = it }

                if (existing[name] == size) {
                    skipped++
                    completedBytes += size
                    UploadProgressTracker.updateFileProgress(docId, name, idx + 1, size, size, bytesBefore)
                    UploadProgressTracker.recordFileOutcome(fileId = docId, fileName = name, skipped = true)
                    onProgress(idx + 1, totalFiles, name, size, size)
                    continue
                }
                onProgress(idx, totalFiles, name, 0L, size)
                val res = uploadUriInChunks(
                    context = context,
                    serverUrl = serverUrl,
                    cookie = cookie,
                    deviceId = deviceId,
                    volumeKey = volumeKey,
                    targetDir = remoteDir,
                    fileName = name,
                    totalSize = size,
                    sourceUri = doc.uri,
                    prefs = prefs,
                    onProgress = { done, tot ->
                        UploadProgressTracker.updateFileProgress(docId, name, idx + 1, done, tot, bytesBefore)
                        onProgress(idx, totalFiles, name, done, tot)
                    },
                )
                completedBytes += size
                if (res.isSuccess) {
                    uploaded++
                    val resumed = res.getOrNull()?.resumedFromBytes ?: 0L
                    UploadProgressTracker.recordFileOutcome(fileId = docId, fileName = name, uploaded = true, resumedFromBytes = resumed)
                } else {
                    failed++
                    UploadProgressTracker.recordFileOutcome(fileId = docId, fileName = name, failed = true, error = res.exceptionOrNull()?.message)
                }
            }
        } finally {
            endThumbBatch(serverUrl, cookie, deviceId, volumeKey)
        }
        listEtagCache.clear()
        return Triple(uploaded, skipped, failed)
    }

    data class E2eeDeviceInfo(
        val deviceId: String,
        val deviceName: String,
        val platform: String,
        val boxPublicKey: String,
        val signPublicKey: String,
        val rsaPublicKey: String,
        val keyWrapAlgorithm: String,
        val fingerprint: String,
        val hardwareSecurityLevel: String,
        val enrollmentStatus: String,
        val hasEnvelope: Boolean,
        val arkVersion: Int,
        val isCurrentDevice: Boolean,
    )

    fun fetchE2eeDevices(
        prefs: ClientPrefs,
        serverUrl: String,
        cookie: String,
    ): Result<List<E2eeDeviceInfo>> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val myDevId = prefs.getOrCreateClientV3DeviceIdentity().also { it.boxSecretKey.fill(0) }.deviceId
        val req = Request.Builder()
            .url("$base/api/encryption/devices")
            .header("Cookie", cookie)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            val j = JSONObject(raw)
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Failed to load E2EE devices (${resp.code})"))
            val arr = j.optJSONArray("devices") ?: org.json.JSONArray()
            buildList {
                for (i in 0 until arr.length()) {
                    val d = arr.optJSONObject(i) ?: continue
                    val id = d.optString("deviceId", "")
                    if (id.isBlank()) continue
                    add(
                        E2eeDeviceInfo(
                            deviceId = id,
                            deviceName = d.optString("deviceName", id),
                            platform = d.optString("platform", "unknown"),
                            boxPublicKey = d.optString("boxPublicKey", ""),
                            signPublicKey = d.optString("signPublicKey", ""),
                            rsaPublicKey = d.optString("rsaPublicKey", "").let { if (it == "null") "" else it },
                            keyWrapAlgorithm = d.optString("keyWrapAlgorithm", "x25519"),
                            fingerprint = d.optString("fingerprint", ""),
                            hardwareSecurityLevel = d.optString("hardwareSecurityLevel", ""),
                            enrollmentStatus = d.optString("enrollmentStatus", "pending_approval"),
                            hasEnvelope = d.optBoolean("hasEnvelope", false),
                            arkVersion = d.optInt("arkVersion", 1),
                            isCurrentDevice = id == myDevId,
                        )
                    )
                }
            }
        }
    }

    fun approveE2eeDevice(
        prefs: ClientPrefs,
        serverUrl: String,
        cookie: String,
        target: E2eeDeviceInfo,
    ): Result<Unit> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val (vrk, vrkVer) = prefs.getVaultKey()
            ?: throw IllegalStateException("Unlock E2EE vault before approving devices")
        val ark = com.cloudora.client.crypto.E2eeCrypto.activeArk
            ?: throw IllegalStateException("ARK is not unlocked on this device")
        val arkVer = com.cloudora.client.crypto.E2eeCrypto.activeArkVersion
        val userId = com.cloudora.client.crypto.E2eeCrypto.activeUserId
        val myDev = prefs.getOrCreateClientV3DeviceIdentity()
        val myBoxPub = com.cloudora.client.crypto.E2eeCrypto.fromB64Url(myDev.boxPublicKey)
        try {
            val payload = JSONObject().apply {
                put("vrkB64", com.cloudora.client.crypto.E2eeCrypto.toB64Url(vrk))
                put("vrkVersion", vrkVer)
                put("arkB64", com.cloudora.client.crypto.E2eeCrypto.toB64Url(ark))
                put("arkVersion", arkVer)
                if (userId.isNotBlank()) put("userId", userId)
            }
            val envelopeJson = com.cloudora.client.crypto.E2eeCrypto.encryptDeviceSyncPayload(
                payload = payload,
                myBoxPriv = myDev.boxSecretKey,
                myBoxPub = myBoxPub,
                myDeviceId = myDev.deviceId,
                targetDeviceId = target.deviceId,
                targetBoxPubB64 = target.boxPublicKey,
                targetRsaPubB64 = target.rsaPublicKey,
                arkVersion = arkVer,
            )
            val body = JSONObject().apply {
                put("deviceId", target.deviceId)
                put("deviceName", target.deviceName)
                put("platform", target.platform)
                put("publicKeyBox", target.boxPublicKey)
                put("publicKeySign", target.signPublicKey)
                if (target.rsaPublicKey.isNotBlank()) put("publicKeyRsa", target.rsaPublicKey)
                put("keyWrapAlgorithm", target.keyWrapAlgorithm)
                put("fingerprint", target.fingerprint)
                put("hardwareSecurityLevel", target.hardwareSecurityLevel)
                put("encryptedKeyEnvelope", envelopeJson.toString())
                put("arkVersion", arkVer)
                put("markEnrolled", true)
            }
            val req = Request.Builder()
                .url("$base/api/encryption/device/enroll")
                .header("Cookie", cookie)
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string() ?: "{}"
                if (!resp.isSuccessful) {
                    throw IllegalStateException(JSONObject(raw).optString("error", "Approve failed (${resp.code})"))
                }
            }
        } finally {
            myDev.boxSecretKey.fill(0)
        }
    }

    fun revokeE2eeDevice(
        serverUrl: String,
        cookie: String,
        deviceId: String,
    ): Result<Unit> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val body = JSONObject().apply { put("deviceId", deviceId) }
        val req = Request.Builder()
            .url("$base/api/encryption/device/revoke")
            .header("Cookie", cookie)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) {
                throw IllegalStateException(JSONObject(raw).optString("error", "Revoke failed (${resp.code})"))
            }
        }
    }

    fun fetchPlaintextMode(serverUrl: String, cookie: String): Boolean? {
        val base = serverUrl.trim().trimEnd('/')
        if (!base.startsWith("http") || cookie.isBlank()) return null
        val req = Request.Builder()
            .url("$base/api/encryption/plaintext-mode")
            .header("Cookie", cookie)
            .get()
            .build()
        return runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                JSONObject(resp.body?.string() ?: "{}").optBoolean("skipEncryption", false)
            }
        }.getOrNull()
    }

    fun setPlaintextMode(serverUrl: String, cookie: String, skipEncryption: Boolean): Result<Boolean> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val body = JSONObject().put("skipEncryption", skipEncryption).toString()
        val req = Request.Builder()
            .url("$base/api/encryption/plaintext-mode")
            .header("Cookie", cookie)
            .put(body.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) {
                throw IllegalStateException(JSONObject(raw).optString("error", "Update failed (${resp.code})"))
            }
            JSONObject(raw).optBoolean("skipEncryption", skipEncryption)
        }
    }
}
