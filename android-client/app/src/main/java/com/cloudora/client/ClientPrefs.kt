package com.cloudora.client

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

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
    }

    fun setServerUrl(url: String) {
        prefs.edit().putString("server_url", url.trim().trimEnd('/')).apply()
    }

    fun getServerUrl(): String = prefs.getString("server_url", "") ?: ""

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
}
