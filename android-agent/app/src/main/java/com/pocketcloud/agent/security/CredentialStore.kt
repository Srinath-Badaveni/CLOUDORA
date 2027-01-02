package com.pocketcloud.agent.security

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

data class PairedCredentials(
    val serverUrl: String,
    val deviceId: String,
    val deviceToken: String,
    val deviceName: String,
)

class CredentialStore(context: Context) {
    private val prefs: SharedPreferences

    init {
        val masterKey = MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        prefs = EncryptedSharedPreferences.create(
            context.applicationContext,
            "pocketcloud_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    fun savePairing(serverUrl: String, deviceId: String, deviceToken: String, deviceName: String) {
        prefs.edit()
            .putString(KEY_SERVER_URL, serverUrl.trim().trimEnd('/'))
            .putString(KEY_DEVICE_ID, deviceId)
            .putString(KEY_DEVICE_TOKEN, deviceToken)
            .putString(KEY_DEVICE_NAME, deviceName)
            .apply()
    }

    fun getCredentials(): PairedCredentials? {
        val url = prefs.getString(KEY_SERVER_URL, null) ?: return null
        val id = prefs.getString(KEY_DEVICE_ID, null) ?: return null
        val token = prefs.getString(KEY_DEVICE_TOKEN, null) ?: return null
        val name = prefs.getString(KEY_DEVICE_NAME, "Redmi 9 Power") ?: "Redmi 9 Power"
        if (url.isBlank() || id.isBlank() || token.isBlank()) return null
        return PairedCredentials(url, id, token, name)
    }

    fun clearPairing() {
        prefs.edit()
            .remove(KEY_DEVICE_ID)
            .remove(KEY_DEVICE_TOKEN)
            .apply()
    }

    fun getServerUrl(): String = prefs.getString(KEY_SERVER_URL, "") ?: ""

    fun setBackupServerUrls(urls: List<String>) {
        val joined = urls.map { it.trim().trimEnd('/') }.filter { it.startsWith("http") }.distinct().joinToString(",")
        prefs.edit().putString("backup_server_urls", joined).apply()
    }

    fun getBackupServerUrls(): List<String> =
        (prefs.getString("backup_server_urls", "") ?: "")
            .split(',')
            .map { it.trim().trimEnd('/') }
            .filter { it.startsWith("http") }

    fun saveVolumeUri(volumeKey: String, uri: Uri) {
        prefs.edit().putString("volume_uri_$volumeKey", uri.toString()).apply()
    }

    fun getVolumeUri(volumeKey: String): Uri? {
        val raw = prefs.getString("volume_uri_$volumeKey", null) ?: return null
        return runCatching { Uri.parse(raw) }.getOrNull()
    }

    fun clearVolumeUri(volumeKey: String) {
        prefs.edit().remove("volume_uri_$volumeKey").apply()
    }

    fun saveBackupConfig(sourceUri: Uri?, targetVolume: String, enabled: Boolean) {
        prefs.edit().apply {
            if (sourceUri != null) putString("backup_source_uri", sourceUri.toString())
            putString("backup_target_volume", targetVolume)
            putBoolean("backup_enabled", enabled)
        }.apply()
    }

    fun getBackupSourceUri(): Uri? {
        val raw = prefs.getString("backup_source_uri", null) ?: return null
        return runCatching { Uri.parse(raw) }.getOrNull()
    }

    fun clearBackupSourceUri() {
        prefs.edit()
            .remove("backup_source_uri")
            .putBoolean("backup_enabled", false)
            .apply()
    }

    fun getBackupTargetVolume(): String = prefs.getString("backup_target_volume", "microsd") ?: "microsd"

    fun isBackupEnabled(): Boolean = prefs.getBoolean("backup_enabled", false)

    fun saveBackupSummary(summary: String) {
        prefs.edit().putString("backup_last_summary", summary).apply()
    }

    fun getBackupSummary(): String = prefs.getString("backup_last_summary", "Not run yet") ?: "Not run yet"

    // Client-to-Redmi backup mode (for secondary phones like Samsung)
    fun saveClientSession(serverUrl: String, email: String, cookie: String) {
        prefs.edit()
            .putString(KEY_SERVER_URL, serverUrl.trim().trimEnd('/'))
            .putString("client_email", email)
            .putString("client_cookie", cookie)
            .apply()
    }

    fun getClientCookie(): String? = prefs.getString("client_cookie", null)
    fun getClientEmail(): String = prefs.getString("client_email", "") ?: ""

    fun saveClientTarget(deviceId: String, volumeKey: String, targetDir: String, enabled: Boolean) {
        prefs.edit()
            .putString("client_target_device", deviceId)
            .putString("client_target_volume", volumeKey)
            .putString("client_target_dir", targetDir)
            .putBoolean("client_sync_enabled", enabled)
            .apply()
    }

    fun getClientTargetDevice(): String = prefs.getString("client_target_device", "") ?: ""
    fun getClientTargetVolume(): String = prefs.getString("client_target_volume", "microsd") ?: "microsd"
    fun getClientTargetDir(): String = prefs.getString("client_target_dir", "SamsungBackup") ?: "SamsungBackup"
    fun isClientSyncEnabled(): Boolean = prefs.getBoolean("client_sync_enabled", false)

    fun addClientSourceUri(uri: Uri) {
        val set = prefs.getStringSet("client_source_uris", emptySet())?.toMutableSet() ?: mutableSetOf()
        set.add(uri.toString())
        prefs.edit().putStringSet("client_source_uris", set).apply()
    }

    fun clearClientSourceUris() {
        prefs.edit().remove("client_source_uris").apply()
    }

    fun getClientSourceUris(): List<Uri> =
        (prefs.getStringSet("client_source_uris", emptySet()) ?: emptySet())
            .mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }

