package com.cloudora.client.intelligence

import com.cloudora.client.RemoteEntryDto
import com.cloudora.client.crypto.E2eeCrypto
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import kotlin.math.*

object LocalTripDetector {
    private const val DAY_MS = 86_400_000L

    private fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2.0) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2.0)
        return r * 2.0 * atan2(sqrt(a), sqrt(1.0 - a))
    }

    private fun parseTs(iso: String): Long? =
        runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull()

    fun detectAndBuildSyncPayload(
        entries: List<RemoteEntryDto>,
        useLocation: Boolean = false,
    ): JSONArray {
        val media = entries
            .filter { !it.isDir && (it.mediaKind == "photo" || it.mediaKind == "video") }
            .mapNotNull { e ->
                val ts = parseTs(e.takenAt.ifBlank { e.modifiedAt }) ?: return@mapNotNull null
                e to ts
            }
            .sortedBy { it.second }

        val out = JSONArray()
        if (media.size < 4) return out

        val geotagged = if (useLocation) media.filter { it.first.gpsLat != null && it.first.gpsLon != null } else emptyList()
        val homeLatLon = if (geotagged.size >= 5) {
            val lats = geotagged.mapNotNull { it.first.gpsLat }.sorted()
            val lons = geotagged.mapNotNull { it.first.gpsLon }.sorted()
            lats[lats.size / 2] to lons[lons.size / 2]
        } else null

        val clusters = mutableListOf<MutableList<Pair<RemoteEntryDto, Long>>>()
        var current = mutableListOf<Pair<RemoteEntryDto, Long>>()

        for (item in media) {
            if (current.isEmpty()) {
                current.add(item)
                continue
            }
            val prev = current.last()
            val gapHours = (item.second - prev.second) / 3_600_000.0
            var geoJump = false
            if (useLocation &&
                item.first.gpsLat != null && item.first.gpsLon != null &&
                prev.first.gpsLat != null && prev.first.gpsLon != null
            ) {
                if (haversineKm(prev.first.gpsLat!!, prev.first.gpsLon!!, item.first.gpsLat!!, item.first.gpsLon!!) > 65.0) {
                    geoJump = true
                }
            }
            if (gapHours > 36.0 || geoJump) {
                clusters.add(current)
                current = mutableListOf(item)
            } else {
                current.add(item)
            }
        }
        if (current.isNotEmpty()) clusters.add(current)

        val vrk = E2eeCrypto.activeVrk
        for (idx in clusters.indices) {
            val cluster = clusters[idx]
            val startTs = cluster.first().second
            val endTs = cluster.last().second
            val spanDays = (endTs - startTs).toDouble() / DAY_MS
            val prevEnd = if (idx > 0) clusters[idx - 1].last().second else 0L
            val nextStart = if (idx + 1 < clusters.size) clusters[idx + 1].first().second else Long.MAX_VALUE
            val isolatedGapHours = minOf(
                if (prevEnd > 0L) (startTs - prevEnd) / 3_600_000.0 else 72.0,
                if (nextStart < Long.MAX_VALUE) (nextStart - endTs) / 3_600_000.0 else 72.0
            )
            val awayFromHome = if (useLocation && homeLatLon != null) {
                cluster.count { (e, _) ->
                    e.gpsLat != null && e.gpsLon != null &&
                        haversineKm(homeLatLon.first, homeLatLon.second, e.gpsLat!!, e.gpsLon!!) >= 35.0
                }
            } else 0

            val qualifiesGeo = awayFromHome >= 3 && cluster.size >= 4
            val qualifiesTime = cluster.size >= 6 && isolatedGapHours >= 24.0 && (spanDays >= 1.0 || cluster.size >= 12)
            if (!qualifiesGeo && !qualifiesTime) continue

            val entryIds = cluster.map { it.first.entryId }.filter { it.isNotBlank() }
            if (entryIds.isEmpty()) continue

            val startIso = Instant.ofEpochMilli(startTs).toString()
            val endIso = Instant.ofEpochMilli(endTs).toString()
            val tripId = "trip_${startIso.take(10)}_${endIso.take(10)}_${entryIds.first().take(8)}"
            val destination = if (useLocation) {
                cluster.mapNotNull { it.first.locationLabel.takeIf { s -> s.isNotBlank() } }
                    .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: ""
            } else ""
            val title = if (destination.isNotBlank()) "Trip to $destination" else "Trip · ${startIso.take(10)} – ${endIso.take(10)}"

            val encMeta = if (vrk != null) {
                runCatching {
                    val extra = if (destination.isNotBlank()) JSONObject().put("locationLabel", destination) else null
                    E2eeCrypto.encryptMetadata(
                        vrk = vrk,
                        name = title,
                        relativePath = destination,
                        parentPath = "/trips",
                        mimeCategory = "trip",
                        size = entryIds.size.toLong(),
                        modifiedAtIso = endIso,
                        entryId = "trip:$tripId",
                        extraMeta = extra,
                    )
                }.getOrNull()
            } else null

            val cover = cluster.firstOrNull { it.first.isFavorite }?.first ?: cluster.first().first
            out.put(JSONObject().apply {
                put("id", tripId)
                put("startDate", startIso)
                put("endDate", endIso)
                put("photoCount", cluster.count { it.first.mediaKind != "video" })
                put("videoCount", cluster.count { it.first.mediaKind == "video" })
                put("totalCount", entryIds.size)
                put("entryIds", JSONArray(entryIds))
                if (!encMeta.isNullOrBlank()) put("encryptedTripMeta", encMeta)
                put("confidence", minOf(0.96, (if (qualifiesGeo) 0.65 else 0.48) + minOf(0.28, cluster.size * 0.015)))
                put("coverEntryId", cover.entryId)
                put("coverDeviceId", cover.deviceId)
            })
        }
        return out
    }
}
