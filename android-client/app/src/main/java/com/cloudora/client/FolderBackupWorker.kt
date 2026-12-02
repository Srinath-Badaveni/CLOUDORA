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
        if (activeDeviceId != deviceId) {
            prefs.saveBackupTarget(activeDeviceId, volumeKey, customDir, prefs.isBackupEnabled())
        }
        val targetVol = targetDev.volumes.firstOrNull { it.volumeKey == volumeKey }
        if (targetVol != null && targetVol.status != "writable") {
            prefs.setSummary("Paused: Redmi $volumeKey is ${targetVol.status}. Select a writable volume.")
            return Result.success()
        }

        var baseParent = ""
        if (customDir.isNotEmpty()) {
            for (seg in customDir.split('/').filter { it.isNotBlank() }) {
                CloudApiClient.ensureFolderExists(base, cookie, activeDeviceId, volumeKey, baseParent, seg)
                baseParent = if (baseParent.isEmpty()) seg else "$baseParent/$seg"
            }
        }

        var uploaded = 0
        var skipped = 0
        var failed = 0
        val dirCache = mutableMapOf<String, Map<String, Long>>()

        for (uri in sources) {
            val rootDoc = DocumentFile.fromTreeUri(applicationContext, uri) ?: continue
            if (!rootDoc.exists() || !rootDoc.isDirectory) continue

            val stats = syncDirectoryRecursive(
                base = base,
                cookie = cookie,
                deviceId = activeDeviceId,
                volumeKey = volumeKey,
                localDir = rootDoc,
                remoteDirPath = baseParent,
                dirCache = dirCache,
            )
            uploaded += stats.first
            skipped += stats.second
            failed += stats.third
        }

        val volLabel = if (volumeKey == "microsd") "SD Card" else "Internal"
        val destLabel = if (baseParent.isNotEmpty()) "$volLabel/$baseParent" else "$volLabel (Agent Root)"
        prefs.setSummary("Saved $uploaded new, skipped $skipped, failed $failed -> ${targetDev.deviceName} ($destLabel) at ${Instant.now()}")
        return Result.success()
    }

    private fun syncDirectoryRecursive(
        base: String,
        cookie: String,
        deviceId: String,
        volumeKey: String,
        localDir: DocumentFile,
        remoteDirPath: String,
        dirCache: MutableMap<String, Map<String, Long>>,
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
                val subRemote = "$remoteDirPath/$name"
                CloudApiClient.ensureFolderExists(base, cookie, deviceId, volumeKey, remoteDirPath, name)
                val sub = syncDirectoryRecursive(base, cookie, deviceId, volumeKey, child, subRemote, dirCache)
                uploaded += sub.first
                skipped += sub.second
                failed += sub.third
            } else if (child.isFile) {
                val size = child.length()
                if (existing[name] == size) {
                    skipped++
                    continue
                }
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
                )
                if (res.isSuccess) uploaded++ else failed++
            }
        }
        return Triple(uploaded, skipped, failed)
    }
}
