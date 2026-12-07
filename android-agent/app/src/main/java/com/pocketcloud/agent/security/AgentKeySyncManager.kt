package com.pocketcloud.agent.security

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Shared E2EE v3 + Master RSA-2048 device enrollment & packet unlock manager for the Agent.
 */
object AgentKeySyncManager {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    fun fetchEncryptionMetadata(serverUrl: String, cookie: String): Result<JSONObject> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val req = Request.Builder()
            .url("$base/api/encryption/metadata")
            .header("Cookie", cookie)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val j = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
            if (resp.code == 401) throw IllegalStateException("SESSION_EXPIRED")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Metadata fetch failed (${resp.code})"))
            j
        }
    }

    /**
     * Enrolls this Agent device's RSA-2048 + X25519 + Ed25519 keys with `/api/encryption/device/enroll`
     * and checks for the Web-approved RSA-2048 encrypted packet (`master-rsa-2048-locked`).
     * Returns: "SYNCED" | "AWAITING_MASTER_PASSWORD" | "PENDING_APPROVAL" | "NOT_INITIALIZED"
     */
    fun enrollAndSyncWithWebApproval(
        creds: CredentialStore,
        serverUrl: String,
        cookie: String,
    ): Result<String> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val devId = creds.getOrCreateAgentV3DeviceIdentity()
        try {
            val meta = fetchEncryptionMetadata(base, cookie).getOrThrow()
            if (!meta.optBoolean("initialized", false)) {
                return@runCatching "NOT_INITIALIZED"
            }

            if (creds.loadV3Hierarchy() && LocalVaultCrypto.activeVrk != null && LocalVaultCrypto.activeVaultKeys.isNotEmpty()) {
                return@runCatching "SYNCED"
            }

            val userId = meta.optString("userId", "")
            val arkVersion = meta.optInt("arkVersion", 1)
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

            val rsaPub = runCatching { KeystoreManager.getRsaPublicKeySpkiB64() }.getOrNull()
            if (enrolledObj == null || (!rsaPub.isNullOrBlank() && enrolledObj.optString("rsaPublicKey", "").isBlank())) {
                val modelName = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim().ifBlank { "Android Agent" }
                val enrollBody = JSONObject().apply {
                    put("deviceId", devId.deviceId)
                    put("deviceName", "${creds.getCredentials()?.deviceName ?: modelName} (Agent Vault)")
                    put("platform", "android")
                    put("publicKeyBox", devId.boxPublicKey)
                    put("publicKeySign", devId.signPublicKey)
                    if (!rsaPub.isNullOrBlank()) {
                        put("publicKeyRsa", rsaPub)
                        put("keyWrapAlgorithm", "rsa-oaep-2048+x25519")
                    }
                    put("fingerprint", devId.fingerprint)
                    put("hardwareSecurityLevel", KeystoreManager.hardwareSecurityLevel())
                    put("arkVersion", arkVersion)
                    put("markEnrolled", false)
                }
                val req = Request.Builder()
                    .url("$base/api/encryption/device/enroll")
                    .header("Cookie", cookie)
                    .post(enrollBody.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val j = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
                        throw IllegalStateException(j?.optString("error") ?: "Device enrollment failed (${resp.code})")
                    }
                }
                if (enrolledObj == null) return@runCatching "PENDING_APPROVAL"
            }

            if (enrolledObj.optString("enrollmentStatus") == "revoked") {
                creds.clearOfflineWrappedVrk()
                throw IllegalStateException("This Agent device was revoked")
            }

            if (!creds.getPendingMasterPacket().isNullOrBlank()) {
                return@runCatching "AWAITING_MASTER_PASSWORD"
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
                    val plainBytes = KeystoreManager.rsaUnwrapHybrid(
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
                val myBoxPubBytes = LocalVaultCrypto.fromB64Url(devId.boxPublicKey)
                syncJson = LocalVaultCrypto.decryptDeviceSyncPayload(
                    envelopeJson = envStr,
                    myBoxPriv = devId.boxSecretKey,
                    myBoxPub = myBoxPubBytes,
                    myDeviceId = devId.deviceId,
                )
            }

            val packetMasterLock = syncJson.optJSONObject("masterLock") ?: meta.optJSONObject("masterLock")
            if (syncJson.optString("packetType") == "master-rsa-2048-locked" || packetMasterLock != null) {
                if (packetMasterLock != null) {
                    creds.savePendingMasterPacket(packetMasterLock.toString())
                }
                return@runCatching "AWAITING_MASTER_PASSWORD"
            }

            val vrkB64 = syncJson.optString("vrkB64", "")
            val vrkVer = syncJson.optInt("vrkVersion", 1)
            if (vrkB64.isNotBlank()) {
                creds.saveRawVrk(LocalVaultCrypto.fromB64Url(vrkB64), vrkVer)
            }
            val arkB64 = syncJson.optString("arkB64", "")
            val syncedArkVer = syncJson.optInt("arkVersion", arkVersion)
            if (arkB64.isNotBlank() && userId.isNotBlank()) {
                val resolvedArk = LocalVaultCrypto.fromB64Url(arkB64)
                val vaultKeys = unwrapAllVaultKeys(resolvedArk, userId, meta)
                creds.saveV3Hierarchy(userId, resolvedArk, syncedArkVer, vaultKeys)
                resolvedArk.fill(0)
                vaultKeys.values.forEach { it.first.fill(0) }
            }
            "SYNCED"
        } finally {
            devId.boxSecretKey.fill(0)
        }
    }

    /**
     * Unlocks the received Master RSA-2048 packet with the user's Long Master Password,
     * decrypts { ARK, VRK }, unwraps all 4 Category Vault Keys, and seals everything locally
     * in AndroidKeyStore-protected storage so encrypted upload/download/offline decrypt works automatically.
     */
    fun unlockWithMasterPassword(
        creds: CredentialStore,
        serverUrl: String,
        cookie: String,
        masterPassword: String,
    ): Result<String> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val meta = fetchEncryptionMetadata(base, cookie).getOrThrow()
        val userId = meta.optString("userId", "")
        if (userId.isBlank()) throw IllegalStateException("Missing userId in encryption metadata")

        val pendingStr = creds.getPendingMasterPacket()
        val lockJson = pendingStr?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: meta.optJSONObject("masterLock")
            ?: throw IllegalStateException("No Master RSA-2048 encrypted packet found. Approve this device on Web first.")

        val unlocked = LocalVaultCrypto.unlockMasterRsaLock(
            masterPassword = masterPassword,
            userId = userId,
            masterLock = lockJson,
        )
        val vrkB64 = unlocked.getString("vrkB64")
        val vrkVer = unlocked.optInt("vrkVersion", 1)
        val arkB64 = unlocked.getString("arkB64")
        val arkVer = unlocked.optInt("arkVersion", meta.optInt("arkVersion", 1))
        val resolvedArk = LocalVaultCrypto.fromB64Url(arkB64)
        val resolvedVrk = LocalVaultCrypto.fromB64Url(vrkB64)

        val vaultKeys = unwrapAllVaultKeys(resolvedArk, userId, meta)
        creds.saveRawVrk(resolvedVrk, vrkVer)
        creds.saveV3Hierarchy(userId, resolvedArk, arkVer, vaultKeys)
        creds.clearPendingMasterPacket()

        resolvedArk.fill(0)
        resolvedVrk.fill(0)
        vaultKeys.values.forEach { it.first.fill(0) }
        KeystoreManager.hardwareSecurityLevel()
    }

    private fun unwrapAllVaultKeys(
        ark: ByteArray,
        userId: String,
        meta: JSONObject,
    ): MutableMap<String, Pair<ByteArray, Int>> {
        val vaultKeys = mutableMapOf<String, Pair<ByteArray, Int>>()
        val vaults = meta.optJSONArray("vaults") ?: return vaultKeys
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
                    LocalVaultCrypto.unwrapVaultKeyWithArk(
                        ark = ark,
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
        return vaultKeys
    }
}
