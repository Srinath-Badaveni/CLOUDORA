package com.cloudora.client.features.agent

import android.content.Context
import com.cloudora.client.intelligence.db.AgentMemoryIndexEntity
import com.cloudora.client.intelligence.db.AgentSessionEntity
import com.cloudora.client.intelligence.db.CloudoraDatabase
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

data class AgentSessionUi(
    val id: String,
    val title: String,
    val updatedAtMs: Long,
)

data class AgentRefUi(
    val id: String,
    val sourceType: String,
    val title: String,
    val subtitle: String = "",
)

data class AgentActionUi(
    val id: String,
    val toolName: String,
    val namespace: String,
    val status: String,
    val requiresApproval: Boolean,
    val error: String = "",
)

data class AgentMessageUi(
    val id: String,
    val role: String,
    val text: String,
    val isVoice: Boolean = false,
    val grounding: String = "",
    val provider: String = "",
    val processingMode: String = "local_only",
    val refs: List<AgentRefUi> = emptyList(),
    val actions: List<AgentActionUi> = emptyList(),
    val createdAtMs: Long = System.currentTimeMillis(),
)

data class AgentMemoryUi(
    val id: String,
    val category: String,
    val summary: String,
    val importance: Double,
    val entityId: String = "",
)

data class AgentAutomationUi(
    val id: String,
    val name: String,
    val triggerType: String,
    val actionName: String,
    val status: String,
)

data class AgentPermissionUi(
    val id: String,
    val namespace: String,
    val allowed: Boolean,
    val requireApproval: Boolean,
)

data class AgentAuditUi(
    val id: String,
    val eventType: String,
    val details: String,
    val createdAt: String,
)

object AgentRepository {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun baseUrl(serverUrl: String) = serverUrl.trim().trimEnd('/')

