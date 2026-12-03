package com.cloudora.client

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import java.time.Instant

class FolderBackupWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val prefs = ClientPrefs(applicationContext)
        val base = prefs.getServerUrl().trimEnd('/')
        val cookie = prefs.getCookie() ?: run {
            prefs.setSummary("Not signed in — open Cloud or Auto-Backup and sign in.")
            return Result.success()
        }
        val deviceId = prefs.getTargetDevice()
        val volumeKey = prefs.getTargetVolume()
        val customDir = prefs.getTargetDir().trim('/')
        val sources = prefs.getSourceUris()

        if (base.isBlank() || sources.isEmpty()) {
            prefs.setSummary("Missing source folders.")
            return Result.success()
        }

        // Verify Redmi is online; auto-fallback to active device if old deviceId was removed
        val devices = CloudApiClient.getDevices(base, cookie).getOrElse { err ->
            prefs.setSummary("Paused: ${err.message}")
            return Result.retry()
        }
        val targetDev = devices.firstOrNull { it.id == deviceId }
            ?: devices.firstOrNull { it.status == "online" }
            ?: devices.firstOrNull()
        if (targetDev == null || targetDev.status != "online") {
            prefs.setSummary("Paused: Redmi is offline. Will retry automatically.")
            return Result.retry()
        }
        val activeDeviceId = targetDev.id
        val targetVol = targetDev.volumes.firstOrNull { it.volumeKey == volumeKey && it.status == "writable" }
            ?: targetDev.volumes.firstOrNull { it.status == "writable" }
        if (targetVol == null) {
            prefs.setSummary("Paused: No writable storage volume on ${targetDev.deviceName}. Select a folder in Redmi Agent.")
            return Result.success()
        }
        val activeVolumeKey = targetVol.volumeKey
        if (activeDeviceId != deviceId || activeVolumeKey != volumeKey) {
            prefs.saveBackupTarget(activeDeviceId, activeVolumeKey, customDir, prefs.isBackupEnabled())
        }

        var baseParent = ""
        if (customDir.isNotEmpty()) {
            for (seg in customDir.split('/').filter { it.isNotBlank() }) {
                val mkRes = CloudApiClient.ensureFolderExists(base, cookie, activeDeviceId, activeVolumeKey, baseParent, seg)
                if (mkRes.isFailure) {
                    prefs.setSummary("Failed creating folder '$seg': ${mkRes.exceptionOrNull()?.message ?: "error"}")
                    return Result.retry()
                }
                baseParent = if (baseParent.isEmpty()) seg else "$baseParent/$seg"
            }
        }

        var uploaded = 0
        var skipped = 0
        var failed = 0
        var lastError: String? = null
        val dirCache = mutableMapOf<String, Map<String, Long>>()

        val preScan = countLocalFiles(sources)
        UploadProgressTracker.startSession(
            mode = "Auto-Backup",
            totalFiles = preScan.first,
            totalBytes = preScan.second,
        )
        UploadNotificationHelper.postProgress(applicationContext, UploadProgressTracker.state.value)

        val progressState = BackupProgressState(
            totalFiles = preScan.first,
            totalBytes = preScan.second,
        )

        for (uri in sources) {
            val rootDoc = DocumentFile.fromTreeUri(applicationContext, uri) ?: continue
            if (!rootDoc.exists() || !rootDoc.isDirectory) continue

            val folderName = rootDoc.name?.takeIf { it.isNotBlank() } ?: "Backup"
            val mkRoot = CloudApiClient.ensureFolderExists(base, cookie, activeDeviceId, activeVolumeKey, baseParent, folderName)
            if (mkRoot.isFailure) {
                failed++
                lastError = mkRoot.exceptionOrNull()?.message
                UploadProgressTracker.recordFileOutcome(folderName, failed = true, error = lastError)
                continue
            }
            val remoteFolder = if (baseParent.isNotEmpty()) "$baseParent/$folderName" else folderName

            val stats = syncDirectoryRecursive(
                base = base,
                cookie = cookie,
                deviceId = activeDeviceId,
                volumeKey = activeVolumeKey,
                localDir = rootDoc,
                remoteDirPath = remoteFolder,
                dirCache = dirCache,
                progressState = progressState,
                prefs = prefs,
            )
            uploaded += stats.first
            skipped += stats.second
            failed += stats.third
            if (progressState.lastError != null) {
                lastError = progressState.lastError
            }
        }

        val volLabel = if (activeVolumeKey == "microsd") "SD Card" else "Internal"
        val destLabel = if (baseParent.isNotEmpty()) "$volLabel/$baseParent/<folder>" else "$volLabel/<folder>"
        val errNote = if (lastError != null) " ($lastError)" else ""
        val summary = "Saved $uploaded new, skipped $skipped, failed $failed$errNote -> ${targetDev.deviceName} ($destLabel) at ${Instant.now()}"
        prefs.setSummary(summary)
        UploadProgressTracker.finishSession(
            summaryMessage = "Saved $uploaded new, skipped $skipped, failed $failed$errNote",
            lastError = lastError,
        )
        UploadNotificationHelper.postCompleted(applicationContext, UploadProgressTracker.state.value)
        return Result.success()
    }

    private class BackupProgressState(
        val totalFiles: Int,
        val totalBytes: Long,
        var processedFiles: Int = 0,
        var completedBytes: Long = 0L,
        var lastNotifyMs: Long = 0L,
        var lastError: String? = null,
    )

    private fun countLocalFiles(sources: List<android.net.Uri>): Pair<Int, Long> {
        var count = 0
        var bytes = 0L
        fun walk(dir: DocumentFile) {
            for (child in dir.listFiles()) {
                val name = child.name ?: continue
                if (name.startsWith(".")) continue
                if (child.isDirectory) {
                    walk(child)
                } else if (child.isFile) {
                    count++
                    bytes += child.length().coerceAtLeast(0L)
                }
            }
        }
        for (uri in sources) {
            val root = DocumentFile.fromTreeUri(applicationContext, uri) ?: continue
            if (root.exists() && root.isDirectory) walk(root)
        }
        return Pair(count, bytes)
    }

    private fun syncDirectoryRecursive(
        base: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        localDir: DocumentFile,
        remoteDirPath: String,
        dirCache: MutableMap<String, Map<String, Long>>,
        progressState: BackupProgressState,
        prefs: ClientPrefs,
    ): Triple<Int, Int, Int> {
        var uploaded = 0
        var skipped = 0
        var failed = 0

        val existing = dirCache.getOrPut(remoteDirPath) {
            CloudApiClient.listFiles(base, cookie, deviceId, volumeKey, remoteDirPath)
                .getOrNull()?.first
                ?.filter { !it.isDir }
                ?.associate { it.name to it.size }
                ?: emptyMap()
        }

        for (child in localDir.listFiles()) {
            val name = child.name ?: continue
            if (name.startsWith(".")) continue

            if (child.isDirectory) {
                val subRemote = if (remoteDirPath.isNotEmpty()) "$remoteDirPath/$name" else name
                val mkSub = CloudApiClient.ensureFolderExists(base, cookie, deviceId, volumeKey, remoteDirPath, name)
                if (mkSub.isFailure) {
                    failed++
                    progressState.lastError = mkSub.exceptionOrNull()?.message
                    UploadProgressTracker.recordFileOutcome(name, failed = true, error = progressState.lastError)
                    continue
                }
                val sub = syncDirectoryRecursive(base, cookie, deviceId, volumeKey, child, subRemote, dirCache, progressState, prefs)
                uploaded += sub.first
                skipped += sub.second
                failed += sub.third
            } else if (child.isFile) {
                val size = child.length().coerceAtLeast(0L)
                progressState.processedFiles++
                if (existing[name] == size) {
                    skipped++
                    progressState.completedBytes += size
                    UploadProgressTracker.updateFileProgress(
                        fileName = name,
                        fileIndex = progressState.processedFiles,
                        fileUploadedBytes = size,
                        fileTotalBytes = size,
                        completedBytesBeforeFile = progressState.completedBytes - size,
                    )
                    UploadProgressTracker.recordFileOutcome(name, skipped = true)
                    continue
                }
                val bytesBefore = progressState.completedBytes
                UploadProgressTracker.updateFileProgress(
                    fileName = name,
                    fileIndex = progressState.processedFiles,
                    fileUploadedBytes = 0L,
                    fileTotalBytes = size,
                    completedBytesBeforeFile = bytesBefore,
                )
                UploadNotificationHelper.postProgress(applicationContext, UploadProgressTracker.state.value)

                val res = CloudApiClient.uploadUriInChunks(
                    context = applicationContext,
                    serverUrl = base,
                    cookie = cookie,
                    deviceId = deviceId,
                    volumeKey = volumeKey,
                    targetDir = remoteDirPath,
                    fileName = name,
                    totalSize = size,
                    sourceUri = child.uri,
                    prefs = prefs,
                    onProgress = { fileDone, fileTotal ->
                        UploadProgressTracker.updateFileProgress(
                            fileName = name,
                            fileIndex = progressState.processedFiles,
                            fileUploadedBytes = fileDone,
                            fileTotalBytes = fileTotal,
                            completedBytesBeforeFile = bytesBefore,
                        )
                        val now = System.currentTimeMillis()
                        if (now - progressState.lastNotifyMs >= 350L || fileDone >= fileTotal) {
                            progressState.lastNotifyMs = now
                            UploadNotificationHelper.postProgress(applicationContext, UploadProgressTracker.state.value)
                        }
                    },
                )
                progressState.completedBytes += size
                if (res.isSuccess) {
                    uploaded++
                    val resumedFrom = res.getOrNull()?.resumedFromBytes ?: 0L
                    UploadProgressTracker.recordFileOutcome(name, uploaded = true, resumedFromBytes = resumedFrom)
                } else {
                    failed++
                    val errMsg = res.exceptionOrNull()?.message ?: "Upload failed"
                    progressState.lastError = errMsg
                    UploadProgressTracker.recordFileOutcome(name, failed = true, error = errMsg)
                }
            }
        }
        return Triple(uploaded, skipped, failed)
    }
}
