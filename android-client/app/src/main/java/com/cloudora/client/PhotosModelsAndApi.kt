package com.cloudora.client

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.util.Base64
import com.cloudora.client.crypto.E2eeCrypto
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class ExifExtractResult(
    val takenAt: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val cameraMake: String = "",
    val cameraModel: String = "",
    val gpsLat: Double? = null,
    val gpsLon: Double? = null,
    val locationLabel: String = "",
    val isScreenshot: Boolean = false,
    val blurDataUrl: String = "",
)

data class TimelineMonthBucketDto(
    val year: Int,
    val month: String,
    val count: Int,
    val photoCount: Int,
    val videoCount: Int,
)

data class TimelinePageDto(
    val items: List<RemoteEntryDto>,
    val nextCursor: String?,
    val hasMore: Boolean,
    val total: Int,
)

data class AlbumCollectionDto(
    val id: String,
    val title: String,
    val encryptedTitle: String?,
    val sortOrder: String,
    val isExcludedFromMemories: Boolean,
    val mediaCount: Int,
    val coverItem: RemoteEntryDto?,
    val coverEntryId: String? = null,
)

data class SmartCollectionsDto(
    val allPhotos: Int = 0,
    val favorites: Int = 0,
    val recentlyAdded: Int = 0,
    val videos: Int = 0,
    val screenshots: Int = 0,
    val documents: Int = 0,
    val archived: Int = 0,
    val trash: Int = 0,
)

data class CollectionsOverviewDto(
    val smart: SmartCollectionsDto,
    val albums: List<AlbumCollectionDto>,
)

data class MemoryGroupDto(
    val id: String,
    val kind: String,
    val title: String,
    val subtitle: String,
    val year: Int = 0,
    val yearsAgo: Int = 0,
    val month: String = "",
    val count: Int = 0,
    val photoCount: Int = 0,
    val videoCount: Int = 0,
    val isFavorite: Boolean = false,
    val coverItem: RemoteEntryDto?,
    val items: List<RemoteEntryDto> = emptyList(),
)

data class MemoriesResponseDto(
    val disabled: Boolean,
    val monthDay: String,
    val onThisDay: List<MemoryGroupDto>,
    val monthly: List<MemoryGroupDto>,
    val recentHighlights: List<RemoteEntryDto>,
    val hiddenMemoryIds: List<String> = emptyList(),
    val favoriteMemoryIds: List<String> = emptyList(),
    val excludedDates: List<String> = emptyList(),
    val excludedCollectionIds: List<String> = emptyList(),
    val trips: List<com.cloudora.client.intelligence.DetectedTripDto> = emptyList(),
)

data class YearlyMonthSummaryDto(
    val month: String,
    val monthIndex: Int,
    val photos: Int,
    val videos: Int,
    val total: Int,
    val sampleItems: List<RemoteEntryDto>,
)

data class YearlyHighlightsDto(
    val year: Int,
    val title: String,
    val availableYears: List<Int>,
    val isIncompleteYear: Boolean,
    val totalPhotos: Int,
    val totalVideos: Int,
    val totalItems: Int,
    val uniqueDays: Int,
    val mostActiveMonthLabel: String?,
    val mostActiveMonthCount: Int,
    val mostActiveDayDate: String?,
    val mostActiveDayCount: Int,
    val monthlyDistribution: List<YearlyMonthSummaryDto>,
    val favoriteItems: List<RemoteEntryDto>,
    val highlightItems: List<RemoteEntryDto>,
    val excludedPrivateCount: Int,
)

