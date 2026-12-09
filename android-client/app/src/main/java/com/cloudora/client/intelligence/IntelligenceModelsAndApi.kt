package com.cloudora.client.intelligence

import com.cloudora.client.CloudApiClient
import com.cloudora.client.PhotosApi
import com.cloudora.client.RemoteEntryDto
import com.cloudora.client.crypto.E2eeCrypto
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

data class IntelligencePrefsDto(
    val enabled: Boolean = true,
    val dailyBriefingEnabled: Boolean = true,
    val briefingTime: String = "08:00",
    val timezone: String = "UTC",
    val quietHoursEnabled: Boolean = false,
    val quietStart: String = "22:00",
    val quietEnd: String = "07:00",
    val importantAlertsEnabled: Boolean = true,
    val storageWarnPct: Int = 80,
    val storageCriticalPct: Int = 95,
    val memoriesEnabled: Boolean = true,
    val tripsEnabled: Boolean = true,
    val locationGroupingEnabled: Boolean = false,
    val localVisualTaggingEnabled: Boolean = true,
    val onDeviceNlpEnabled: Boolean = true,
    val localOnlySearch: Boolean = false,
    val searchHistoryEnabled: Boolean = true,
    val personalizationEnabled: Boolean = true,
    val activityRetentionDays: Int = 90,
)

data class GuardianProviderDto(
    val provider: String,
    val label: String,
    val mode: String,
    val configured: Boolean,
    val enabled: Boolean,
    val needsReauth: Boolean,
    val usedBytes: Long,
    val budgetBytes: Long,
    val utilizationPct: Int,
    val health: String,
)

data class GuardianRecommendationDto(
    val id: String,
    val severity: String,
    val title: String,
    val detail: String,
    val actionRoute: String,
)

data class GuardianDto(
    val checkedAt: String,
    val overallHealth: String,
    val pendingCount: Int,
    val failedCount: Int,
    val onlineDevices: Int,
    val totalDevices: Int,
    val providers: List<GuardianProviderDto>,
    val recommendations: List<GuardianRecommendationDto>,
)

data class DailyBriefingDto(
    val id: String,
    val dateKey: String,
    val timezone: String,
    val headline: String,
    val bullets: List<String>,
    val suggestionText: String,
    val suggestionRoute: String,
    val generatedAt: String,
)

data class IntelligenceNotificationDto(
    val id: String,
    val type: String,
    val priority: String,
    val title: String,
    val body: String,
    val actionLabel: String,
    val actionRoute: String,
    val status: String,
    val groupCount: Int,
    val createdAt: String,
)

data class ActivityEventDto(
    val id: String,
    val category: String,
    val action: String,
    val provider: String,
    val status: String,
    val itemCount: Int,
    val sizeBytes: Long,
    val occurredAt: String,
)

data class DetectedTripDto(
    val id: String,
    val startDate: String,
    val endDate: String,
    val photoCount: Int,
    val videoCount: Int,
    val totalCount: Int,
    val entryIds: List<String>,
    val encryptedTripMeta: String?,
    val confidence: Double,
    val status: String,
    val title: String = "",
    val destination: String = "",
)

data class PreferenceEntryDto(
    val group: String,
    val key: String,
    val score: Double,
)

data class PreferenceProfileDto(
    val disabled: Boolean,
    val explicitInterests: List<String>,
    val learned: List<PreferenceEntryDto>,
)

data class IntelligenceDashboardDto(
    val disabled: Boolean,
    val briefing: DailyBriefingDto?,
    val notifications: List<IntelligenceNotificationDto>,
    val unreadImportantCount: Int,
    val guardian: GuardianDto?,
    val recentActivity: List<ActivityEventDto>,
    val total7dActivity: Int,
    val recentMedia: List<RemoteEntryDto>,
    val trips: List<DetectedTripDto>,
    val prefs: IntelligencePrefsDto,
)

object IntelligenceApi {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8")

