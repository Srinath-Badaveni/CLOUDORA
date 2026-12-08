package com.pocketcloud.agent.security

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Thread-safe persistent index mapping opaque Cloudora `fileId`s to original-format
 * plaintext SAF paths on the Agent so files stay readable locally while still supporting
 * blind-indexed E2EE sync, on-demand encrypted outbound streaming, and clean deletion.
 */
object PlainIndexStore {
    private const val INDEX_FILE_NAME = "cloudora_plain_index.json"

    data class PlainIndexEntry(
        val fileId: String,
        val volumeKey: String,
        val plainRelPath: String,
        val encryptionVersion: String,
        val keyVersion: Int,
        val wrappedFek: String,
        val vaultId: String = "",
        val vaultKeyVersion: Int = keyVersion,
        val keyWrapNonce: String = "",
        val userId: String = "",
    )

    private fun indexFile(context: Context): File = File(context.filesDir, INDEX_FILE_NAME)

    private fun toJson(entry: PlainIndexEntry): JSONObject =
        JSONObject().apply {
            put("volumeKey", entry.volumeKey)
            put("plainRelPath", entry.plainRelPath)
            put("encryptionVersion", entry.encryptionVersion)
            put("keyVersion", entry.keyVersion)
            put("wrappedFek", entry.wrappedFek)
            if (entry.vaultId.isNotBlank()) put("vaultId", entry.vaultId)
            if (entry.vaultKeyVersion > 0) put("vaultKeyVersion", entry.vaultKeyVersion)
            if (entry.keyWrapNonce.isNotBlank()) put("keyWrapNonce", entry.keyWrapNonce)
            if (entry.userId.isNotBlank()) put("userId", entry.userId)
        }

    fun saveBatch(context: Context, entries: List<PlainIndexEntry>) {
        if (entries.isEmpty()) return
        synchronized(this) {
            val f = indexFile(context)
            val root = runCatching { JSONObject(if (f.exists()) f.readText() else "{}") }.getOrElse { JSONObject() }
            for (entry in entries) {
                if (entry.fileId.isBlank()) continue
                root.put(entry.fileId, toJson(entry))
            }
            f.writeText(root.toString())
        }
    }

    fun save(context: Context, entry: PlainIndexEntry) {
        if (entry.fileId.isBlank()) return
        saveBatch(context, listOf(entry))
    }

    fun lookup(context: Context, fileId: String): JSONObject? {
        if (fileId.isBlank()) return null
        synchronized(this) {
            val f = indexFile(context)
            if (!f.exists()) return null
            val root = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return null
            return root.optJSONObject(fileId)
        }
    }

    fun remove(context: Context, fileId: String): Boolean {
        if (fileId.isBlank()) return false
        synchronized(this) {
            val f = indexFile(context)
            if (!f.exists()) return false
            val root = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return false
            if (!root.has(fileId)) return false
            root.remove(fileId)
            f.writeText(root.toString())
            return true
        }
    }

    fun loadTrackedPlainKeys(context: Context): Set<String> {
        synchronized(this) {
            val f = indexFile(context)
            if (!f.exists()) return emptySet()
            val root = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return emptySet()
            val result = HashSet<String>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = root.optJSONObject(k) ?: continue
                val vk = obj.optString("volumeKey", "").trim()
                val rel = obj.optString("plainRelPath", "").trim().trim('/')
                if (vk.isNotEmpty() && rel.isNotEmpty()) {
                    result.add("$vk:$rel")
                }
            }
            return result
        }
    }
}
