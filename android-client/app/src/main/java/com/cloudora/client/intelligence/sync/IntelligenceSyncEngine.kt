package com.cloudora.client.intelligence.sync

import android.content.Context
import com.cloudora.client.intelligence.db.CloudoraDatabase
import com.cloudora.client.intelligence.db.SyncInboxEntity
import com.cloudora.client.intelligence.db.SyncOutboxEntity
import com.cloudora.client.intelligence.db.TimelineEventEntity
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

object IntelligenceSyncEngine {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun recordLocalEvent(
        context: Context,
        entityId: String,
        entityType: String,
        module: String,
        eventType: String,
        encryptedPayload: String = "",
        publicSummary: String = "",
        version: Long = 1L,
        isDeleted: Boolean = false,
    ) {
        val db = CloudoraDatabase.getInstance(context).timelineSyncDao()
        val now = System.currentTimeMillis()
        val evId = "ev_${UUID.randomUUID()}"
        val idem = "$entityId:$eventType:$version:$evId"
        db.upsertTimelineEvent(
            TimelineEventEntity(
                eventId = evId,
                entityId = entityId,
                entityType = entityType,
                module = module,
                eventType = eventType,
                occurredAtMs = now,
                version = version,
                isDeleted = isDeleted,
                encryptedPayload = encryptedPayload,
                publicSummary = publicSummary,
            )
        )
        db.enqueueOutbox(
            SyncOutboxEntity(
                eventId = evId,
                entityId = entityId,
                entityType = entityType,
                module = module,
                eventType = eventType,
                occurredAtMs = now,
                version = version,
                isDeleted = isDeleted,
                idempotencyKey = idem,
                encryptedPayload = encryptedPayload,
                publicSummary = publicSummary,
                synced = false,
                createdAtMs = now,
            )
        )
    }

    suspend fun syncWithServer(
        context: Context,
        serverUrl: String,
        cookie: String,
        sinceMs: Long = 0L,
    ): Result<Int> = runCatching {
        val dao = CloudoraDatabase.getInstance(context).timelineSyncDao()
        val pending = dao.pendingOutbox()
        val outArr = JSONArray().apply {
            pending.forEach { ev ->
                put(
                    JSONObject().apply {
                        put("eventId", ev.eventId)
                        put("entityId", ev.entityId)
                        put("entityType", ev.entityType)
                        put("module", ev.module)
                        put("eventType", ev.eventType)
                        put("occurredAtMs", ev.occurredAtMs)
                        put("version", ev.version)
                        put("isDeleted", ev.isDeleted)
                        put("idempotencyKey", ev.idempotencyKey)
                        put("encryptedPayload", ev.encryptedPayload)
                        put("publicSummary", ev.publicSummary)
                    }
                )
            }
        }
        val body = JSONObject().apply {
            put("outboxEvents", outArr)
            put("sinceMs", sinceMs)
        }.toString().toRequestBody("application/json".toMediaType())

        val req = Request.Builder()
            .url("${serverUrl.trim().trimEnd('/')}/api/v1/timeline/sync")
            .header("Cookie", cookie)
            .post(body)
            .build()
        val respJson = http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) throw IllegalStateException("Timeline sync failed (${resp.code})")
            JSONObject(raw)
        }
        val acked = respJson.optJSONArray("ackedIds")
        if (acked != null && acked.length() > 0) {
            val ids = buildList {
                for (i in 0 until acked.length()) {
                    val s = acked.optString(i, "")
                    if (s.isNotBlank()) add(s)
                }
            }
            if (ids.isNotEmpty()) dao.markOutboxSynced(ids)
        }
        val inbox = respJson.optJSONArray("inboxEvents")
        var imported = 0
        if (inbox != null) {
            val now = System.currentTimeMillis()
            for (i in 0 until inbox.length()) {
                val o = inbox.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                if (id.isBlank()) continue
                val tl = TimelineEventEntity(
                    eventId = id,
                    entityId = o.optString("entity_id", ""),
                    entityType = o.optString("entity_type", ""),
                    module = o.optString("module", "timeline"),
                    eventType = o.optString("event_type", ""),
                    occurredAtMs = o.optLong("occurred_at_ms", now),
                    version = o.optLong("version", 1L),
                    isDeleted = o.optBoolean("is_deleted", false),
                    encryptedPayload = o.optString("encrypted_payload", ""),
                    publicSummary = o.optString("public_summary", ""),
                )
                dao.upsertTimelineEvent(tl)
                dao.upsertInbox(
                    SyncInboxEntity(
                        eventId = id,
                        entityId = tl.entityId,
                        entityType = tl.entityType,
                        module = tl.module,
                        eventType = tl.eventType,
                        occurredAtMs = tl.occurredAtMs,
                        version = tl.version,
                        isDeleted = tl.isDeleted,
                        encryptedPayload = tl.encryptedPayload,
                        publicSummary = tl.publicSummary,
                        receivedAtMs = now,
                    )
                )
                imported++
            }
        }
        imported
    }
}
