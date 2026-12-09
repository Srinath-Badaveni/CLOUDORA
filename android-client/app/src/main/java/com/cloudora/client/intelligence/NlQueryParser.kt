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
        val raw = rawInput.trim()
        val lower = raw.lowercase(Locale.US).replace(Regex("[?!.,]+"), " ").replace(Regex("\\s+"), " ").trim()
        if (lower.isEmpty()) return ParsedNlQuery(raw = raw)

        var intent = "general"
        var kind: String? = null
        var sortBy: String? = null
        var fromDate: String? = null
        var toDate: String? = null
        var year: Int? = null
        var monthDay: String? = null
        var isScreenshot = false
        var isFavorite = false
        var backupState: String? = null
        var isLastTrip = false

        when {
            Regex("\\b(photos?|pictures?|pics?|images?|selfies?|snapshots?)\\b").containsMatchIn(lower) -> kind = "photo"
            Regex("\\b(videos?|clips?|movies?|recordings?)\\b").containsMatchIn(lower) -> kind = "video"
            Regex("\\b(documents?|docs?|pdfs?|notes?|receipts?|invoices?)\\b").containsMatchIn(lower) -> kind = "document"
        }

        if (Regex("\\bscreenshots?\\b").containsMatchIn(lower)) {
            isScreenshot = true
            if (kind == null) kind = "photo"
        }
        if (Regex("\\b(favorites?|favourite|starred)\\b").containsMatchIn(lower)) isFavorite = true

        if (Regex("\\b(not backed up|unbacked|not been backed up|without backup|pending backup)\\b").containsMatchIn(lower)) {
            backupState = "unbacked_only"
            intent = "backup_audit"
        } else if (Regex("\\balready backed up|backed up\\b").containsMatchIn(lower)) {
            backupState = "backed_up"
        }

        if (Regex("\\b(largest|biggest|heaviest|huge)\\b").containsMatchIn(lower)) {
            sortBy = "size_desc"
            if (intent == "general") intent = "storage_audit"
        } else if (Regex("\\b(recently uploaded|uploaded recently|just uploaded|latest uploads?)\\b").containsMatchIn(lower)) {
            sortBy = "uploaded_desc"
            fromDate = today.minusDays(14).toString()
            toDate = today.toString()
        } else if (Regex("\\b(oldest|earliest|first)\\b").containsMatchIn(lower)) {
            sortBy = "taken_asc"
        }

        val mmDd = "%02d-%02d".format(Locale.US, today.monthValue, today.dayOfMonth)
        when {
            Regex("\\bon this day|this day\\b").containsMatchIn(lower) -> {
                monthDay = mmDd
                intent = "memories"
                if (lower.contains("last year")) {
                    year = today.year - 1
                    val d = today.minusYears(1).toString()
                    fromDate = d
                    toDate = d
                }
            }
            Regex("\\btoday\\b").containsMatchIn(lower) -> {
                fromDate = today.toString()
                toDate = today.toString()
            }
            Regex("\\byesterday\\b").containsMatchIn(lower) -> {
                val y = today.minusDays(1).toString()
                fromDate = y
                toDate = y
            }
            Regex("\\b(last month|previous month)\\b").containsMatchIn(lower) -> {
                val lm = today.minusMonths(1)
                fromDate = lm.withDayOfMonth(1).toString()
                toDate = lm.withDayOfMonth(lm.lengthOfMonth()).toString()
            }
            Regex("\\b(previous week|last week|past week)\\b").containsMatchIn(lower) -> {
                fromDate = today.minusDays(7).toString()
                toDate = today.toString()
                if (lower.contains("uploaded") && sortBy == null) sortBy = "uploaded_desc"
            }
            Regex("\\blast year\\b").containsMatchIn(lower) -> {
                year = today.year - 1
                fromDate = "$year-01-01"
                toDate = "$year-12-31"
            }
        }

        val ymMatch = Regex("\\b(20\\d{2}|19\\d{2})-(0[1-9]|1[0-2])\\b").find(lower)
        if (ymMatch != null) {
            val y = ymMatch.groupValues[1].toInt()
            val m = ymMatch.groupValues[2].toInt()
            val start = LocalDate.of(y, m, 1)
            year = y
            fromDate = start.toString()
            toDate = start.withDayOfMonth(start.lengthOfMonth()).toString()
        } else {
            val yMatch = Regex("\\b(20\\d{2}|19\\d{2})\\b").find(lower)
            if (yMatch != null && year == null) {
                year = yMatch.groupValues[1].toInt()
                if (fromDate == null) fromDate = "$year-01-01"
                if (toDate == null) toDate = "$year-12-31"
            }
            for ((mName, mNum) in monthMap) {
                if (Regex("\\b$mName\\b").containsMatchIn(lower)) {
                    val y = year ?: today.year
                    val start = LocalDate.of(y, mNum, 1)
                    year = y
                    fromDate = start.toString()
                    toDate = start.withDayOfMonth(start.lengthOfMonth()).toString()
                    break
                }
            }
        }

        if (Regex("\\b(trips?|travel|vacation|holiday|journey)\\b").containsMatchIn(lower)) {
            intent = "trip"
            if (Regex("\\b(last|latest|recent|previous)\\b").containsMatchIn(lower)) isLastTrip = true
        } else if (Regex("\\bmemories?\\b").containsMatchIn(lower) && intent == "general") {
            intent = "memories"
        }

        val visualCats = buildList {
            for ((cat, syns) in visualSynonyms) {
                if (syns.any { s -> Regex("\\b${Regex.escape(s)}\\b").containsMatchIn(lower) }) add(cat)
            }
        }

        val locTerms = mutableListOf<String>()
        Regex("\\b(?:in|from|at|to)\\s+([a-z][a-z0-9-]{2,24})\\b").find(lower)?.groupValues?.getOrNull(1)?.let { term ->
            if (term !in stopWords && term !in monthMap) locTerms.add(term)
        }
        Regex("\\bmy\\s+([a-z][a-z0-9-]{2,24})\\s+(?:photos?|pictures?|pics?|videos?|trip|memories)\\b")
            .find(lower)?.groupValues?.getOrNull(1)?.let { term ->
                if (term !in stopWords && term !in locTerms) locTerms.add(term)
            }

        val keywords = lower.split(" ").filter { tok ->
            tok.isNotBlank() && tok !in stopWords && tok !in monthMap && !Regex("^(20\\d{2}|19\\d{2})(-\\d{2})?$").matches(tok)
        }.distinct()

        val clarifications = if (
            intent == "general" && fromDate == null && year == null && backupState == null &&
            sortBy == null && !isScreenshot && !isFavorite && visualCats.isEmpty() && locTerms.isEmpty() && keywords.isEmpty()
        ) {
            listOf(
                "Show me photos from my last trip",
                "Show photos that have not been backed up",
                "Show my largest videos",
                "Find recently uploaded files",
            )
        } else emptyList()

        return ParsedNlQuery(
            raw = raw,
            intent = intent,
            kind = kind,
            sortBy = sortBy,
            fromDate = fromDate,
            toDate = toDate,
            year = year,
            monthDay = monthDay,
            isScreenshot = isScreenshot,
            isFavorite = isFavorite,
            backupState = backupState,
            isLastTrip = isLastTrip,
            locationTerms = locTerms,
            visualCategories = visualCats,
            keywords = keywords,
            clarificationSuggestions = clarifications,
        )
    }
}
