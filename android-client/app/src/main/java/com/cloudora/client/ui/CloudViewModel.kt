package com.cloudora.client.ui

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.cloudora.client.ClientPrefs
import com.cloudora.client.CloudApiClient
import com.cloudora.client.DeviceDto
import com.cloudora.client.RemoteEntryDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

@Immutable
data class CloudBrowserUiState(
    val devices: List<DeviceDto> = emptyList(),
    val activeDeviceId: String = "",
    val activeVolume: String = "internal",
    val currentPath: String = "",
    val activeCategory: String = "all",
    val entries: List<RemoteEntryDto> = emptyList(),
    val stale: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
)

class CloudViewModel : ViewModel() {
    private val _uiState = MutableStateFlow(CloudBrowserUiState())
    val uiState: StateFlow<CloudBrowserUiState> = _uiState.asStateFlow()

    fun initTargetDevice(deviceId: String) {
        if (_uiState.value.activeDeviceId.isBlank() && deviceId.isNotBlank()) {
            _uiState.update { it.copy(activeDeviceId = deviceId) }
        }
    }

    fun selectDevice(deviceId: String, serverUrl: String, cookie: String, prefs: ClientPrefs) {
        _uiState.update { it.copy(activeDeviceId = deviceId, currentPath = "") }
        reloadCloud(serverUrl, cookie, prefs)
    }

    fun selectVolume(volume: String, serverUrl: String, cookie: String, prefs: ClientPrefs) {
        _uiState.update { it.copy(activeVolume = volume, currentPath = "") }
        reloadCloud(serverUrl, cookie, prefs)
    }

    fun navigatePath(path: String, serverUrl: String, cookie: String, prefs: ClientPrefs) {
        _uiState.update { it.copy(currentPath = path) }
        reloadCloud(serverUrl, cookie, prefs)
    }

    fun selectCategory(category: String, serverUrl: String, cookie: String, prefs: ClientPrefs) {
        _uiState.update { it.copy(activeCategory = category) }
        reloadCloud(serverUrl, cookie, prefs)
    }

    fun updateDevices(devices: List<DeviceDto>) {
        _uiState.update { state ->
            val nextId = if (state.activeDeviceId.isBlank() && devices.isNotEmpty()) {
                devices.first().id
            } else {
                state.activeDeviceId
            }
            state.copy(devices = devices, activeDeviceId = nextId)
        }
    }

    fun reloadCloud(
        serverUrl: String,
        cookie: String?,
        prefs: ClientPrefs,
        forceRefresh: Boolean = false,
    ) {
        val ck = cookie?.takeIf { it.isNotBlank() } ?: return
        if (!serverUrl.startsWith("http")) return

        val snap = _uiState.value
        _uiState.update { it.copy(loading = true, error = null) }

        viewModelScope.launch(Dispatchers.IO) {
            val devsRes = CloudApiClient.getDevices(serverUrl, ck)
            val devs = if (devsRes.isSuccess) {
                val live = devsRes.getOrDefault(emptyList())
                runCatching {
                    val arr = org.json.JSONArray()
                    live.forEach { d ->
                        arr.put(
                            org.json.JSONObject().apply {
                                put("id", d.id)
                                put("deviceName", d.deviceName)
                                put("status", d.status)
                            },
                        )
                    }
                    prefs.saveCachedDevicesJson(arr.toString())
                }
                live
            } else {
                runCatching {
                    val arr = org.json.JSONArray(prefs.getCachedDevicesJson())
                    buildList {
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val id = o.optString("id", "")
                            if (id.isBlank()) continue
                            add(
                                DeviceDto(
                                    id = id,
                                    deviceName = o.optString("deviceName", "Cloudora Agent"),
                                    status = o.optString("status", "offline").let { if (it == "revoked") "revoked" else "offline" },
                                    volumes = emptyList(),
                                ),
                            )
                        }
                    }
                }.getOrDefault(snap.devices)
            }
            val devId = if (devs.any { it.id == snap.activeDeviceId }) {
                snap.activeDeviceId
            } else {
                devs.firstOrNull { it.status == "online" }?.id ?: devs.firstOrNull()?.id ?: ""
            }
            val isCategoryFiltered = snap.activeCategory != "all"
            val listRes = if (devId.isNotBlank()) {
                CloudApiClient.listFiles(
                    serverUrl = serverUrl,
                    cookie = ck,
                    deviceId = devId,
                    volumeKey = snap.activeVolume,
                    path = if (isCategoryFiltered) "" else snap.currentPath,
                    recursive = isCategoryFiltered,
                    category = snap.activeCategory,
                    forceRefresh = forceRefresh,
                )
            } else {
                Result.failure(IllegalStateException("No Redmi device paired yet"))
            }

            withContext(Dispatchers.Main) {
                val deviceChanged = devId != snap.activeDeviceId
                if (deviceChanged && devId.isNotBlank()) {
                    prefs.saveBackupTarget(
                        devId,
                        prefs.getTargetVolume(),
                        prefs.getTargetDir(),
                        prefs.isBackupEnabled(),
                    )
                }
                _uiState.update { current ->
                    val base = current.copy(
                        loading = false,
                        devices = devs,
                        activeDeviceId = devId,
                        currentPath = if (deviceChanged) "" else current.currentPath,
                    )
                    listRes.fold(
                        onSuccess = { (list, isStale) ->
                            base.copy(entries = list, stale = isStale, error = null)
                        },
                        onFailure = { err ->
                            base.copy(error = err.message ?: "Failed to load files")
                        },
                    )
                }
            }
        }
    }
}

