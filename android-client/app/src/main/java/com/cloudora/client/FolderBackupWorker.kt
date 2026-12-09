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
        if (com.cloudora.client.crypto.E2eeCrypto.activeVrk == null) {
            prefs.getVaultKey()?.let { com.cloudora.client.crypto.E2eeCrypto.activeVrk = it.first }
        }
        if (com.cloudora.client.crypto.E2eeCrypto.activeVaultKeys.isEmpty()) {
            prefs.loadV3Hierarchy()
        }
        val base = prefs.getServerUrl().trimEnd('/')
        val cookie = prefs.getCookie() ?: run {
            val msg = "Not signed in — open Cloud or Auto-Backup and sign in."
            prefs.setSummary(msg)
            UploadProgressTracker.startSession("Auto-Backup", 0, 0L)
            UploadProgressTracker.finishSession(msg, lastError = msg)
            return Result.success()
        }
        val deviceId = prefs.getTargetDevice()
        val volumeKey = prefs.getTargetVolume()
        val customDir = prefs.getTargetDir().trim('/')
        val sources = prefs.getSourceUris()

        if (base.isBlank() || sources.isEmpty()) {
            val msg = "Missing source folders."
            prefs.setSummary(msg)
            UploadProgressTracker.startSession("Auto-Backup", 0, 0L)
            UploadProgressTracker.finishSession(msg, lastError = msg)
            return Result.success()
        }

        val preScanFiles = scanLocalFiles(sources)
        val totalScanBytes = preScanFiles.sumOf { it.totalBytes }
        UploadProgressTracker.startSession(
            mode = "Auto-Backup",
            totalFiles = preScanFiles.size,
            totalBytes = totalScanBytes,
            files = preScanFiles,
        )
        UploadNotificationHelper.postProgress(applicationContext, UploadProgressTracker.state.value)

        // Verify Redmi is online; auto-fallback to active device if old deviceId was removed
        val devices = CloudApiClient.getDevices(base, cookie).getOrElse { err ->
            val msg = "Paused: ${err.message}"
            prefs.setSummary(msg)
            UploadProgressTracker.finishSession(msg, lastError = msg)
            UploadNotificationHelper.postCompleted(applicationContext, UploadProgressTracker.state.value)
            return Result.retry()
        }
        val targetDev = devices.firstOrNull { it.id == deviceId }
            ?: devices.firstOrNull { it.status == "online" }
            ?: devices.firstOrNull()
        if (targetDev == null) {
            val msg = "Paused: No storage device paired. Pair Redmi Agent first."
            prefs.setSummary(msg)
            UploadProgressTracker.finishSession(msg, lastError = msg)
            UploadNotificationHelper.postCompleted(applicationContext, UploadProgressTracker.state.value)
            return Result.retry()
        }
        val activeDeviceId = targetDev.id
        val targetVol = targetDev.volumes.firstOrNull { it.volumeKey == volumeKey && it.status == "writable" }
            ?: targetDev.volumes.firstOrNull { it.status == "writable" }
        val activeVolumeKey = targetVol?.volumeKey ?: volumeKey.ifBlank { "internal" }
        if (activeDeviceId != deviceId || activeVolumeKey != volumeKey) {
            prefs.saveBackupTarget(activeDeviceId, activeVolumeKey, customDir, prefs.isBackupEnabled())
        }

        var baseParent = ""
        if (customDir.isNotEmpty()) {
            for (seg in customDir.split('/').filter { it.isNotBlank() }) {
                val mkRes = CloudApiClient.ensureFolderExists(base, cookie, activeDeviceId, activeVolumeKey, baseParent, seg)
                if (mkRes.isFailure) {
                    val msg = "Failed creating folder '$seg': ${mkRes.exceptionOrNull()?.message ?: "error"}"
                    prefs.setSummary(msg)
                    UploadProgressTracker.finishSession(msg, lastError = msg)
                    UploadNotificationHelper.postCompleted(applicationContext, UploadProgressTracker.state.value)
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

        val progressState = BackupProgressState(
            totalFiles = preScanFiles.size,
            totalBytes = totalScanBytes,
        )

        CloudApiClient.beginThumbBatch()
        try {
            for (uri in sources) {
                val rootDoc = DocumentFile.fromTreeUri(applicationContext, uri) ?: continue
                if (!rootDoc.exists() || !rootDoc.isDirectory) continue

                val folderName = rootDoc.name?.takeIf { it.isNotBlank() } ?: "Backup"
                val mkRoot = CloudApiClient.ensureFolderExists(base, cookie, activeDeviceId, activeVolumeKey, baseParent, folderName)
                if (mkRoot.isFailure) {
                    failed++
                    lastError = mkRoot.exceptionOrNull()?.message
                    UploadProgressTracker.recordFileOutcome(fileName = folderName, failed = true, error = lastError)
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
                if (progressState.networkPaused) {
                    val msg = "Paused: Network/DNS unavailable (auto-resume queued)"
                    prefs.setSummary(msg)
                    UploadProgressTracker.finishSession(summaryMessage = msg, lastError = lastError)
                    UploadNotificationHelper.postCompleted(applicationContext, UploadProgressTracker.state.value)
                    return Result.retry()
                }
            }
        } finally {
            CloudApiClient.endThumbBatch(base, cookie, activeDeviceId, activeVolumeKey)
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
        var consecutiveNetworkErrors: Int = 0,
        var networkPaused: Boolean = false,
    )

    private fun isNetworkError(err: Throwable?): Boolean {
        if (err is java.io.IOException) return true
        val msg = err?.message.orEmpty()
        return msg.contains("Unable to resolve host", ignoreCase = true) ||
            msg.contains("No address associated with hostname", ignoreCase = true) ||
            msg.contains("Failed to connect", ignoreCase = true) ||
            msg.contains("timeout", ignoreCase = true) ||
            msg.contains("Connection reset", ignoreCase = true) ||
            msg.contains("offline", ignoreCase = true)
    }

    private fun scanLocalFiles(sources: List<android.net.Uri>): List<UploadFileEntry> {
        val entries = mutableListOf<UploadFileEntry>()
        fun walk(dir: DocumentFile, relFolder: String) {
            for (child in dir.listFiles()) {
                val name = child.name ?: continue
                if (name.startsWith(".")) continue
                val childRel = if (relFolder.isEmpty()) name else "$relFolder/$name"
                if (child.isDirectory) {
                    walk(child, childRel)
                } else if (child.isFile) {
                    entries.add(
                        UploadFileEntry(
                            id = child.uri.toString(),
                            name = name,
                            relativePath = childRel,
                            totalBytes = child.length().coerceAtLeast(0L),
                            status = UploadFileStatus.PENDING,
                        )
                    )
                }
            }
        }
        for (uri in sources) {
            val root = DocumentFile.fromTreeUri(applicationContext, uri) ?: continue
            if (root.exists() && root.isDirectory) {
                val rootName = root.name?.takeIf { it.isNotBlank() } ?: "Backup"
                walk(root, rootName)
            }
        }
        return entries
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

        val existing: Map<String, Long> = dirCache[remoteDirPath] ?: run {
            val res = CloudApiClient.listAllEntriesInDir(base, cookie, deviceId, volumeKey, remoteDirPath)
            val list = res.getOrElse { err ->
                progressState.lastError = err.message ?: "Failed listing remote folder"
                if (isNetworkError(err)) {
                    progressState.networkPaused = true
                }
                return Triple(uploaded, skipped, failed)
            }
            list.filter { !it.isDir }.associate { it.name to it.size }.also {
                dirCache[remoteDirPath] = it
            }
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
                    UploadProgressTracker.recordFileOutcome(fileName = name, failed = true, error = progressState.lastError)
                    continue
                }
                val sub = syncDirectoryRecursive(base, cookie, deviceId, volumeKey, child, subRemote, dirCache, progressState, prefs)
                uploaded += sub.first
                skipped += sub.second
                failed += sub.third
                if (progressState.networkPaused) break
            } else if (child.isFile) {
                val fileId = child.uri.toString()
                val size = child.length().coerceAtLeast(0L)
                val transferKey = prefs.buildTransferKey(
                    deviceId = deviceId,
                    volumeKey = volumeKey,
                    targetDir = remoteDirPath,
                    fileName = name,
                    totalSize = size,
                    sourceUri = fileId,
                )
                progressState.processedFiles++
                if (existing[name] == size || (existing.containsKey(name) && prefs.isFileCommitted(transferKey))) {
                    skipped++
                    prefs.markFileCommitted(transferKey)
                    progressState.completedBytes += size
                    UploadProgressTracker.updateFileProgress(
                        fileId = fileId,
                        fileName = name,
                        fileIndex = progressState.processedFiles,
                        fileUploadedBytes = size,
                        fileTotalBytes = size,
                        completedBytesBeforeFile = progressState.completedBytes - size,
                    )
                    UploadProgressTracker.recordFileOutcome(fileId = fileId, fileName = name, skipped = true)
                    continue
                }
                val bytesBefore = progressState.completedBytes
                UploadProgressTracker.updateFileProgress(
                    fileId = fileId,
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
                            fileId = fileId,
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
                    progressState.consecutiveNetworkErrors = 0
                    val resumedFrom = res.getOrNull()?.resumedFromBytes ?: 0L
                    UploadProgressTracker.recordFileOutcome(fileId = fileId, fileName = name, uploaded = true, resumedFromBytes = resumedFrom)
                } else {
                    failed++
                    val err = res.exceptionOrNull()
                    val errMsg = err?.message ?: "Upload failed"
                    progressState.lastError = errMsg
                    UploadProgressTracker.recordFileOutcome(fileId = fileId, fileName = name, failed = true, error = errMsg)
                    if (isNetworkError(err)) {
                        progressState.consecutiveNetworkErrors++
                        if (progressState.consecutiveNetworkErrors >= 3) {
                            progressState.networkPaused = true
                            break
                        }
                    } else {
                        progressState.consecutiveNetworkErrors = 0
                    }
                }
            }
        }
        return Triple(uploaded, skipped, failed)
    }
}
