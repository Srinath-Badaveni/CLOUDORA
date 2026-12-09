package com.cloudora.client.intelligence

import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

data class ParsedNlQuery(
    val raw: String,
    val intent: String = "general",
    val kind: String? = null,
    val sortBy: String? = null,
    val fromDate: String? = null,
    val toDate: String? = null,
    val year: Int? = null,
    val monthDay: String? = null,
    val isScreenshot: Boolean = false,
    val isFavorite: Boolean = false,
    val backupState: String? = null,
    val isLastTrip: Boolean = false,
    val locationTerms: List<String> = emptyList(),
    val visualCategories: List<String> = emptyList(),
    val keywords: List<String> = emptyList(),
    val clarificationSuggestions: List<String> = emptyList(),
)

object NlQueryParser {
    private val monthMap = mapOf(
        "january" to 1, "jan" to 1, "february" to 2, "feb" to 2, "march" to 3, "mar" to 3,
        "april" to 4, "apr" to 4, "may" to 5, "june" to 6, "jun" to 6,
        "july" to 7, "jul" to 7, "august" to 8, "aug" to 8, "september" to 9, "sep" to 9, "sept" to 9,
        "october" to 10, "oct" to 10, "november" to 11, "nov" to 11, "december" to 12, "dec" to 12,
    )

    val visualSynonyms = mapOf(
        "beaches" to listOf("beach", "beaches", "coast", "ocean", "sea", "shore"),
        "mountains" to listOf("mountain", "mountains", "hill", "hills", "peak", "trek"),
        "sunsets" to listOf("sunset", "sunsets", "sunrise", "dusk", "golden hour"),
        "buildings" to listOf("building", "buildings", "architecture", "temple", "city", "monument"),
        "nature" to listOf("nature", "forest", "tree", "trees", "garden", "park", "waterfall"),
        "food" to listOf("food", "meal", "dinner", "lunch", "breakfast", "cafe", "restaurant"),
        "vehicles" to listOf("car", "cars", "bike", "train", "flight", "vehicle", "vehicles", "road"),
        "documents" to listOf("receipt", "invoice", "bill", "certificate", "ticket"),
        "screenshots" to listOf("screenshot", "screenshots"),
        "events" to listOf("birthday", "wedding", "party", "festival", "celebration"),
    )

    private val stopWords = setOf(
        "show", "me", "find", "my", "get", "list", "search", "all", "the", "a", "an",
        "from", "on", "in", "at", "of", "for", "to", "with", "during", "that", "have",
        "not", "been", "are", "is", "photos", "photo", "pictures", "picture", "pics",
        "images", "image", "videos", "video", "clips", "files", "file", "documents",
        "document", "docs", "pdfs", "pdf", "taken", "uploaded", "saved", "memories",
        "memory", "largest", "biggest", "heaviest", "recent", "recently", "latest", "new",
        "last", "previous", "this", "day", "year", "month", "week", "yesterday", "today",
        "trip", "trips", "travel", "vacation", "journey", "backed", "up", "unbacked",
        "pending", "favorites", "favorite", "fav", "starred", "particular",
    )

    fun parse(rawInput: String, today: LocalDate = LocalDate.now(ZoneOffset.UTC)): ParsedNlQuery {
        val plan = NlpPipeline.buildPlan(rawInput, today = today)
        val f = plan.filters
        val mappedIntent = when (plan.intent) {
            "trip_search" -> "trip"
            "memory_search" -> "memories"
            "backup_audit" -> "backup_audit"
            "storage_audit" -> "storage_audit"
            else -> "general"
        }
        return ParsedNlQuery(
            raw = plan.rawQuery,
            intent = mappedIntent,
            kind = f.kind,
            sortBy = if (f.sortBy == "relevance") null else f.sortBy,
            fromDate = f.fromDate,
            toDate = f.toDate,
            year = f.year,
            monthDay = f.monthDay,
            isScreenshot = f.isScreenshot,
            isFavorite = f.isFavorite,
            backupState = if (f.backupState == "failed_backup") "unbacked_only" else f.backupState,
            isLastTrip = f.tripSelector == "last",
            locationTerms = f.locationTerms,
            visualCategories = f.visualCategories,
            keywords = f.keywords,
            clarificationSuggestions = plan.clarificationSuggestions,
        )
    }
}
