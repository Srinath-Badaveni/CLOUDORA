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
        prefs.edit()
            .putString("raw_vrk_b64", b64)
            .putInt("raw_vrk_ver", keyVersion)
            .apply()
    }

    fun getRawVrk(): ByteArray? {
        val b64 = prefs.getString("raw_vrk_b64", null) ?: return null
        return runCatching { android.util.Base64.decode(b64, android.util.Base64.NO_WRAP) }.getOrNull()
    }

    fun getRawVrkVersion(): Int = prefs.getInt("raw_vrk_ver", 1)

    fun hasSavedEncryptionKey(): Boolean = prefs.getString("raw_vrk_b64", null) != null

    fun clearRawVrk() {
        prefs.edit()
            .remove("raw_vrk_b64")
            .remove("raw_vrk_ver")
            .apply()
    }

    fun clearOfflineWrappedVrk() {
        prefs.edit()
            .remove("offline_vault_salt")
            .remove("offline_vault_wrapped")
            .remove("offline_vault_ver")
            .remove("vault_catalog_cache")
            .remove("raw_vrk_b64")
            .remove("raw_vrk_ver")
            .apply()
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
