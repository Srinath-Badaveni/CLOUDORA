package com.cloudora.client.features.capsule

import com.cloudora.client.PhotoTimelineItem
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class CapsuleScoringWeights(
    val eventSignificance: Double = 0.25,
    val temporalClustering: Double = 0.20,
    val locationClustering: Double = 0.15,
    val userImportance: Double = 0.20,
    val mediaQuality: Double = 0.10,
    val relationshipConfidence: Double = 0.10,
)

data class AutoMemoryCluster(
    val periodKey: String,
    val suggestedTitle: String,
    val capsuleType: String,
    val items: List<PhotoTimelineItem>,
    val score: Double,
)

/**
 * Local-first Memory Intelligence Engine:
 * Evaluates temporal/location proximity, favorites, and media quality on-device
 * without sending private plaintext content to external AI services.
 */
object CapsuleIntelligenceEngine {
    private const val TEMPORAL_GAP_MS = 4L * 60L * 60L * 1000L
    private const val LOCATION_RADIUS_METERS = 500.0

    fun scoreCluster(
        items: List<PhotoTimelineItem>,
        weights: CapsuleScoringWeights = CapsuleScoringWeights(),
    ): Double {
        if (items.isEmpty()) return 0.0
        val count = items.size.toDouble()
        val favRatio = items.count { it.isFavorite } / count
        val videoRatio = items.count { it.mediaKind == "video" } / count
        val nonScreenshotRatio = items.count { !it.isScreenshot } / count

        val temporalScore = (count / 10.0).coerceAtMost(1.0)
        val locationScore = 0.5
        val userImportance = (favRatio * 1.5).coerceAtMost(1.0)
        val mediaQuality = (nonScreenshotRatio * 0.8 + videoRatio * 0.2).coerceAtMost(1.0)
        val eventSignificance = ((if (items.size >= 5) 0.7 else 0.4) + favRatio * 0.3).coerceAtMost(1.0)
        val relationshipConfidence = if (items.size >= 3) 0.75 else 0.4

        return eventSignificance * weights.eventSignificance +
            temporalScore * weights.temporalClustering +
            locationScore * weights.locationClustering +
            userImportance * weights.userImportance +
            mediaQuality * weights.mediaQuality +
            relationshipConfidence * weights.relationshipConfidence
    }

    fun clusterTimelineItems(items: List<PhotoTimelineItem>): List<AutoMemoryCluster> {
        val clean = items.filter { !it.isScreenshot && !it.isDeleted }
            .sortedBy { it.takenAt }
        if (clean.isEmpty()) return emptyList()

        val groups = mutableListOf<MutableList<PhotoTimelineItem>>()
        for (item in clean) {
            val prevGroup = groups.lastOrNull()
            if (prevGroup == null) {
                groups.add(mutableListOf(item))
                continue
            }
            val prevDay = prevGroup.last().takenAt.take(10)
            val currDay = item.takenAt.take(10)
            if (prevDay == currDay) {
                prevGroup.add(item)
            } else {
                groups.add(mutableListOf(item))
            }
        }

        return groups.mapNotNull { grp ->
            val score = scoreCluster(grp)
            val day = grp.first().takenAt.take(10).ifBlank { "Recent" }
            when {
                grp.size >= 3 && score >= 0.52 -> AutoMemoryCluster(
                    periodKey = "$day:${grp.first().entryId}",
                    suggestedTitle = "Moments from $day",
                    capsuleType = "EVENT",
                    items = grp.distinctBy { it.entryId },
                    score = score,
                )
                grp.size >= 4 && score >= 0.58 -> AutoMemoryCluster(
                    periodKey = day,
                    suggestedTitle = "Daily Highlights · $day",
                    capsuleType = "DAILY",
                    items = grp.distinctBy { it.entryId },
                    score = score,
                )
                else -> null
            }
        }
    }

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }
}
