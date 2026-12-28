package com.presentplus.app.domain.repository

import com.presentplus.app.domain.model.ReleaseManifest
import com.presentplus.app.domain.model.UpdateChannel
import java.io.File

interface UpdateRepository {
    fun getInstalledVersionName(): String
    fun getInstalledVersionCode(): Int
    fun getDatabaseSchemaVersion(): Int
    fun getVersionHistory(): List<ReleaseManifest>
    suspend fun getCachedRelease(): ReleaseManifest?
    suspend fun checkForUpdates(channel: UpdateChannel): Result<ReleaseManifest?>
    suspend fun downloadAndVerifyApk(
        manifest: ReleaseManifest,
        onProgress: (Float) -> Unit
    ): Result<File>
}
