package com.pocketcloud.agent.drop

import com.pocketcloud.agent.security.CredentialStore
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.URLEncoder
import java.net.UnknownHostException
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Direct Google Drive v3 repository for Cloudora Drop on Android Agent.
 * Discovers READY manifests addressed to this Agent, downloads encrypted blobs,
 * updates versioned manifest revisions, and verifies remote backup objects.
 */
class DropDriveRepository(
    private val identity: DropDeviceIdentityManager,
) {
    private val dohHttp = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    private val fallbackDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            try {
                val sys = Dns.SYSTEM.lookup(hostname)
                if (sys.isNotEmpty()) return sys
            } catch (_: UnknownHostException) {
            }
            val endpoints = listOf(
                "https://1.1.1.1/dns-query?name=${URLEncoder.encode(hostname, "UTF-8")}&type=A",
                "https://8.8.8.8/resolve?name=${URLEncoder.encode(hostname, "UTF-8")}&type=A",
            )
            for (ep in endpoints) {
                runCatching {
                    val req = Request.Builder().url(ep).header("Accept", "application/dns-json").get().build()
                    dohHttp.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        val answers = JSONObject(resp.body?.string() ?: "{}").optJSONArray("Answer") ?: return@use
                        val ips = mutableListOf<InetAddress>()
                        for (i in 0 until answers.length()) {
                            val item = answers.optJSONObject(i) ?: continue
                            if (item.optInt("type") == 1) {
                                val data = item.optString("data", "")
                                if (data.isNotBlank()) ips.add(InetAddress.getByName(data))
                            }
                        }
                        if (ips.isNotEmpty()) return ips
                    }
                }
            }
            throw UnknownHostException("Unable to resolve host \"$hostname\"")
        }
    }

    private val http = OkHttpClient.Builder()
        .dns(fallbackDns)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    data class FolderIds(
        val rootId: String,
        val deviceRegistryId: String,
        val devicePublicKeysId: String,
        val transfersIncomingId: String,
        val transfersCompletedId: String,
        val transfersFailedId: String,
        val manifestsId: String,
    )

    @Volatile
    private var cachedFolders: FolderIds? = null

    @Volatile
    private var activeBackendAccountId: String = ""

    fun listBackendAccountIds(): List<String> {
        val creds = CredentialStore(identity.appContext).getCredentials() ?: return loadCachedAccountIds()
        val base = creds.serverUrl.trim().trimEnd('/')
        val ovReq = Request.Builder()
            .url("$base/api/cloud/overview")
            .header("x-device-id", creds.deviceId)
            .header("x-device-token", creds.deviceToken)
            .get()
            .build()
        val ids: List<String>? = runCatching {
            val ovJson = http.newCall(ovReq).execute().use { resp ->
                val raw = resp.body?.string() ?: "{}"
                if (!resp.isSuccessful) return@runCatching null
                JSONObject(raw)
            } ?: return@runCatching null
            val accounts = ovJson.optJSONObject("gdrive")?.optJSONArray("accounts") ?: return@runCatching emptyList<String>()
            buildList<String> {
                for (i in 0 until accounts.length()) {
                    val a = accounts.optJSONObject(i) ?: continue
                    if (a.optBoolean("enabled", true)) {
                        val id = a.optString("id", "")
                        if (id.isNotBlank()) add(id)
                    }
                }
            }
        }.getOrNull()
        if (!ids.isNullOrEmpty()) {
            saveCachedAccountIds(ids)
            return ids
        }
        return loadCachedAccountIds()
    }

    private fun saveCachedAccountIds(ids: List<String>) {
        val arr = JSONArray().apply { ids.forEach { put(it) } }
        identity.securePrefs.edit().putString("last_known_account_ids", arr.toString()).apply()
    }

    private fun loadCachedAccountIds(): List<String> {
        val raw = identity.securePrefs.getString("last_known_account_ids", "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i, "").trim()
                    if (s.isNotBlank()) add(s)
                }
            }
        }.getOrDefault(emptyList())
    }

    fun fetchPendingFromBackend(): List<Pair<String, JSONObject>> {
        val creds = CredentialStore(identity.appContext).getCredentials() ?: return emptyList()
        val base = creds.serverUrl.trim().trimEnd('/')
        val req = Request.Builder()
            .url("$base/api/devices/drop-pending")
            .header("x-device-id", creds.deviceId)
            .header("x-device-token", creds.deviceToken)
            .get()
            .build()
        return runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val arr = JSONObject(resp.body?.string() ?: "{}").optJSONArray("items") ?: return@use emptyList()
                buildList {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val acctId = item.optString("accountId", "")
                        val manifest = item.optJSONObject("manifest") ?: continue
                        add(acctId to manifest)
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun ackTransferOnBackend(
        transferId: String,
        status: String,
        error: String = "",
        deliveredFiles: JSONArray? = null,
    ) {
        val creds = CredentialStore(identity.appContext).getCredentials() ?: return
        val base = creds.serverUrl.trim().trimEnd('/')
        val body = JSONObject().apply {
            put("transferId", transferId)
            put("status", status)
            if (error.isNotBlank()) put("error", error)
            if (deliveredFiles != null && deliveredFiles.length() > 0) put("deliveredFiles", deliveredFiles)
        }.toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url("$base/api/devices/drop-ack")
            .header("x-device-id", creds.deviceId)
            .header("x-device-token", creds.deviceToken)
            .post(body)
            .build()
        runCatching { http.newCall(req).execute().close() }
    }

    fun switchBackendAccount(accountId: String) {
        if (accountId.isBlank() || accountId == activeBackendAccountId) return
        identity.setPreferredAccountId(accountId)
        identity.securePrefs.edit()
            .remove("access_token")
            .remove("access_token_exp")
            .apply()
        cachedFolders = null
        activeBackendAccountId = accountId
    }

    fun getValidAccessToken(): String {
        val prefs = identity.securePrefs
        val cached = prefs.getString("access_token", "") ?: ""
        val exp = prefs.getLong("access_token_exp", 0L)
        if (cached.isNotBlank() && System.currentTimeMillis() < exp) return cached
        val refresh = prefs.getString("refresh_token", "") ?: ""
        val clientId = identity.getOAuthClientId()
        if (refresh.isBlank() || clientId.isBlank()) {
            val creds = CredentialStore(identity.appContext).getCredentials()
                ?: throw IllegalStateException("Cloudora Drop Agent Drive OAuth not configured")
            val base = creds.serverUrl.trim().trimEnd('/')
            val candidates = linkedSetOf<String>()
            val preferred = identity.getPreferredAccountId()
            if (preferred.isNotBlank()) candidates.add(preferred)

            val ovReq = Request.Builder()
                .url("$base/api/cloud/overview")
                .header("x-device-id", creds.deviceId)
                .header("x-device-token", creds.deviceToken)
                .get()
                .build()
            runCatching {
                http.newCall(ovReq).execute().use { resp ->
                    val raw = resp.body?.string() ?: "{}"
                    if (!resp.isSuccessful) {
                        if (candidates.isEmpty()) {
                            throw IllegalStateException("Failed to load Cloudora Drive accounts (${resp.code})")
                        }
                        return@use
                    }
                    val ovJson = JSONObject(raw)
                    val accounts = ovJson.optJSONObject("gdrive")?.optJSONArray("accounts") ?: JSONArray()
                    val enabledIds = mutableListOf<String>()
                    val disabledIds = mutableListOf<String>()
                    for (i in 0 until accounts.length()) {
                        val a = accounts.optJSONObject(i) ?: continue
                        val id = a.optString("id", "").trim()
                        if (id.isBlank()) continue
                        if (a.optBoolean("enabled", true)) enabledIds.add(id) else disabledIds.add(id)
                    }
                    candidates.addAll(enabledIds)
                    candidates.addAll(disabledIds)
                }
            }.onFailure { err ->
                if (candidates.isEmpty()) throw err
            }

            if (candidates.isEmpty()) {
                candidates.addAll(loadCachedAccountIds())
            }
            if (candidates.isEmpty()) {
                throw IllegalStateException("No connected Google Drive account found in Cloudora Cloud Services")
            }

            var lastErr = "Cloudora Drive token mint failed"
            for (acctId in candidates) {
                val tokReq = Request.Builder()
                    .url("$base/api/cloud/google-drive/accounts/${URLEncoder.encode(acctId, "UTF-8")}/token")
                    .header("x-device-id", creds.deviceId)
                    .header("x-device-token", creds.deviceToken)
                    .post("{}".toRequestBody("application/json".toMediaType()))
                    .build()
                val res = http.newCall(tokReq).execute().use { resp ->
                    val raw = resp.body?.string() ?: "{}"
                    if (resp.isSuccessful) {
                        JSONObject(raw)
                    } else {
                        val errMsg = runCatching { JSONObject(raw).optString("error", "") }.getOrDefault("")
                        lastErr = if (errMsg.isNotBlank()) {
                            "Cloudora Drive token mint failed (${resp.code}): $errMsg"
                        } else {
                            "Cloudora Drive token mint failed (${resp.code})"
                        }
                        null
                    }
                }
                if (res != null) {
                    val tok = res.getString("accessToken")
                    val expIn = res.optLong("expiresInSec", 3000L)
                    if (acctId != preferred) {
                        identity.setPreferredAccountId(acctId)
                        activeBackendAccountId = acctId
                        cachedFolders = null
                    }
                    prefs.edit()
                        .putString("access_token", tok)
                        .putLong("access_token_exp", System.currentTimeMillis() + (expIn - 60L).coerceAtLeast(60L) * 1000L)
                        .apply()
                    return tok
                }
            }
            if (preferred.isNotBlank()) identity.setPreferredAccountId("")
            throw IllegalStateException("$lastErr — Reconnect Google Drive in Cloud Services")
        }
        val body = "client_id=${URLEncoder.encode(clientId, "UTF-8")}" +
            "&refresh_token=${URLEncoder.encode(refresh, "UTF-8")}" +
            "&grant_type=refresh_token"
        val req = Request.Builder()
            .url("https://oauth2.googleapis.com/token")
            .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        val j = http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) throw IllegalStateException("Drop OAuth refresh failed (${resp.code})")
            JSONObject(raw)
        }
        val tok = j.getString("access_token")
        val expIn = j.optLong("expires_in", 3600L)
        prefs.edit()
            .putString("access_token", tok)
            .putLong("access_token_exp", System.currentTimeMillis() + (expIn - 60L) * 1000L)
            .apply()
        return tok
    }

    fun ensureFolderStructure(): FolderIds {
        cachedFolders?.let { return it }
        val acctKey = activeBackendAccountId.ifBlank { identity.getPreferredAccountId() }.ifBlank { "default" }
        val cachedJson = identity.securePrefs.getString("cached_folders_$acctKey", null)
        if (!cachedJson.isNullOrBlank()) {
            val loaded = runCatching {
                val j = JSONObject(cachedJson)
                FolderIds(
                    rootId = j.getString("rootId"),
                    deviceRegistryId = j.getString("deviceRegistryId"),
                    devicePublicKeysId = j.getString("devicePublicKeysId"),
                    transfersIncomingId = j.getString("transfersIncomingId"),
                    transfersCompletedId = j.getString("transfersCompletedId"),
                    transfersFailedId = j.getString("transfersFailedId"),
                    manifestsId = j.getString("manifestsId"),
                )
            }.getOrNull()
            if (loaded != null &&
                loaded.rootId.isNotBlank() &&
                isFolderAlive(loaded.rootId) &&
                isFolderAlive(loaded.deviceRegistryId) &&
                isFolderAlive(loaded.transfersIncomingId) &&
                isFolderAlive(loaded.transfersCompletedId)
            ) {
                cachedFolders = loaded
                return loaded
            }
            identity.securePrefs.edit().remove("cached_folders_$acctKey").apply()
        }
        val root = ensureFolder("Cloudora-Drop", null)
        val devices = ensureFolder("Devices", root)
        val transfers = ensureFolder("Transfers", root)
        val ids = FolderIds(
            rootId = root,
            deviceRegistryId = ensureFolder("Device-Registry", devices),
            devicePublicKeysId = ensureFolder("Device-Public-Keys", devices),
            transfersIncomingId = ensureFolder("Incoming", transfers),
            transfersCompletedId = ensureFolder("Completed", transfers),
            transfersFailedId = ensureFolder("Failed", transfers),
            manifestsId = ensureFolder("Manifests", root),
        )
        runCatching {
            val j = JSONObject().apply {
                put("rootId", ids.rootId)
                put("deviceRegistryId", ids.deviceRegistryId)
                put("devicePublicKeysId", ids.devicePublicKeysId)
                put("transfersIncomingId", ids.transfersIncomingId)
                put("transfersCompletedId", ids.transfersCompletedId)
                put("transfersFailedId", ids.transfersFailedId)
                put("manifestsId", ids.manifestsId)
            }
            identity.securePrefs.edit().putString("cached_folders_$acctKey", j.toString()).apply()
        }
        cachedFolders = ids
        return ids
    }

    private fun ensureFolder(name: String, parentId: String?): String {
        val tok = getValidAccessToken()
        val q = buildString {
            append("name='").append(name.replace("'", "\\'")).append("'")
            append(" and mimeType='application/vnd.google-apps.folder' and trashed=false")
            if (!parentId.isNullOrBlank()) append(" and '").append(parentId).append("' in parents")
        }
        val listUrl = "https://www.googleapis.com/drive/v3/files?q=${URLEncoder.encode(q, "UTF-8")}&orderBy=createdTime%20asc&fields=files(id)&pageSize=1"
        http.newCall(Request.Builder().url(listUrl).header("Authorization", "Bearer $tok").get().build()).execute().use { resp ->
            if (resp.isSuccessful) {
                val arr = JSONObject(resp.body?.string() ?: "{}").optJSONArray("files")
                if (arr != null && arr.length() > 0) return arr.getJSONObject(0).getString("id")
            }
        }
        val meta = JSONObject().apply {
            put("name", name)
            put("mimeType", "application/vnd.google-apps.folder")
            if (!parentId.isNullOrBlank()) put("parents", JSONArray(listOf(parentId)))
        }
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files?fields=id")
            .header("Authorization", "Bearer $tok")
            .post(meta.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Create Drop folder '$name' failed (${resp.code})")
            JSONObject(resp.body?.string() ?: "{}").getString("id")
        }
    }

    private fun isFolderAlive(folderId: String): Boolean {
        if (folderId.isBlank()) return false
        val tok = runCatching { getValidAccessToken() }.getOrNull() ?: return false
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$folderId?fields=id,trashed")
            .header("Authorization", "Bearer $tok")
            .get()
            .build()
        return runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val j = JSONObject(resp.body?.string() ?: "{}")
                !j.optBoolean("trashed", false)
            }
        }.getOrDefault(false)
    }

    fun getDropAccountKeyPair(): Pair<ByteArray, ByteArray>? {
        val originalAccount = activeBackendAccountId
        fun loadFromCurrentAccount(): Pair<ByteArray, ByteArray>? {
            val folders = ensureFolderStructure()
            val found = findFileInFolder(folders.deviceRegistryId, "drop_account_key.json") ?: return null
            return runCatching {
                val j = JSONObject(downloadSmallText(found.first))
                val pubB64 = j.getString("publicKeyX25519B64")
                val privB64 = j.getString("privateKeyX25519B64")
                identity.securePrefs.edit()
                    .putString("cached_drop_account_key_pub", pubB64)
                    .putString("cached_drop_account_key_priv", privB64)
                    .apply()
                val pub = com.pocketcloud.agent.security.LocalVaultCrypto.fromB64Url(pubB64)
                val priv = com.pocketcloud.agent.security.LocalVaultCrypto.fromB64Url(privB64)
                pub to priv
            }.getOrNull()
        }

        // 1. Try active account first
        runCatching { loadFromCurrentAccount() }.getOrNull()?.let { return it }

        // 2. Search across all connected backend Drive accounts
        val allAccounts = runCatching { listBackendAccountIds() }.getOrDefault(emptyList())
        try {
            for (acctId in allAccounts) {
                if (acctId.isBlank() || acctId == originalAccount) continue
                val found = runCatching {
                    switchBackendAccount(acctId)
                    loadFromCurrentAccount()
                }.getOrNull()
                if (found != null) return found
            }
        } finally {
            if (activeBackendAccountId != originalAccount && originalAccount.isNotBlank()) {
                runCatching { switchBackendAccount(originalAccount) }
            } else if (originalAccount.isBlank()) {
                activeBackendAccountId = ""
                cachedFolders = null
            }
        }

        // 3. Fallback to encrypted local cache if previously fetched
        val cachedPub = identity.securePrefs.getString("cached_drop_account_key_pub", null)
        val cachedPriv = identity.securePrefs.getString("cached_drop_account_key_priv", null)
        if (!cachedPub.isNullOrBlank() && !cachedPriv.isNullOrBlank()) {
            return runCatching {
                com.pocketcloud.agent.security.LocalVaultCrypto.fromB64Url(cachedPub) to
                    com.pocketcloud.agent.security.LocalVaultCrypto.fromB64Url(cachedPriv)
            }.getOrNull()
        }
        return null
    }

    fun appendDeliveredHashesToDrive(deviceId: String, newHashes: List<String>) {
        if (deviceId.isBlank() || newHashes.isEmpty()) return
        val folders = ensureFolderStructure()
        val fileName = "delivered_$deviceId.json"
        val existing = findFileInFolder(folders.deviceRegistryId, fileName)
        val set = linkedSetOf<String>()
        if (existing != null) {
            runCatching {
                val arr = JSONObject(downloadSmallText(existing.first)).optJSONArray("hashes")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val h = arr.optString(i, "").trim().lowercase()
                        if (h.isNotBlank()) set.add(h)
                    }
                }
            }
        }
        for (h in newHashes) {
            val clean = h.trim().lowercase()
            if (clean.isNotBlank()) set.add(clean)
        }
        // Keep last 5000 hashes in Drive fallback file
        val trimmed = set.toList().takeLast(5000)
        val payload = JSONObject().apply {
            put("deviceId", deviceId)
            put("hashes", JSONArray(trimmed))
            put("updatedAt", Instant.now().toString())
        }
        upsertJsonFile(folders.deviceRegistryId, fileName, payload)
    }

    fun registerSelfDevice() {
        val folders = ensureFolderStructure()
        val id = identity.getDeviceId()
        val pub = identity.getPublicKeyB64()
        val rec = JSONObject().apply {
            put("deviceId", id)
            put("deviceName", identity.getDeviceName())
            put("platform", "android-agent")
            put("publicKeyX25519B64", pub)
            put("keyVersion", 1)
            put("approved", true)
            put("revoked", false)
            put("lastSeenAtIso", Instant.now().toString())
        }
        upsertJsonFile(folders.deviceRegistryId, "$id.json", rec)
        upsertJsonFile(
            folders.devicePublicKeysId,
            "$id.json",
            JSONObject().apply {
                put("deviceId", id)
                put("publicKeyX25519B64", pub)
                put("keyVersion", 1)
            },
        )
    }

    fun isSenderApproved(senderDeviceId: String): Boolean {
        val folders = ensureFolderStructure()
        val found = findFileInFolder(folders.deviceRegistryId, "$senderDeviceId.json") ?: return false
        return runCatching {
            val j = JSONObject(downloadSmallText(found.first))
            j.optBoolean("approved", false) && !j.optBoolean("revoked", false)
        }.getOrDefault(false)
    }

    fun listIncomingManifestsForSelf(): List<Pair<String, JSONObject>> {
        val folders = ensureFolderStructure()
        val myId = identity.getDeviceId()
        val tok = getValidAccessToken()
        val q = "'${folders.transfersIncomingId}' in parents and trashed=false"
        val url = "https://www.googleapis.com/drive/v3/files?q=${URLEncoder.encode(q, "UTF-8")}&fields=files(id,name)&pageSize=100"
        val arr = http.newCall(Request.Builder().url(url).header("Authorization", "Bearer $tok").get().build()).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            JSONObject(resp.body?.string() ?: "{}").optJSONArray("files") ?: return emptyList()
        }
        return buildList {
            for (i in 0 until arr.length()) {
                val f = arr.getJSONObject(i)
                val fid = f.getString("id")
                val json = runCatching { JSONObject(downloadSmallText(fid)) }.getOrNull() ?: continue
                if (json.optString("receiverDeviceId") == myId && json.optString("uploadStatus") == "READY") {
                    add(fid to json)
                }
            }
        }
    }

    fun deleteDriveFile(driveFileId: String): Boolean {
        if (driveFileId.isBlank()) return false
        val tok = getValidAccessToken()
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$driveFileId")
            .header("Authorization", "Bearer $tok")
            .delete()
            .build()
        return http.newCall(req).execute().use { resp -> resp.isSuccessful || resp.code == 404 }
    }

    fun verifyDriveFileExists(driveFileId: String, expectedCipherSize: Long): Boolean {
        if (driveFileId.isBlank()) return false
        val tok = getValidAccessToken()
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$driveFileId?fields=id,size,trashed")
            .header("Authorization", "Bearer $tok")
            .get()
            .build()
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use false
            val j = JSONObject(resp.body?.string() ?: "{}")
            !j.optBoolean("trashed", false) &&
                (expectedCipherSize <= 0L || (j.optString("size", "0").toLongOrNull() ?: 0L) == expectedCipherSize)
        }
    }

    fun downloadDriveFile(
        driveFileId: String,
        dest: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ) {
        val tok = getValidAccessToken()
        val partFile = File(dest.parentFile, "${dest.name}.part")
        val existingLen = if (partFile.exists()) partFile.length() else 0L
        val reqBuilder = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$driveFileId?alt=media")
            .header("Authorization", "Bearer $tok")
        if (existingLen > 0L) {
            reqBuilder.header("Range", "bytes=$existingLen-")
        }
        http.newCall(reqBuilder.get().build()).execute().use { resp ->
            if (resp.code == 416 && existingLen > 0L) {
                if (dest.exists()) dest.delete()
                partFile.renameTo(dest)
                onProgress(existingLen, existingLen)
                return
            }
            if (!resp.isSuccessful) throw IllegalStateException("Drive download failed (${resp.code})")
            val body = resp.body ?: throw IllegalStateException("Empty Drive response")
            val isAppend = resp.code == 206 && existingLen > 0L
            val contentLen = body.contentLength()
            val totalBytes = if (contentLen > 0L) (if (isAppend) existingLen + contentLen else contentLen) else -1L
            var downloaded = if (isAppend) existingLen else 0L
            body.byteStream().use { ins ->
                FileOutputStream(partFile, isAppend).use { fos ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        downloaded += n
                        onProgress(downloaded, totalBytes)
                    }
                    fos.flush()
                }
            }
        }
        if (dest.exists()) dest.delete()
        if (!partFile.renameTo(dest)) {
            partFile.copyTo(dest, overwrite = true)
            partFile.delete()
        }
    }

    fun invalidateFolderCache() {
        val acctKey = activeBackendAccountId.ifBlank { identity.getPreferredAccountId() }.ifBlank { "default" }
        cachedFolders = null
        identity.securePrefs.edit().remove("cached_folders_$acctKey").apply()
    }

    fun upsertJsonFile(folderId: String, name: String, json: JSONObject): String {
        return try {
            upsertJsonFileInternal(folderId, name, json)
        } catch (err: IllegalStateException) {
            if (err.message?.contains("(404)") != true) throw err
            val prev = cachedFolders
            invalidateFolderCache()
            val refreshed = ensureFolderStructure()
            val remapped = when (folderId) {
                prev?.rootId -> refreshed.rootId
                prev?.deviceRegistryId -> refreshed.deviceRegistryId
                prev?.devicePublicKeysId -> refreshed.devicePublicKeysId
                prev?.transfersIncomingId -> refreshed.transfersIncomingId
                prev?.transfersCompletedId -> refreshed.transfersCompletedId
                prev?.transfersFailedId -> refreshed.transfersFailedId
                prev?.manifestsId -> refreshed.manifestsId
                else -> folderId
            }
            upsertJsonFileInternal(remapped, name, json)
        }
    }

    private fun upsertJsonFileInternal(folderId: String, name: String, json: JSONObject): String {
        val tok = getValidAccessToken()
        val existing = findFileInFolder(folderId, name)
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        val fileId = existing?.first ?: run {
            val meta = JSONObject().apply {
                put("name", name)
                put("mimeType", "application/json")
                put("parents", JSONArray(listOf(folderId)))
            }
            val cReq = Request.Builder()
                .url("https://www.googleapis.com/drive/v3/files?fields=id")
                .header("Authorization", "Bearer $tok")
                .post(meta.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(cReq).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Create JSON failed (${resp.code})")
                JSONObject(resp.body?.string() ?: "{}").getString("id")
            }
        }
        val pReq = Request.Builder()
            .url("https://www.googleapis.com/upload/drive/v3/files/$fileId?uploadType=media&fields=id")
            .header("Authorization", "Bearer $tok")
            .patch(bytes.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(pReq).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Write JSON failed (${resp.code})")
        }
        return fileId
    }

    fun findFileInFolder(folderId: String, name: String): Pair<String, Long>? {
        val tok = getValidAccessToken()
        val q = "name='${name.replace("'", "\\'")}' and '$folderId' in parents and trashed=false"
        val url = "https://www.googleapis.com/drive/v3/files?q=${URLEncoder.encode(q, "UTF-8")}&fields=files(id,size)&pageSize=1"
        return http.newCall(Request.Builder().url(url).header("Authorization", "Bearer $tok").get().build()).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val arr = JSONObject(resp.body?.string() ?: "{}").optJSONArray("files") ?: return@use null
            if (arr.length() == 0) null
            else {
                val o = arr.getJSONObject(0)
                o.getString("id") to (o.optString("size", "0").toLongOrNull() ?: 0L)
            }
        }
    }

    private fun downloadSmallText(fileId: String): String {
        val tok = getValidAccessToken()
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$fileId?alt=media")
            .header("Authorization", "Bearer $tok")
            .get()
            .build()
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Download failed (${resp.code})")
            resp.body?.string() ?: ""
        }
    }
}
