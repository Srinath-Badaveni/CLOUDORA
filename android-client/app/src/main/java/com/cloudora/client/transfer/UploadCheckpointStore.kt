package com.cloudora.client.transfer

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

enum class TransferLifecycleState {
    CONNECTED,
    UPLOADING,
    DISCONNECTED,
    PAUSED,
    RECONNECTING,
    VALIDATING,
    RESUMING,
    COMPLETED,
    FAILED,
}

data class CompletedPartInfo(
    val partNumber: Int,
    val etag: String,
    val byteCount: Long,
)

data class UploadCheckpoint(
    val checkpointKey: String,
    val transferId: String,
    val sourceUri: String,
    val fileName: String,
    val totalSize: Long,
    val lastModifiedMs: Long,
    val sha256: String,
    val encryptionSessionId: String,
    val encryptionVersion: String = "",
    val keyVersion: Int = 1,
    val vaultKeyVersion: Int = 1,
    val vaultId: String = "",
    val keyWrapNonce: String = "",
    val wrappedFek: String = "",
    val streamHeader: String = "",
    val encryptedMeta: String = "",
    val cipherFilePath: String = "",
    val cipherSize: Long = 0L,
    val totalChunks: Int = 0,
    val chunkSize: Int = 4 * 1024 * 1024,
    val lastAckedChunkIndex: Int = -1,
    val lastAckedByteOffset: Long = 0L,
    val destinationDeviceId: String = "",
    val volumeKey: String = "",
    val targetDir: String = "",
    val provider: String = "",
    val providerJobId: String = "",
    val providerSessionUri: String = "",
    val multipartUploadId: String = "",
    val completedParts: List<CompletedPartInfo> = emptyList(),
    val state: TransferLifecycleState = TransferLifecycleState.CONNECTED,
    val lastCheckpointMs: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("checkpointKey", checkpointKey)
        put("transferId", transferId)
        put("sourceUri", sourceUri)
        put("fileName", fileName)
        put("totalSize", totalSize)
        put("lastModifiedMs", lastModifiedMs)
        put("sha256", sha256)
        put("encryptionSessionId", encryptionSessionId)
        put("encryptionVersion", encryptionVersion)
        put("keyVersion", keyVersion)
        put("vaultKeyVersion", vaultKeyVersion)
        put("vaultId", vaultId)
        put("keyWrapNonce", keyWrapNonce)
        put("wrappedFek", wrappedFek)
        put("streamHeader", streamHeader)
        put("encryptedMeta", encryptedMeta)
        put("cipherFilePath", cipherFilePath)
        put("cipherSize", cipherSize)
        put("totalChunks", totalChunks)
        put("chunkSize", chunkSize)
        put("lastAckedChunkIndex", lastAckedChunkIndex)
        put("lastAckedByteOffset", lastAckedByteOffset)
        put("destinationDeviceId", destinationDeviceId)
        put("volumeKey", volumeKey)
        put("targetDir", targetDir)
        put("provider", provider)
        put("providerJobId", providerJobId)
        put("providerSessionUri", providerSessionUri)
        put("multipartUploadId", multipartUploadId)
        put("state", state.name)
        put("lastCheckpointMs", lastCheckpointMs)
        put(
            "completedParts",
            JSONArray().apply {
                completedParts.forEach { p ->
                    put(
                        JSONObject().apply {
                            put("partNumber", p.partNumber)
                            put("etag", p.etag)
                            put("byteCount", p.byteCount)
                        }
                    )
                }
            }
        )
    }

    companion object {
        fun fromJson(j: JSONObject): UploadCheckpoint {
            val partsArr = j.optJSONArray("completedParts") ?: JSONArray()
            val parts = buildList {
                for (i in 0 until partsArr.length()) {
                    val o = partsArr.optJSONObject(i) ?: continue
                    add(
                        CompletedPartInfo(
                            partNumber = o.optInt("partNumber", 0),
                            etag = o.optString("etag", ""),
                            byteCount = o.optLong("byteCount", 0L),
                        )
                    )
                }
            }
            val stateName = j.optString("state", TransferLifecycleState.PAUSED.name)
            val parsedState = runCatching { TransferLifecycleState.valueOf(stateName) }
                .getOrDefault(TransferLifecycleState.PAUSED)
            return UploadCheckpoint(
                checkpointKey = j.getString("checkpointKey"),
                transferId = j.getString("transferId"),
                sourceUri = j.optString("sourceUri", ""),
                fileName = j.optString("fileName", ""),
                totalSize = j.optLong("totalSize", 0L),
                lastModifiedMs = j.optLong("lastModifiedMs", 0L),
                sha256 = j.optString("sha256", ""),
                encryptionSessionId = j.optString("encryptionSessionId", ""),
                encryptionVersion = j.optString("encryptionVersion", ""),
                keyVersion = j.optInt("keyVersion", 1),
                vaultKeyVersion = j.optInt("vaultKeyVersion", 1),
                vaultId = j.optString("vaultId", ""),
                keyWrapNonce = j.optString("keyWrapNonce", ""),
                wrappedFek = j.optString("wrappedFek", ""),
                streamHeader = j.optString("streamHeader", ""),
                encryptedMeta = j.optString("encryptedMeta", ""),
                cipherFilePath = j.optString("cipherFilePath", ""),
                cipherSize = j.optLong("cipherSize", 0L),
                totalChunks = j.optInt("totalChunks", 0),
                chunkSize = j.optInt("chunkSize", 4 * 1024 * 1024),
                lastAckedChunkIndex = j.optInt("lastAckedChunkIndex", -1),
                lastAckedByteOffset = j.optLong("lastAckedByteOffset", 0L),
                destinationDeviceId = j.optString("destinationDeviceId", ""),
                volumeKey = j.optString("volumeKey", ""),
                targetDir = j.optString("targetDir", ""),
                provider = j.optString("provider", ""),
                providerJobId = j.optString("providerJobId", ""),
                providerSessionUri = j.optString("providerSessionUri", ""),
                multipartUploadId = j.optString("multipartUploadId", ""),
                completedParts = parts,
                state = parsedState,
                lastCheckpointMs = j.optLong("lastCheckpointMs", 0L),
            )
        }
    }
}

