package com.cloudora.client.drop

import org.json.JSONArray
import org.json.JSONObject

enum class DropTransferState {
    CREATED,
    UPLOADING,
    READY,
    DOWNLOADING,
    RECEIVED,
    BACKUP_PENDING,
    BACKED_UP,
    COMPLETED,
    PAUSED,
    FAILED,
    CANCELLED,
    EXPIRED;

    companion object {
        fun fromString(raw: String?): DropTransferState =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: CREATED
    }
}

enum class DropBackupTarget {
    GOOGLE_DRIVE,
    GOOGLE_PHOTOS,
    NONE;

    companion object {
        fun fromString(raw: String?): DropBackupTarget =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: GOOGLE_DRIVE
    }
}

data class DropDeviceRecord(
    val deviceId: String,
    val deviceName: String,
    val platform: String = "android",
    val publicKeyX25519B64: String,
    val keyVersion: Int = 1,
    val approved: Boolean = true,
    val revoked: Boolean = false,
    val lastSeenAtIso: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("deviceId", deviceId)
        put("deviceName", deviceName)
        put("platform", platform)
        put("publicKeyX25519B64", publicKeyX25519B64)
        put("keyVersion", keyVersion)
        put("approved", approved)
        put("revoked", revoked)
        put("lastSeenAtIso", lastSeenAtIso)
    }

    companion object {
        fun fromJson(j: JSONObject): DropDeviceRecord = DropDeviceRecord(
            deviceId = j.optString("deviceId", ""),
            deviceName = j.optString("deviceName", "Cloudora Device"),
            platform = j.optString("platform", "android"),
            publicKeyX25519B64 = j.optString("publicKeyX25519B64", ""),
            keyVersion = j.optInt("keyVersion", 1),
            approved = j.optBoolean("approved", true),
            revoked = j.optBoolean("revoked", false),
            lastSeenAtIso = j.optString("lastSeenAtIso", ""),
        )
    }
}

data class DropFileItem(
    val fileId: String,
    val fileName: String,
    val mimeType: String,
    val plainSize: Long,
    val cipherSize: Long,
    val sha256: String,
    val driveFileId: String = "",
    val capturedAtMs: Long = 0L,
    val mediaKind: String = "image",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("fileId", fileId)
        put("fileName", fileName)
        put("mimeType", mimeType)
        put("plainSize", plainSize)
        put("cipherSize", cipherSize)
        put("sha256", sha256)
        put("driveFileId", driveFileId)
        put("capturedAtMs", capturedAtMs)
        put("mediaKind", mediaKind)
    }

    companion object {
        fun fromJson(j: JSONObject): DropFileItem = DropFileItem(
            fileId = j.optString("fileId", ""),
            fileName = j.optString("fileName", "media.bin"),
            mimeType = j.optString("mimeType", "application/octet-stream"),
            plainSize = j.optLong("plainSize", 0L),
            cipherSize = j.optLong("cipherSize", 0L),
            sha256 = j.optString("sha256", ""),
            driveFileId = j.optString("driveFileId", ""),
            capturedAtMs = j.optLong("capturedAtMs", 0L),
            mediaKind = j.optString("mediaKind", "image"),
        )
    }
}

data class DropTransferManifest(
    val transferId: String,
    val senderDeviceId: String,
    val senderDeviceName: String = "",
    val receiverDeviceId: String,
    val createdAt: String,
    val updatedAt: String,
    val files: List<DropFileItem>,
    val totalSize: Long,
    val encrypted: Boolean = true,
    val encryptionVersion: String = "drop-xchacha20-v1",
    val senderEphemeralPubB64: String = "",
    val wrappedTransferKeyB64: String = "",
    val checksum: String = "",
    val uploadStatus: DropTransferState = DropTransferState.CREATED,
    val downloadStatus: DropTransferState = DropTransferState.CREATED,
    val backupStatus: DropTransferState = DropTransferState.CREATED,
    val cleanupStatus: String = "disabled",
    val protocolVersion: Int = 1,
    val revision: Int = 1,
    val errorMessage: String = "",
    val keyScope: String = "device",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("transferId", transferId)
        put("senderDeviceId", senderDeviceId)
        if (senderDeviceName.isNotBlank()) put("senderDeviceName", senderDeviceName)
        put("receiverDeviceId", receiverDeviceId)
        put("createdAt", createdAt)
        put("updatedAt", updatedAt)
        put("files", JSONArray().apply { files.forEach { put(it.toJson()) } })
        put("totalSize", totalSize)
        put("encrypted", encrypted)
        put("encryptionVersion", encryptionVersion)
        put("senderEphemeralPubB64", senderEphemeralPubB64)
        put("wrappedTransferKeyB64", wrappedTransferKeyB64)
        put("checksum", checksum)
        put("uploadStatus", uploadStatus.name)
        put("downloadStatus", downloadStatus.name)
        put("backupStatus", backupStatus.name)
        put("cleanupStatus", cleanupStatus)
        put("protocolVersion", protocolVersion)
        put("revision", revision)
        put("keyScope", keyScope)
        if (errorMessage.isNotBlank()) put("errorMessage", errorMessage)
    }

    companion object {
        fun fromJson(j: JSONObject): DropTransferManifest {
            val arr = j.optJSONArray("files") ?: JSONArray()
            val list = buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { add(DropFileItem.fromJson(it)) }
                }
            }
            return DropTransferManifest(
                transferId = j.optString("transferId", ""),
                senderDeviceId = j.optString("senderDeviceId", ""),
                senderDeviceName = j.optString("senderDeviceName", ""),
                receiverDeviceId = j.optString("receiverDeviceId", ""),
                createdAt = j.optString("createdAt", ""),
                updatedAt = j.optString("updatedAt", ""),
                files = list,
                totalSize = j.optLong("totalSize", 0L),
                encrypted = j.optBoolean("encrypted", true),
                encryptionVersion = j.optString("encryptionVersion", "drop-xchacha20-v1"),
                senderEphemeralPubB64 = j.optString("senderEphemeralPubB64", ""),
                wrappedTransferKeyB64 = j.optString("wrappedTransferKeyB64", ""),
                checksum = j.optString("checksum", ""),
                uploadStatus = DropTransferState.fromString(j.optString("uploadStatus")),
                downloadStatus = DropTransferState.fromString(j.optString("downloadStatus")),
                backupStatus = DropTransferState.fromString(j.optString("backupStatus")),
                cleanupStatus = j.optString("cleanupStatus", "disabled"),
                protocolVersion = j.optInt("protocolVersion", 1),
                revision = j.optInt("revision", 1),
                errorMessage = j.optString("errorMessage", ""),
                keyScope = j.optString("keyScope", "device"),
            )
        }
    }
}

data class DropSettingsState(
    val enabled: Boolean = true,
    val oauthClientId: String = "",
    val oauthClientSecret: String = "",
    val selectedAccountId: String = "",
    val rankedAccountIds: List<String> = emptyList(),
    val connectedEmail: String = "",
    val destinationFolder: String = "Pictures/Cloudora-Inbox",
    val backupTarget: DropBackupTarget = DropBackupTarget.GOOGLE_DRIVE,
    val autoCleanupAfterVerifiedBackup: Boolean = false,
    val allowDuplicates: Boolean = false,
    val dailyLimitBytes: Long = 10L * 1024L * 1024L * 1024L,
    val chunkSizeBytes: Int = 4 * 1024 * 1024,
)
