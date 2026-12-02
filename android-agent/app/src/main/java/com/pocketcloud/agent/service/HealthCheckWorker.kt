package com.pocketcloud.agent.service

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.pocketcloud.agent.network.AgentStateStore
import com.pocketcloud.agent.security.CredentialStore

class HealthCheckWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : Worker(appContext, workerParams) {
    override fun doWork(): Result {
        val creds = CredentialStore(applicationContext).getCredentials() ?: return Result.success()
        if (creds.deviceToken.isNotBlank() && !AgentStateStore.state.value.isServiceRunning) {
            runCatching { AgentForegroundService.start(applicationContext) }
        }
        return Result.success()
    }
}