/**
 * Durable local checkpoint store for resumable uploads across Wi-Fi drops,
 * app process kills, and device restarts.
 */
object UploadCheckpointStore {
    private const val PREFS_NAME = "cloudora_upload_checkpoints_v1"
    private const val KEY_PREFIX = "ckpt_"
    private const val MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L // 7 days

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun buildKey(
        destinationDeviceId: String,
        volumeKey: String,
        targetDir: String,
        fileName: String,
        totalSize: Long,
        lastModifiedMs: Long,
        routeTag: String = "unified",
    ): String {
        val raw = "$routeTag|$destinationDeviceId|$volumeKey|$targetDir|$fileName|$totalSize|$lastModifiedMs"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return KEY_PREFIX + digest.take(16).joinToString("") { "%02x".format(it) }
    }

    fun readSourceLastModified(context: Context, uri: Uri): Long {
        runCatching {
            DocumentFile.fromSingleUri(context, uri)?.lastModified()?.let { lm ->
                if (lm > 0L) return lm
            }
        }
        runCatching {
            context.contentResolver.query(uri, arrayOf("last_modified", OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex("last_modified")
                    if (idx >= 0) {
                        val lm = c.getLong(idx)
                        if (lm > 0L) return lm
                    }
                }
            }
        }
        if (uri.scheme == "file") {
            val f = uri.path?.let { File(it) }
            if (f != null && f.exists()) return f.lastModified()
        }
        return 0L
    }

    @Synchronized
    fun get(context: Context, checkpointKey: String): UploadCheckpoint? {
        val raw = prefs(context).getString(checkpointKey, null) ?: return null
        val ckpt = runCatching { UploadCheckpoint.fromJson(JSONObject(raw)) }.getOrNull() ?: return null
        if (System.currentTimeMillis() - ckpt.lastCheckpointMs > MAX_AGE_MS) {
            remove(context, checkpointKey)
            return null
        }
        return ckpt
    }

    /**
     * Validates that the source file still matches size/mtime and (for staging) cipher file exists.
     */
    @Synchronized
    fun getValidForSource(
        context: Context,
        checkpointKey: String,
        expectedSize: Long,
        expectedLastModifiedMs: Long,
        requireCipherFile: Boolean = false,
    ): UploadCheckpoint? {
        val ckpt = get(context, checkpointKey) ?: return null
        if (ckpt.totalSize != expectedSize) {
            remove(context, checkpointKey)
            return null
        }
        if (expectedLastModifiedMs > 0L && ckpt.lastModifiedMs > 0L && ckpt.lastModifiedMs != expectedLastModifiedMs) {
            remove(context, checkpointKey)
            return null
        }
        if (requireCipherFile) {
            val cf = ckpt.cipherFilePath.takeIf { it.isNotBlank() }?.let { File(it) }
            if (cf == null || !cf.isFile || cf.length() != ckpt.cipherSize) {
                return null
            }
        }
        return ckpt
    }

    @Synchronized
    fun save(context: Context, checkpoint: UploadCheckpoint) {
        val updated = checkpoint.copy(lastCheckpointMs = System.currentTimeMillis())
        prefs(context).edit().putString(updated.checkpointKey, updated.toJson().toString()).apply()
    }

    @Synchronized
    fun remove(context: Context, checkpointKey: String, deleteCipherFile: Boolean = false) {
        if (deleteCipherFile) {
            val existing = get(context, checkpointKey)
            existing?.cipherFilePath?.takeIf { it.isNotBlank() }?.let { p ->
                runCatching { File(p).delete() }
            }
        }
        prefs(context).edit().remove(checkpointKey).apply()
    }

    @Synchronized
    fun listPending(context: Context): List<UploadCheckpoint> {
        val all = prefs(context).all
        val now = System.currentTimeMillis()
        return buildList {
            for ((k, v) in all) {
                if (!k.startsWith(KEY_PREFIX) || v !is String) continue
                val ckpt = runCatching { UploadCheckpoint.fromJson(JSONObject(v)) }.getOrNull() ?: continue
                if (now - ckpt.lastCheckpointMs <= MAX_AGE_MS &&
                    ckpt.state != TransferLifecycleState.COMPLETED
                ) {
                    add(ckpt)
                }
            }
        }
    }

    @Synchronized
    fun pruneOrphanedStageFiles(context: Context) {
        val stageDir = File(context.filesDir, "upload_stage")
        if (!stageDir.isDirectory) return
        val activePaths = listPending(context).mapNotNull { it.cipherFilePath.takeIf(String::isNotBlank) }.toSet()
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        stageDir.listFiles()?.forEach { f ->
            if (f.isFile && f.absolutePath !in activePaths && f.lastModified() < cutoff) {
                runCatching { f.delete() }
            }
        }
    }
}
