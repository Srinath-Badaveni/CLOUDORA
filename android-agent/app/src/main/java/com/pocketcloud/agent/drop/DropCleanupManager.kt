package com.pocketcloud.agent.drop

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/**
 * Safe receiver-side cleanup manager.
 * - Disabled by default.
 * - Never deletes sender originals.
 * - Deletes receiver-local MediaStore copies ONLY when autoCleanup is enabled AND backup is verified.
 * - Records an audit entry for every cleanup decision.
 */
class DropCleanupManager(
    private val context: Context,
    private val identity: DropDeviceIdentityManager,
) {
    fun cleanupIfVerified(
        transferId: String,
        savedLocalUris: List<Uri>,
        verification: DropBackupVerifier.VerificationResult,
    ): String {
        if (!identity.isAutoCleanupEnabled()) {
            recordAudit(transferId, "skipped_disabled", savedLocalUris.size, "Auto cleanup disabled")
            return "disabled"
        }
        if (!verification.verified) {
            recordAudit(transferId, "skipped_unverified", savedLocalUris.size, verification.reason)
            return "preserved_unverified"
        }
        var deleted = 0
        for (uri in savedLocalUris) {
            val rows = runCatching { context.contentResolver.delete(uri, null, null) }.getOrDefault(0)
            if (rows > 0) deleted++
        }
        val status = if (deleted == savedLocalUris.size) "cleaned" else "partial_cleanup"
        recordAudit(transferId, status, deleted, verification.reason)
        return status
    }

    private fun recordAudit(transferId: String, status: String, count: Int, reason: String) {
        val prefs = identity.securePrefs
        val arr = runCatching { JSONArray(prefs.getString("drop_cleanup_audit", "[]") ?: "[]") }.getOrElse { JSONArray() }
        val next = JSONArray()
        next.put(
            JSONObject().apply {
                put("transferId", transferId)
                put("status", status)
                put("count", count)
                put("reason", reason)
                put("at", Instant.now().toString())
            }
        )
        for (i in 0 until minOf(49, arr.length())) {
            next.put(arr.get(i))
        }
        prefs.edit().putString("drop_cleanup_audit", next.toString()).apply()
    }
}
