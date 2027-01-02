package com.cloudora.client

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONObject
import java.security.MessageDigest

data class PendingUploadRecord(
    val transferId: String,
    val offset: Long,
    val sha256: String,
)

data class AndroidV3DeviceIdentity(
    val deviceId: String,
    val boxPublicKey: String,
    val boxSecretKey: ByteArray,
    val signPublicKey: String,
    val fingerprint: String,
)

class ClientPrefs(context: Context) {
    private val prefs: SharedPreferences

    init {
        val masterKey = MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        prefs = EncryptedSharedPreferences.create(
            context.applicationContext,
            "cloudora_client_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
        getVaultKey()?.let { com.cloudora.client.crypto.E2eeCrypto.activeVrk = it.first }
        loadV3Hierarchy()
    }

    fun isSkipEncryptionEnabled(): Boolean = prefs.getBoolean("skip_encryption_mode", false)

    fun setSkipEncryptionEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("skip_encryption_mode", enabled).apply()
    }

    fun setServerUrl(url: String) {
        val cleaned = url.trim().trim('"', '\'').trimEnd('/')
        val normalized = if (cleaned.isNotEmpty() && !cleaned.startsWith("http://", ignoreCase = true) && !cleaned.startsWith("https://", ignoreCase = true)) {
            "https://$cleaned"
        } else {
            cleaned
        }
        val parts = normalized.split(',').map { it.trim().trimEnd('/') }.filter { it.isNotBlank() }
        val primary = parts.firstOrNull().orEmpty()
        val backups = parts.drop(1).filter { it.startsWith("http") }.joinToString(",")
        prefs.edit()
            .putString("server_url", primary.ifBlank { normalized })
            .apply { if (parts.size > 1) putString("backup_server_urls", backups) }
            .apply()
    }

    fun getServerUrl(): String = prefs.getString("server_url", "") ?: ""

    fun setBackupServerUrls(urls: List<String>) {
        val joined = urls.map { it.trim().trimEnd('/') }.filter { it.startsWith("http") }.distinct().joinToString(",")
        prefs.edit().putString("backup_server_urls", joined).apply()
    }

    fun getBackupServerUrls(): List<String> =
        (prefs.getString("backup_server_urls", "") ?: "")
            .split(',')
            .map { it.trim().trimEnd('/') }
            .filter { it.startsWith("http") }

    fun saveSession(email: String, cookie: String) {
        prefs.edit()
            .putString("email", email.trim())
            .putString("cookie", cookie)
            .apply()
    }

    fun getEmail(): String = prefs.getString("email", "") ?: ""
    fun getCookie(): String? = prefs.getString("cookie", null)

    fun saveBackupTarget(deviceId: String, volumeKey: String, targetDir: String, enabled: Boolean) {
        prefs.edit()
            .putString("target_device", deviceId)
            .putString("target_volume", volumeKey)
            .putString("target_dir", targetDir)
            .putBoolean("backup_enabled", enabled)
            .apply()
    }

    fun getTargetDevice(): String = prefs.getString("target_device", "") ?: ""
    fun getTargetVolume(): String = prefs.getString("target_volume", "internal") ?: "internal"
    fun getTargetDir(): String = prefs.getString("target_dir", "") ?: ""
    fun isBackupEnabled(): Boolean = prefs.getBoolean("backup_enabled", false)

    fun addSourceUri(uri: Uri) {
        val set = prefs.getStringSet("source_uris", emptySet())?.toMutableSet() ?: mutableSetOf()
        set.add(uri.toString())
        prefs.edit().putStringSet("source_uris", set).apply()
    }

    fun clearSourceUris() {
        prefs.edit().remove("source_uris").apply()
    }

