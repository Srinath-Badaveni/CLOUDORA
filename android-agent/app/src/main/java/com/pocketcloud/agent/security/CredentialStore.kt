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

    companion object {
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_TOKEN = "device_token"
        private const val KEY_DEVICE_NAME = "device_name"
    }
}