private const val MAX_PACK_RAM_BYTES = 24L * 1024L * 1024L
private val packRamLock = Any()
private val packRamLru = object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {}
private var packRamBytes: Long = 0L
private val packInflightMap = ConcurrentHashMap<String, CompletableFuture<ByteArray?>>()

private fun getCachedPackBytes(packId: String): ByteArray? = synchronized(packRamLock) {
    packRamLru[packId]
}

private fun putCachedPackBytes(packId: String, bytes: ByteArray) {
    if (bytes.isEmpty() || bytes.size > 16 * 1024 * 1024) return
    synchronized(packRamLock) {
        packRamLru.remove(packId)?.let { packRamBytes -= it.size }
        packRamLru[packId] = bytes
        packRamBytes += bytes.size
        val it = packRamLru.entries.iterator()
        while (packRamBytes > MAX_PACK_RAM_BYTES && it.hasNext()) {
            val eldest = it.next()
            packRamBytes -= eldest.value.size
            it.remove()
        }
    }
}

private fun fetchPackBytesSingleFlight(packId: String, packUrl: String, cookie: String?): ByteArray? {
    getCachedPackBytes(packId)?.let { return it }
    var isOwner = false
    val future = packInflightMap.computeIfAbsent(packId) {
        isOwner = true
        CompletableFuture()
    }
    if (isOwner) {
        try {
            val req = Request.Builder()
                .url(packUrl)
                .apply { if (!cookie.isNullOrBlank()) header("Cookie", cookie) }
                .build()
            val downloaded = CloudApiClient.http.newCall(req).execute().use { r ->
                if (r.isSuccessful) r.body?.bytes() else null
            }
            if (downloaded != null && downloaded.isNotEmpty()) {
                putCachedPackBytes(packId, downloaded)
            }
            future.complete(downloaded)
            return downloaded
        } catch (t: Throwable) {
            future.complete(null)
            return null
        } finally {
            packInflightMap.remove(packId, future)
        }
    }
    return runCatching { future.get() }.getOrNull()
}