    private fun parsePrefs(o: JSONObject?): IntelligencePrefsDto {
        if (o == null) return IntelligencePrefsDto()
        val bh = o.optInt("briefingHour", 8).coerceIn(0, 23)
        val bm = o.optInt("briefingMinute", 0).coerceIn(0, 59)
        val qs = o.optInt("quietHoursStart", 22).coerceIn(0, 23)
        val qe = o.optInt("quietHoursEnd", 7).coerceIn(0, 23)
        return IntelligencePrefsDto(
            enabled = o.optBoolean("enabled", true),
            dailyBriefingEnabled = o.optBoolean("briefingEnabled", true),
            briefingTime = "%02d:%02d".format(bh, bm),
            timezone = o.optString("timezone", "UTC"),
            quietHoursEnabled = o.optBoolean("quietHoursEnabled", false),
            quietStart = "%02d:00".format(qs),
            quietEnd = "%02d:00".format(qe),
            importantAlertsEnabled = o.optBoolean("importantAlertsEnabled", true),
            storageWarnPct = o.optInt("storageWarnPct", 80),
            storageCriticalPct = o.optInt("storageCriticalPct", 95),
            memoriesEnabled = o.optBoolean("memoriesEnabled", true),
            tripsEnabled = o.optBoolean("tripsEnabled", true),
            locationGroupingEnabled = o.optBoolean("locationGroupingEnabled", false),
            localVisualTaggingEnabled = o.optBoolean("localVisualTaggingEnabled", true),
            onDeviceNlpEnabled = o.optBoolean("onDeviceNlpEnabled", true),
            localOnlySearch = o.optBoolean("localOnlySearch", false),
            searchHistoryEnabled = o.optBoolean("searchHistoryEnabled", true),
            personalizationEnabled = o.optBoolean("personalizationEnabled", true),
            activityRetentionDays = o.optInt("activityRetentionDays", 90),
        )
    }

    internal fun decryptTrip(o: JSONObject): DetectedTripDto {
        val id = o.optString("id", "")
        val encMeta = if (o.isNull("encryptedTripMeta")) null else o.optString("encryptedTripMeta", "")
        var title = ""
        var dest = ""
        val vrk = E2eeCrypto.activeVrk
        if (vrk != null && !encMeta.isNullOrBlank() && id.isNotBlank()) {
            runCatching {
                val plain = E2eeCrypto.decryptMetadata(vrk, encMeta, "trip:$id")
                title = plain.optString("name", "")
                dest = plain.optString("locationLabel", plain.optString("relativePath", ""))
            }
        }
        val entryArr = o.optJSONArray("entryIds") ?: JSONArray()
        val entryIds = buildList {
            for (i in 0 until entryArr.length()) {
                val e = entryArr.optString(i, "")
                if (e.isNotBlank()) add(e)
            }
        }
        val startDate = o.optString("startDate", "")
        if (title.isBlank()) title = "Trip · ${startDate.take(10)}"
        return DetectedTripDto(
            id = id,
            startDate = startDate,
            endDate = o.optString("endDate", ""),
            photoCount = o.optInt("photoCount", 0),
            videoCount = o.optInt("videoCount", 0),
            totalCount = o.optInt("totalCount", entryIds.size),
            entryIds = entryIds,
            encryptedTripMeta = encMeta,
            confidence = o.optDouble("confidence", 0.5),
            status = o.optString("status", "detected"),
            title = title,
            destination = dest,
        )
    }

    private fun parseBriefing(o: JSONObject?): DailyBriefingDto? {
        if (o == null || o.optBoolean("enabled", true).not() || o.optString("headline", "").isBlank()) return null
        val bulletsArr = o.optJSONArray("bullets") ?: JSONArray()
        val bullets = buildList {
            for (i in 0 until bulletsArr.length()) {
                val b = bulletsArr.optString(i, "")
                if (b.isNotBlank()) add(b)
            }
        }
        val sug = o.optJSONObject("suggestion")
        return DailyBriefingDto(
            id = o.optString("id", ""),
            dateKey = o.optString("dateKey", ""),
            timezone = o.optString("timezone", "UTC"),
            headline = o.optString("headline", ""),
            bullets = bullets,
            suggestionText = sug?.optString("label", sug.optString("text", "")) ?: "",
            suggestionRoute = sug?.optString("actionRoute", "memories") ?: "memories",
            generatedAt = o.optString("generatedAt", ""),
        )
    }