    suspend fun listSessions(context: Context, serverUrl: String, cookie: String): Result<List<AgentSessionUi>> = runCatching {
        val dao = CloudoraDatabase.getInstance(context).personalAgentDao()
        val req = Request.Builder()
            .url("${baseUrl(serverUrl)}/api/v1/agent/sessions")
            .header("Cookie", cookie)
            .get()
            .build()
        val remote = runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Sessions HTTP ${resp.code}")
                JSONObject(resp.body?.string() ?: "{}").optJSONArray("sessions") ?: JSONArray()
            }
        }.getOrNull()

        if (remote != null) {
            val list = mutableListOf<AgentSessionUi>()
            val now = System.currentTimeMillis()
            for (i in 0 until remote.length()) {
                val o = remote.optJSONObject(i) ?: continue
                val s = AgentSessionUi(
                    id = o.optString("id"),
                    title = o.optString("title", "Personal Assistant"),
                    updatedAtMs = now,
                )
                list.add(s)
                dao.upsertSession(AgentSessionEntity(s.id, s.title, now, now))
            }
            return@runCatching list
        }
        dao.listSessions().map { AgentSessionUi(it.id, it.title, it.updatedAtMs) }
    }

    suspend fun createSession(context: Context, serverUrl: String, cookie: String, title: String = "Personal Assistant"): Result<AgentSessionUi> = runCatching {
        val payload = JSONObject().put("title", title).toString()
        val req = Request.Builder()
            .url("${baseUrl(serverUrl)}/api/v1/agent/sessions")
            .header("Cookie", cookie)
            .post(payload.toRequestBody(jsonMedia))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) throw IllegalStateException("Create session failed (${resp.code})")
            val o = JSONObject(raw).getJSONObject("session")
            val now = System.currentTimeMillis()
            val s = AgentSessionUi(o.getString("id"), o.optString("title", title), now)
            CloudoraDatabase.getInstance(context).personalAgentDao()
                .upsertSession(AgentSessionEntity(s.id, s.title, now, now))
            s
        }
    }

    suspend fun loadSessionMessages(serverUrl: String, cookie: String, sessionId: String): Result<List<AgentMessageUi>> = runCatching {
        val req = Request.Builder()
            .url("${baseUrl(serverUrl)}/api/v1/agent/sessions/$sessionId")
            .header("Cookie", cookie)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) throw IllegalStateException("Load session failed (${resp.code})")
            val arr = JSONObject(raw).optJSONArray("messages") ?: JSONArray()
            val out = mutableListOf<AgentMessageUi>()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                out.add(
                    AgentMessageUi(
                        id = m.optString("id"),
                        role = m.optString("role", "assistant"),
                        text = m.optString("text", ""),
                        isVoice = m.optBoolean("is_voice", false),
                        grounding = m.optString("grounding", ""),
                        provider = m.optString("provider", ""),
                        processingMode = m.optString("processing_mode", "local_only"),
                        refs = parseRefs(m.optJSONArray("retrieved_refs")),
                    )
                )
            }
            out
        }
    }

    suspend fun sendMessage(
        serverUrl: String,
        cookie: String,
        sessionId: String,
        text: String,
        isVoice: Boolean = false,
        cloudAiConsent: Boolean = false,
    ): Result<AgentMessageUi> = runCatching {
        val endpoint = if (isVoice) "voice" else "messages"
        val bodyJson = JSONObject()
            .put(if (isVoice) "transcript" else "message", text)
            .put("cloudAiConsent", cloudAiConsent)
            .toString()
        val req = Request.Builder()
            .url("${baseUrl(serverUrl)}/api/v1/agent/sessions/$sessionId/$endpoint")
            .header("Cookie", cookie)
            .header("X-Idempotency-Key", UUID.randomUUID().toString())
            .post(bodyJson.toRequestBody(jsonMedia))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) throw IllegalStateException(JSONObject(raw).optString("error", "Agent error ${resp.code}"))
            val obj = JSONObject(raw)
            val reply = obj.optJSONObject("reply") ?: JSONObject()
            AgentMessageUi(
                id = "msg_${UUID.randomUUID()}",
                role = "assistant",
                text = reply.optString("text", ""),
                isVoice = isVoice,
                grounding = reply.optString("grounding", ""),
                provider = reply.optString("provider", "cloudora-local-v1"),
                processingMode = obj.optString("processingMode", "local_only"),
                refs = parseRefs(obj.optJSONArray("retrievedItems")),
                actions = parseActions(obj.optJSONArray("proposedActions")),
            )
        }
    }

    suspend fun approveOrRejectAction(serverUrl: String, cookie: String, actionId: String, approved: Boolean): Result<AgentActionUi> = runCatching {
        val path = if (approved) "approve" else "reject"
        val body = JSONObject().put("approved", approved).toString()
        val req = Request.Builder()
            .url("${baseUrl(serverUrl)}/api/v1/agent/actions/$actionId/$path")
            .header("Cookie", cookie)
            .post(body.toRequestBody(jsonMedia))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) throw IllegalStateException("Action update failed (${resp.code})")
            val a = JSONObject(raw).getJSONObject("action")
            AgentActionUi(
                id = a.optString("id"),
                toolName = a.optString("tool_name"),
                namespace = a.optString("namespace"),
                status = a.optString("status"),
                requiresApproval = a.optBoolean("requires_approval"),
                error = a.optString("error", ""),
            )
        }
    }

    suspend fun listActions(serverUrl: String, cookie: String): Result<List<AgentActionUi>> = runCatching {
        val req = Request.Builder().url("${baseUrl(serverUrl)}/api/v1/agent/actions").header("Cookie", cookie).get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Actions HTTP ${resp.code}")
            parseActions(JSONObject(resp.body?.string() ?: "{}").optJSONArray("actions"))
        }
    }

    suspend fun searchKnowledge(serverUrl: String, cookie: String, query: String): Result<List<AgentRefUi>> = runCatching {
        val body = JSONObject().put("query", query).toString()
        val req = Request.Builder()
            .url("${baseUrl(serverUrl)}/api/v1/agent/knowledge/search")
            .header("Cookie", cookie)
            .post(body.toRequestBody(jsonMedia))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Knowledge HTTP ${resp.code}")
            parseRefs(JSONObject(resp.body?.string() ?: "{}").optJSONArray("items"))
        }
    }

    suspend fun listMemories(context: Context, serverUrl: String, cookie: String, query: String = ""): Result<List<AgentMemoryUi>> = runCatching {
        val body = JSONObject().put("query", query).toString()
        val req = Request.Builder()
            .url("${baseUrl(serverUrl)}/api/v1/agent/memories/search")
            .header("Cookie", cookie)
            .post(body.toRequestBody(jsonMedia))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Memories HTTP ${resp.code}")
            val arr = JSONObject(resp.body?.string() ?: "{}").optJSONArray("memories") ?: JSONArray()
            val dao = CloudoraDatabase.getInstance(context).personalAgentDao()
            val out = mutableListOf<AgentMemoryUi>()
            val now = System.currentTimeMillis()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val ui = AgentMemoryUi(
                    id = m.optString("id"),
                    category = m.optString("category", "CONVERSATIONAL"),
                    summary = m.optString("encrypted_summary", ""),
                    importance = m.optDouble("importance", 0.5),
                    entityId = m.optString("entity_id", ""),
                )
                out.add(ui)
                dao.upsertMemory(
                    AgentMemoryIndexEntity(
                        id = ui.id,
                        entityId = ui.entityId,
                        entityType = ui.category,
                        relation = m.optString("relation", "related_to"),
                        targetId = m.optString("target_id", ""),
                        encryptedSummary = ui.summary,
                        updatedAtMs = now,
                    )
                )
            }
            out
        }
    }

    suspend fun deleteMemory(serverUrl: String, cookie: String, memoryId: String): Result<Unit> = runCatching {
        val req = Request.Builder()
            .url("${baseUrl(serverUrl)}/api/v1/agent/memories/$memoryId")
            .header("Cookie", cookie)
            .delete()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Delete memory failed (${resp.code})")
        }
    }

    suspend fun listAutomations(serverUrl: String, cookie: String): Result<List<AgentAutomationUi>> = runCatching {
        val req = Request.Builder().url("${baseUrl(serverUrl)}/api/v1/automations").header("Cookie", cookie).get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Automations HTTP ${resp.code}")
            val arr = JSONObject(resp.body?.string() ?: "{}").optJSONArray("automations") ?: JSONArray()
            val out = mutableListOf<AgentAutomationUi>()
            for (i in 0 until arr.length()) {
                val a = arr.optJSONObject(i) ?: continue
                out.add(
                    AgentAutomationUi(
                        id = a.optString("id"),
                        name = a.optString("name"),
                        triggerType = a.optString("trigger_type"),
                        actionName = a.optString("action_name"),
                        status = a.optString("status"),
                    )
                )
            }
            out
        }
    }

    suspend fun createAutomation(serverUrl: String, cookie: String, naturalLanguage: String): Result<AgentAutomationUi> = runCatching {
        val body = JSONObject().put("naturalLanguage", naturalLanguage).toString()
        val req = Request.Builder()
            .url("${baseUrl(serverUrl)}/api/v1/automations")
            .header("Cookie", cookie)
            .post(body.toRequestBody(jsonMedia))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Create automation HTTP ${resp.code}")
            val a = JSONObject(resp.body?.string() ?: "{}").getJSONObject("automation")
            AgentAutomationUi(
                id = a.optString("id"),
                name = a.optString("name"),
                triggerType = a.optString("trigger_type"),
                actionName = a.optString("action_name"),
                status = a.optString("status"),
            )
        }
    }

    suspend fun toggleAutomation(serverUrl: String, cookie: String, id: String, pause: Boolean): Result<Unit> = runCatching {
        val op = if (pause) "pause" else "resume"
        val req = Request.Builder()
            .url("${baseUrl(serverUrl)}/api/v1/automations/$id/$op")
            .header("Cookie", cookie)
            .post("{}".toRequestBody(jsonMedia))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Automation toggle HTTP ${resp.code}")
        }
    }

    suspend fun listPermissions(serverUrl: String, cookie: String): Result<List<AgentPermissionUi>> = runCatching {
        val req = Request.Builder().url("${baseUrl(serverUrl)}/api/v1/agent/permissions").header("Cookie", cookie).get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Permissions HTTP ${resp.code}")
            val arr = JSONObject(resp.body?.string() ?: "{}").optJSONArray("permissions") ?: JSONArray()
            val out = mutableListOf<AgentPermissionUi>()
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                out.add(
                    AgentPermissionUi(
                        id = p.optString("id", p.optString("namespace")),
                        namespace = p.optString("namespace"),
                        allowed = p.optBoolean("allowed", true),
                        requireApproval = p.optBoolean("require_approval", false),
                    )
                )
            }
            out
        }
    }

    suspend fun updatePermission(serverUrl: String, cookie: String, namespace: String, allowed: Boolean, requireApproval: Boolean): Result<Unit> = runCatching {
        val body = JSONObject().put("allowed", allowed).put("requireApproval", requireApproval).toString()
        val req = Request.Builder()
            .url("${baseUrl(serverUrl)}/api/v1/agent/permissions/$namespace")
            .header("Cookie", cookie)
            .put(body.toRequestBody(jsonMedia))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Permission update HTTP ${resp.code}")
        }
    }

    suspend fun listAuditLogs(serverUrl: String, cookie: String): Result<List<AgentAuditUi>> = runCatching {
        val req = Request.Builder().url("${baseUrl(serverUrl)}/api/v1/agent/audit").header("Cookie", cookie).get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Audit HTTP ${resp.code}")
            val arr = JSONObject(resp.body?.string() ?: "{}").optJSONArray("logs") ?: JSONArray()
            val out = mutableListOf<AgentAuditUi>()
            for (i in 0 until arr.length()) {
                val l = arr.optJSONObject(i) ?: continue
                out.add(
                    AgentAuditUi(
                        id = l.optString("id"),
                        eventType = l.optString("event_type"),
                        details = l.optJSONObject("details")?.toString() ?: "{}",
                        createdAt = l.optString("created_at"),
                    )
                )
            }
            out
        }
    }

    private fun parseRefs(arr: JSONArray?): List<AgentRefUi> {
        if (arr == null) return emptyList()
        val out = mutableListOf<AgentRefUi>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                AgentRefUi(
                    id = o.optString("id"),
                    sourceType = o.optString("sourceType", "record"),
                    title = o.optString("title", "Record"),
                    subtitle = o.optString("subtitle", ""),
                )
            )
        }
        return out
    }

    private fun parseActions(arr: JSONArray?): List<AgentActionUi> {
        if (arr == null) return emptyList()
        val out = mutableListOf<AgentActionUi>()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            out.add(
                AgentActionUi(
                    id = a.optString("id"),
                    toolName = a.optString("tool_name"),
                    namespace = a.optString("namespace"),
                    status = a.optString("status"),
                    requiresApproval = a.optBoolean("requires_approval"),
                    error = a.optString("error", ""),
                )
            )
        }
        return out
    }
}
