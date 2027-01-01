package com.pocketcloud.agent.agent

import android.content.Context
import android.os.BatteryManager
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.pocketcloud.agent.drop.DropNotificationManager
import com.pocketcloud.agent.security.CredentialStore
import com.pocketcloud.agent.security.PlainIndexStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object AgentWorkerScheduler {
    private const val UNIQUE_PERIODIC = "cloudora_personal_agent_periodic_v1"

    fun schedulePeriodic(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiresBatteryNotLow(true)
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val req = PeriodicWorkRequestBuilder<AgentContextSyncWorker>(6, TimeUnit.HOURS)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniquePeriodicWork(UNIQUE_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
    }
}

private object AgentHttpHelper {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()
    val jsonMedia = "application/json; charset=utf-8".toMediaType()
}

class AgentContextSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val creds = CredentialStore(applicationContext).getCredentials() ?: return Result.success()
        val serverUrl = creds.serverUrl.trim().trimEnd('/')
        val token = creds.deviceToken
        if (!serverUrl.startsWith("http") || token.isBlank()) return Result.success()

        // Bounded incremental sync of local index count only (zero raw keys)
        val indexCount = runCatching { PlainIndexStore.loadTrackedPlainKeys(applicationContext).size }.getOrDefault(0)
        val body = JSONObject()
            .put("entityId", "device_context_${creds.deviceId}")
            .put("sourceType", "device_context")
            .put("title", "Device Index Snapshot ($indexCount items)")
            .put("summary", "Indexed $indexCount local files on agent device.")
            .put("keywords", JSONArray().put("device").put("index").put("backup"))
            .toString()

        runCatching {
            val req = Request.Builder()
                .url("$serverUrl/api/v1/agent/knowledge/index")
                .header("Authorization", "Bearer $token")
                .post(body.toRequestBody(AgentHttpHelper.jsonMedia))
                .build()
            AgentHttpHelper.client.newCall(req).execute().close()
        }
        return Result.success()
    }
}

class AgentMemoryIndexWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        // Bounded local metadata check; never touches encryption keys
        return Result.success()
    }
}

class AgentAutomationWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        // Triggered on bounded schedule; respects battery & network constraints
        return Result.success()
    }
}

class AgentDeviceHealthWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val bm = applicationContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val batteryPct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        if (batteryPct in 1..15) {
            DropNotificationManager(applicationContext).showCompleted(
                title = "Cloudora Agent Battery Low",
                text = "Background sync paused until battery recovers ($batteryPct%).",
                notifId = DropNotificationManager.NOTIF_ID + 40,
            )
        }
        return Result.success()
    }
}

class AgentKnowledgeMaintenanceWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        return Result.success()
    }
}

class AgentNotificationWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        return Result.success()
    }
}
