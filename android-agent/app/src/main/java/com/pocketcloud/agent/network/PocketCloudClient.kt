package com.pocketcloud.agent.network

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.pocketcloud.agent.BuildConfig
import com.pocketcloud.agent.protocol.Protocol
import com.pocketcloud.agent.network.GoogleDriveTransferHelper
import com.pocketcloud.agent.security.CredentialStore
import com.pocketcloud.agent.security.PairedCredentials
import com.pocketcloud.agent.storage.SafStorageAdapter
import com.pocketcloud.agent.transfer.TransferEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

class PocketCloudClient(
    private val context: Context,
    private val credentialStore: CredentialStore,
    val adapters: Map<String, SafStorageAdapter>,
    val transferEngine: TransferEngine,
    private val scope: CoroutineScope,
    private val lanDirectServer: LanDirectServer? = null,
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // required for persistent WebSocket
        .writeTimeout(60, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    // Dedicated HTTP client with generous timeouts for multi-MB cloud uploads / Drive staging chunks
    private val transferHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null
    private val socketLock = Any()
    private val lastHeartbeatAckMs = java.util.concurrent.atomic.AtomicLong(0L)
    private val activeDeliveryJobs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val activeStageRequests = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val agentBoxKeyPair = com.pocketcloud.agent.security.LocalVaultCrypto.generateBoxKeyPair()
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0
    @Volatile
    private var stopped = false
    @Volatile
    private var lastAutoIndexSyncMs = 0L
    private sealed class WsEvent {
        data class Text(val ws: WebSocket, val text: String) : WsEvent()
        data class Binary(val ws: WebSocket, val bytes: ByteArray) : WsEvent()
    }
    private var eventChannel: Channel<WsEvent>? = null
    private var eventProcessorJob: Job? = null

    fun loginAndLinkDevice(
        serverUrl: String,
        email: String,
        password: String,
        totpCode: String? = null,
        deviceName: String = "Redmi Storage Agent",
    ): Result<PairedCredentials> {
        return runCatching {
            val cleanUrl = normalizeServerBaseUrl(serverUrl)
            val loginJson = JSONObject().apply {
                put("email", email.trim())
                put("password", password)
                if (!totpCode.isNullOrBlank()) put("totpCode", totpCode.trim())
            }
            val loginReq = Request.Builder()
                .url("$cleanUrl/api/auth/login")
                .post(loginJson.toString().toRequestBody("application/json".toMediaType()))
                .build()

            val cookie = httpClient.newCall(loginReq).execute().use { resp ->
                val raw = resp.body?.string() ?: "{}"
                if (!resp.isSuccessful) {
                    throw IllegalStateException(serverApiErrorMessage("Login", resp.code, raw))
                }
                val cookie = resp.headers("Set-Cookie")
                    .firstOrNull { it.startsWith("cloudora.sid=") }
                    ?.substringBefore(';')
                    ?: throw IllegalStateException("Missing session cookie from server")
                credentialStore.saveClientSession(cleanUrl, email.trim(), cookie)
                cookie
            }

            val pairJson = JSONObject().apply {
                put("deviceName", deviceName.trim().ifEmpty { android.os.Build.MODEL ?: "Redmi Storage Agent" })
            }
            val pairReq = Request.Builder()
                .url("$cleanUrl/api/devices/auto-pair")
                .header("Cookie", cookie)
                .post(pairJson.toString().toRequestBody("application/json".toMediaType()))
                .build()

            httpClient.newCall(pairReq).execute().use { resp ->
                val raw = resp.body?.string() ?: "{}"
                val json = JSONObject(raw)
                if (!resp.isSuccessful) {
                    throw IllegalStateException(json.optString("error", "Auto-link failed (${resp.code})"))
                }
                val deviceId = json.getString("deviceId")
                val deviceToken = json.getString("deviceToken")
                val finalName = json.optString("deviceName", deviceName)
                credentialStore.savePairing(cleanUrl, deviceId, deviceToken, finalName)
                PairedCredentials(cleanUrl, deviceId, deviceToken, finalName)
            }
        }
    }

    fun pairDevice(serverUrl: String, code: String, deviceName: String): Result<PairedCredentials> {
        return runCatching {
            val cleanUrl = normalizeServerBaseUrl(serverUrl)
            val bodyJson = JSONObject().apply {
                put("code", code.trim().uppercase())
                put("deviceName", deviceName.trim().ifEmpty { "Redmi 9 Power" })
            }
            val req = Request.Builder()
                .url("$cleanUrl/api/devices/complete-pairing")
                .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                .build()

            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string() ?: "{}"
                if (!resp.isSuccessful) {
                    throw IllegalStateException(serverApiErrorMessage("Pairing", resp.code, raw))
                }
                val json = JSONObject(raw)
                val deviceId = json.getString("deviceId")
                val deviceToken = json.getString("deviceToken")
                val finalName = json.optString("deviceName", deviceName)
                credentialStore.savePairing(cleanUrl, deviceId, deviceToken, finalName)
                PairedCredentials(cleanUrl, deviceId, deviceToken, finalName)
            }
        }
    }

    fun connect() {
        val creds = credentialStore.getCredentials() ?: run {
            AgentStateStore.update { it.copy(isPaired = false, connectionState = "Not Paired") }
            return
        }
        stopped = false
        reconnectJob?.cancel()
        openSocket(creds)
    }

    fun reconnectNow() {
        if (stopped) return
        synchronized(socketLock) {
            val old = webSocket
            webSocket = null
            old?.close(1000, "Network changed")
            heartbeatJob?.cancel()
            reconnectJob?.cancel()
            reconnectAttempt = 0
        }
        connect()
    }

    fun disconnect() {
        stopped = true
        heartbeatJob?.cancel()
        reconnectJob?.cancel()
        webSocket?.close(1000, "Agent stopped")
        webSocket = null
        AgentStateStore.update { it.copy(connectionState = "Disconnected", reconnectAttempt = 0) }
    }

    fun sendStorageStatus() {
        val creds = credentialStore.getCredentials() ?: return
        val ws = webSocket ?: return
        val statuses = adapters.values.map { it.probeStatus() }
        AgentStateStore.update { it.copy(volumes = statuses) }

        val arr = JSONArray()
        statuses.forEach { arr.put(it.toJson()) }

        ws.send(
            JSONObject().apply {
                put("protocolVersion", Protocol.VERSION)
                put("type", Protocol.STORAGE_STATUS)
                put("requestId", UUID.randomUUID().toString())
                put("deviceId", creds.deviceId)
                put("volumes", arr)
                put("timestamp", Instant.now().toString())
            }.toString()
        )
        launchIndexSync(creds, force = false)
    }

    @Volatile
    private var activeServerUrlOverride: String? = null
    private val wsAttemptCounter = java.util.concurrent.atomic.AtomicInteger(0)

    private fun openSocket(creds: PairedCredentials) {
        val candidates = (listOf(creds.serverUrl) + credentialStore.getBackupServerUrls())
            .map { it.trim().trimEnd('/') }
            .filter { it.startsWith("http") }
            .distinct()
        val chosenBase = if (candidates.isNotEmpty()) {
            candidates[wsAttemptCounter.getAndIncrement() % candidates.size]
        } else {
            creds.serverUrl
        }
        activeServerUrlOverride = chosenBase
        val wsUrl = chosenBase
            .replace(Regex("^http://", RegexOption.IGNORE_CASE), "ws://")
            .replace(Regex("^https://", RegexOption.IGNORE_CASE), "wss://") + "/ws/agent"

        AgentStateStore.update {
            it.copy(
                isPaired = true,
                serverUrl = chosenBase,
                deviceId = creds.deviceId,
                deviceName = creds.deviceName,
                connectionState = "Connecting...",
                lastError = null,
            )
        }

        val request = Request.Builder().url(wsUrl).build()
        eventProcessorJob?.cancel()
        eventChannel?.close()
        val ch = Channel<WsEvent>(Channel.UNLIMITED)
        eventChannel = ch
        eventProcessorJob = scope.launch(Dispatchers.IO) {
            for (ev in ch) {
                when (ev) {
                    is WsEvent.Text -> runCatching { handleTextMessage(ev.ws, creds, ev.text) }
                        .onFailure { err -> AgentStateStore.update { s -> s.copy(lastError = err.message) } }
                    is WsEvent.Binary -> runCatching {
                        val frame = Protocol.decodeBinaryFrame(ev.bytes)
                        if (frame.header.optString("type") == Protocol.UPLOAD_CHUNK) {
                            transferEngine.handleUploadChunk(frame.header, frame.payload, ev.ws)
                        }
                    }.onFailure { err -> AgentStateStore.update { s -> s.copy(lastError = err.message) } }
                }
            }
        }

        val newWs = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (this@PocketCloudClient.webSocket !== webSocket) {
                    webSocket.close(1000, "Stale socket")
                    return
                }
                val statuses = adapters.values.map { it.probeStatus() }
                AgentStateStore.update { it.copy(volumes = statuses, connectionState = "Authenticating...") }
                val arr = JSONArray().apply { statuses.forEach { put(it.toJson()) } }

                webSocket.send(
                    JSONObject().apply {
                        put("protocolVersion", Protocol.VERSION)
                        put("type", Protocol.DEVICE_REGISTER)
                        put("requestId", UUID.randomUUID().toString())
                        put("deviceId", creds.deviceId)
                        put("deviceToken", creds.deviceToken)
                        put("deviceName", creds.deviceName)
                        put("agentVersion", BuildConfig.VERSION_NAME)
                        put("agentBoxPub", agentBoxKeyPair.publicKeyB64)
                        GoogleDriveTransferHelper.detectTailscaleIpv4()?.let { put("tailscaleIp", it) }
                        lanDirectServer?.buildDirectUrl()?.let { put("directUrl", it) }
                        put("volumes", arr)
                        put("timestamp", Instant.now().toString())
                    }.toString()
                )
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (this@PocketCloudClient.webSocket !== webSocket) return
                eventChannel?.trySend(WsEvent.Text(webSocket, text))
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (this@PocketCloudClient.webSocket !== webSocket) return
                eventChannel?.trySend(WsEvent.Binary(webSocket, bytes.toByteArray()))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (this@PocketCloudClient.webSocket !== webSocket) return
                this@PocketCloudClient.webSocket = null
                heartbeatJob?.cancel()
                if (code == 4003) {
                    AgentStateStore.update {
                        it.copy(connectionState = "Revoked / Auth Failed", lastError = reason)
                    }
                    return
                }
                AgentStateStore.update {
                    it.copy(connectionState = "Disconnected", lastError = reason.ifBlank { "Connection closed" })
                }
                scheduleReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (this@PocketCloudClient.webSocket !== webSocket) return
                this@PocketCloudClient.webSocket = null
                heartbeatJob?.cancel()
                AgentStateStore.update {
                    it.copy(connectionState = "Disconnected", lastError = t.message ?: "Connection failed")
                }
                scheduleReconnect()
            }
        })
        synchronized(socketLock) {
            val prev = webSocket
            webSocket = newWs
            if (prev != null && prev !== newWs) {
                prev.close(1000, "Superseded")
            }
        }
    }

    private fun handleTextMessage(ws: WebSocket, creds: PairedCredentials, raw: String) {
        val msg = JSONObject(raw)
        val type = msg.optString("type")
        val requestId = msg.optString("requestId", UUID.randomUUID().toString())

        when (type) {
            Protocol.DEVICE_REGISTER_ACK -> {
                if (msg.optString("status") == "ok") {
                    reconnectAttempt = 0
                    lastHeartbeatAckMs.set(System.currentTimeMillis())
                    val directSec = msg.optString("directSecret", "")
                    if (directSec.isNotBlank()) lanDirectServer?.updateSecret(directSec)
                    if (msg.has("skipEncryption")) {
                        credentialStore.setSkipEncryptionEnabled(msg.optBoolean("skipEncryption", false))
                    }
                    AgentStateStore.update {
                        it.copy(connectionState = "Online", reconnectAttempt = 0, lastError = null)
                    }
                    startHeartbeatLoop(ws, creds)
                    sendStorageStatus()
                    launchIndexSync(creds, force = false)
                    pollPendingDeliveries(ws, creds)
                    scope.launch(Dispatchers.IO) {
                        val dropIdentity = com.pocketcloud.agent.drop.DropDeviceIdentityManager(context)
                        if (dropIdentity.isEnabled() && dropIdentity.isAuthenticated()) {
                            runCatching {
                                com.pocketcloud.agent.drop.DropTransferProcessor(context, dropIdentity)
                                    .processPendingIncoming()
                            }
                        }
                    }
                } else {
                    AgentStateStore.update {
                        it.copy(connectionState = "Rejected", lastError = msg.optString("error"))
                    }
                }
            }

            "plaintext_mode_sync" -> {
                credentialStore.setSkipEncryptionEnabled(msg.optBoolean("skipEncryption", false))
            }

            "drop_sync_now" -> {
                val acctId = msg.optString("accountId", "")
                val directManifest = msg.optJSONObject("manifest")
                scope.launch(Dispatchers.IO) {
                    val dropIdentity = com.pocketcloud.agent.drop.DropDeviceIdentityManager(context)
                    if (acctId.isNotBlank()) dropIdentity.setPreferredAccountId(acctId)
                    if (dropIdentity.isEnabled() && dropIdentity.isAuthenticated()) {
                        runCatching {
                            val processor = com.pocketcloud.agent.drop.DropTransferProcessor(context, dropIdentity)
                            if (directManifest != null) {
                                processor.processDirectManifest(directManifest, acctId)
                            } else {
                                processor.processPendingIncoming()
                            }
                        }.onFailure { err ->
                            AgentStateStore.update { it.copy(lastError = "Drop sync: ${err.message}") }
                        }
                    }
                }
            }

            Protocol.HEARTBEAT_ACK -> {
                lastHeartbeatAckMs.set(System.currentTimeMillis())
                AgentStateStore.update { it.copy(lastHeartbeat = Instant.now().toString(), connectionState = "Online") }
            }

            Protocol.GET_STORAGE_STATUS -> {
                sendStorageStatus()
            }

            Protocol.LIST_FILES -> {
                val volumeKey = msg.optString("volumeKey", "internal")
                val reply = runCatching {
                    val adapter = adapters[volumeKey] ?: throw IllegalArgumentException("Unknown volume: $volumeKey")
                    adapter.listFiles(
                        relPath = msg.optString("path", ""),
                        search = msg.optString("search", ""),
                        sortBy = msg.optString("sortBy", "name"),
                        sortOrder = msg.optString("sortOrder", "asc"),
                        page = msg.optInt("page", 1),
                        pageSize = msg.optInt("pageSize", 100),
                    ).apply {
                        put("protocolVersion", Protocol.VERSION)
                        put("type", Protocol.FILE_LIST_RESULT)
                        put("requestId", requestId)
                        put("deviceId", creds.deviceId)
                        put("status", "ok")
                    }
                }.getOrElse { err ->
                    JSONObject().apply {
                        put("protocolVersion", Protocol.VERSION)
                        put("type", Protocol.FILE_LIST_RESULT)
                        put("requestId", requestId)
                        put("deviceId", creds.deviceId)
                        put("status", "error")
                        put("volumeKey", volumeKey)
                        put("error", err.message ?: "List failed")
                    }
                }
                ws.send(reply.toString())
            }

            Protocol.CREATE_FOLDER -> {
                val reply = runCatching {
                    val adapter = adapters[msg.optString("volumeKey")]!!
                    adapter.createFolder(msg.optString("parentPath", ""), msg.optString("name"))
                        .apply {
                            adapter.invalidateCache()
                            put("protocolVersion", Protocol.VERSION)
                            put("type", Protocol.CREATE_FOLDER_RESULT)
                            put("requestId", requestId)
                            put("status", "ok")
                        }
                }.getOrElse { errorReply(Protocol.CREATE_FOLDER_RESULT, requestId, it) }
                ws.send(reply.toString())
            }

            Protocol.RENAME_FILE -> {
                val reply = runCatching {
                    val adapter = adapters[msg.optString("volumeKey")]!!
                    adapter.renameEntry(msg.optString("path"), msg.optString("newName"))
                        .apply {
                            adapter.invalidateCache()
                            put("protocolVersion", Protocol.VERSION)
                            put("type", Protocol.RENAME_FILE_RESULT)
                            put("requestId", requestId)
                            put("status", "ok")
                        }
                }.getOrElse { errorReply(Protocol.RENAME_FILE_RESULT, requestId, it) }
                ws.send(reply.toString())
            }

            Protocol.MOVE_FILE -> {
                val reply = runCatching {
                    val adapter = adapters[msg.optString("volumeKey")]!!
                    adapter.moveEntry(msg.optString("sourcePath"), msg.optString("targetDirPath", ""))
                        .apply {
                            adapter.invalidateCache()
                            put("protocolVersion", Protocol.VERSION)
                            put("type", Protocol.MOVE_FILE_RESULT)
                            put("requestId", requestId)
                            put("status", "ok")
                        }
                }.getOrElse { errorReply(Protocol.MOVE_FILE_RESULT, requestId, it) }
                ws.send(reply.toString())
            }

            Protocol.DELETE_FILE -> {
                val reply = runCatching {
                    val volKey = msg.optString("volumeKey", "internal")
                    val reqPath = msg.optString("path", "")
                    val fileIdCandidate = msg.optString("fileId", "").ifBlank {
                        reqPath.substringAfterLast('/').substringBeforeLast('.', "")
                    }
                    val plainEntry = if (fileIdCandidate.isNotBlank()) {
                        com.pocketcloud.agent.security.PlainIndexStore.lookup(context, fileIdCandidate)
                    } else null
                    val plainVol = plainEntry?.optString("volumeKey", "").orEmpty()
                    val plainRel = plainEntry?.optString("plainRelPath", "").orEmpty()
                    val fallbackVol = resolveWritableVolumeKey(volKey)

                    val candidateVols = buildList {
                        if (plainVol.isNotBlank()) add(plainVol)
                        if (volKey.isNotBlank()) add(volKey)
                        if (fallbackVol.isNotBlank()) add(fallbackVol)
                        adapters.forEach { (k, adp) ->
                            if (adp.probeStatus().writable) add(k)
                        }
                    }.distinct()

                    val candidatePaths = buildList {
                        if (plainRel.isNotBlank()) add(plainRel)
                        if (reqPath.isNotBlank()) add(reqPath)
                    }.distinct()

                    var deletedResult: JSONObject? = null
                    var deletedAdapter: SafStorageAdapter? = null
                    outer@ for (vKey in candidateVols) {
                        val adp = adapters[vKey] ?: continue
                        if (!adp.probeStatus().writable) continue
                        for (pathToTry in candidatePaths) {
                            val res = runCatching { adp.deleteEntry(pathToTry) }.getOrNull()
                            if (res != null) {
                                deletedResult = res
                                deletedAdapter = adp
                                break@outer
                            }
                        }
                    }

                    if (plainEntry != null && fileIdCandidate.isNotBlank()) {
                        com.pocketcloud.agent.security.PlainIndexStore.remove(context, fileIdCandidate)
                    }

                    val resultJson = deletedResult ?: JSONObject().put(
                        "deletedPath",
                        plainRel.ifBlank { reqPath }
                    )
                    deletedAdapter?.invalidateCache()
                    if (deletedAdapter == null) {
                        adapters.values.forEach { runCatching { it.invalidateCache() } }
                    }
                    resultJson.apply {
                        put("protocolVersion", Protocol.VERSION)
                        put("type", Protocol.DELETE_FILE_RESULT)
                        put("requestId", requestId)
                        put("status", "ok")
                    }
                }.getOrElse { errorReply(Protocol.DELETE_FILE_RESULT, requestId, it) }
                ws.send(reply.toString())
            }

            Protocol.DELETE_FILES_BATCH -> {
                scope.launch(Dispatchers.IO) {
                    val reply = runCatching {
                        val itemsArr = msg.optJSONArray("items") ?: org.json.JSONArray()
                        val fileIds = ArrayList<String>(itemsArr.length())
                        val requestedPaths = ArrayList<Triple<String, String, String>>(itemsArr.length())
                        for (i in 0 until itemsArr.length()) {
                            val obj = itemsArr.optJSONObject(i) ?: continue
                            val volKey = obj.optString("volumeKey", "internal")
                            val reqPath = obj.optString("path", "")
                            val fId = obj.optString("fileId", "").ifBlank {
                                reqPath.substringAfterLast('/').substringBeforeLast('.', "")
                            }
                            if (fId.isNotBlank()) fileIds.add(fId)
                            requestedPaths.add(Triple(volKey, reqPath, fId))
                        }
                        val plainMap = com.pocketcloud.agent.security.PlainIndexStore.lookupMany(context, fileIds)
                        val pathsByVol = HashMap<String, LinkedHashSet<String>>()
                        val toRemoveIds = HashSet<String>(fileIds.size)
                        val writableVols = adapters.filterValues { it.probeStatus().writable }.keys

                        for ((volKey, reqPath, fId) in requestedPaths) {
                            val plainEntry = plainMap[fId]
                            val plainVol = plainEntry?.optString("volumeKey", "").orEmpty()
                            val plainRel = plainEntry?.optString("plainRelPath", "").orEmpty()
                            val fallbackVol = resolveWritableVolumeKey(volKey)

                            val targetVols = buildList {
                                if (plainVol.isNotBlank()) add(plainVol)
                                if (volKey.isNotBlank()) add(volKey)
                                if (fallbackVol.isNotBlank()) add(fallbackVol)
                            }.distinct().filter { adapters[it]?.probeStatus()?.writable == true }
                                .ifEmpty { writableVols.toList() }

                            for (targetVol in targetVols) {
                                val set = pathsByVol.getOrPut(targetVol) { LinkedHashSet() }
                                if (plainRel.isNotBlank()) set.add(plainRel)
                                if (reqPath.isNotBlank()) set.add(reqPath)
                            }
                            if (fId.isNotBlank()) toRemoveIds.add(fId)
                        }
                        var totalDeleted = 0
                        for ((volKey, paths) in pathsByVol) {
                            val adapter = adapters[volKey] ?: continue
                            if (!adapter.probeStatus().writable) continue
                            totalDeleted += runCatching {
                                adapter.deleteEntriesBatch(paths.toList())
                            }.getOrDefault(0)
                            runCatching { adapter.invalidateCache() }
                        }
                        com.pocketcloud.agent.security.PlainIndexStore.removeBatch(context, toRemoveIds)
                        JSONObject().apply {
                            put("protocolVersion", Protocol.VERSION)
                            put("type", Protocol.DELETE_FILES_BATCH_RESULT)
                            put("requestId", requestId)
                            put("status", "ok")
                            put("deletedCount", totalDeleted)
                        }
                    }.getOrElse { errorReply(Protocol.DELETE_FILES_BATCH_RESULT, requestId, it) }
                    ws.send(reply.toString())
                }
            }

            Protocol.GET_THUMBNAIL -> {
                scope.launch(Dispatchers.IO) {
                    val reply = runCatching {
                        val adapter = adapters[msg.optString("volumeKey")]!!
                        val path = msg.optString("path")
                        val maxSize = msg.optInt("maxSize", 240).coerceIn(64, 512)
                        val (mime, b64) = adapter.generateThumbnailBase64(path, maxSize)
                        JSONObject().apply {
                            put("protocolVersion", Protocol.VERSION)
                            put("type", Protocol.THUMBNAIL_RESULT)
                            put("requestId", requestId)
                            put("deviceId", creds.deviceId)
                            put("status", "ok")
                            put("mimeType", mime)
                            put("dataBase64", b64)
                        }
                    }.getOrElse { errorReply(Protocol.THUMBNAIL_RESULT, requestId, it) }
                    ws.send(reply.toString())
                }
            }

            Protocol.SYNC_INDEX -> {
                val volKey = msg.optString("volumeKey").takeIf { it.isNotBlank() }
                launchIndexSync(creds, volKey, force = true)
            }

            Protocol.UPLOAD_START -> {
                scope.launch(Dispatchers.IO) {
                    val reply = runCatching {
                        transferEngine.startUpload(msg).apply {
                            put("protocolVersion", Protocol.VERSION)
                            put("type", Protocol.UPLOAD_START_ACK)
                            put("requestId", requestId)
                            put("status", "ok")
                        }
                    }.getOrElse { errorReply(Protocol.UPLOAD_START_ACK, requestId, it) }
                    ws.send(reply.toString())
                }
            }

            Protocol.UPLOAD_COMPLETE -> {
                scope.launch(Dispatchers.IO) {
                    val reply = runCatching {
                        transferEngine.completeUpload(msg.getString("transferId")).apply {
                            adapters.values.forEach { it.invalidateCache() }
                            put("protocolVersion", Protocol.VERSION)
                            put("type", Protocol.UPLOAD_COMPLETE)
                            put("requestId", requestId)
                            put("status", "ok")
                        }
                    }.getOrElse { errorReply(Protocol.UPLOAD_COMPLETE, requestId, it) }
                    ws.send(reply.toString())
                }
            }

            Protocol.TRANSFER_CANCEL -> {
                val tid = msg.optString("transferId")
                val cancelled = transferEngine.cancelTransfer(tid)
                ws.send(
                    JSONObject().apply {
                        put("protocolVersion", Protocol.VERSION)
                        put("type", Protocol.TRANSFER_CANCEL_RESULT)
                        put("requestId", requestId)
                        put("transferId", tid)
                        put("cancelled", cancelled)
                    }.toString()
                )
            }

            Protocol.STAGE_TO_B2 -> {
                scope.launch(Dispatchers.IO) {
                    val reply = runCatching {
                        transferEngine.stageCipherRangeToB2(
                            volumeKey = msg.getString("volumeKey"),
                            relPath = msg.optString("path", ""),
                            fileId = msg.optString("fileId", ""),
                            uploadUrl = msg.getString("uploadUrl"),
                            startByte = msg.optLong("startByte", 0L),
                            endByte = msg.optLong("endByte", -1L),
                            wrappedFekHint = msg.optString("wrappedFek", ""),
                            keyVersionHint = msg.optInt("keyVersion", 1),
                            encryptionVersionHint = msg.optString("encryptionVersion", ""),
                            vaultIdHint = msg.optString("vaultId", ""),
                            vaultKeyVersionHint = msg.optInt("vaultKeyVersion", msg.optInt("keyVersion", 1)),
                            keyWrapNonceHint = msg.optString("keyWrapNonce", ""),
                            userIdHint = msg.optString("userId", ""),
                        )
                        JSONObject().apply {
                            put("protocolVersion", Protocol.VERSION)
                            put("type", Protocol.STAGE_TO_B2_RESULT)
                            put("requestId", requestId)
                            put("status", "ok")
                        }
                    }.getOrElse { errorReply(Protocol.STAGE_TO_B2_RESULT, requestId, it) }
                    ws.send(reply.toString())
                }
            }

            Protocol.STAGE_TO_DRIVE_ON_DEMAND -> {
                val reqId = msg.optString("requestId", requestId)
                if (reqId.isNotBlank() && !activeStageRequests.add(reqId)) {
                    return
                }
                com.pocketcloud.agent.security.UsbVaultEncryptor.notifyLivePlaybackStart()
                scope.launch(Dispatchers.IO) {
                    val reply = try {
                        runCatching {
                            transferEngine.stageCipherFileToDriveOnDemand(
                                creds = creds,
                                httpClient = transferHttpClient,
                                volumeKey = msg.optString("volumeKey", "internal"),
                                fileId = msg.getString("fileId"),
                                relPath = msg.optString("relativePath", ""),
                                requestId = reqId,
                                driveAccountId = msg.optString("driveAccountId", ""),
                                sessionUri = msg.optString("sessionUri", ""),
                                offset = msg.optLong("offset", 0L),
                                windowLength = msg.optLong("length", 0L),
                                isSegmentedWindow = msg.optBoolean("isSegmentedWindow", false),
                                uploadKind = msg.optString("uploadKind", "gdrive"),
                                provider = msg.optString("provider", "gdrive"),
                                uploadUrl = msg.optString("uploadUrl", ""),
                                objectKey = msg.optString("objectKey", ""),
                                forceRestage = msg.optBoolean("forceRestage", false),
                                wrappedFekHint = msg.optString("wrappedFek", ""),
                                keyVersionHint = msg.optInt("keyVersion", 1),
                                encryptionVersionHint = msg.optString("encryptionVersion", ""),
                                vaultIdHint = msg.optString("vaultId", ""),
                                vaultKeyVersionHint = msg.optInt("vaultKeyVersion", msg.optInt("keyVersion", 1)),
                                keyWrapNonceHint = msg.optString("keyWrapNonce", ""),
                                userIdHint = msg.optString("userId", ""),
                            )
                            JSONObject().apply {
                                put("protocolVersion", Protocol.VERSION)
                                put("type", Protocol.STAGE_TO_DRIVE_RESULT)
                                put("requestId", reqId)
                                put("status", "ok")
                            }
                        }.getOrElse { errorReply(Protocol.STAGE_TO_DRIVE_RESULT, reqId, it) }
                    } finally {
                        if (reqId.isNotBlank()) activeStageRequests.remove(reqId)
                        com.pocketcloud.agent.security.UsbVaultEncryptor.notifyLivePlaybackEnd()
                    }
                    ws.send(reply.toString())
                }
            }

            Protocol.DELIVERY_AVAILABLE -> {
                val jobId = msg.optString("jobId", "")
                val rawVol = msg.optString("volumeKey", "")
                val volumeKey = resolveWritableVolumeKey(rawVol)
                val fileId = msg.optString("fileId", "")
                if (jobId.isNotBlank() && !activeDeliveryJobs.add(jobId)) {
                    return
                }
                scope.launch(Dispatchers.IO) {
                    val reply = try {
                        val localPath = executeDeliveryJob(creds, jobId, volumeKey, fileId)
                        JSONObject().apply {
                            put("protocolVersion", Protocol.VERSION)
                            put("type", Protocol.DELIVERY_ACK)
                            put("requestId", requestId)
                            put("jobId", jobId)
                            put("localPath", localPath)
                            put("status", "delivered")
                        }
                    } catch (err: Throwable) {
                        AgentStateStore.update { s -> s.copy(lastError = "Delivery: ${err.message}") }
                        errorReply(Protocol.DELIVERY_ACK, requestId, err)
                    } finally {
                        if (jobId.isNotBlank()) activeDeliveryJobs.remove(jobId)
                    }
                    ws.send(reply.toString())
                }
            }

            Protocol.DOWNLOAD_REQUEST -> {
                val tid = msg.getString("transferId")
                scope.launch(Dispatchers.IO) {
                    runCatching {
                        transferEngine.streamDownload(
                            transferId = tid,
                            requestId = requestId,
                            deviceId = creds.deviceId,
                            volumeKey = msg.getString("volumeKey"),
                            relPath = msg.getString("path"),
                            fileId = msg.optString("fileId", ""),
                            chunkSize = msg.optInt("chunkSize", 4 * 1024 * 1024),
                            ws = ws,
                            wrappedFekHint = msg.optString("wrappedFek", ""),
                            keyVersionHint = msg.optInt("keyVersion", 1),
                            encryptionVersionHint = msg.optString("encryptionVersion", ""),
                            vaultIdHint = msg.optString("vaultId", ""),
                            vaultKeyVersionHint = msg.optInt("vaultKeyVersion", msg.optInt("keyVersion", 1)),
                            keyWrapNonceHint = msg.optString("keyWrapNonce", ""),
                            userIdHint = msg.optString("userId", ""),
                        )
                    }.onFailure { err ->
                        ws.send(
                            JSONObject().apply {
                                put("protocolVersion", Protocol.VERSION)
                                put("type", Protocol.DOWNLOAD_COMPLETE)
                                put("requestId", requestId)
                                put("transferId", tid)
                                put("deviceId", creds.deviceId)
                                put("status", "error")
                                put("error", err.message ?: "Download failed")
                            }.toString()
                        )
                    }
                }
            }

            Protocol.DOWNLOAD_RANGE_REQUEST -> {
                val tid = msg.getString("transferId")
                scope.launch(Dispatchers.IO) {
                    runCatching {
                        transferEngine.streamRangeDownload(
                            transferId = tid,
                            requestId = requestId,
                            deviceId = creds.deviceId,
                            volumeKey = msg.getString("volumeKey"),
                            relPath = msg.getString("path"),
                            fileId = msg.optString("fileId", ""),
                            offset = msg.optLong("offset", 0L),
                            length = msg.optLong("length", 1024L * 1024L),
                            clientEphPub = msg.optString("clientEphPub", ""),
                            sealedKey = msg.optString("sealedKey", ""),
                            chunkSize = msg.optInt("chunkSize", 512 * 1024),
                            agentBoxKeyPair = agentBoxKeyPair,
                            ws = ws,
                        )
                    }.onFailure { err ->
                        ws.send(
                            JSONObject().apply {
                                put("protocolVersion", Protocol.VERSION)
                                put("type", Protocol.DOWNLOAD_COMPLETE)
                                put("requestId", requestId)
                                put("transferId", tid)
                                put("deviceId", creds.deviceId)
                                put("status", "error")
                                put("error", err.message ?: "Range download failed")
                            }.toString()
                        )
                    }
                }
            }
        }
    }

    private fun startHeartbeatLoop(ws: WebSocket, creds: PairedCredentials) {
        heartbeatJob?.cancel()
        lastHeartbeatAckMs.set(System.currentTimeMillis())
        heartbeatJob = scope.launch(Dispatchers.IO) {
            while (isActive && !stopped && webSocket === ws) {
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastHeartbeatAckMs.get() > 90_000L) {
                    AgentStateStore.update {
                        it.copy(connectionState = "Reconnecting (Timeout)", lastError = "Heartbeat ack timeout")
                    }
                    synchronized(socketLock) {
                        if (webSocket === ws) webSocket = null
                    }
                    runCatching { ws.cancel() }
                    scheduleReconnect()
                    break
                }
                val (pct, temp) = readBatteryTelemetry()
                AgentStateStore.update { it.copy(batteryPercent = pct, batteryTempC = temp) }
                val batteryJson = JSONObject().apply {
                    if (pct != null) put("percentage", pct)
                    if (temp != null) put("temperature", temp)
                }
                val sent = ws.send(
                    JSONObject().apply {
                        put("protocolVersion", Protocol.VERSION)
                        put("type", Protocol.HEARTBEAT)
                        put("requestId", UUID.randomUUID().toString())
                        put("deviceId", creds.deviceId)
                        put("battery", batteryJson)
                        put("timestamp", Instant.now().toString())
                    }.toString()
                )
                if (!sent) {
                    AgentStateStore.update {
                        it.copy(connectionState = "Disconnected", lastError = "Heartbeat send failed")
                    }
                    synchronized(socketLock) {
                        if (webSocket === ws) webSocket = null
                    }
                    runCatching { ws.cancel() }
                    scheduleReconnect()
                    break
                }
                delay(30_000L)
            }
        }
    }

    private fun readBatteryTelemetry(): Pair<Int?, Float?> {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return Pair(null, null)
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else null
        val temp = if (tempTenths > 0) tempTenths / 10.0f else null
        return Pair(pct, temp)
    }

    private fun scheduleReconnect() {
        if (stopped) return
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch(Dispatchers.IO) {
            val exp = min(6, reconnectAttempt)
            val delayMs = min(60_000L, (1000.0 * 2.0.pow(exp)).toLong()) + Random.nextLong(0, 1000)
            reconnectAttempt++
            AgentStateStore.update {
                it.copy(connectionState = "Reconnecting in ${delayMs / 1000}s...", reconnectAttempt = reconnectAttempt)
            }
            delay(delayMs)
            if (!stopped) connect()
        }
    }

    private fun reportDeliveryFailure(
        cleanUrl: String,
        creds: PairedCredentials,
        jobId: String,
        error: String,
        permanent: Boolean,
    ) {
        runCatching {
            val failBody = JSONObject().apply {
                put("error", error.take(500))
                put("permanent", permanent)
            }.toString().toRequestBody("application/json".toMediaType())
            httpClient.newCall(
                Request.Builder()
                    .url("$cleanUrl/api/delivery/jobs/$jobId/fail")
                    .header("x-device-id", creds.deviceId)
                    .header("x-device-token", creds.deviceToken)
                    .post(failBody)
                    .build()
            ).execute().close()
        }
    }

    private fun executeDeliveryJob(
        creds: PairedCredentials,
        jobId: String,
        volumeKey: String,
        fileId: String,
    ): String {
        if (jobId.isBlank()) throw IllegalArgumentException("Missing jobId")
        val cleanUrl = creds.serverUrl.trim().trimEnd('/')
        val urlReq = Request.Builder()
            .url("$cleanUrl/api/delivery/jobs/$jobId/download-url")
            .header("x-device-id", creds.deviceId)
            .header("x-device-token", creds.deviceToken)
            .header("x-supports-bearer", "1")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        val metaJson = httpClient.newCall(urlReq).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            val j = JSONObject(raw)
            if (!resp.isSuccessful) {
                throw IllegalStateException(j.optString("error", "download-url failed (${resp.code})"))
            }
            j
        }
        val localPath = try {
            transferEngine.downloadStagedObject(
                jobId = jobId,
                volumeKey = volumeKey,
                fileId = fileId,
                downloadUrl = metaJson.getString("downloadUrl"),
                encryptionVersion = metaJson.optString("encryptionVersion", "e2ee-v2"),
                keyVersion = metaJson.optInt("keyVersion", 1),
                vaultKeyVersion = metaJson.optInt("vaultKeyVersion", metaJson.optInt("keyVersion", 1)),
                wrappedFek = metaJson.optString("wrappedFek", ""),
                keyWrapNonce = metaJson.optString("keyWrapNonce", ""),
                vaultId = metaJson.optString("vaultId", ""),
                userId = metaJson.optString("userId", ""),
                streamHeader = metaJson.optString("streamHeader", ""),
                encryptedMeta = metaJson.optString("encryptedMeta", ""),
                plainSha256 = metaJson.optString("plainSha256", ""),
                expectedCipherSize = metaJson.optLong("encryptedSize", 0L),
                bearerAccessToken = metaJson.optString("accessToken", ""),
            )
        } catch (err: TransferEngine.PermanentStagingMissingException) {
            reportDeliveryFailure(cleanUrl, creds, jobId, err.message ?: "Staging object missing (${err.code})", permanent = true)
            throw err
        } catch (err: Throwable) {
            reportDeliveryFailure(cleanUrl, creds, jobId, err.message ?: "Delivery download failed", permanent = false)
            throw err
        }
        val ackBody = JSONObject().apply {
            put("localPath", localPath)
            put("verifiedSha256", metaJson.optString("plainSha256", ""))
            put("immediateCleanup", true)
        }
        val ackReq = Request.Builder()
            .url("$cleanUrl/api/delivery/jobs/$jobId/ack")
            .header("x-device-id", creds.deviceId)
            .header("x-device-token", creds.deviceToken)
            .post(ackBody.toString().toRequestBody("application/json".toMediaType()))
            .build()
        httpClient.newCall(ackReq).execute().use { resp ->
            if (!resp.isSuccessful) {
                val raw = resp.body?.string() ?: "{}"
                throw IllegalStateException(JSONObject(raw).optString("error", "ack failed (${resp.code})"))
            }
        }
        return localPath
    }

    private fun resolveWritableVolumeKey(requestedKey: String): String {
        val clean = requestedKey.trim()
        if (clean.isNotBlank() && adapters[clean]?.probeStatus()?.writable == true) {
            return clean
        }
        val fallback = adapters.entries.firstOrNull { it.value.probeStatus().writable }?.key
        return fallback ?: clean.ifBlank { adapters.keys.firstOrNull() ?: "internal" }
    }

    fun triggerPendingDeliveryPoll() {
        val creds = credentialStore.getCredentials() ?: return
        pollPendingDeliveries(webSocket, creds)
    }

    private fun pollPendingDeliveries(ws: WebSocket?, creds: PairedCredentials) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val cleanUrl = creds.serverUrl.trim().trimEnd('/')
                val req = Request.Builder()
                    .url("$cleanUrl/api/delivery/jobs/pending?deviceId=${creds.deviceId}")
                    .header("x-device-id", creds.deviceId)
                    .header("x-device-token", creds.deviceToken)
                    .get()
                    .build()
                val jobs = httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching
                    val j = JSONObject(resp.body?.string() ?: "{}")
                    j.optJSONArray("jobs")
                } ?: return@runCatching
                for (i in 0 until jobs.length()) {
                    val job = jobs.optJSONObject(i) ?: continue
                    val jobId = job.optString("id", "")
                    val rawVol = job.optString("volume_key", "")
                    val volKey = resolveWritableVolumeKey(rawVol)
                    val fileId = job.optString("file_id", "")
                    if (jobId.isBlank() || fileId.isBlank()) continue
                    if (!activeDeliveryJobs.add(jobId)) continue
                    try {
                        val localPath = executeDeliveryJob(creds, jobId, volKey, fileId)
                        ws?.send(
                            JSONObject().apply {
                                put("protocolVersion", Protocol.VERSION)
                                put("type", Protocol.DELIVERY_ACK)
                                put("requestId", UUID.randomUUID().toString())
                                put("jobId", jobId)
                                put("localPath", localPath)
                                put("status", "delivered")
                            }.toString()
                        )
                    } catch (err: Throwable) {
                        AgentStateStore.update { s -> s.copy(lastError = "Delivery: ${err.message}") }
                    } finally {
                        activeDeliveryJobs.remove(jobId)
                    }
                }
            }
        }
    }

    fun triggerUsbVaultSync(onlyVolumeKey: String? = null, force: Boolean = true) {
        val creds = credentialStore.getCredentials() ?: return
        launchIndexSync(creds, onlyVolumeKey, force)
    }

    private fun launchIndexSync(
        creds: PairedCredentials,
        onlyVolumeKey: String? = null,
        force: Boolean = true,
    ) {
        val now = System.currentTimeMillis()
        if (!force && now - lastAutoIndexSyncMs < 2 * 60 * 1000L) {
            return
        }
        lastAutoIndexSyncMs = now
        scope.launch(Dispatchers.IO) {
            runCatching {
                val summary = com.pocketcloud.agent.security.UsbVaultEncryptor.ingestAllVolumes(
                    context = context,
                    credentialStore = credentialStore,
                    creds = creds,
                    adapters = adapters,
                    httpClient = transferHttpClient,
                    onlyVolumeKey = onlyVolumeKey,
                )
                if (summary.skippedLocked) {
                    lastAutoIndexSyncMs = 0L
                }
            }
        }
    }

    private fun errorReply(type: String, requestId: String, err: Throwable): JSONObject =
        JSONObject().apply {
            put("protocolVersion", Protocol.VERSION)
            put("type", type)
            put("requestId", requestId)
            put("status", "error")
            put("error", err.message ?: "Operation failed")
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

    private fun requirePairedCreds(): PairedCredentials =
        credentialStore.getCredentials()
            ?: throw IllegalStateException("Device not paired yet")

    private fun agentRequest(path: String): Request.Builder {
        val creds = requirePairedCreds()
        val base = creds.serverUrl.trim().trimEnd('/')
        return Request.Builder()
            .url("$base$path")
            .header("x-device-id", creds.deviceId)
            .header("x-device-token", creds.deviceToken)
    }

    fun fetchCloudServicesState(): Result<CloudServicesSnapshot> = runCatching {
        val usageJson = httpClient.newCall(agentRequest("/api/cloud/overview").get().build()).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            val j = JSONObject(raw)
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Cloud overview failed (${resp.code})"))
            j
        }
        val jobsJson = httpClient.newCall(agentRequest("/api/delivery/jobs").get().build()).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            val j = JSONObject(raw)
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Jobs failed (${resp.code})"))
            j
        }
        val fbJson = httpClient.newCall(agentRequest("/api/delivery/filebase/cached").get().build()).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            val j = JSONObject(raw)
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Filebase list failed (${resp.code})"))
            j
        }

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

    fun switchPrimaryCloudProvider(primaryProvider: String): Result<String> = runCatching {
        val body = JSONObject().put("primaryProvider", primaryProvider)
            .toString()
            .toRequestBody("application/json".toMediaType())
        httpClient.newCall(agentRequest("/api/delivery/routing/primary").post(body).build()).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            val j = JSONObject(raw)
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Switch failed (${resp.code})"))
            j.optString("primaryProvider", primaryProvider)
        }
    }

    fun setZeroRenderOnlineUploads(enabled: Boolean): Result<Boolean> = runCatching {
        val body = JSONObject().put("zeroRenderOnlineUploads", enabled)
            .toString()
            .toRequestBody("application/json".toMediaType())
        httpClient.newCall(agentRequest("/api/delivery/routing/primary").post(body).build()).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            val j = JSONObject(raw)
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Update failed (${resp.code})"))
            j.optBoolean("zeroRenderOnlineUploads", enabled)
        }
    }

    fun runCloudCleanup(purgeFailed: Boolean): Result<String> = runCatching {
        val body = JSONObject().put("purgeFailed", purgeFailed)
            .toString()
            .toRequestBody("application/json".toMediaType())
        httpClient.newCall(agentRequest("/api/delivery/cleanup").post(body).build()).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            val j = JSONObject(raw)
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Cleanup failed (${resp.code})"))
            if (purgeFailed) {
                "Cleared ${j.optInt("purgedFailed", 0)} failed/stuck job(s)"
            } else {
                val total = j.optInt("cleanedDelivered", 0) + j.optInt("cleanedExpired", 0)
                "Cleaned $total expired/delivered object(s)"
            }
        }
    }

    fun evictFilebaseItem(deviceId: String, volumeKey: String, fileId: String): Result<Unit> = runCatching {
        val d = URLEncoder.encode(deviceId, "UTF-8")
        val v = URLEncoder.encode(volumeKey, "UTF-8")
        val f = URLEncoder.encode(fileId, "UTF-8")
        httpClient.newCall(agentRequest("/api/delivery/filebase/cached/$d/$v/$f").delete().build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                val raw = resp.body?.string() ?: "{}"
                val j = JSONObject(raw)
                throw IllegalStateException(j.optString("error", "Evict failed (${resp.code})"))
            }
        }
    }

    fun updateProviderControl(controlKey: String, mode: String? = null, enabled: Boolean? = null): Result<Unit> = runCatching {
        val payload = JSONObject().apply {
            if (mode != null) put("mode", mode)
            if (enabled != null) put("enabled", enabled)
        }.toString().toRequestBody("application/json".toMediaType())
        val enc = URLEncoder.encode(controlKey, "UTF-8")
        httpClient.newCall(agentRequest("/api/cloud/providers/$enc").patch(payload).build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                val j = JSONObject(resp.body?.string() ?: "{}")
                throw IllegalStateException(j.optString("error", "Update failed (${resp.code})"))
            }
        }
    }

    fun testProviderConnection(controlKey: String): Result<String> = runCatching {
        val enc = URLEncoder.encode(controlKey, "UTF-8")
        val empty = "{}".toRequestBody("application/json".toMediaType())
        httpClient.newCall(agentRequest("/api/cloud/providers/$enc/test").post(empty).build()).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Probe failed (${resp.code})"))
            "$controlKey reachable & verified"
        }
    }

    fun updateDriveAccount(accountId: String, mode: String? = null, enabled: Boolean? = null): Result<Unit> = runCatching {
        val payload = JSONObject().apply {
            if (mode != null) put("mode", mode)
            if (enabled != null) put("enabled", enabled)
        }.toString().toRequestBody("application/json".toMediaType())
        val enc = URLEncoder.encode(accountId, "UTF-8")
        httpClient.newCall(agentRequest("/api/cloud/google-drive/accounts/$enc").patch(payload).build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                val j = JSONObject(resp.body?.string() ?: "{}")
                throw IllegalStateException(j.optString("error", "Update failed (${resp.code})"))
            }
        }
    }

    fun refreshDriveQuota(accountId: String): Result<Unit> = runCatching {
        val enc = URLEncoder.encode(accountId, "UTF-8")
        val empty = "{}".toRequestBody("application/json".toMediaType())
        httpClient.newCall(agentRequest("/api/cloud/google-drive/accounts/$enc/refresh-quota").post(empty).build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                val j = JSONObject(resp.body?.string() ?: "{}")
                throw IllegalStateException(j.optString("error", "Quota refresh failed (${resp.code})"))
            }
        }
    }

    fun evictDriveLru(accountId: String, bytesToFree: Long = 512L * 1024L * 1024L): Result<String> = runCatching {
        val enc = URLEncoder.encode(accountId, "UTF-8")
        val body = JSONObject().put("bytesToFree", bytesToFree).toString().toRequestBody("application/json".toMediaType())
        httpClient.newCall(agentRequest("/api/cloud/google-drive/accounts/$enc/evict").post(body).build()).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Evict failed (${resp.code})"))
            "LRU evicted ${j.optInt("evictedCount", 0)} file(s)"
        }
    }

    fun disconnectDriveAccount(accountId: String): Result<Unit> = runCatching {
        val enc = URLEncoder.encode(accountId, "UTF-8")
        httpClient.newCall(agentRequest("/api/cloud/google-drive/accounts/$enc").delete().build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                val j = JSONObject(resp.body?.string() ?: "{}")
                throw IllegalStateException(j.optString("error", "Disconnect failed (${resp.code})"))
            }
        }
    }

    fun purgeProviderData(provider: String): Result<String> = runCatching {
        val enc = URLEncoder.encode(provider, "UTF-8")
        val body = "{}".toRequestBody("application/json".toMediaType())
        httpClient.newCall(agentRequest("/api/cloud/providers/$enc/purge").post(body).build()).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Delete failed (${resp.code})"))
            "Deleted ${j.optInt("deletedCount", 0)} object(s)"
        }
    }

    fun purgeDriveAccountData(accountId: String): Result<String> = runCatching {
        val enc = URLEncoder.encode(accountId, "UTF-8")
        val body = "{}".toRequestBody("application/json".toMediaType())
        httpClient.newCall(agentRequest("/api/cloud/google-drive/accounts/$enc/purge").post(body).build()).execute().use { resp ->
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

    fun fetchFlowLogs(limit: Int = 80): Result<List<FlowLogItem>> = runCatching {
        httpClient.newCall(agentRequest("/api/cloud/flow-logs?limit=$limit").get().build()).execute().use { resp ->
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

    fun clearFlowLogs(): Result<Int> = runCatching {
        httpClient.newCall(agentRequest("/api/cloud/flow-logs").delete().build()).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Clear logs failed (${resp.code})"))
            j.optInt("deletedCount", 0)
        }
    }
}
