package com.cloudora.client.features.capsule

import android.content.Context
import com.cloudora.client.ClientPrefs
import com.cloudora.client.intelligence.db.CapsuleLocalEntity
import com.cloudora.client.intelligence.db.CapsuleUnlockConditionEntity
import com.cloudora.client.intelligence.db.CloudoraDatabase
import com.cloudora.client.intelligence.sync.IntelligenceSyncEngine
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

data class CapsuleUiModel(
    val id: String,
    val title: String,
    val summary: String = "",
    val capsuleType: String,
    val state: String,
    val encryptedPayload: String,
    val wrappedKey: String,
    val version: Long,
    val unlockSummary: String,
    val mediaCount: Int = 0,
    val relevanceScore: Double = 0.0,
    val isAutomatic: Boolean = false,
    val periodKey: String = "",
)

data class CapsulePreferencesUi(
    val setupCompleted: Boolean = false,
    val autoDiscoveryEnabled: Boolean = true,
    val dailyEnabled: Boolean = true,
    val monthlyEnabled: Boolean = true,
    val yearlyEnabled: Boolean = true,
    val eventEnabled: Boolean = true,
    val travelEnabled: Boolean = true,
    val peopleOptInEnabled: Boolean = false,
    val futureDefaultYears: Int = 3,
    val wifiOnly: Boolean = true,
    val batteryNotLow: Boolean = true,
    val cloudAiConsent: Boolean = false,
    val notificationsEnabled: Boolean = true,
)