fun buildCloudoraImageLoader(context: Context, cookieProvider: () -> String?): ImageLoader {
    val authedClient = CloudApiClient.http.newBuilder()
        .addInterceptor { chain ->
            val ck = cookieProvider()
            val origReq = chain.request()
            // Fast path: packed Google Drive thumbnail sprite — coalesces all tiles in a pack into 1 download
            val segments = origReq.url.pathSegments
            val packIdx = segments.indexOf("thumb-pack")
            if (packIdx >= 0 && packIdx + 1 < segments.size) {
                val packId = segments[packIdx + 1]
                val entryId = origReq.url.queryParameter("entryId").orEmpty()
                val off = origReq.url.queryParameter("off")?.toIntOrNull() ?: 0
                val len = origReq.url.queryParameter("len")?.toIntOrNull() ?: 0
                val vId = origReq.url.queryParameter("vId").orEmpty()
                val kv = origReq.url.queryParameter("kv")?.toIntOrNull() ?: 1
                val vkv = origReq.url.queryParameter("vkv")?.toIntOrNull() ?: kv
                val vrk = com.cloudora.client.crypto.E2eeCrypto.activeVrk
                if (packId.isNotBlank() && entryId.isNotBlank() && len > 0 && vrk != null) {
                    val cleanPackUrl = origReq.url.newBuilder().query(null).build().toString()
                    val packBytes = fetchPackBytesSingleFlight(packId, cleanPackUrl, ck)
                    if (packBytes != null && off >= 0 && off + len <= packBytes.size) {
                        val cipherStr = String(packBytes, off, len, Charsets.UTF_8).trim()
                        val plainBytes = runCatching {
                            com.cloudora.client.crypto.E2eeCrypto.decryptThumbnail(vrk, cipherStr, entryId)
                        }.getOrElse {
                            val vk = com.cloudora.client.crypto.E2eeCrypto.activeVaultKeys[vId]?.first
                            if (vk != null) {
                                runCatching {
                                    com.cloudora.client.crypto.E2eeCrypto.decryptThumbnail(vk, cipherStr, entryId)
                                }.getOrNull()
                            } else null
                        }
                        if (plainBytes != null) {
                            return@addInterceptor Response.Builder()
                                .request(origReq)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Type", "image/jpeg")
                                .body(plainBytes.toResponseBody("image/jpeg".toMediaType()))
                                .build()
                        }
                    }
                }
            }
            val req = if (!ck.isNullOrBlank()) {
                origReq.newBuilder().header("Cookie", ck).build()
            } else {
                origReq
            }
            val resp = chain.proceed(req)
            val vrk = com.cloudora.client.crypto.E2eeCrypto.activeVrk
            val hasV3 = com.cloudora.client.crypto.E2eeCrypto.activeVaultKeys.isNotEmpty()
            if (resp.isSuccessful && (vrk != null || hasV3)) {
                val cType = resp.header("Content-Type").orEmpty()
                val entryId = req.url.queryParameter("entryId")
                if (cType.contains("application/json", ignoreCase = true) && !entryId.isNullOrBlank() && vrk != null) {
                    val raw = resp.peekBody(2L * 1024L * 1024L).string()
                    val jsonObj = runCatching { org.json.JSONObject(raw) }.getOrNull()
                    var encThumb = jsonObj?.optString("encryptedThumb", "").orEmpty()
                    if (encThumb.isBlank() && jsonObj?.optString("provider") == "gdrive") {
                        val dlUrl = jsonObj.optString("downloadUrl", "")
                        val token = jsonObj.optString("accessToken", "")
                        val offset = jsonObj.optLong("byteOffset", 0L)
                        val length = jsonObj.optLong("byteLength", 0L)
                        if (dlUrl.isNotBlank() && token.isNotBlank()) {
                            val gdReq = okhttp3.Request.Builder()
                                .url(dlUrl)
                                .header("Authorization", "Bearer $token")
                                .apply {
                                    if (length > 0L) {
                                        header("Range", "bytes=$offset-${offset + length - 1L}")
                                    }
                                }
                                .build()
                            encThumb = runCatching {
                                CloudApiClient.http.newCall(gdReq).execute().use { gdResp ->
                                    if (gdResp.isSuccessful) gdResp.body?.string().orEmpty().trim() else ""
                                }
                            }.getOrDefault("")
                        }
                    }
                    if (encThumb.isNotBlank()) {
                        val plainBytes = runCatching {
                            com.cloudora.client.crypto.E2eeCrypto.decryptThumbnail(vrk, encThumb, entryId)
                        }.getOrNull()
                        if (plainBytes != null) {
                            return@addInterceptor resp.newBuilder()
                                .body(plainBytes.toResponseBody("image/jpeg".toMediaType()))
                                .header("Content-Type", "image/jpeg")
                                .build()
                        }
                    }
                } else if (resp.header("X-Cloudora-E2EE") == "e2ee-v2" ||
                    (resp.header("X-Cloudora-E2EE") == "e2ee-v3" && resp.header("X-Cloudora-Stream-Header").isNullOrBlank())
                ) {
                    val fId = resp.header("X-Cloudora-File-Id").orEmpty()
                    val wFek = resp.header("X-Cloudora-Wrapped-Fek").orEmpty()
                    val kVer = resp.header("X-Cloudora-Key-Version")?.toIntOrNull() ?: 1
                    val vkVer = resp.header("X-Cloudora-Vault-Key-Version")?.toIntOrNull() ?: kVer
                    val vId = resp.header("X-Cloudora-Vault-Id").orEmpty()
                    val wrapNonce = resp.header("X-Cloudora-Key-Wrap-Nonce").orEmpty()
                    val cipherBytes = resp.body?.bytes()
                    if (cipherBytes != null && fId.isNotBlank() && wFek.isNotBlank()) {
                        val plainBytes = runCatching {
                            val fek = com.cloudora.client.crypto.E2eeCrypto.resolveEntryFek(wFek, fId, kVer, "e2ee-v2", vId, wrapNonce, vkVer)
                            try {
                                val out = java.io.ByteArrayOutputStream()
                                val maxChunk = com.cloudora.client.crypto.E2eeCrypto.V2_PLAIN_CHUNK_SIZE + com.cloudora.client.crypto.E2eeCrypto.V2_OVERHEAD_BYTES
                                var off = 0
                                var idx = 0
                                while (off < cipherBytes.size) {
                                    val end = minOf(cipherBytes.size, off + maxChunk)
                                    val pt = com.cloudora.client.crypto.E2eeCrypto.decryptV2Chunk(
                                        fek, fId, kVer, idx, cipherBytes.copyOfRange(off, end)
                                    )
                                    out.write(pt)
                                    off = end
                                    idx++
                                }
                                out.toByteArray()
                            } finally {
                                fek.fill(0)
                            }
                        }.getOrNull()
                        if (plainBytes != null) {
                            return@addInterceptor resp.newBuilder()
                                .body(plainBytes.toResponseBody("image/*".toMediaType()))
                                .header("Content-Type", "image/*")
                                .build()
                        }
                    }
                } else if (resp.header("X-Cloudora-E2EE") in setOf("e2ee-v1", "e2ee-v3")) {
                    val e2eeHdr = resp.header("X-Cloudora-E2EE").orEmpty()
                    val fId = resp.header("X-Cloudora-File-Id").orEmpty()
                    val wFek = resp.header("X-Cloudora-Wrapped-Fek").orEmpty()
                    val sHdr = resp.header("X-Cloudora-Stream-Header").orEmpty()
                    val kVer = resp.header("X-Cloudora-Key-Version")?.toIntOrNull() ?: 1
                    val vkVer = resp.header("X-Cloudora-Vault-Key-Version")?.toIntOrNull() ?: kVer
                    val vId = resp.header("X-Cloudora-Vault-Id").orEmpty()
                    val wrapNonce = resp.header("X-Cloudora-Key-Wrap-Nonce").orEmpty()
                    val cipherBytes = resp.body?.bytes()
                    if (cipherBytes != null && fId.isNotBlank() && wFek.isNotBlank() && sHdr.isNotBlank()) {
                        val plainBytes = runCatching {
                            val fek = com.cloudora.client.crypto.E2eeCrypto.resolveEntryFek(wFek, fId, kVer, e2eeHdr, vId, wrapNonce, vkVer)
                            try {
                                com.cloudora.client.crypto.E2eeCrypto.decryptFileBytesWithFek(
                                    fek = fek,
                                    streamHeaderB64 = sHdr,
                                    fileId = fId,
                                    keyVersion = kVer,
                                    cipherBytes = cipherBytes,
                                )
                            } finally {
                                fek.fill(0)
                            }
                        }.getOrNull()
                        if (plainBytes != null) {
                            return@addInterceptor resp.newBuilder()
                                .body(plainBytes.toResponseBody("image/*".toMediaType()))
                                .header("Content-Type", "image/*")
                                .build()
                        }
                    }
                }
            }
            resp
        }
        .build()

    return ImageLoader.Builder(context.applicationContext)
        .okHttpClient(authedClient)
        .respectCacheHeaders(false)
        .memoryCache {
            MemoryCache.Builder(context.applicationContext)
                .maxSizePercent(0.22)
                .build()
        }
        .diskCache {
            DiskCache.Builder()
                .directory(File(context.applicationContext.cacheDir, "cloudora_thumbs"))
                .maxSizeBytes(96L * 1024L * 1024L)
                .build()
        }
        .crossfade(140)
        .build()
}