    private fun parseGuardian(g: JSONObject?): GuardianDto? {
        if (g == null) return null
        val provArr = g.optJSONArray("providers") ?: JSONArray()
        val providers = buildList {
            for (i in 0 until provArr.length()) {
                val p = provArr.optJSONObject(i) ?: continue
                add(
                    GuardianProviderDto(
                        provider = p.optString("provider", p.optString("id", "")),
                        label = p.optString("label", ""),
                        mode = p.optString("role", p.optString("mode", "")),
                        configured = p.optString("health", "") != "disabled" || p.optBoolean("enabled", false),
                        enabled = p.optBoolean("enabled", false),
                        needsReauth = p.optString("authStatus", "") == "reauth_required" || p.optString("health", "") == "reauth_required",
                        usedBytes = p.optLong("usedBytes", 0L),
                        budgetBytes = p.optLong("limitBytes", p.optLong("budgetBytes", 0L)),
                        utilizationPct = p.optInt("utilizationPct", 0),
                        health = p.optString("health", "healthy"),
                    )
                )
            }
        }
        val findingArr = g.optJSONArray("findings") ?: JSONArray()
        val recArr = g.optJSONArray("recommendations") ?: JSONArray()
        val recs = buildList {
            for (i in 0 until findingArr.length()) {
                val f = findingArr.optJSONObject(i) ?: continue
                add(
                    GuardianRecommendationDto(
                        id = f.optString("dedupKey", "finding_$i"),
                        severity = if (f.optString("priority") == "CRITICAL") "critical" else if (f.optString("priority") == "IMPORTANT") "warning" else "info",
                        title = f.optString("title", ""),
                        detail = f.optString("message", ""),
                        actionRoute = f.optString("actionRoute", "cloud"),
                    )
                )
            }
            for (i in 0 until recArr.length()) {
                val rObj = recArr.optJSONObject(i)
                if (rObj != null) {
                    add(
                        GuardianRecommendationDto(
                            id = rObj.optString("id", "rec_$i"),
                            severity = rObj.optString("severity", "info"),
                            title = rObj.optString("title", "Tip"),
                            detail = rObj.optString("detail", ""),
                            actionRoute = rObj.optString("actionRoute", "cloud"),
                        )
                    )
                } else {
                    val str = recArr.optString(i, "")
                    if (str.isNotBlank()) add(GuardianRecommendationDto("rec_$i", "info", "Recommendation", str, "cloud"))
                }
            }
        }
        val b = g.optJSONObject("backlog")
        val dev = g.optJSONObject("devices")
        return GuardianDto(
            checkedAt = g.optString("evaluatedAt", g.optString("checkedAt", "")),
            overallHealth = g.optString("overallStatus", g.optString("overallHealth", "healthy")),
            pendingCount = b?.optInt("pendingJobs", 0) ?: 0,
            failedCount = b?.optInt("failedJobs", 0) ?: 0,
            onlineDevices = dev?.optInt("online", 0) ?: 0,
            totalDevices = dev?.optInt("total", 0) ?: 0,
            providers = providers,
            recommendations = recs,
        )
    }

