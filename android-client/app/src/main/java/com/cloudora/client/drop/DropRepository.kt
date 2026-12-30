package com.cloudora.client.drop

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.cloudora.client.DeviceDto
import com.cloudora.client.crypto.E2eeCrypto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/**
 * Local persistent state + Drive registry sync for Cloudora Drop on Android Client.
 */
class DropRepository(
    private val context: Context,
    val driveService: DropDriveService = DropDriveService(context),
) {
    private val prefs = context.getSharedPreferences("cloudora_drop_client_prefs", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<DropSettingsState> = _settings.asStateFlow()

    private val _history = MutableStateFlow(loadHistory())
    val history: StateFlow<List<DropTransferManifest>> = _history.asStateFlow()

    private val _devices = MutableStateFlow<List<DropDeviceRecord>>(emptyList())
    val devices: StateFlow<List<DropDeviceRecord>> = _devices.asStateFlow()

    fun getOrCreateDeviceId(): String {
        val existing = prefs.getString("drop_device_id", "") ?: ""
        if (existing.isNotBlank()) return existing
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty().takeLast(6)
        val created = "client-${androidId.ifBlank { java.util.UUID.randomUUID().toString().take(8) }}"
        prefs.edit().putString("drop_device_id", created).apply()
        return created
    }

    fun getOrCreateDeviceKeys(): Pair<ByteArray, ByteArray> {
        val pubStr = prefs.getString("drop_pub_b64", "") ?: ""
        val privStr = prefs.getString("drop_priv_b64", "") ?: ""
        if (pubStr.isNotBlank() && privStr.isNotBlank()) {
            return E2eeCrypto.fromB64Url(pubStr) to E2eeCrypto.fromB64Url(privStr)
        }
        val kp = DropEncryptionService.generateDeviceKeyPair()
        prefs.edit()
            .putString("drop_pub_b64", kp.publicKeyB64)
            .putString("drop_priv_b64", E2eeCrypto.toB64Url(kp.secretKey))
            .apply()
        return kp.publicKey to kp.secretKey
    }

    fun getPublicKeyB64(): String {
        getOrCreateDeviceKeys()
        return prefs.getString("drop_pub_b64", "") ?: ""
    }

    fun updateSettings(transform: (DropSettingsState) -> DropSettingsState) {
        val raw = transform(_settings.value)
        val cleanCid = raw.oauthClientId.trim().removePrefix("https://").removePrefix("http://").trimEnd('/').trim()
        val next = raw.copy(oauthClientId = cleanCid, oauthClientSecret = raw.oauthClientSecret.trim())
        driveService.saveOAuthConfig(next.oauthClientId, next.oauthClientSecret)
        val rankedArr = JSONArray().apply { next.rankedAccountIds.forEach { put(it) } }
        prefs.edit()
            .putBoolean("enabled", next.enabled)
            .putString("oauth_client_id", next.oauthClientId)
            .putString("selected_account_id", next.selectedAccountId)
            .putString("ranked_account_ids_json", rankedArr.toString())
            .putString("selected_email", next.connectedEmail)
            .putString("destination_folder", next.destinationFolder)
            .putString("backup_target", next.backupTarget.name)
            .putBoolean("auto_cleanup", next.autoCleanupAfterVerifiedBackup)
            .putBoolean("allow_duplicates", next.allowDuplicates)
            .putLong("daily_limit_bytes", next.dailyLimitBytes)
            .putInt("chunk_size_bytes", next.chunkSizeBytes)
            .apply()
        _settings.value = next
    }

    fun refreshAuthSettings() {
        _settings.value = _settings.value.copy(
            oauthClientId = driveService.getOAuthClientId().ifBlank { _settings.value.oauthClientId },
            oauthClientSecret = driveService.getOAuthClientSecret().ifBlank { _settings.value.oauthClientSecret },
            connectedEmail = driveService.getConnectedEmail(),
        )
    }

    private fun loadSettings(): DropSettingsState = DropSettingsState(
        enabled = prefs.getBoolean("enabled", true),
        oauthClientId = prefs.getString("oauth_client_id", "") ?: driveService.getOAuthClientId(),
        oauthClientSecret = driveService.getOAuthClientSecret(),
        selectedAccountId = prefs.getString("selected_account_id", "") ?: "",
        rankedAccountIds = runCatching {
            val arr = JSONArray(prefs.getString("ranked_account_ids_json", "[]") ?: "[]")
            buildList {
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i, "").trim()
                    if (s.isNotBlank() && s !in this) add(s)
                }
            }
        }.getOrDefault(emptyList()),
        connectedEmail = driveService.getConnectedEmail().ifBlank { prefs.getString("selected_email", "") ?: "" },
        destinationFolder = prefs.getString("destination_folder", "Pictures/Cloudora-Inbox") ?: "Pictures/Cloudora-Inbox",
        backupTarget = DropBackupTarget.fromString(prefs.getString("backup_target", "GOOGLE_DRIVE")),
        autoCleanupAfterVerifiedBackup = prefs.getBoolean("auto_cleanup", false),
        allowDuplicates = prefs.getBoolean("allow_duplicates", false),
        dailyLimitBytes = prefs.getLong("daily_limit_bytes", 10L * 1024L * 1024L * 1024L),
        chunkSizeBytes = prefs.getInt("chunk_size_bytes", 4 * 1024 * 1024).coerceAtLeast(4 * 1024 * 1024),
    )

    fun saveManifestToHistory(manifest: DropTransferManifest) {
        val list = _history.value.toMutableList()
        val idx = list.indexOfFirst { it.transferId == manifest.transferId }
        if (idx >= 0) list[idx] = manifest else list.add(0, manifest)
        val trimmed = list.take(100)
        val arr = JSONArray().apply { trimmed.forEach { put(it.toJson()) } }
        prefs.edit().putString("drop_history_json", arr.toString()).apply()
        _history.value = trimmed
    }

    fun clearHistory() {
        prefs.edit().putString("drop_history_json", "[]").apply()
        _history.value = emptyList()
    }

    private fun loadHistory(): List<DropTransferManifest> {
        val raw = prefs.getString("drop_history_json", "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { add(DropTransferManifest.fromJson(it)) }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun setRegisteredDevicesImmediate(registeredDevices: List<DeviceDto>) {
        if (registeredDevices.isEmpty()) return
        val existingById = _devices.value.associateBy { it.deviceId }
        val merged = registeredDevices.map { d ->
            val prev = existingById[d.id]
            DropDeviceRecord(
                deviceId = d.id,
                deviceName = d.deviceName.ifBlank { d.id },
                platform = if (d.status.equals("online", ignoreCase = true)) "android-agent · Online" else "android-agent · Offline",
                publicKeyX25519B64 = prev?.publicKeyX25519B64.orEmpty(),
                keyVersion = prev?.keyVersion ?: 1,
                approved = true,
                revoked = false,
                lastSeenAtIso = prev?.lastSeenAtIso.orEmpty(),
            )
        }
        _devices.value = merged
    }

    fun registerSelfAndFetchDevices(registeredDevices: List<DeviceDto> = emptyList()): Result<List<DropDeviceRecord>> = runCatching {
        val folders = driveService.ensureFolderStructure()
        val myId = getOrCreateDeviceId()
        val myPub = getPublicKeyB64()
        val selfRec = DropDeviceRecord(
            deviceId = myId,
            deviceName = Build.MODEL ?: "Cloudora Client",
            platform = "android-client",
            publicKeyX25519B64 = myPub,
            approved = true,
            revoked = false,
            lastSeenAtIso = Instant.now().toString(),
        )
        driveService.upsertJsonFile(folders.deviceRegistryId, "$myId.json", selfRec.toJson())
        driveService.upsertJsonFile(
            folders.devicePublicKeysId,
            "$myId.json",
            JSONObject().apply {
                put("deviceId", myId)
                put("publicKeyX25519B64", myPub)
                put("keyVersion", 1)
            },
        )
        val files = driveService.listFilesInFolder(folders.deviceRegistryId)
        val driveDevices = files.mapNotNull { (fileId, name) ->
            if (name == "drop_account_key.json") return@mapNotNull null
            runCatching {
                val txt = driveService.downloadSmallTextFile(fileId)
                DropDeviceRecord.fromJson(JSONObject(txt))
            }.getOrNull()
        }.filter {
            it.approved &&
                !it.revoked &&
                it.publicKeyX25519B64.isNotBlank() &&
                it.platform.equals("android-agent", ignoreCase = true)
        }
        val driveById = driveDevices.associateBy { it.deviceId }
        val merged = if (registeredDevices.isNotEmpty()) {
            val fromBackend = registeredDevices.map { d ->
                val drv = driveById[d.id]
                DropDeviceRecord(
                    deviceId = d.id,
                    deviceName = d.deviceName.ifBlank { drv?.deviceName ?: d.id },
                    platform = if (d.status.equals("online", ignoreCase = true)) "android-agent · Online" else "android-agent · Offline",
                    publicKeyX25519B64 = drv?.publicKeyX25519B64.orEmpty(),
                    keyVersion = drv?.keyVersion ?: 1,
                    approved = true,
                    revoked = false,
                    lastSeenAtIso = drv?.lastSeenAtIso.orEmpty(),
                )
            }
            val backendIds = registeredDevices.map { it.id }.toSet()
            fromBackend + driveDevices.filter { it.deviceId !in backendIds }
        } else {
            driveDevices
        }
        _devices.value = merged
        merged
    }
}