object CapsuleRepository {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun listCapsules(
        context: Context,
        serverUrl: String,
        cookie: String,
    ): Result<List<CapsuleUiModel>> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val dao = CloudoraDatabase.getInstance(context).capsuleDao()
        val req = Request.Builder()
            .url("$base/api/v1/capsules")
            .header("Cookie", cookie)
            .get()
            .build()
        val remote = runCatching {
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string() ?: "{}"
                if (!resp.isSuccessful) throw IllegalStateException("Capsules fetch failed (${resp.code})")
                JSONObject(raw).optJSONArray("capsules") ?: JSONArray()
            }
        }.getOrNull()

        if (remote != null) {
            val out = mutableListOf<CapsuleUiModel>()
            val now = System.currentTimeMillis()
            for (i in 0 until remote.length()) {
                val o = remote.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                if (id.isBlank()) continue
                val conds = o.optJSONArray("unlock_conditions") ?: JSONArray()
                val summary = buildString {
                    for (cIdx in 0 until conds.length()) {
                        val c = conds.optJSONObject(cIdx) ?: continue
                        if (isNotEmpty()) append(" · ")
                        append(c.optString("conditionType", "DATE"))
                    }
                }.ifBlank { "Immediate" }
                val entity = CapsuleLocalEntity(
                    id = id,
                    ownerUserId = o.optString("owner_user_id", ""),
                    title = o.optString("title", "Time Capsule"),
                    capsuleType = o.optString("capsule_type", "PERSONAL"),
                    state = o.optString("state", "DRAFT"),
                    encryptedPayload = o.optString("encrypted_payload", ""),
                    wrappedCapsuleKey = o.optString("myWrappedKey", ""),
                    version = o.optLong("version", 1L),
                    isDeleted = o.optBoolean("is_deleted", false),
                    createdAtMs = now,
                    updatedAtMs = now,
                )
                dao.upsertCapsule(entity)
                out.add(
                    CapsuleUiModel(
                        id = entity.id,
                        title = entity.title,
                        summary = o.optString("summary", ""),
                        capsuleType = entity.capsuleType,
                        state = entity.state,
                        encryptedPayload = entity.encryptedPayload,
                        wrappedKey = entity.wrappedCapsuleKey,
                        version = entity.version,
                        unlockSummary = summary,
                        mediaCount = o.optInt("media_count", 0),
                        relevanceScore = o.optDouble("relevance_score", 0.0),
                        isAutomatic = o.optBoolean("is_automatic", false),
                        periodKey = o.optString("period_key", ""),
                    )
                )
            }
            return@runCatching out
        }

        dao.listActive().map {
            CapsuleUiModel(
                id = it.id,
                title = it.title,
                capsuleType = it.capsuleType,
                state = it.state,
                encryptedPayload = it.encryptedPayload,
                wrappedKey = it.wrappedCapsuleKey,
                version = it.version,
                unlockSummary = "Offline cached",
            )
        }
    }

    suspend fun createAndSealCapsule(
        context: Context,
        prefs: ClientPrefs,
        serverUrl: String,
        cookie: String,
        title: String,
        capsuleType: String,
        messageText: String,
        unlockAtMs: Long,
        latitude: Double? = null,
        longitude: Double? = null,
        milestoneKey: String = "",
        sealImmediately: Boolean = true,
    ): Result<String> = runCatching {
        val (vrk, _) = prefs.getVaultKey()
            ?: throw IllegalStateException("Unlock E2EE vault before creating a Time Capsule")
        val userId = com.cloudora.client.crypto.E2eeCrypto.activeUserId.ifBlank { "self" }
        val capsuleId = "cap_${UUID.randomUUID()}"
        val ck = CapsuleCrypto.generateCapsuleKey()
        val encryptedPayload: String
        val wrappedSelfKey: String
        try {
            val payloadJson = JSONObject().apply {
                put("text", messageText)
                put("createdAtMs", System.currentTimeMillis())
                put("capsuleType", capsuleType)
            }
            encryptedPayload = CapsuleCrypto.encryptCapsulePayload(capsuleId, 1L, ck, payloadJson)
            wrappedSelfKey = CapsuleCrypto.wrapKeyForSelf(vrk, capsuleId, userId, ck)
        } finally {
            ck.fill(0)
        }

        val conditions = JSONArray().apply {
            if (unlockAtMs > 0L) {
                put(JSONObject().apply {
                    put("conditionType", "DATE")
                    put("unlockAtMs", unlockAtMs)
                })
            }
            if (latitude != null && longitude != null) {
                put(JSONObject().apply {
                    put("conditionType", "LOCATION")
                    put("latitude", latitude)
                    put("longitude", longitude)
                    put("radiusMeters", 150.0)
                })
            }
            if (milestoneKey.isNotBlank()) {
                put(JSONObject().apply {
                    put("conditionType", "MILESTONE")
                    put("milestoneKey", milestoneKey)
                })
            }
        }

        val dao = CloudoraDatabase.getInstance(context).capsuleDao()
        val now = System.currentTimeMillis()
        dao.upsertCapsule(
            CapsuleLocalEntity(
                id = capsuleId,
                ownerUserId = userId,
                title = title,
                capsuleType = capsuleType,
                state = if (sealImmediately) "SEALED" else "DRAFT",
                encryptedPayload = encryptedPayload,
                wrappedCapsuleKey = wrappedSelfKey,
                version = 1L,
                createdAtMs = now,
                updatedAtMs = now,
            )
        )
        if (unlockAtMs > 0L) {
            dao.upsertCondition(
                CapsuleUnlockConditionEntity(
                    id = "cond_${UUID.randomUUID()}",
                    capsuleId = capsuleId,
                    conditionType = "DATE",
                    unlockAtMs = unlockAtMs,
                )
            )
        }

        val base = serverUrl.trim().trimEnd('/')
        val createBody = JSONObject().apply {
            put("id", capsuleId)
            put("title", title)
            put("capsuleType", capsuleType)
            put("encryptedPayload", encryptedPayload)
            put("ownerWrappedKey", wrappedSelfKey)
            put("unlockConditions", conditions)
        }.toString().toRequestBody("application/json".toMediaType())
        http.newCall(
            Request.Builder().url("$base/api/v1/capsules").header("Cookie", cookie).post(createBody).build()
        ).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Create capsule failed (${resp.code})")
        }

        if (sealImmediately) {
            val sealBody = JSONObject().apply {
                put("unlockConditions", conditions)
            }.toString().toRequestBody("application/json".toMediaType())
            http.newCall(
                Request.Builder().url("$base/api/v1/capsules/$capsuleId/seal").header("Cookie", cookie).post(sealBody).build()
            ).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Seal capsule failed (${resp.code})")
            }
        }

        IntelligenceSyncEngine.recordLocalEvent(
            context = context,
            entityId = capsuleId,
            entityType = "capsule",
            module = "capsule",
            eventType = if (sealImmediately) "CAPSULE_SEALED" else "CAPSULE_CREATED",
            publicSummary = "Time Capsule: $title",
        )
        capsuleId
    }

    suspend fun openAndDecryptCapsule(
        prefs: ClientPrefs,
        serverUrl: String,
        cookie: String,
        capsule: CapsuleUiModel,
        latitude: Double? = null,
        longitude: Double? = null,
    ): Result<String> = runCatching {
        val (vrk, _) = prefs.getVaultKey()
            ?: throw IllegalStateException("Unlock E2EE vault to decrypt Time Capsule")
        val userId = com.cloudora.client.crypto.E2eeCrypto.activeUserId.ifBlank { "self" }
        val base = serverUrl.trim().trimEnd('/')
        val proof = JSONObject().apply {
            if (latitude != null && longitude != null) {
                put("latitude", latitude)
                put("longitude", longitude)
            }
        }
        val req = Request.Builder()
            .url("$base/api/v1/capsules/${capsule.id}/open")
            .header("Cookie", cookie)
            .post(JSONObject().put("unlockProof", proof).toString().toRequestBody("application/json".toMediaType()))
            .build()
        val respJson = http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            val j = JSONObject(raw)
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Cannot open capsule (${resp.code})"))
            j
        }
        val capObj = respJson.optJSONObject("capsule") ?: JSONObject()
        val cipher = capObj.optString("encrypted_payload", capsule.encryptedPayload)
        val wrapped = respJson.optString("keyEnvelope", capsule.wrappedKey)
        val ver = capObj.optLong("version", capsule.version)
        val ck = CapsuleCrypto.unwrapKeyForSelf(vrk, capsule.id, userId, wrapped)
        try {
            val plain = CapsuleCrypto.decryptCapsulePayload(capsule.id, ver, ck, cipher)
            plain.optString("text", plain.toString())
        } finally {
            ck.fill(0)
        }
    }

    suspend fun getSettings(serverUrl: String, cookie: String): Result<CapsulePreferencesUi> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val req = Request.Builder().url("$base/api/v1/capsules/settings").header("Cookie", cookie).get().build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) throw IllegalStateException("Settings load failed (${resp.code})")
            val s = JSONObject(raw).optJSONObject("settings") ?: JSONObject()
            CapsulePreferencesUi(
                setupCompleted = s.optBoolean("setupCompleted", false),
                autoDiscoveryEnabled = s.optBoolean("autoDiscoveryEnabled", true),
                dailyEnabled = s.optBoolean("dailyEnabled", true),
                monthlyEnabled = s.optBoolean("monthlyEnabled", true),
                yearlyEnabled = s.optBoolean("yearlyEnabled", true),
                eventEnabled = s.optBoolean("eventEnabled", true),
                travelEnabled = s.optBoolean("travelEnabled", true),
                peopleOptInEnabled = s.optBoolean("peopleOptInEnabled", false),
                futureDefaultYears = s.optInt("futureDefaultYears", 3),
                wifiOnly = s.optBoolean("wifiOnly", true),
                batteryNotLow = s.optBoolean("batteryNotLow", true),
                cloudAiConsent = s.optBoolean("cloudAiConsent", false),
                notificationsEnabled = s.optBoolean("notificationsEnabled", true),
            )
        }
    }

    suspend fun updateSettings(
        serverUrl: String,
        cookie: String,
        prefsUi: CapsulePreferencesUi,
    ): Result<CapsulePreferencesUi> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val body = JSONObject().apply {
            put("setupCompleted", prefsUi.setupCompleted)
            put("autoDiscoveryEnabled", prefsUi.autoDiscoveryEnabled)
            put("dailyEnabled", prefsUi.dailyEnabled)
            put("monthlyEnabled", prefsUi.monthlyEnabled)
            put("yearlyEnabled", prefsUi.yearlyEnabled)
            put("eventEnabled", prefsUi.eventEnabled)
            put("travelEnabled", prefsUi.travelEnabled)
            put("peopleOptInEnabled", prefsUi.peopleOptInEnabled)
            put("futureDefaultYears", prefsUi.futureDefaultYears)
            put("wifiOnly", prefsUi.wifiOnly)
            put("batteryNotLow", prefsUi.batteryNotLow)
            put("cloudAiConsent", prefsUi.cloudAiConsent)
            put("notificationsEnabled", prefsUi.notificationsEnabled)
        }.toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url("$base/api/v1/capsules/settings").header("Cookie", cookie).patch(body).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Settings update failed (${resp.code})")
            prefsUi
        }
    }

    suspend fun triggerDiscoverySync(serverUrl: String, cookie: String): Result<Int> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val req = Request.Builder()
            .url("$base/api/v1/capsules/discovery/sync")
            .header("Cookie", cookie)
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) throw IllegalStateException("Discovery sync failed (${resp.code})")
            JSONObject(raw).optInt("createdCount", 0)
        }
    }

    suspend fun correctCapsuleTitle(
        serverUrl: String,
        cookie: String,
        capsuleId: String,
        newTitle: String,
    ): Result<Unit> = runCatching {
        val base = serverUrl.trim().trimEnd('/')
        val body = JSONObject().put("title", newTitle).toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url("$base/api/v1/capsules/$capsuleId/correct")
            .header("Cookie", cookie)
            .post(body)
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Correction failed (${resp.code})")
        }
    }
}
