package com.pocketcloud.agent.drop

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class DropUploadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val identity = DropDeviceIdentityManager(applicationContext)
        if (!identity.isEnabled() || !identity.isAuthenticated()) return@withContext Result.success()
        runCatching {
            DropDriveRepository(identity).registerSelfDevice()
        }.fold(
            onSuccess = { Result.success() },
            onFailure = { if (runAttemptCount < 3) Result.retry() else Result.failure() },
        )
    }
}
