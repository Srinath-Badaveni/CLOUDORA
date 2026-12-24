package com.pocketcloud.agent.drop

import org.json.JSONObject

/**
 * Verifies actual backup completion before any local cleanup is permitted.
 * - GOOGLE_DRIVE: verifies every file's remote Drive fileId exists, is non-trashed, and matches cipherSize.
 * - GOOGLE_PHOTOS: Google Photos removed unrestricted background upload APIs for third-party apps;
 *   files are saved into Pictures/Cloudora-Inbox/ so Google Photos' native device-folder backup backs them up,
 *   and auto-cleanup refuses deletion unless explicitly verified/confirmed.
 */
class DropBackupVerifier(
    private val driveRepo: DropDriveRepository,
) {
    data class VerificationResult(
        val verified: Boolean,
        val reason: String,
    )

    fun verifyTransferBackup(
        manifest: JSONObject,
        target: AgentDropBackupTarget,
    ): VerificationResult {
        return when (target) {
            AgentDropBackupTarget.NONE -> VerificationResult(false, "Backup target is NONE")
            AgentDropBackupTarget.GOOGLE_PHOTOS -> {
                // Google Photos API does not expose third-party device-folder backup completion status;
                // never allow blind automatic deletion on GOOGLE_PHOTOS without explicit verification.
                VerificationResult(false, "Google Photos device-folder backup requires manual confirmation before cleanup")
            }
            AgentDropBackupTarget.GOOGLE_DRIVE -> {
                val files = manifest.optJSONArray("files") ?: return VerificationResult(false, "No files in manifest")
                for (i in 0 until files.length()) {
                    val f = files.getJSONObject(i)
                    val driveId = f.optString("driveFileId", "")
                    val cipherSize = f.optLong("cipherSize", 0L)
                    if (!driveRepo.verifyDriveFileExists(driveId, cipherSize)) {
                        return VerificationResult(false, "Remote Drive file verification failed for ${f.optString("fileName")}")
                    }
                }
                VerificationResult(true, "All encrypted files verified on Google Drive")
            }
        }
    }
}