object PhotosMetadataHelper {
    private val isoUtc = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    fun extractExifAndBlur(context: Context, uri: Uri, fileName: String, isVideo: Boolean): ExifExtractResult {
        val lower = fileName.lowercase(Locale.US)
        val isScreenshot = lower.contains("screenshot") || lower.startsWith("screen_") || lower.startsWith("screencap")
        if (isVideo) {
            return ExifExtractResult(isScreenshot = isScreenshot)
        }
        var takenAt: String? = null
        var make = ""
        var model = ""
        var width = 0
        var height = 0
        var gpsLat: Double? = null
        var gpsLon: Double? = null

        runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                val rawDate = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                    ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
                val offset = exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)
                if (!rawDate.isNullOrBlank()) {
                    val fmt = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US)
                    fmt.timeZone = if (!offset.isNullOrBlank()) TimeZone.getTimeZone("GMT$offset") else TimeZone.getDefault()
                    val parsed = runCatching { fmt.parse(rawDate) }.getOrNull()
                    if (parsed != null && parsed.time > 0L && parsed.time <= System.currentTimeMillis() + 48L * 3600L * 1000L) {
                        takenAt = synchronized(isoUtc) { isoUtc.format(parsed) }
                    }
                }
                make = exif.getAttribute(ExifInterface.TAG_MAKE).orEmpty().trim()
                model = exif.getAttribute(ExifInterface.TAG_MODEL).orEmpty().trim()
                width = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
                height = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
                val latLong = FloatArray(2)
                if (exif.getLatLong(latLong)) {
                    val lat = latLong[0].toDouble()
                    val lon = latLong[1].toDouble()
                    if (lat in -90.0..90.0 && lon in -180.0..180.0 && (lat != 0.0 || lon != 0.0)) {
                        gpsLat = Math.round(lat * 100000.0) / 100000.0
                        gpsLon = Math.round(lon * 100000.0) / 100000.0
                    }
                }
            }
        }

        val blurDataUrl = runCatching {
            val opts = BitmapFactory.Options().apply { inSampleSize = 16 }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val bmp = BitmapFactory.decodeStream(stream, null, opts) ?: return@use ""
                if (width <= 0) width = bmp.width * 16
                if (height <= 0) height = bmp.height * 16
                val scaled = Bitmap.createScaledBitmap(bmp, 20, maxOf(12, (20f * bmp.height / maxOf(1, bmp.width)).toInt()), true)
                val bos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 40, bos)
                if (scaled != bmp) scaled.recycle()
                bmp.recycle()
                "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
            } ?: ""
        }.getOrDefault("")

        val loc = if (gpsLat != null && gpsLon != null) {
            String.format(Locale.US, "%.2f, %.2f", gpsLat, gpsLon)
        } else ""

        return ExifExtractResult(
            takenAt = takenAt,
            width = width,
            height = height,
            cameraMake = make,
            cameraModel = model,
            gpsLat = gpsLat,
            gpsLon = gpsLon,
            locationLabel = loc,
            isScreenshot = isScreenshot,
            blurDataUrl = blurDataUrl,
        )
    }
}

object PhotosCatalogDiskCache {
    fun saveTimelineSnapshot(context: Context, key: String, items: List<RemoteEntryDto>) {
        runCatching {
            val arr = JSONArray()
            for (it in items.take(1500)) {
                arr.put(JSONObject().apply {
                    put("name", it.name)
                    put("relativePath", it.relativePath)
                    put("volumeKey", it.volumeKey)
                    put("size", it.size)
                    put("modifiedAt", it.modifiedAt)
                    put("mimeCategory", it.mimeCategory)
                    put("entryId", it.entryId)
                    put("deviceId", it.deviceId)
                    put("mediaKind", it.mediaKind)
                    put("takenAt", it.takenAt)
                    put("uploadedAt", it.uploadedAt)
                    put("isFavorite", it.isFavorite)
                    put("isArchived", it.isArchived)
                    put("isScreenshot", it.isScreenshot)
                    put("width", it.width)
                    put("height", it.height)
                    put("durationMs", it.durationMs)
                    put("inDrive", it.inDrive)
                    put("inCloudCache", it.inCloudCache)
                    put("hasVideoCache", it.hasVideoCache)
                    put("cloudCacheProvider", it.cloudCacheProvider)
                    put("videoCacheProvider", it.videoCacheProvider)
                    put("encryptionVersion", it.encryptionVersion)
                    put("thumbPackDriveId", it.thumbPackDriveId)
                    put("thumbOffset", it.thumbOffset)
                    put("thumbLength", it.thumbLength)
                    put("vaultId", it.vaultId)
                    put("keyVersion", it.keyVersion)
                    put("vaultKeyVersion", it.vaultKeyVersion)
                })
            }
            val safeKey = key.replace(Regex("[^a-zA-Z0-9_-]"), "_")
            File(context.filesDir, "photos_cache_$safeKey.json").writeText(arr.toString())
        }
    }

