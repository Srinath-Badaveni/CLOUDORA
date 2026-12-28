package com.pocketcloud.agent.drop

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.pocketcloud.agent.security.CredentialStore
import com.pocketcloud.agent.security.LocalVaultCrypto
import java.util.UUID

enum class AgentDropBackupTarget {
    GOOGLE_DRIVE,
    GOOGLE_PHOTOS,
    NONE;

    companion object {
        fun fromString(raw: String?): AgentDropBackupTarget =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: GOOGLE_DRIVE
    }
}

/**
 * Manages Cloudora Drop identity, Android Keystore-backed OAuth tokens, X25519 keys,
 * and Drop settings independently of the core Cloudora backend.
 */
class DropDeviceIdentityManager(private val context: Context) {
    internal val appContext: Context get() = context
    val securePrefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "cloudora_agent_drop_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    fun isEnabled(): Boolean = securePrefs.getBoolean("drop_enabled", true)

    fun setEnabled(enabled: Boolean) {
        securePrefs.edit().putBoolean("drop_enabled", enabled).apply()
    }

    fun getDestinationFolder(): String =
        securePrefs.getString("drop_dest_folder", "Pictures/Cloudora-Inbox") ?: "Pictures/Cloudora-Inbox"

    fun setDestinationFolder(folder: String) {
        securePrefs.edit().putString("drop_dest_folder", folder.trim().ifBlank { "Pictures/Cloudora-Inbox" }).apply()
    }

    /** "auto" (SD Card if authorized, else Internal), "internal", or "microsd" */
    fun getDestinationVolume(): String =
        securePrefs.getString("drop_dest_volume", "auto") ?: "auto"

    fun setDestinationVolume(volume: String) {
        val v = when (volume.lowercase()) {
            "internal", "microsd", "auto" -> volume.lowercase()
            else -> "auto"
        }
        securePrefs.edit().putString("drop_dest_volume", v).apply()
    }

    fun getBackupTarget(): AgentDropBackupTarget =
        AgentDropBackupTarget.fromString(securePrefs.getString("drop_backup_target", "GOOGLE_DRIVE"))

    fun setBackupTarget(target: AgentDropBackupTarget) {
        securePrefs.edit().putString("drop_backup_target", target.name).apply()
    }

    fun isAutoCleanupEnabled(): Boolean = securePrefs.getBoolean("drop_auto_cleanup", false)

    fun setAutoCleanupEnabled(enabled: Boolean) {
        securePrefs.edit().putBoolean("drop_auto_cleanup", enabled).apply()
    }

    fun getOAuthClientId(): String = securePrefs.getString("oauth_client_id", "") ?: ""

    fun saveOAuthClientId(clientId: String) {
        securePrefs.edit().putString("oauth_client_id", clientId.trim()).apply()
    }

    fun getPreferredAccountId(): String = securePrefs.getString("drop_preferred_account_id", "") ?: ""

    fun setPreferredAccountId(accountId: String) {
        val clean = accountId.trim()
        if (clean.isBlank()) return
        val prev = getPreferredAccountId()
        if (clean != prev) {
            securePrefs.edit()
                .putString("drop_preferred_account_id", clean)
                .remove("access_token")
                .remove("access_token_exp")
                .apply()
        }
    }

    fun isAuthenticated(): Boolean {
        if (!securePrefs.getString("refresh_token", "").isNullOrBlank()) return true
        return CredentialStore(context).getCredentials() != null
    }

    fun getDeviceId(): String {
        val pairedId = CredentialStore(context).getCredentials()?.deviceId?.trim().orEmpty()
        if (pairedId.isNotBlank()) return pairedId
        val existing = securePrefs.getString("drop_device_id", "") ?: ""
        if (existing.isNotBlank()) return existing
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty().takeLast(6)
        val id = "agent-${androidId.ifBlank { UUID.randomUUID().toString().take(8) }}"
        securePrefs.edit().putString("drop_device_id", id).apply()
        return id
    }

    fun getDeviceName(): String = Build.MODEL ?: "Cloudora Agent"

    fun getOrCreateKeyPair(): Pair<ByteArray, ByteArray> {
        val pubStr = securePrefs.getString("drop_pub_b64", "") ?: ""
        val privStr = securePrefs.getString("drop_priv_b64", "") ?: ""
        if (pubStr.isNotBlank() && privStr.isNotBlank()) {
            return LocalVaultCrypto.fromB64Url(pubStr) to LocalVaultCrypto.fromB64Url(privStr)
        }
        val kp = LocalVaultCrypto.generateBoxKeyPair()
        securePrefs.edit()
            .putString("drop_pub_b64", kp.publicKeyB64)
            .putString("drop_priv_b64", LocalVaultCrypto.toB64Url(kp.secretKey))
            .apply()
        return kp.publicKey to kp.secretKey
    }

    fun getPublicKeyB64(): String {
        getOrCreateKeyPair()
        return securePrefs.getString("drop_pub_b64", "") ?: ""
    }

    fun unwrapTransferKey(
        transferId: String,
        senderEphemeralPubB64: String,
        wrappedTransferKeyB64: String,
    ): ByteArray {
        val (pub, priv) = getOrCreateKeyPair()
        val kek = LocalVaultCrypto.deriveTransitKey(
            agentPriv = priv,
            agentPub = pub,
            clientPubB64 = senderEphemeralPubB64,
        )
        return try {
            LocalVaultCrypto.aeadDecrypt(kek, wrappedTransferKeyB64, "drop-key:$transferId")
        } finally {
            kek.fill(0)
        }
    }
}
