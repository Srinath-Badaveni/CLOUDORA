package com.pocketcloud.agent.service

import android.content.Context
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.pocketcloud.agent.security.CredentialStore
import com.pocketcloud.agent.storage.SafStorageAdapter
import java.time.Instant

class BackupWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val creds = CredentialStore(applicationContext)
        val sourceUri = creds.getBackupSourceUri() ?: return Result.success()
        val targetVol = creds.getBackupTargetVolume()

        val sourceDoc = DocumentFile.fromTreeUri(applicationContext, sourceUri)
        if (sourceDoc == null || !sourceDoc.exists() || !sourceDoc.isDirectory) {
            creds.saveBackupSummary("Source folder unavailable")
            return Result.success()
        }

        val targetAdapter = SafStorageAdapter(
            applicationContext,
            creds,
            targetVol,
            if (targetVol == "microsd") "Portable microSD" else "Internal Storage",
        )
        val targetRoot = targetAdapter.resolveRootDoc() ?: run {
            creds.saveBackupSummary("Destination $targetVol not mounted")
            return Result.success()
        }

        val backupDir = targetRoot.findFile("AutoBackup")?.takeIf { it.isDirectory }
            ?: targetRoot.listFiles().firstOrNull { it.isDirectory && it.name.equals("AutoBackup", ignoreCase = true) }
            ?: targetRoot.createDirectory("AutoBackup")
            ?: targetRoot.findFile("AutoBackup")?.takeIf { it.isDirectory }
            ?: run {
                creds.saveBackupSummary("Cannot create AutoBackup folder")
                return Result.failure()
            }

        val existing = backupDir.listFiles()
            .filter { it.isFile }
            .associate { (it.name ?: "") to it.length() }

        var copied = 0
        var skipped = 0

        for (srcFile in sourceDoc.listFiles()) {
            if (!srcFile.isFile) continue
            val name = srcFile.name ?: continue
            if (name.startsWith(".")) continue

            val size = srcFile.length()
            if (existing[name] == size) {
                skipped++
                continue
            }

            val ext = name.substringAfterLast('.', "").lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            val dstFile = backupDir.createFile(mime, name) ?: continue

            val ok = runCatching {
                applicationContext.contentResolver.openInputStream(srcFile.uri)?.use { input ->
                    applicationContext.contentResolver.openOutputStream(dstFile.uri, "w")?.use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
                true
            }.getOrDefault(false)

            if (ok) copied++ else runCatching { dstFile.delete() }
        }

        val msg = "Backed up $copied new file(s), skipped $skipped existing (${Instant.now()})"
        creds.saveBackupSummary(msg)
        AgentForegroundService.sharedClient?.sendStorageStatus()
        return Result.success()
    }
}