    fun loadTimelineSnapshot(context: Context, key: String): List<RemoteEntryDto> {
        return runCatching {
            val safeKey = key.replace(Regex("[^a-zA-Z0-9_-]"), "_")
            val f = File(context.filesDir, "photos_cache_$safeKey.json")
            if (!f.exists()) return@runCatching emptyList()
            val arr = JSONArray(f.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        RemoteEntryDto(
                            name = o.optString("name", "Encrypted file"),
                            relativePath = o.optString("relativePath", ""),
                            volumeKey = o.optString("volumeKey", "internal"),
                            isDir = false,
                            size = o.optLong("size", 0L),
                            modifiedAt = o.optString("modifiedAt", ""),
                            mimeCategory = o.optString("mimeCategory", "image"),
                            entryId = o.optString("entryId", ""),
                            deviceId = o.optString("deviceId", ""),
                            mediaKind = o.optString("mediaKind", "photo"),
                            takenAt = o.optString("takenAt", ""),
                            uploadedAt = o.optString("uploadedAt", ""),
                            isFavorite = o.optBoolean("isFavorite", false),
                            isArchived = o.optBoolean("isArchived", false),
                            isScreenshot = o.optBoolean("isScreenshot", false),
                            width = o.optInt("width", 0),
                            height = o.optInt("height", 0),
                            durationMs = o.optLong("durationMs", 0L),
                            inDrive = o.optBoolean("inDrive", false),
                            inCloudCache = o.optBoolean("inCloudCache", false),
                            hasVideoCache = o.optBoolean("hasVideoCache", false),
                            cloudCacheProvider = o.optString("cloudCacheProvider", ""),
                            videoCacheProvider = o.optString("videoCacheProvider", ""),
                            encryptionVersion = o.optString("encryptionVersion", "e2ee-v3"),
                            thumbPackDriveId = o.optString("thumbPackDriveId", ""),
                            thumbOffset = o.optLong("thumbOffset", 0L),
                            thumbLength = o.optLong("thumbLength", 0L),
                            vaultId = o.optString("vaultId", ""),
                            keyVersion = o.optInt("keyVersion", 1),
                            vaultKeyVersion = o.optInt("vaultKeyVersion", 1),
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun queueOfflineOp(context: Context, op: JSONObject) {
        runCatching {
            val f = File(context.filesDir, "offline_photo_ops.json")
            val arr = if (f.exists()) runCatching { JSONArray(f.readText()) }.getOrDefault(JSONArray()) else JSONArray()
            arr.put(op)
            f.writeText(arr.toString())
        }
    }

    fun flushOfflineOps(context: Context, serverUrl: String, cookie: String) {
        val f = File(context.filesDir, "offline_photo_ops.json")
        if (!f.exists()) return
        val arr = runCatching { JSONArray(f.readText()) }.getOrDefault(JSONArray())
        if (arr.length() == 0) return
        val remaining = JSONArray()
        for (i in 0 until arr.length()) {
            val op = arr.optJSONObject(i) ?: continue
            val ok = when (op.optString("type")) {
                "flag" -> PhotosApi.patchFlags(
                    serverUrl = serverUrl,
                    cookie = cookie,
                    entryId = op.optString("entryId"),
                    isFavorite = if (op.has("isFavorite")) op.optBoolean("isFavorite") else null,
                    isArchived = if (op.has("isArchived")) op.optBoolean("isArchived") else null,
                ).isSuccess
                else -> true
            }
            if (!ok) remaining.put(op)
        }
        if (remaining.length() == 0) f.delete() else f.writeText(remaining.toString())
    }
}

object PhotosApi {
    private val jsonMedia = "application/json".toMediaType()
    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    internal fun parseEntry(o: JSONObject?): RemoteEntryDto? {
        if (o == null) return null
        val entryId = o.optString("entryId", "")
        val encVer = o.optString("encryptionVersion", "legacy")
        val encMeta = o.optString("encryptedMeta", "")
        var name = o.optString("name", "")
        var relPath = o.optString("relativePath", "")
        var mimeCat = o.optString("mimeCategory", o.optString("mediaKind", "image"))
        var modAt = o.optString("modifiedAt", "")
        var takenAt = o.optString("takenAt", "")
        var width = o.optInt("width", 0)
        var height = o.optInt("height", 0)
        var durationMs = o.optLong("durationMs", 0L)
        var cameraMake = ""
        var cameraModel = ""
        var gpsLat: Double? = null
        var gpsLon: Double? = null
        var locLabel = ""
        var blurDataUrl = ""
        var isScreenshot = o.optBoolean("isScreenshot", false)

        val vrk = E2eeCrypto.activeVrk
        if (vrk != null && encMeta.isNotBlank() && entryId.isNotBlank() &&
            encVer in setOf("e2ee-v1", "e2ee-v2", "e2ee-v3")
        ) {
            runCatching {
                val plain = E2eeCrypto.decryptMetadata(vrk, encMeta, entryId)
                if (plain.has("name")) name = plain.optString("name", name)
                if (plain.has("relativePath")) relPath = plain.optString("relativePath", relPath)
                if (plain.has("mimeCategory")) mimeCat = plain.optString("mimeCategory", mimeCat)
                if (plain.has("modifiedAt")) modAt = plain.optString("modifiedAt", modAt)
                if (takenAt.isBlank() && plain.has("takenAt")) takenAt = plain.optString("takenAt", "")
                if (width <= 0 && plain.has("width")) width = plain.optInt("width", 0)
                if (height <= 0 && plain.has("height")) height = plain.optInt("height", 0)
                if (durationMs <= 0L && plain.has("durationMs")) durationMs = plain.optLong("durationMs", 0L)
                cameraMake = plain.optString("cameraMake", "")
                cameraModel = plain.optString("cameraModel", "")
                if (plain.has("gpsLat") && plain.has("gpsLon")) {
                    gpsLat = plain.optDouble("gpsLat")
                    gpsLon = plain.optDouble("gpsLon")
                }
                locLabel = plain.optString("locationLabel", "")
                blurDataUrl = plain.optString("blurDataUrl", "")
                if (plain.optBoolean("isScreenshot", false)) isScreenshot = true
            }
        }
        if (name.isBlank()) name = if (o.optString("mediaKind") == "video") "Encrypted Video" else "Encrypted Photo"
        val rawKind = o.optString("mediaKind", "")
        val resolvedKind = if (rawKind in setOf("photo", "video", "document")) {
            rawKind
        } else {
            val lower = name.lowercase(Locale.US)
            val mc = mimeCat.lowercase(Locale.US)
            when {
                mc == "video" || lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm") || lower.endsWith(".mov") || lower.endsWith(".3gp") || lower.endsWith(".m4v") -> "video"
                mc == "image" || mc == "photo" || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".heic") || lower.endsWith(".heif") -> "photo"
                mc in setOf("pdf", "text", "document") || lower.endsWith(".pdf") || lower.endsWith(".doc") || lower.endsWith(".docx") || lower.endsWith(".txt") -> "document"
                else -> "other"
            }
        }

        return RemoteEntryDto(
            name = name,
            relativePath = relPath,
            volumeKey = o.optString("volumeKey", "internal"),
            isDir = o.optBoolean("isDir", false),
            size = o.optLong("plainSize", o.optLong("size", 0L)),
            modifiedAt = modAt,
            mimeCategory = mimeCat,
            entryId = entryId,
            encryptionVersion = encVer,
            storageBackend = o.optString("storageBackend", "agent"),
            pinnedImportant = o.optBoolean("pinnedImportant", false),
            inDrive = o.optBoolean("inDrive", false),
            inCloudCache = o.optBoolean("inCloudCache", false),
            cloudCacheProvider = o.optString("cloudCacheProvider", ""),
            deviceId = o.optString("deviceId", ""),
            mediaKind = resolvedKind,
            takenAt = takenAt.ifBlank { modAt },
            uploadedAt = o.optString("uploadedAt", modAt),
            isFavorite = o.optBoolean("isFavorite", false),
            isArchived = o.optBoolean("isArchived", false),
            isDeleted = o.optBoolean("isDeleted", false),
            isScreenshot = isScreenshot,
            width = width,
            height = height,
            durationMs = durationMs,
            cameraMake = cameraMake,
            cameraModel = cameraModel,
            gpsLat = gpsLat,
            gpsLon = gpsLon,
            locationLabel = locLabel,
            blurDataUrl = blurDataUrl,
            hasVideoCache = o.optBoolean("hasVideoCache", false),
            videoCacheProvider = o.optString("videoCacheProvider", ""),
            onAgent = o.optBoolean("onAgent", true),
            thumbPackDriveId = if (o.isNull("thumbPackDriveId")) "" else o.optString("thumbPackDriveId", ""),
            thumbOffset = o.optLong("thumbOffset", 0L),
            thumbLength = o.optLong("thumbLength", 0L),
            vaultId = if (o.isNull("vaultId")) "" else o.optString("vaultId", ""),
            keyVersion = o.optInt("keyVersion", 1),
            vaultKeyVersion = o.optInt("vaultKeyVersion", o.optInt("keyVersion", 1)),
        )
    }

    private fun parseEntryArray(arr: JSONArray?): List<RemoteEntryDto> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                parseEntry(arr.optJSONObject(i))?.let { add(it) }
            }
        }
    }