    fun getSourceUris(): List<Uri> =
        (prefs.getStringSet("source_uris", emptySet()) ?: emptySet())
            .mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }

    fun setSummary(msg: String) {
        prefs.edit().putString("last_summary", msg).apply()
    }

    fun getSummary(): String = prefs.getString("last_summary", "Not run yet") ?: "Not run yet"

    fun setDownloadFolderUri(uri: Uri?) {
        prefs.edit().apply {
            if (uri == null) remove("download_folder_uri")
            else putString("download_folder_uri", uri.toString())
        }.apply()
    }

    fun getDownloadFolderUri(): Uri? {
        val raw = prefs.getString("download_folder_uri", null) ?: return null
        return runCatching { Uri.parse(raw) }.getOrNull()
    }

    fun setThemePreference(pref: String) {
        prefs.edit().putString("theme_preference", pref).apply()
    }

    fun getThemePreference(): String = prefs.getString("theme_preference", "SYSTEM") ?: "SYSTEM"

    fun setThemePreset(preset: String) {
        prefs.edit().putString("theme_preset", preset).apply()
    }

    fun getThemePreset(): String = prefs.getString("theme_preset", "AURORA_CLOUD") ?: "AURORA_CLOUD"

    fun setReduceMotion(enabled: Boolean) {
        prefs.edit().putBoolean("reduce_motion", enabled).apply()
    }

    fun isReduceMotion(): Boolean = prefs.getBoolean("reduce_motion", false)

    fun setHapticsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("haptics_enabled", enabled).apply()
    }

    fun isHapticsEnabled(): Boolean = prefs.getBoolean("haptics_enabled", true)

    fun setWifiOnlyDrop(enabled: Boolean) {
        prefs.edit().putBoolean("wifi_only_drop", enabled).apply()
    }

    fun isWifiOnlyDrop(): Boolean = prefs.getBoolean("wifi_only_drop", false)

    fun setThumbnailQuality(quality: String) {
        prefs.edit().putString("thumb_quality", quality).apply()
    }

    fun getThumbnailQuality(): String = prefs.getString("thumb_quality", "balanced") ?: "balanced"

    fun saveCachedDevicesJson(json: String) {
        prefs.edit().putString("cached_devices_json", json).apply()
    }

    fun getCachedDevicesJson(): String = prefs.getString("cached_devices_json", "[]") ?: "[]"

    fun buildTransferKey(
        deviceId: String,
        volumeKey: String,
        targetDir: String,
        fileName: String,
        totalSize: Long,
        sourceUri: String = "",
    ): String {
        val raw = "$deviceId|${volumeKey.ifBlank { "internal" }}|${targetDir.trim('/')}|$fileName|$totalSize|$sourceUri"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    fun getPendingUpload(transferKey: String): PendingUploadRecord? {
        val raw = prefs.getString("pending_upload_$transferKey", null) ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            val id = obj.optString("transferId", "")
            if (id.isBlank()) return null
            PendingUploadRecord(
                transferId = id,
                offset = obj.optLong("offset", 0L).coerceAtLeast(0L),
                sha256 = obj.optString("sha256", ""),
            )
        }.getOrNull()
    }

    fun savePendingUpload(transferKey: String, record: PendingUploadRecord) {
        val obj = JSONObject().apply {
            put("transferId", record.transferId)
            put("offset", record.offset)
            put("sha256", record.sha256)
        }
        prefs.edit().putString("pending_upload_$transferKey", obj.toString()).apply()
    }

    fun clearPendingUpload(transferKey: String) {
        prefs.edit().remove("pending_upload_$transferKey").apply()
    }

    fun markFileCommitted(transferKey: String) {
        val set = prefs.getStringSet("committed_files_ledger", emptySet())?.toMutableSet() ?: mutableSetOf()
        set.add(transferKey)
        val trimmed = if (set.size > 2000) set.toList().takeLast(2000).toSet() else set
        prefs.edit().putStringSet("committed_files_ledger", trimmed).apply()
    }

    fun isFileCommitted(transferKey: String): Boolean {
        val set = prefs.getStringSet("committed_files_ledger", emptySet()) ?: return false
        return set.contains(transferKey)
    }

    fun unmarkFileCommitted(transferKey: String) {
        val set = prefs.getStringSet("committed_files_ledger", emptySet())?.toMutableSet() ?: return
        if (set.remove(transferKey)) {
            prefs.edit().putStringSet("committed_files_ledger", set).apply()
        }
    }

    fun saveVaultKey(vrkB64: String, keyVersion: Int) {
        prefs.edit()
            .putString("e2ee_vrk_b64", vrkB64)
            .putInt("e2ee_key_version", keyVersion)
            .apply()
        runCatching {
            com.cloudora.client.crypto.E2eeCrypto.activeVrk =
                com.cloudora.client.crypto.E2eeCrypto.fromB64Url(vrkB64)
        }
    }

    fun getVaultKey(): Pair<ByteArray, Int>? {
        val b64 = prefs.getString("e2ee_vrk_b64", null) ?: return null
        val ver = prefs.getInt("e2ee_key_version", 1)
        return runCatching {
            com.cloudora.client.crypto.E2eeCrypto.fromB64Url(b64) to ver
        }.getOrNull()
    }

    fun clearVaultKey() {
        com.cloudora.client.crypto.E2eeCrypto.activeVrk = null
        prefs.edit().remove("e2ee_vrk_b64").remove("e2ee_key_version").apply()
    }

    /**
     * Persists the v3 ARK + compartment Vault Keys sealed under AndroidKeyStore AES-256-GCM
     * inside EncryptedSharedPreferences (hardware/TEE/StrongBox backed when supported).
     */
    fun saveV3Hierarchy(
        userId: String,
        ark: ByteArray,
        arkVersion: Int,
        vaultKeys: Map<String, Pair<ByteArray, Int>>,
    ) {
        val vaultsJson = JSONObject()
        vaultKeys.forEach { (vaultId, pair) ->
            vaultsJson.put(vaultId, JSONObject().apply {
                put("keyB64", com.cloudora.client.crypto.E2eeCrypto.toB64Url(pair.first))
                put("keyVersion", pair.second)
            })
        }
        val payload = JSONObject().apply {
            put("userId", userId)
            put("arkB64", com.cloudora.client.crypto.E2eeCrypto.toB64Url(ark))
            put("arkVersion", arkVersion)
            put("vaults", vaultsJson)
        }.toString().toByteArray(Charsets.UTF_8)

        val sealed = com.cloudora.client.crypto.KeystoreManager.sealBytes(payload)
        payload.fill(0)
        prefs.edit().putString("e2ee_v3_hierarchy_sealed", sealed).apply()

        com.cloudora.client.crypto.E2eeCrypto.activeUserId = userId
        com.cloudora.client.crypto.E2eeCrypto.activeArk = ark.copyOf()
        com.cloudora.client.crypto.E2eeCrypto.activeArkVersion = arkVersion
        com.cloudora.client.crypto.E2eeCrypto.activeVaultKeys.clear()
        vaultKeys.forEach { (k, v) ->
            com.cloudora.client.crypto.E2eeCrypto.activeVaultKeys[k] = v.first.copyOf() to v.second
        }
    }

    fun loadV3Hierarchy(): Boolean {
        val sealed = prefs.getString("e2ee_v3_hierarchy_sealed", null) ?: return false
        return runCatching {
            val raw = com.cloudora.client.crypto.KeystoreManager.unsealBytes(sealed)
            val obj = JSONObject(String(raw, Charsets.UTF_8))
            raw.fill(0)
            val userId = obj.optString("userId", "")
            val ark = com.cloudora.client.crypto.E2eeCrypto.fromB64Url(obj.getString("arkB64"))
            val arkVer = obj.optInt("arkVersion", 1)
            val vaultsObj = obj.optJSONObject("vaults") ?: JSONObject()
            com.cloudora.client.crypto.E2eeCrypto.activeUserId = userId
            com.cloudora.client.crypto.E2eeCrypto.activeArk = ark
            com.cloudora.client.crypto.E2eeCrypto.activeArkVersion = arkVer
            com.cloudora.client.crypto.E2eeCrypto.activeVaultKeys.clear()
            vaultsObj.keys().forEach { vId ->
                val item = vaultsObj.optJSONObject(vId) ?: return@forEach
                val vKey = com.cloudora.client.crypto.E2eeCrypto.fromB64Url(item.getString("keyB64"))
                val vVer = item.optInt("keyVersion", 1)
                com.cloudora.client.crypto.E2eeCrypto.activeVaultKeys[vId] = vKey to vVer
            }
            true
        }.getOrDefault(false)
    }

    fun clearV3Hierarchy() {
        com.cloudora.client.crypto.E2eeCrypto.clearHierarchyMemory()
        prefs.edit()
            .remove("e2ee_v3_hierarchy_sealed")
            .remove("e2ee_pending_master_packet_sealed")
            .apply()
    }

    fun savePendingMasterPacket(packetJson: String) {
        val raw = packetJson.toByteArray(Charsets.UTF_8)
        val sealed = com.cloudora.client.crypto.KeystoreManager.sealBytes(raw)
        raw.fill(0)
        prefs.edit().putString("e2ee_pending_master_packet_sealed", sealed).apply()
    }

    fun getPendingMasterPacket(): String? {
        val sealed = prefs.getString("e2ee_pending_master_packet_sealed", null) ?: return null
        return runCatching {
            val raw = com.cloudora.client.crypto.KeystoreManager.unsealBytes(sealed)
            val txt = String(raw, Charsets.UTF_8)
            raw.fill(0)
            txt
        }.getOrNull()
    }

    fun clearPendingMasterPacket() {
        prefs.edit().remove("e2ee_pending_master_packet_sealed").apply()
    }

    fun getOrCreateClientV3DeviceIdentity(): AndroidV3DeviceIdentity {
        val existing = prefs.getString("e2ee_v3_device_identity_sealed", null)
        if (!existing.isNullOrBlank()) {
            val loaded = runCatching {
                val raw = com.cloudora.client.crypto.KeystoreManager.unsealBytes(existing)
                val obj = JSONObject(String(raw, Charsets.UTF_8))
                raw.fill(0)
                AndroidV3DeviceIdentity(
                    deviceId = obj.getString("deviceId"),
                    boxPublicKey = obj.getString("boxPublicKey"),
                    boxSecretKey = com.cloudora.client.crypto.E2eeCrypto.fromB64Url(obj.getString("boxSecretB64")),
                    signPublicKey = obj.getString("signPublicKey"),
                    fingerprint = obj.getString("fingerprint"),
                )
            }.getOrNull()
            if (loaded != null) return loaded
        }

        val boxKp = com.cloudora.client.crypto.E2eeCrypto.generateBoxKeyPair()
        val signPub = com.cloudora.client.crypto.E2eeCrypto.generateSignPublicKeyB64()
        val fpBytes = MessageDigest.getInstance("SHA-256")
            .digest("${boxKp.publicKeyB64}|$signPub".toByteArray(Charsets.UTF_8))
        val fp = fpBytes.joinToString("") { "%02x".format(it) }.take(32)
        val devId = "android-client-${fp.take(12)}"

        val payload = JSONObject().apply {
            put("deviceId", devId)
            put("boxPublicKey", boxKp.publicKeyB64)
            put("boxSecretB64", com.cloudora.client.crypto.E2eeCrypto.toB64Url(boxKp.secretKey))
            put("signPublicKey", signPub)
            put("fingerprint", fp)
        }.toString().toByteArray(Charsets.UTF_8)
        val sealed = com.cloudora.client.crypto.KeystoreManager.sealBytes(payload)
        payload.fill(0)
        prefs.edit().putString("e2ee_v3_device_identity_sealed", sealed).apply()

        return AndroidV3DeviceIdentity(
            deviceId = devId,
            boxPublicKey = boxKp.publicKeyB64,
            boxSecretKey = boxKp.secretKey,
            signPublicKey = signPub,
            fingerprint = fp,
        )
    }
}
