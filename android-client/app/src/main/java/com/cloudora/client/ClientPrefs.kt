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
    }

    fun setServerUrl(url: String) {
        val cleaned = url.trim().trim('"', '\'').trimEnd('/')
        val normalized = if (cleaned.isNotEmpty() && !cleaned.startsWith("http://", ignoreCase = true) && !cleaned.startsWith("https://", ignoreCase = true)) {
            "https://$cleaned"
        } else {
            cleaned
        }
        prefs.edit().putString("server_url", normalized).apply()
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
}