    private fun decryptAlbumTitle(o: JSONObject): String {
        val plain = o.optString("title", "")
        val encTitle = o.optString("encryptedTitle", "")
        val id = o.optString("id", "")
        val vrk = E2eeCrypto.activeVrk
        if (vrk != null && encTitle.isNotBlank() && id.isNotBlank()) {
            val dec = runCatching { E2eeCrypto.decryptMetadata(vrk, encTitle, "album:$id").optString("name", "") }.getOrDefault("")
            if (dec.isNotBlank()) return dec
        }
        return plain.ifBlank { "Album" }
    }

    fun getTimeline(
        serverUrl: String,
        cookie: String,
        cursor: String? = null,
        limit: Int = 60,
        sort: String = "taken_desc",
        kind: String = "media",
        favorite: Boolean = false,
        archived: String = "exclude",
        screenshot: Boolean = false,
        deleted: String = "exclude",
        year: Int? = null,
        month: String? = null,
    ): Result<TimelinePageDto> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val includeUnclassified = kind in setOf("media", "photo", "video")
            val params = buildList {
                add("limit=$limit")
                add("sort=${enc(sort)}")
                add("kind=${enc(kind)}")
                add("archived=${enc(archived)}")
                add("deleted=${enc(deleted)}")
                if (includeUnclassified) add("includeUnclassified=1")
                if (!cursor.isNullOrBlank()) add("cursor=${enc(cursor)}")
                if (favorite) add("favorite=true")
                if (screenshot) add("screenshot=true")
                if (year != null) add("year=$year")
                if (!month.isNullOrBlank()) add("month=${enc(month)}")
            }.joinToString("&")
            val req = Request.Builder()
                .url("$base/api/photos/timeline?$params")
                .header("Cookie", cookie)
                .get()
                .build()
            CloudApiClient.http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string() ?: "{}"
                val j = JSONObject(raw)
                if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Timeline HTTP ${resp.code}"))
                val rawArr = j.optJSONArray("items") ?: JSONArray()
                val parsedAll = parseEntryArray(rawArr)
                val backfill = JSONArray()
                for (i in 0 until rawArr.length()) {
                    val rawObj = rawArr.optJSONObject(i) ?: continue
                    val dto = parsedAll.getOrNull(i) ?: continue
                    val rawMk = rawObj.optString("mediaKind", "other")
                    if ((rawMk.isBlank() || rawMk == "other") && dto.mediaKind in setOf("photo", "video", "document") && dto.entryId.isNotBlank()) {
                        backfill.put(JSONObject().apply {
                            put("entryId", dto.entryId)
                            put("mediaKind", dto.mediaKind)
                            if (dto.takenAt.isNotBlank()) put("takenAt", dto.takenAt)
                            put("isScreenshot", dto.isScreenshot)
                            if (dto.width > 0) put("width", dto.width)
                            if (dto.height > 0) put("height", dto.height)
                            if (dto.durationMs > 0) put("durationMs", dto.durationMs)
                        })
                    }
                }
                if (backfill.length() > 0) {
                    runCatching {
                        val bReq = Request.Builder()
                            .url("$base/api/photos/backfill-kinds")
                            .header("Cookie", cookie)
                            .post(JSONObject().put("updates", backfill).toString().toRequestBody(jsonMedia))
                            .build()
                        CloudApiClient.http.newCall(bReq).execute().close()
                    }
                }
                val finalItems = if (includeUnclassified) {
                    parsedAll.filter { dto ->
                        when (kind) {
                            "photo" -> dto.mediaKind == "photo"
                            "video" -> dto.mediaKind == "video"
                            else -> dto.mediaKind == "photo" || dto.mediaKind == "video"
                        }
                    }
                } else parsedAll
                TimelinePageDto(
                    items = finalItems,
                    nextCursor = if (j.isNull("nextCursor")) null else j.optString("nextCursor", ""),
                    hasMore = j.optBoolean("hasMore", false),
                    total = j.optInt("total", 0),
                )
            }
        }
    }

    fun getTimelineMonths(serverUrl: String, cookie: String): Result<List<TimelineMonthBucketDto>> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val req = Request.Builder()
                .url("$base/api/photos/timeline/months")
                .header("Cookie", cookie)
                .get()
                .build()
            CloudApiClient.http.newCall(req).execute().use { resp ->
                val j = JSONObject(resp.body?.string() ?: "{}")
                if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Months HTTP ${resp.code}"))
                val arr = j.optJSONArray("months") ?: JSONArray()
                buildList {
                    for (i in 0 until arr.length()) {
                        val m = arr.getJSONObject(i)
                        add(TimelineMonthBucketDto(
                            year = m.optInt("year"),
                            month = m.optString("month"),
                            count = m.optInt("count"),
                            photoCount = m.optInt("photoCount"),
                            videoCount = m.optInt("videoCount"),
                        ))
                    }
                }
            }
        }
    }

    fun patchFlags(
        serverUrl: String,
        cookie: String,
        entryId: String,
        isFavorite: Boolean? = null,
        isArchived: Boolean? = null,
    ): Result<Unit> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val body = JSONObject().apply {
                if (isFavorite != null) put("isFavorite", isFavorite)
                if (isArchived != null) put("isArchived", isArchived)
            }
            val req = Request.Builder()
                .url("$base/api/photos/${enc(entryId)}/flags")
                .header("Cookie", cookie)
                .patch(body.toString().toRequestBody(jsonMedia))
                .build()
            CloudApiClient.http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Update flags failed (${resp.code})")
            }
        }
    }

    fun batchFlags(
        serverUrl: String,
        cookie: String,
        entryIds: List<String>,
        isFavorite: Boolean? = null,
        isArchived: Boolean? = null,
        isDeleted: Boolean? = null,
    ): Result<Unit> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val body = JSONObject().apply {
                put("entryIds", JSONArray(entryIds))
                if (isFavorite != null) put("isFavorite", isFavorite)
                if (isArchived != null) put("isArchived", isArchived)
                if (isDeleted != null) put("isDeleted", isDeleted)
            }
            val req = Request.Builder()
                .url("$base/api/photos/batch-flags")
                .header("Cookie", cookie)
                .post(body.toString().toRequestBody(jsonMedia))
                .build()
            CloudApiClient.http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Batch flags failed (${resp.code})")
            }
        }
    }

    fun restoreItems(serverUrl: String, cookie: String, entryIds: List<String>): Result<Unit> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val req = Request.Builder()
                .url("$base/api/photos/restore")
                .header("Cookie", cookie)
                .post(JSONObject().put("entryIds", JSONArray(entryIds)).toString().toRequestBody(jsonMedia))
                .build()
            CloudApiClient.http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Restore failed (${resp.code})")
            }
        }
    }

    fun emptyTrash(serverUrl: String, cookie: String, entryIds: List<String>? = null): Result<Int> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val body = JSONObject().apply {
                if (!entryIds.isNullOrEmpty()) {
                    put("entryIds", JSONArray(entryIds))
                }
            }
            val req = Request.Builder()
                .url("$base/api/photos/trash/empty")
                .header("Cookie", cookie)
                .post(body.toString().toRequestBody(jsonMedia))
                .build()
            CloudApiClient.http.newCall(req).execute().use { resp ->
                val j = JSONObject(resp.body?.string() ?: "{}")
                if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Clear trash failed (${resp.code})"))
                j.optInt("deleted", 0)
            }
        }
    }

    fun getCollections(serverUrl: String, cookie: String): Result<CollectionsOverviewDto> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val req = Request.Builder().url("$base/api/photos/collections").header("Cookie", cookie).get().build()
            CloudApiClient.http.newCall(req).execute().use { resp ->
                val j = JSONObject(resp.body?.string() ?: "{}")
                if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Collections HTTP ${resp.code}"))
                val s = j.optJSONObject("smart") ?: JSONObject()
                val smart = SmartCollectionsDto(
                    allPhotos = s.optInt("allPhotos"),
                    favorites = s.optInt("favorites"),
                    recentlyAdded = s.optInt("recentlyAdded"),
                    videos = s.optInt("videos"),
                    screenshots = s.optInt("screenshots"),
                    documents = s.optInt("documents"),
                    archived = s.optInt("archived"),
                    trash = s.optInt("trash"),
                )
                val arr = j.optJSONArray("albums") ?: JSONArray()
                val albums = buildList {
                    for (i in 0 until arr.length()) {
                        val a = arr.getJSONObject(i)
                        add(AlbumCollectionDto(
                            id = a.optString("id"),
                            title = decryptAlbumTitle(a),
                            encryptedTitle = a.optString("encryptedTitle", ""),
                            sortOrder = a.optString("sortOrder", "taken_desc"),
                            isExcludedFromMemories = a.optBoolean("isExcludedFromMemories", false),
                            mediaCount = a.optInt("mediaCount", 0),
                            coverItem = parseEntry(a.optJSONObject("coverItem")),
                            coverEntryId = a.optString("coverEntryId", ""),
                        ))
                    }
                }
                CollectionsOverviewDto(smart, albums)
            }
        }
    }

    fun createCollection(serverUrl: String, cookie: String, title: String): Result<AlbumCollectionDto> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val req = Request.Builder()
                .url("$base/api/photos/collections")
                .header("Cookie", cookie)
                .post(JSONObject().put("title", title).toString().toRequestBody(jsonMedia))
                .build()
            CloudApiClient.http.newCall(req).execute().use { resp ->
                val j = JSONObject(resp.body?.string() ?: "{}")
                if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Create album failed"))
                val a = j.getJSONObject("album")
                AlbumCollectionDto(
                    id = a.optString("id"),
                    title = decryptAlbumTitle(a),
                    encryptedTitle = null,
                    sortOrder = a.optString("sortOrder", "taken_desc"),
                    isExcludedFromMemories = false,
                    mediaCount = 0,
                    coverItem = null,
                )
            }
        }
    }

    fun updateCollection(
        serverUrl: String,
        cookie: String,
        albumId: String,
        title: String? = null,
        coverEntryId: String? = null,
        sortOrder: String? = null,
        isExcludedFromMemories: Boolean? = null,
    ): Result<Unit> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val body = JSONObject().apply {
                if (title != null) put("title", title)
                if (coverEntryId != null) put("coverEntryId", coverEntryId)
                if (sortOrder != null) put("sortOrder", sortOrder)
                if (isExcludedFromMemories != null) put("isExcludedFromMemories", isExcludedFromMemories)
            }
            val req = Request.Builder()
                .url("$base/api/photos/collections/${enc(albumId)}")
                .header("Cookie", cookie)
                .patch(body.toString().toRequestBody(jsonMedia))
                .build()
            CloudApiClient.http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Update album failed (${resp.code})")
            }
        }
    }

    fun deleteCollection(serverUrl: String, cookie: String, albumId: String): Result<Unit> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val req = Request.Builder()
                .url("$base/api/photos/collections/${enc(albumId)}")
                .header("Cookie", cookie)
                .delete()
                .build()
            CloudApiClient.http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Delete album failed (${resp.code})")
            }
        }
    }

    fun getCollectionItems(serverUrl: String, cookie: String, albumId: String, sort: String? = null): Result<List<RemoteEntryDto>> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val url = "$base/api/photos/collections/${enc(albumId)}/items" + (if (!sort.isNullOrBlank()) "?sort=${enc(sort)}" else "")
            val req = Request.Builder().url(url).header("Cookie", cookie).get().build()
            CloudApiClient.http.newCall(req).execute().use { resp ->
                val j = JSONObject(resp.body?.string() ?: "{}")
                if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Album items failed"))
                parseEntryArray(j.optJSONArray("items"))
            }
        }
    }

    fun addCollectionItems(serverUrl: String, cookie: String, albumId: String, items: List<RemoteEntryDto>): Result<Unit> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val arr = JSONArray().apply {
                for (it in items) {
                    put(JSONObject().apply {
                        put("entryId", it.entryId)
                        put("deviceId", it.deviceId)
                        put("volumeKey", it.volumeKey)
                    })
                }
            }
            val req = Request.Builder()
                .url("$base/api/photos/collections/${enc(albumId)}/items")
                .header("Cookie", cookie)
                .post(JSONObject().put("items", arr).toString().toRequestBody(jsonMedia))
                .build()
            CloudApiClient.http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Add to album failed (${resp.code})")
            }
        }
    }

    fun removeCollectionItems(serverUrl: String, cookie: String, albumId: String, entryIds: List<String>): Result<Unit> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val req = Request.Builder()
                .url("$base/api/photos/collections/${enc(albumId)}/items")
                .header("Cookie", cookie)
                .delete(JSONObject().put("entryIds", JSONArray(entryIds)).toString().toRequestBody(jsonMedia))
                .build()
            CloudApiClient.http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Remove from album failed (${resp.code})")
            }
        }
    }

    fun getMemories(serverUrl: String, cookie: String, forceRefresh: Boolean = false): Result<MemoriesResponseDto> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val req = if (forceRefresh) {
                Request.Builder().url("$base/api/photos/memories/refresh").header("Cookie", cookie).post("{}".toRequestBody(jsonMedia)).build()
            } else {
                Request.Builder().url("$base/api/photos/memories").header("Cookie", cookie).get().build()
            }
            CloudApiClient.http.newCall(req).execute().use { resp ->
                val j = JSONObject(resp.body?.string() ?: "{}")
                if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Memories failed"))
                val parseGroup = { arr: JSONArray?, itemsProp: String ->
                    buildList {
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val g = arr.getJSONObject(i)
                                add(MemoryGroupDto(
                                    id = g.optString("id"),
                                    kind = g.optString("kind"),
                                    title = g.optString("title"),
                                    subtitle = g.optString("subtitle", ""),
                                    year = g.optInt("year"),
                                    yearsAgo = g.optInt("yearsAgo"),
                                    month = g.optString("month", ""),
                                    count = g.optInt("count", g.optInt("totalCount", 0)),
                                    photoCount = g.optInt("photoCount", 0),
                                    videoCount = g.optInt("videoCount", 0),
                                    isFavorite = g.optBoolean("isFavorite", false),
                                    coverItem = parseEntry(g.optJSONObject("coverItem")),
                                    items = parseEntryArray(g.optJSONArray(itemsProp)),
                                ))
                            }
                        }
                    }
                }
                val p = j.optJSONObject("prefs") ?: JSONObject()
                val toStrList = { k: String ->
                    val a = p.optJSONArray(k) ?: JSONArray()
                    buildList { for (i in 0 until a.length()) add(a.optString(i)) }
                }
                val tripsArr = j.optJSONArray("trips") ?: JSONArray()
                val parsedTrips = buildList {
                    for (i in 0 until tripsArr.length()) {
                        tripsArr.optJSONObject(i)?.let { add(com.cloudora.client.intelligence.IntelligenceApi.decryptTrip(it)) }
                    }
                }
                MemoriesResponseDto(
                    disabled = j.optBoolean("disabled", false),
                    monthDay = j.optString("monthDay", ""),
                    onThisDay = parseGroup(j.optJSONArray("onThisDay"), "items"),
                    monthly = parseGroup(j.optJSONArray("monthly"), "sampleItems"),
                    recentHighlights = parseEntryArray(j.optJSONArray("recentHighlights")),
                    hiddenMemoryIds = toStrList("hiddenMemoryIds"),
                    favoriteMemoryIds = toStrList("favoriteMemoryIds"),
                    excludedDates = toStrList("excludedDates"),
                    excludedCollectionIds = toStrList("excludedCollectionIds"),
                    trips = parsedTrips,
                )
            }
        }
    }

    fun updateMemoryPrefs(
        serverUrl: String,
        cookie: String,
        disabled: Boolean? = null,
        hideMemoryId: String? = null,
        favoriteMemoryId: String? = null,
        unfavoriteMemoryId: String? = null,
    ): Result<Unit> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val body = JSONObject().apply {
                if (disabled != null) put("disabled", disabled)
                if (hideMemoryId != null) put("hideMemoryId", hideMemoryId)
                if (favoriteMemoryId != null) put("favoriteMemoryId", favoriteMemoryId)
                if (unfavoriteMemoryId != null) put("unfavoriteMemoryId", unfavoriteMemoryId)
            }
            val req = Request.Builder()
                .url("$base/api/photos/memories/prefs")
                .header("Cookie", cookie)
                .patch(body.toString().toRequestBody(jsonMedia))
                .build()
            CloudApiClient.http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Memory prefs failed (${resp.code})")
            }
        }
    }

    fun getYearlyHighlights(serverUrl: String, cookie: String, year: Int, refresh: Boolean = false): Result<YearlyHighlightsDto> {
        val base = serverUrl.trim().trimEnd('/')
        return runCatching {
            val req = Request.Builder()
                .url("$base/api/photos/highlights/$year" + (if (refresh) "?refresh=true" else ""))
                .header("Cookie", cookie)
                .get()
                .build()
            CloudApiClient.http.newCall(req).execute().use { resp ->
                val j = JSONObject(resp.body?.string() ?: "{}")
                if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Highlights failed"))
                val yrsArr = j.optJSONArray("availableYears") ?: JSONArray()
                val availableYears = buildList { for (i in 0 until yrsArr.length()) add(yrsArr.optInt(i)) }
                val mArr = j.optJSONArray("monthlyDistribution") ?: JSONArray()
                val dist = buildList {
                    for (i in 0 until mArr.length()) {
                        val b = mArr.getJSONObject(i)
                        add(YearlyMonthSummaryDto(
                            month = b.optString("month"),
                            monthIndex = b.optInt("monthIndex"),
                            photos = b.optInt("photos"),
                            videos = b.optInt("videos"),
                            total = b.optInt("total"),
                            sampleItems = parseEntryArray(b.optJSONArray("sampleItems")),
                        ))
                    }
                }
                val am = j.optJSONObject("mostActiveMonth")
                val ad = j.optJSONObject("mostActiveDay")
                YearlyHighlightsDto(
                    year = j.optInt("year", year),
                    title = j.optString("title", "$year — Your Year in Cloudora"),
                    availableYears = availableYears,
                    isIncompleteYear = j.optBoolean("isIncompleteYear", false),
                    totalPhotos = j.optInt("totalPhotos", 0),
                    totalVideos = j.optInt("totalVideos", 0),
                    totalItems = j.optInt("totalItems", 0),
                    uniqueDays = j.optInt("uniqueDays", 0),
                    mostActiveMonthLabel = am?.optString("month"),
                    mostActiveMonthCount = am?.optInt("total", 0) ?: 0,
                    mostActiveDayDate = ad?.optString("date"),
                    mostActiveDayCount = ad?.optInt("count", 0) ?: 0,
                    monthlyDistribution = dist,
                    favoriteItems = parseEntryArray(j.optJSONArray("favoriteItems")),
                    highlightItems = parseEntryArray(j.optJSONArray("highlightItems")),
                    excludedPrivateCount = j.optInt("excludedPrivateCount", 0),
                )
            }
        }
    }
}