    fun saveClientSyncSummary(summary: String) {
        prefs.edit().putString("client_sync_summary", summary).apply()
    }

    fun getClientSyncSummary(): String = prefs.getString("client_sync_summary", "Not run yet") ?: "Not run yet"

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

    fun setSkipEncryptionEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("skip_encryption_mode", enabled).apply()
    }

    fun isSkipEncryptionEnabled(): Boolean = prefs.getBoolean("skip_encryption_mode", false)

    fun saveOfflineWrappedVrk(saltB64: String, wrappedVrk: String, keyVersion: Int) {
        prefs.edit()
            .putString("offline_vault_salt", saltB64)
            .putString("offline_vault_wrapped", wrappedVrk)
            .putInt("offline_vault_ver", keyVersion)
            .apply()
    }

    fun getOfflineWrappedVrk(): Triple<String, String, Int>? {
        val salt = prefs.getString("offline_vault_salt", null) ?: return null
        val wrapped = prefs.getString("offline_vault_wrapped", null) ?: return null
        val ver = prefs.getInt("offline_vault_ver", 1)
        return Triple(salt, wrapped, ver)
    }

    fun saveRawVrk(vrk: ByteArray, keyVersion: Int = 1) {
        val b64 = android.util.Base64.encodeToString(vrk, android.util.Base64.NO_WRAP)
        val sealed = KeystoreManager.sealBytes(vrk)
        prefs.edit()
            .putString("raw_vrk_b64", b64)
            .putString("sealed_vrk_json", sealed)
            .putInt("raw_vrk_ver", keyVersion)
            .apply()
        LocalVaultCrypto.activeVrk = vrk.copyOf()
    }

    fun getRawVrk(): ByteArray? {
        val sealed = prefs.getString("sealed_vrk_json", null)
        if (!sealed.isNullOrBlank()) {
            val unsealed = runCatching { KeystoreManager.unsealBytes(sealed) }.getOrNull()
            if (unsealed != null) return unsealed
        }
        val b64 = prefs.getString("raw_vrk_b64", null) ?: return null
        return runCatching { android.util.Base64.decode(b64, android.util.Base64.NO_WRAP) }.getOrNull()
    }

    fun getRawVrkVersion(): Int = prefs.getInt("raw_vrk_ver", 1)

    fun hasV3Hierarchy(): Boolean = prefs.getString("e2ee_v3_hierarchy_sealed", null) != null

    fun hasSavedEncryptionKey(): Boolean =
        prefs.getString("sealed_vrk_json", null) != null ||
            prefs.getString("raw_vrk_b64", null) != null ||
            prefs.getString("e2ee_v3_hierarchy_sealed", null) != null

    fun clearRawVrk() {
        prefs.edit()
            .remove("raw_vrk_b64")
            .remove("sealed_vrk_json")
            .remove("raw_vrk_ver")
            .apply()
    }

    fun clearOfflineWrappedVrk() {
        LocalVaultCrypto.clearHierarchyMemory()
        prefs.edit()
            .remove("offline_vault_salt")
            .remove("offline_vault_wrapped")
            .remove("offline_vault_ver")
            .remove("vault_catalog_cache")
            .remove("raw_vrk_b64")
            .remove("sealed_vrk_json")
            .remove("raw_vrk_ver")
            .remove("e2ee_v3_hierarchy_sealed")
            .remove("e2ee_pending_master_packet_sealed")
            .apply()
    }

    data class AgentV3DeviceIdentity(
        val deviceId: String,
        val boxPublicKey: String,
        val boxSecretKey: ByteArray,
        val signPublicKey: String,
        val fingerprint: String,
    )

    fun saveV3Hierarchy(
        userId: String,
        ark: ByteArray,
        arkVersion: Int,
        vaultKeys: Map<String, Pair<ByteArray, Int>>,
    ) {
        val vaultsJson = org.json.JSONObject()
        vaultKeys.forEach { (vaultId, pair) ->
            vaultsJson.put(vaultId, org.json.JSONObject().apply {
                put("keyB64", LocalVaultCrypto.toB64Url(pair.first))
                put("keyVersion", pair.second)
            })
        }
        val payload = org.json.JSONObject().apply {
            put("userId", userId)
            put("arkB64", LocalVaultCrypto.toB64Url(ark))
            put("arkVersion", arkVersion)
            put("vaults", vaultsJson)
        }.toString().toByteArray(Charsets.UTF_8)

        val sealed = KeystoreManager.sealBytes(payload)
        payload.fill(0)
        prefs.edit().putString("e2ee_v3_hierarchy_sealed", sealed).apply()

        LocalVaultCrypto.activeUserId = userId
        LocalVaultCrypto.activeArk = ark.copyOf()
        LocalVaultCrypto.activeArkVersion = arkVersion
        LocalVaultCrypto.activeVaultKeys.values.forEach { it.first.fill(0) }
        LocalVaultCrypto.activeVaultKeys.clear()
        vaultKeys.forEach { (k, v) ->
            LocalVaultCrypto.activeVaultKeys[k] = v.first.copyOf() to v.second
        }
    }

    fun loadV3Hierarchy(): Boolean {
        getRawVrk()?.let { LocalVaultCrypto.activeVrk = it }
        val sealed = prefs.getString("e2ee_v3_hierarchy_sealed", null) ?: return false
        return runCatching {
            val raw = KeystoreManager.unsealBytes(sealed)
            val obj = org.json.JSONObject(String(raw, Charsets.UTF_8))
            raw.fill(0)
            val userId = obj.optString("userId", "")
            val ark = LocalVaultCrypto.fromB64Url(obj.getString("arkB64"))
            val arkVer = obj.optInt("arkVersion", 1)
            val vaultsObj = obj.optJSONObject("vaults") ?: org.json.JSONObject()
            LocalVaultCrypto.activeUserId = userId
            LocalVaultCrypto.activeArk = ark
            LocalVaultCrypto.activeArkVersion = arkVer
            LocalVaultCrypto.activeVaultKeys.values.forEach { it.first.fill(0) }
            LocalVaultCrypto.activeVaultKeys.clear()
            vaultsObj.keys().forEach { vId ->
                val item = vaultsObj.optJSONObject(vId) ?: return@forEach
                val vKey = LocalVaultCrypto.fromB64Url(item.getString("keyB64"))
                val vVer = item.optInt("keyVersion", 1)
                LocalVaultCrypto.activeVaultKeys[vId] = vKey to vVer
            }
            true
        }.getOrDefault(false)
    }

    fun savePendingMasterPacket(packetJson: String) {
        val raw = packetJson.toByteArray(Charsets.UTF_8)
        val sealed = KeystoreManager.sealBytes(raw)
        raw.fill(0)
        prefs.edit().putString("e2ee_pending_master_packet_sealed", sealed).apply()
    }

    fun getPendingMasterPacket(): String? {
        val sealed = prefs.getString("e2ee_pending_master_packet_sealed", null) ?: return null
        return runCatching {
            val raw = KeystoreManager.unsealBytes(sealed)
            val txt = String(raw, Charsets.UTF_8)
            raw.fill(0)
            txt
        }.getOrNull()
    }

    fun clearPendingMasterPacket() {
        prefs.edit().remove("e2ee_pending_master_packet_sealed").apply()
    }

    fun getOrCreateAgentV3DeviceIdentity(): AgentV3DeviceIdentity {
        val existing = prefs.getString("e2ee_v3_device_identity_sealed", null)
        if (!existing.isNullOrBlank()) {
            val loaded = runCatching {
                val raw = KeystoreManager.unsealBytes(existing)
                val obj = org.json.JSONObject(String(raw, Charsets.UTF_8))
                raw.fill(0)
                AgentV3DeviceIdentity(
                    deviceId = obj.getString("deviceId"),
                    boxPublicKey = obj.getString("boxPublicKey"),
                    boxSecretKey = LocalVaultCrypto.fromB64Url(obj.getString("boxSecretB64")),
                    signPublicKey = obj.getString("signPublicKey"),
                    fingerprint = obj.getString("fingerprint"),
                )
            }.getOrNull()
            if (loaded != null) return loaded
        }

        val boxKp = LocalVaultCrypto.generateBoxKeyPair()
        val signPub = LocalVaultCrypto.generateSignPublicKeyB64()
        val fpBytes = java.security.MessageDigest.getInstance("SHA-256")
            .digest("${boxKp.publicKeyB64}|$signPub".toByteArray(Charsets.UTF_8))
        val fp = fpBytes.joinToString("") { "%02x".format(it) }.take(32)
        val pairedId = getCredentials()?.deviceId?.takeIf { it.isNotBlank() }
        val devId = pairedId ?: "android-agent-${fp.take(12)}"

        val payload = org.json.JSONObject().apply {
            put("deviceId", devId)
            put("boxPublicKey", boxKp.publicKeyB64)
            put("boxSecretB64", LocalVaultCrypto.toB64Url(boxKp.secretKey))
            put("signPublicKey", signPub)
            put("fingerprint", fp)
        }.toString().toByteArray(Charsets.UTF_8)
        val sealed = KeystoreManager.sealBytes(payload)
        payload.fill(0)
        prefs.edit().putString("e2ee_v3_device_identity_sealed", sealed).apply()

        return AgentV3DeviceIdentity(
            deviceId = devId,
            boxPublicKey = boxKp.publicKeyB64,
            boxSecretKey = boxKp.secretKey,
            signPublicKey = signPub,
            fingerprint = fp,
        )
    }

    fun saveVaultCatalogCache(jsonStr: String) {
        prefs.edit().putString("vault_catalog_cache", jsonStr).apply()
    }

    fun getVaultCatalogCache(): String? = prefs.getString("vault_catalog_cache", null)

    companion object {
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_TOKEN = "device_token"
        private const val KEY_DEVICE_NAME = "device_name"
    }
}