    fun getDashboard(serverUrl: String, cookie: String): Result<IntelligenceDashboardDto> = runCatching {
        val base = serverUrl.trimEnd('/')
        val req = Request.Builder().url("$base/api/intelligence/dashboard").header("Cookie", cookie).get().build()
        CloudApiClient.http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Dashboard HTTP ${resp.code}"))
            val notifsArr = j.optJSONArray("notifications") ?: JSONArray()
            val notifs = buildList {
                for (i in 0 until notifsArr.length()) {
                    val n = notifsArr.optJSONObject(i) ?: continue
                    val dismissed = !n.isNull("dismissedAt") && n.optString("dismissedAt", "").isNotBlank()
                    val read = !n.isNull("readAt") && n.optString("readAt", "").isNotBlank()
                    add(
                        IntelligenceNotificationDto(
                            id = n.optString("id", ""),
                            type = n.optString("type", n.optString("category", "")),
                            priority = n.optString("priority", "INFORMATIONAL"),
                            title = n.optString("title", ""),
                            body = n.optString("message", n.optString("body", "")),
                            actionLabel = n.optString("actionLabel", "Review"),
                            actionRoute = n.optString("actionRoute", "intelligence"),
                            status = if (dismissed) "dismissed" else if (read) "acknowledged" else "unread",
                            groupCount = n.optInt("groupCount", 1),
                            createdAt = n.optString("createdAt", ""),
                        )
                    )
                }
            }
            val actArr = j.optJSONArray("recentActivity") ?: JSONArray()
            val activities = buildList {
                for (i in 0 until actArr.length()) {
                    val a = actArr.optJSONObject(i) ?: continue
                    add(
                        ActivityEventDto(
                            id = a.optString("id", ""),
                            category = a.optString("category", ""),
                            action = a.optString("action", ""),
                            provider = a.optString("provider", ""),
                            status = a.optString("status", "ok"),
                            itemCount = a.optInt("count", a.optInt("itemCount", 1)),
                            sizeBytes = a.optLong("sizeBytes", 0L),
                            occurredAt = a.optString("createdAt", a.optString("occurredAt", "")),
                        )
                    )
                }
            }
            val mediaArr = j.optJSONArray("recentMedia") ?: JSONArray()
            val media = buildList {
                for (i in 0 until mediaArr.length()) {
                    PhotosApi.parseEntry(mediaArr.optJSONObject(i))?.let { add(it) }
                }
            }
            val tripsArr = j.optJSONArray("trips") ?: JSONArray()
            val trips = buildList {
                for (i in 0 until tripsArr.length()) {
                    tripsArr.optJSONObject(i)?.let { add(decryptTrip(it)) }
                }
            }
            val byCat = j.optJSONObject("activitySummary")?.optJSONObject("byCategory")
            var total7d = 0
            if (byCat != null) {
                val keys = byCat.keys()
                while (keys.hasNext()) total7d += byCat.optInt(keys.next(), 0)
            }
            IntelligenceDashboardDto(
                disabled = j.optBoolean("enabled", true).not(),
                briefing = parseBriefing(j.optJSONObject("briefing")),
                notifications = notifs,
                unreadImportantCount = notifs.count { it.status == "unread" && it.priority != "INFORMATIONAL" },
                guardian = parseGuardian(j.optJSONObject("guardian")),
                recentActivity = activities,
                total7dActivity = total7d,
                recentMedia = media,
                trips = trips,
                prefs = parsePrefs(j.optJSONObject("prefs")),
            )
        }
    }

    fun getTrips(serverUrl: String, cookie: String): Result<List<DetectedTripDto>> = runCatching {
        val base = serverUrl.trimEnd('/')
        val req = Request.Builder().url("$base/api/intelligence/trips").header("Cookie", cookie).get().build()
        CloudApiClient.http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Trips HTTP ${resp.code}"))
            val arr = j.optJSONArray("trips") ?: JSONArray()
            buildList { for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { add(decryptTrip(it)) } }
        }
    }

    fun syncTrips(serverUrl: String, cookie: String, tripsPayload: JSONArray): Result<List<DetectedTripDto>> = runCatching {
        val base = serverUrl.trimEnd('/')
        val body = JSONObject().put("trips", tripsPayload).toString().toRequestBody(jsonMedia)
        val req = Request.Builder().url("$base/api/intelligence/trips/sync").header("Cookie", cookie).post(body).build()
        CloudApiClient.http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Sync trips HTTP ${resp.code}"))
            val arr = j.optJSONArray("trips") ?: JSONArray()
            buildList { for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { add(decryptTrip(it)) } }
        }
    }

    fun getTripItems(serverUrl: String, cookie: String, tripId: String): Result<Pair<DetectedTripDto, List<RemoteEntryDto>>> = runCatching {
        val base = serverUrl.trimEnd('/')
        val req = Request.Builder().url("$base/api/intelligence/trips/${enc(tripId)}").header("Cookie", cookie).get().build()
        CloudApiClient.http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Trip detail HTTP ${resp.code}"))
            val trip = decryptTrip(j.getJSONObject("trip"))
            val arr = j.optJSONArray("items") ?: JSONArray()
            val items = buildList { for (i in 0 until arr.length()) PhotosApi.parseEntry(arr.optJSONObject(i))?.let { add(it) } }
            trip to items
        }
    }

    fun searchFacets(
        serverUrl: String,
        cookie: String,
        kind: String? = null,
        backupState: String? = null,
        fromDate: String? = null,
        toDate: String? = null,
        year: Int? = null,
        monthDay: String? = null,
        isScreenshot: Boolean = false,
        sortBy: String? = null,
    ): Result<List<RemoteEntryDto>> = runCatching {
        val base = serverUrl.trimEnd('/')
        val params = buildList {
            if (!kind.isNullOrBlank()) add("kind=${enc(kind)}")
            if (!backupState.isNullOrBlank()) add("backupState=${enc(backupState)}")
            if (!fromDate.isNullOrBlank()) add("fromDate=${enc(fromDate)}")
            if (!toDate.isNullOrBlank()) add("toDate=${enc(toDate)}")
            if (year != null) add("year=$year")
            if (!monthDay.isNullOrBlank()) add("monthDay=${enc(monthDay)}")
            if (isScreenshot) add("isScreenshot=true")
            if (!sortBy.isNullOrBlank()) add("sortBy=${enc(sortBy)}")
            add("limit=200")
        }.joinToString("&")
        val req = Request.Builder().url("$base/api/intelligence/search?$params").header("Cookie", cookie).get().build()
        CloudApiClient.http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Search HTTP ${resp.code}"))
            val arr = j.optJSONArray("items") ?: JSONArray()
            buildList { for (i in 0 until arr.length()) PhotosApi.parseEntry(arr.optJSONObject(i))?.let { add(it) } }
        }
    }

    fun interactNotification(serverUrl: String, cookie: String, id: String, action: String): Result<Unit> = runCatching {
        val base = serverUrl.trimEnd('/')
        val body = JSONObject().put("action", action).toString().toRequestBody(jsonMedia)
        val req = Request.Builder().url("$base/api/intelligence/notifications/${enc(id)}/interact").header("Cookie", cookie).post(body).build()
        CloudApiClient.http.newCall(req).execute().close()
    }

    fun getSettings(serverUrl: String, cookie: String): Result<IntelligencePrefsDto> = runCatching {
        val base = serverUrl.trimEnd('/')
        val req = Request.Builder().url("$base/api/intelligence/settings").header("Cookie", cookie).get().build()
        CloudApiClient.http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Settings HTTP ${resp.code}"))
            parsePrefs(j)
        }
    }

    fun updateSettings(serverUrl: String, cookie: String, patch: JSONObject): Result<IntelligencePrefsDto> = runCatching {
        val base = serverUrl.trimEnd('/')
        val req = Request.Builder().url("$base/api/intelligence/settings").header("Cookie", cookie).patch(patch.toString().toRequestBody(jsonMedia)).build()
        CloudApiClient.http.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string() ?: "{}")
            if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Save HTTP ${resp.code}"))
            parsePrefs(j)
        }
    }

    fun getPreferences(serverUrl: String, cookie: String): Result<PreferenceProfileDto> = runCatching {
        val base = serverUrl.trimEnd('/')
        val req = Request.Builder().url("$base/api/intelligence/preferences").header("Cookie", cookie).get().build()
        CloudApiClient.http.newCall(req).execute().use { resp ->
            val p = JSONObject(resp.body?.string() ?: "{}")
            val intArr = p.optJSONArray("explicitInterests") ?: JSONArray()
            val interests = buildList { for (i in 0 until intArr.length()) add(intArr.optString(i)) }
            val learned = buildList {
                for (grp in listOf("categoryWeights", "memoryKindWeights", "albumWeights", "notifMuteFactors")) {
                    val gObj = p.optJSONObject(grp) ?: continue
                    val keys = gObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val row = gObj.optJSONObject(k) ?: continue
                        add(PreferenceEntryDto(grp, k, row.optDouble("score", 0.0)))
                    }
                }
            }
            PreferenceProfileDto(disabled = p.optBoolean("disabled", false), explicitInterests = interests, learned = learned)
        }
    }

    fun resetPreferences(serverUrl: String, cookie: String): Result<Unit> = runCatching {
        val base = serverUrl.trimEnd('/')
        val req = Request.Builder().url("$base/api/intelligence/preferences/reset").header("Cookie", cookie).post("{}".toRequestBody(jsonMedia)).build()
        CloudApiClient.http.newCall(req).execute().close()
    }

    fun wipeAllData(serverUrl: String, cookie: String): Result<Unit> = runCatching {
        val base = serverUrl.trimEnd('/')
        val req = Request.Builder().url("$base/api/intelligence/data").header("Cookie", cookie).delete().build()
        CloudApiClient.http.newCall(req).execute().close()
    }

    fun trackActivity(serverUrl: String, cookie: String, category: String, action: String, itemCount: Int = 1, status: String = "ok") {
        runCatching {
            val base = serverUrl.trimEnd('/')
            val body = JSONObject().apply {
                put("category", category)
                put("action", action)
                put("itemCount", itemCount)
                put("status", status)
            }.toString().toRequestBody(jsonMedia)
            val req = Request.Builder().url("$base/api/intelligence/activity/track").header("Cookie", cookie).post(body).build()
            CloudApiClient.http.newCall(req).execute().close()
        }
    }
}
