package com.cloudora.client.intelligence

import com.cloudora.client.RemoteEntryDto
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

data class SearchFilters(
    val kind: String? = null,
    val excludedKinds: List<String> = emptyList(),
    val excludeScreenshots: Boolean = false,
    val isScreenshot: Boolean = false,
    val isFavorite: Boolean = false,
    val backupState: String? = null,
    val providerHint: String? = null,
    val fromDate: String? = null,
    val toDate: String? = null,
    val year: Int? = null,
    val monthDay: String? = null,
    val minSizeBytes: Long? = null,
    val orientation: String? = null,
    val tripSelector: String? = null,
    val locationTerms: List<String> = emptyList(),
    val visualCategories: List<String> = emptyList(),
    val excludedVisualCategories: List<String> = emptyList(),
    val keywords: List<String> = emptyList(),
    val sortBy: String = "relevance",
)

data class SearchPlan(
    val rawQuery: String,
    val normalizedQuery: String,
    val correctedQuery: String,
    val corrections: List<Pair<String, String>>,
    val intent: String,
    val filters: SearchFilters,
    val confidenceScore: Double,
    val confidenceLevel: String,
    val outcome: String,
    val assumptions: List<String>,
    val explanation: List<String>,
    val clarificationSuggestions: List<String>,
    val usedFollowUpContext: Boolean,
    val usedMlRuntime: Boolean,
    val inferenceMs: Double,
)

data class ConversationTurn(
    val rawQuery: String,
    val intent: String,
    val filters: SearchFilters,
)

data class SearchSessionContext(
    val turns: List<ConversationTurn> = emptyList(),
) {
    fun push(rawQuery: String, intent: String, filters: SearchFilters): SearchSessionContext =
        copy(turns = (turns + ConversationTurn(rawQuery, intent, filters)).takeLast(10))

    fun undo(): SearchSessionContext =
        if (turns.isEmpty()) this else copy(turns = turns.dropLast(1))
}

object NlpPipeline {
    private val abbreviations = mapOf(
        "pic" to "photo", "pics" to "photos", "img" to "photo", "imgs" to "photos",
        "vid" to "video", "vids" to "videos", "mov" to "video",
        "doc" to "document", "docs" to "documents", "ss" to "screenshot", "scr" to "screenshot",
        "fav" to "favorite", "favs" to "favorites", "unbacked" to "not backed up",
        "yday" to "yesterday", "prev" to "previous", "vacay" to "vacation", "bday" to "birthday",
    )

    private val monthMap = mapOf(
        "january" to 1, "jan" to 1, "february" to 2, "feb" to 2, "march" to 3, "mar" to 3,
        "april" to 4, "apr" to 4, "may" to 5, "june" to 6, "jun" to 6,
        "july" to 7, "jul" to 7, "august" to 8, "aug" to 8,
        "september" to 9, "sep" to 9, "sept" to 9, "october" to 10, "oct" to 10,
        "november" to 11, "nov" to 11, "december" to 12, "dec" to 12,
    )

    private val knownVocab = (listOf(
        "photos", "photo", "pictures", "picture", "videos", "video", "documents", "document",
        "screenshots", "screenshot", "favorites", "favorite", "trip", "trips", "vacation",
        "journey", "travel", "memories", "memory", "yesterday", "today", "weekend", "month",
        "week", "year", "last", "previous", "oldest", "latest", "recent", "recently",
        "largest", "biggest", "larger", "smaller", "greater", "over", "more", "than",
        "backed", "uploaded", "excluding", "exclude", "except", "without",
        "landscape", "portrait", "summer", "winter", "failed", "pending",
        "gdrive", "drive", "tigris", "dbbyte", "filebase", "backblaze",
    ) + monthMap.keys + NlQueryParser.visualSynonyms.values.flatten()).distinct()

    private val stopWords = setOf(
        "show", "me", "find", "my", "get", "list", "search", "open", "where", "all", "the", "a", "an",
        "from", "on", "in", "at", "of", "for", "to", "with", "during", "that", "have", "not", "been",
        "are", "is", "i", "took", "photos", "photo", "pictures", "picture", "pics", "images", "image",
        "videos", "video", "clips", "files", "file", "documents", "document", "pdfs", "pdf", "taken",
        "uploaded", "saved", "memories", "memory", "largest", "biggest", "heaviest", "large", "big",
        "recent", "recently", "latest", "new", "last", "previous", "oldest", "this", "day", "year",
        "month", "week", "weekend", "yesterday", "today", "trip", "trips", "travel", "vacation",
        "journey", "backed", "up", "unbacked", "pending", "favorites", "favorite", "starred",
        "particular", "only", "just", "now", "sort", "by", "first", "excluding", "exclude", "except",
        "without", "larger", "than", "mb", "gb", "before", "after", "between", "and", "stored",
        "waiting", "failed", "summer", "landscape", "portrait", "one",
    )

    private fun boundedLevenshtein(a: String, b: String, maxDist: Int = 2): Int {
        if (a == b) return 0
        if (kotlin.math.abs(a.length - b.length) > maxDist) return maxDist + 1
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            var rowMin = curr[0]
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
                if (curr[j] < rowMin) rowMin = curr[j]
            }
            if (rowMin > maxDist) return maxDist + 1
            curr.copyInto(prev)
        }
        return prev[b.length]
    }

    fun normalizeAndCorrect(raw: String): Triple<String, String, List<Pair<String, String>>> {
        val norm = raw.trim().lowercase(Locale.US).replace(Regex("[?!.,;]+"), " ").replace(Regex("\\s+"), " ").trim()
        if (norm.isEmpty()) return Triple("", "", emptyList())
        val corrections = mutableListOf<Pair<String, String>>()
        val corrected = norm.split(" ").map { tok ->
            abbreviations[tok]?.let { rep ->
                corrections.add(tok to rep)
                return@map rep
            }
            if (tok.length < 4 || tok.first().isDigit() || tok in knownVocab) return@map tok
            val maxAllowed = if (tok.length >= 6) 2 else 1
            var best = ""
            var bestDist = maxAllowed + 1
            for (cand in knownVocab) {
                if (cand.first() != tok.first()) continue
                val d = boundedLevenshtein(tok, cand, maxAllowed)
                if (d < bestDist) {
                    bestDist = d
                    best = cand
                }
            }
            if (best.isNotEmpty()) {
                corrections.add(tok to best)
                best
            } else tok
        }.joinToString(" ").replace(Regex("\\s+"), " ").trim()
        return Triple(norm, corrected, corrections)
    }

    private fun isFollowUp(corrected: String, hasPrior: Boolean): Boolean {
        if (!hasPrior || corrected.isBlank()) return false
        if (Regex("^(only|just|now|also|but|except|exclude|excluding|without|sort|show the oldest|oldest first|newest first|largest first|previous trip|next trip)\\b").containsMatchIn(corrected)) {
            return true
        }
        val words = corrected.split(" ")
        return words.size <= 3 && Regex("^(videos?|photos?|documents?|screenshots?|oldest|newest|largest|favorites?)$").matches(corrected)
    }

    private fun mergeFilters(prev: SearchFilters, delta: SearchFilters, corrected: String): SearchFilters {
        val kind = delta.kind ?: prev.kind
        val exclKinds = (prev.excludedKinds + delta.excludedKinds).distinct().filter { it != delta.kind }
        val excludeShots = if (delta.isScreenshot) false else (prev.excludeScreenshots || delta.excludeScreenshots)
        val isShot = if (delta.excludeScreenshots) false else (prev.isScreenshot || delta.isScreenshot)
        val tripSel = if (corrected.contains("previous trip") && prev.tripSelector == "last") {
            "previous"
        } else {
            delta.tripSelector ?: prev.tripSelector
        }
        return SearchFilters(
            kind = kind,
            excludedKinds = exclKinds,
            excludeScreenshots = excludeShots,
            isScreenshot = isShot,
            isFavorite = prev.isFavorite || delta.isFavorite,
            backupState = delta.backupState ?: prev.backupState,
            providerHint = delta.providerHint ?: prev.providerHint,
            fromDate = delta.fromDate ?: prev.fromDate,
            toDate = delta.toDate ?: prev.toDate,
            year = delta.year ?: prev.year,
            monthDay = delta.monthDay ?: prev.monthDay,
            minSizeBytes = delta.minSizeBytes ?: prev.minSizeBytes,
            orientation = delta.orientation ?: prev.orientation,
            tripSelector = tripSel,
            locationTerms = (prev.locationTerms + delta.locationTerms).distinct(),
            visualCategories = (prev.visualCategories + delta.visualCategories).distinct(),
            excludedVisualCategories = (prev.excludedVisualCategories + delta.excludedVisualCategories).distinct(),
            keywords = delta.keywords.ifEmpty { prev.keywords },
            sortBy = if (delta.sortBy != "relevance") delta.sortBy else prev.sortBy,
        )
    }

    fun explainFilters(f: SearchFilters): List<String> = buildList {
        f.kind?.let { add("Type: $it") }
        if (f.excludedKinds.isNotEmpty()) add("Excluding: ${f.excludedKinds.joinToString(", ")}")
        if (f.excludeScreenshots) add("Excluding screenshots")
        if (f.isScreenshot) add("Screenshots only")
        if (f.isFavorite) add("Favorites only")
        when (f.backupState) {
            "unbacked_only" -> add("Not backed up")
            "failed_backup" -> add("Backup failed")
            "backed_up" -> add("Backed up")
        }
        f.tripSelector?.let { add("Trip: $it") }
        if (f.fromDate != null || f.toDate != null) add("Dates: ${f.fromDate ?: "…"} → ${f.toDate ?: "…"}")
        f.minSizeBytes?.let { add("Size ≥ ${it / (1024L * 1024L)} MB") }
        if (f.visualCategories.isNotEmpty()) add("Visual: ${f.visualCategories.joinToString(", ")}")
        if (f.locationTerms.isNotEmpty()) add("Place: ${f.locationTerms.joinToString(", ")}")
        if (f.sortBy != "relevance") add("Sort: ${f.sortBy}")
    }

    fun buildPlan(
        rawQuery: String,
        today: LocalDate = LocalDate.now(ZoneOffset.UTC),
        context: SearchSessionContext? = null,
        onDeviceNlpEnabled: Boolean = true,
        isOffline: Boolean = false,
        isIndexStale: Boolean = false,
        hasNoMedia: Boolean = false,
        visualAnalysisEnabled: Boolean = true,
        candidateTripsCount: Int = 0,
    ): SearchPlan {
        val (norm, corrected, corrections) = normalizeAndCorrect(rawQuery)
        if (norm.isEmpty()) {
            return SearchPlan(
                rawQuery, "", "", emptyList(), "media_search", SearchFilters(),
                1.0, "high", if (hasNoMedia) "empty_library" else "execute_high",
                emptyList(), emptyList(), emptyList(),
                usedFollowUpContext = false, usedMlRuntime = false, inferenceMs = 0.0,
            )
        }

        if (Regex("\\b(weather|forecast|news|stock|bitcoin|recipe|translate|joke|poem)\\b|\\bwho is in\\b|\\bfaces?\\b").containsMatchIn(corrected)) {
            return SearchPlan(
                rawQuery, norm, corrected, corrections, "unsupported", SearchFilters(),
                0.9, "high", "unsupported_intent", emptyList(),
                listOf("Cloudora Search is private, offline, and does not run face recognition or web lookups."),
                listOf("Show photos from my last trip", "Show videos not backed up", "Show largest videos from 2025"),
                usedFollowUpContext = false, usedMlRuntime = false, inferenceMs = 0.0,
            )
        }

        val assumptions = mutableListOf<String>()
        val excludedKinds = mutableListOf<String>()
        val excludedVisual = mutableListOf<String>()
        var excludeScreenshots = false

        val exclMatch = Regex("\\b(?:excluding|exclude|except|without)\\s+([a-z\\s]+?)(?:\\s+(?:from|in|on|sort|that)|$)").find(corrected)
        exclMatch?.let { m ->
            val phrase = m.groupValues[1]
            if (Regex("\\bscreenshots?\\b").containsMatchIn(phrase)) excludeScreenshots = true
            if (Regex("\\bvideos?\\b").containsMatchIn(phrase)) excludedKinds.add("video")
            if (Regex("\\b(photos?|pictures?|images?)\\b").containsMatchIn(phrase)) excludedKinds.add("photo")
            if (Regex("\\b(documents?|pdfs?)\\b").containsMatchIn(phrase)) excludedKinds.add("document")
            for ((cat, syns) in NlQueryParser.visualSynonyms) {
                if (syns.any { phrase.contains(it) }) excludedVisual.add(cat)
            }
        }
        val positiveText = if (exclMatch != null) corrected.replace(exclMatch.value, " ") else corrected

        var kind: String? = null
        when {
            Regex("\\b(photos?|pictures?|pics?|images?|selfies?|snapshots?|photographs?)\\b").containsMatchIn(positiveText) -> kind = "photo"
            Regex("\\b(videos?|clips?|movies?|recordings?)\\b").containsMatchIn(positiveText) -> kind = "video"
            Regex("\\b(documents?|docs?|pdfs?|notes?|receipts?|invoices?)\\b").containsMatchIn(positiveText) -> kind = "document"
        }

        val isScreenshot = Regex("\\bscreenshots?\\b").containsMatchIn(positiveText)
        if (isScreenshot && kind == null) kind = "photo"
        val isFavorite = Regex("\\b(favorites?|favourite|starred)\\b").containsMatchIn(corrected)
        val orientation = when {
            Regex("\\blandscape\\b").containsMatchIn(corrected) -> "landscape"
            Regex("\\bportrait\\b").containsMatchIn(corrected) -> "portrait"
            else -> null
        }

        var intent = "media_search"
        var sortBy = "relevance"
        var minSizeBytes: Long? = null

        val sizeMatch = Regex("\\b(?:larger|bigger|greater|over|more)\\s+than\\s+(\\d+(?:\\.\\d+)?)\\s*(mb|gb|kb)?\\b").find(corrected)
        if (sizeMatch != null) {
            val v = sizeMatch.groupValues[1].toDoubleOrNull() ?: 0.0
            val mult = when (sizeMatch.groupValues[2]) {
                "gb" -> 1024L * 1024L * 1024L
                "kb" -> 1024L
                else -> 1024L * 1024L
            }
            minSizeBytes = (v * mult).toLong()
        } else if (Regex("\\b(largest|biggest|heaviest)\\b").containsMatchIn(corrected)) {
            sortBy = "size_desc"
            intent = "storage_audit"
        } else if (Regex("\\blarge\\b").containsMatchIn(corrected)) {
            val defMb = if (kind == "video") 50L else 5L
            minSizeBytes = defMb * 1024L * 1024L
            assumptions.add("Interpreted \"large\" as >= $defMb MB")
        }

        var backupState: String? = null
        when {
            Regex("\\b(not backed up|unbacked|not been backed up|without backup|waiting for backup|pending backup|incomplete backup)\\b").containsMatchIn(corrected) -> {
                backupState = "unbacked_only"
                intent = "backup_audit"
            }
            Regex("\\b(failed uploads?|backup errors?|failed backup|failed)\\b").containsMatchIn(corrected) -> {
                backupState = "failed_backup"
                intent = "backup_audit"
            }
            Regex("\\balready backed up|backed up\\b").containsMatchIn(corrected) -> backupState = "backed_up"
        }

        val providerHint = Regex("\\b(google drive|gdrive|tigris|dbbyte|filebase|backblaze|b2)\\b").find(corrected)?.groupValues?.getOrNull(1)?.let {
            when {
                it.contains("drive") -> "gdrive"
                it == "b2" -> "backblaze"
                else -> it
            }
        }

        var fromDate: String? = null
        var toDate: String? = null
        var year: Int? = null
        var monthDay: String? = null

        if (Regex("\\b(oldest|earliest)\\b").containsMatchIn(corrected)) {
            sortBy = "taken_asc"
        } else if (Regex("\\b(recently uploaded|uploaded recently|just uploaded|latest uploads?)\\b").containsMatchIn(corrected)) {
            sortBy = "uploaded_desc"
            fromDate = today.minusDays(14).toString()
            toDate = today.toString()
            assumptions.add("Interpreted \"recently uploaded\" as last 14 days")
        }

        val mmDd = "%02d-%02d".format(Locale.US, today.monthValue, today.dayOfMonth)
        val betweenMatch = Regex("\\bbetween\\s+(20\\d{2}-\\d{2}-\\d{2})\\s+and\\s+(20\\d{2}-\\d{2}-\\d{2})\\b").find(corrected)
        when {
            betweenMatch != null -> {
                fromDate = betweenMatch.groupValues[1]
                toDate = betweenMatch.groupValues[2]
            }
            Regex("\\bon this day|same day last year\\b").containsMatchIn(corrected) -> {
                monthDay = mmDd
                intent = "memory_search"
                if (corrected.contains("last year")) {
                    year = today.year - 1
                    val d = today.minusYears(1).toString()
                    fromDate = d
                    toDate = d
                }
            }
            Regex("\\btoday\\b").containsMatchIn(corrected) -> {
                fromDate = today.toString()
                toDate = today.toString()
            }
            Regex("\\byesterday\\b").containsMatchIn(corrected) -> {
                val y = today.minusDays(1).toString()
                fromDate = y
                toDate = y
            }
            Regex("\\blast weekend\\b").containsMatchIn(corrected) -> {
                val sun = today.minusDays(((today.dayOfWeek.value % 7)).toLong().let { if (it == 0L) 7L else it })
                val sat = sun.minusDays(1)
                fromDate = sat.toString()
                toDate = sun.toString()
            }
            Regex("\\b(last month|previous month)\\b").containsMatchIn(corrected) -> {
                val lm = today.minusMonths(1)
                fromDate = lm.withDayOfMonth(1).toString()
                toDate = lm.withDayOfMonth(lm.lengthOfMonth()).toString()
            }
            Regex("\\bthis month\\b").containsMatchIn(corrected) -> {
                fromDate = today.withDayOfMonth(1).toString()
                toDate = today.toString()
            }
            Regex("\\b(last week|previous week|past week)\\b").containsMatchIn(corrected) -> {
                fromDate = today.minusDays(7).toString()
                toDate = today.toString()
            }
            Regex("\\bthis week\\b").containsMatchIn(corrected) -> {
                var d = today
                while (d.dayOfWeek != DayOfWeek.SUNDAY) d = d.minusDays(1)
                fromDate = d.toString()
                toDate = today.toString()
            }
            Regex("\\b(last year|previous year)\\b").containsMatchIn(corrected) -> {
                year = today.year - 1
                fromDate = "$year-01-01"
                toDate = "$year-12-31"
            }
            Regex("\\bthis year\\b").containsMatchIn(corrected) -> {
                year = today.year
                fromDate = "$year-01-01"
                toDate = today.toString()
            }
            Regex("\\blast summer\\b").containsMatchIn(corrected) -> {
                year = today.year - 1
                fromDate = "$year-06-01"
                toDate = "$year-08-31"
                assumptions.add("Interpreted \"last summer\" as Jun–Aug of previous year")
            }
        }

        if (betweenMatch == null) {
            val ymMatch = Regex("\\b(20\\d{2}|19\\d{2})-(0[1-9]|1[0-2])\\b").find(corrected)
            if (ymMatch != null) {
                val y = ymMatch.groupValues[1].toInt()
                val m = ymMatch.groupValues[2].toInt()
                val s = LocalDate.of(y, m, 1)
                year = y
                fromDate = s.toString()
                toDate = s.withDayOfMonth(s.lengthOfMonth()).toString()
            } else {
                Regex("\\b(20\\d{2}|19\\d{2})\\b").find(corrected)?.let { ym ->
                    if (year == null) {
                        year = ym.groupValues[1].toInt()
                        if (fromDate == null) fromDate = "$year-01-01"
                        if (toDate == null) toDate = "$year-12-31"
                    }
                }
                for ((mName, mNum) in monthMap) {
                    if (Regex("\\b$mName\\b").containsMatchIn(corrected)) {
                        val y = year ?: today.year
                        val s = LocalDate.of(y, mNum, 1)
                        year = y
                        fromDate = s.toString()
                        toDate = s.withDayOfMonth(s.lengthOfMonth()).toString()
                        break
                    }
                }
            }
        }

        var tripSelector: String? = null
        if (Regex("\\b(trips?|vacation|holiday|journey|travel)\\b").containsMatchIn(corrected)) {
            intent = "trip_search"
            tripSelector = when {
                Regex("\\b(trip before the latest|previous trip|previous vacation|before the latest)\\b").containsMatchIn(corrected) -> "previous"
                Regex("\\boldest trip\\b").containsMatchIn(corrected) -> "oldest"
                Regex("\\bawaiting confirmation|possible trips?\\b").containsMatchIn(corrected) -> "pending_confirmation"
                Regex("\\b(last|latest|recent)\\b").containsMatchIn(corrected) -> "last"
                else -> "named"
            }
        } else if (Regex("\\bmemories?\\b").containsMatchIn(corrected) && intent == "media_search") {
            intent = "memory_search"
        }

        val visualCategories = if (visualAnalysisEnabled) {
            NlQueryParser.visualSynonyms.entries
                .filter { (cat, syns) -> cat !in excludedVisual && syns.any { Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(corrected) } }
                .map { it.key }
        } else emptyList()

        val locationTerms = mutableListOf<String>()
        Regex("\\b(?:in|from|at|to|near)\\s+([a-z][a-z0-9-]{2,24})\\b").find(corrected)?.groupValues?.getOrNull(1)?.let { term ->
            if (term !in stopWords && term !in monthMap) locationTerms.add(term)
        }
        Regex("\\bmy\\s+([a-z][a-z0-9-]{2,24})\\s+(?:photos?|pictures?|videos?|trip|memories)\\b").find(corrected)?.groupValues?.getOrNull(1)?.let { term ->
            if (term !in stopWords && term !in locationTerms) locationTerms.add(term)
        }

        val keywords = positiveText.split(" ").filter { tok ->
            tok.isNotBlank() && tok !in stopWords && tok !in monthMap &&
                !Regex("^(?:19|20)\\d{2}(?:-\\d{2}){0,2}$").matches(tok) &&
                !Regex("^\\d+(?:\\.\\d+)?$").matches(tok)
        }.distinct()

        val rawFilters = SearchFilters(
            kind = kind,
            excludedKinds = excludedKinds,
            excludeScreenshots = excludeScreenshots,
            isScreenshot = isScreenshot,
            isFavorite = isFavorite,
            backupState = backupState,
            providerHint = providerHint,
            fromDate = fromDate,
            toDate = toDate,
            year = year,
            monthDay = monthDay,
            minSizeBytes = minSizeBytes,
            orientation = orientation,
            tripSelector = tripSelector,
            locationTerms = locationTerms,
            visualCategories = visualCategories,
            excludedVisualCategories = excludedVisual,
            keywords = keywords,
            sortBy = sortBy,
        )

        val prevTurn = context?.turns?.lastOrNull()
        val usedFollowUp = prevTurn != null && isFollowUp(corrected, true)
        val mergedFilters = if (usedFollowUp && prevTurn != null) {
            if (intent == "media_search" && prevTurn.intent != "media_search") intent = prevTurn.intent
            mergeFilters(prevTurn.filters, rawFilters, corrected)
        } else rawFilters

        var usedMl = false
        var infMs = 0.0
        var mlScore = 0.0
        if (onDeviceNlpEnabled) {
            val ml = LocalModelRuntime.classifyIntentOffline(corrected)
            usedMl = true
            infMs = ml.inferenceMs
            mlScore = ml.score
            if (intent == "media_search" && mergedFilters.keywords.isEmpty() && mergedFilters.kind == null && ml.score >= 0.28) {
                intent = ml.intent
                assumptions.add("Matched local semantic intent ($intent)")
            }
        }

        if (mergedFilters.fromDate != null && mergedFilters.toDate != null && mergedFilters.fromDate > mergedFilters.toDate) {
            return SearchPlan(
                rawQuery, norm, corrected, corrections, intent, mergedFilters, 0.25, "low",
                "invalid_date_range", assumptions,
                listOf("Start date (${mergedFilters.fromDate}) is after end date (${mergedFilters.toDate})."),
                listOf("Show photos from last month", "Show photos from 2025"),
                usedFollowUp, usedMl, infMs,
            )
        }

        if ((mergedFilters.kind != null && mergedFilters.kind in mergedFilters.excludedKinds) ||
            (mergedFilters.isScreenshot && mergedFilters.excludeScreenshots)
        ) {
            return SearchPlan(
                rawQuery, norm, corrected, corrections, intent, mergedFilters, 0.2, "low",
                "contradictory_filters", assumptions,
                listOf("Query both requires and excludes the same media filter."),
                listOf("Show photos excluding screenshots", "Show videos from last month"),
                usedFollowUp, usedMl, infMs,
            )
        }

        val signals = (if (mergedFilters.kind != null) 1.0 else 0.0) +
            (if (mergedFilters.fromDate != null || mergedFilters.year != null || mergedFilters.monthDay != null) 1.0 else 0.0) +
            (if (mergedFilters.backupState != null) 1.0 else 0.0) +
            (if (mergedFilters.tripSelector != null) 1.0 else 0.0) +
            (if (mergedFilters.minSizeBytes != null || mergedFilters.sortBy != "relevance") 1.0 else 0.0) +
            (if (mergedFilters.visualCategories.isNotEmpty()) 1.0 else 0.0) +
            (if (mergedFilters.locationTerms.isNotEmpty()) 1.0 else 0.0) +
            (if (mergedFilters.keywords.isNotEmpty()) 0.5 else 0.0)

        val confScore = (0.38 + signals * 0.18 + (if (mlScore >= 0.25) 0.08 else 0.0) - corrections.size * 0.04).coerceIn(0.15, 0.98)
        val confLevel = when {
            confScore >= 0.72 -> "high"
            confScore >= 0.48 -> "medium"
            else -> "low"
        }

        val outcome = when {
            hasNoMedia -> "empty_library"
            isOffline -> "offline_local_only"
            isIndexStale -> "index_stale"
            mergedFilters.tripSelector == "named" && mergedFilters.locationTerms.isEmpty() && candidateTripsCount > 1 -> "multiple_trips_ambiguous"
            confLevel == "high" -> "execute_high"
            confLevel == "medium" -> "execute_medium_with_assumptions"
            else -> "clarify_low_confidence"
        }

        val clarifications = when (outcome) {
            "clarify_low_confidence" -> listOf("Show photos from my last trip", "Show photos not backed up", "Show largest videos")
            "multiple_trips_ambiguous" -> listOf("Show photos from my last trip", "Show photos from the previous trip")
            else -> emptyList()
        }

        val explanation = buildList {
            if (usedFollowUp && prevTurn != null) add("Refined previous search: \"${prevTurn.rawQuery}\"")
            addAll(explainFilters(mergedFilters))
        }

        return SearchPlan(
            rawQuery = rawQuery,
            normalizedQuery = norm,
            correctedQuery = corrected,
            corrections = corrections,
            intent = intent,
            filters = mergedFilters,
            confidenceScore = confScore,
            confidenceLevel = confLevel,
            outcome = outcome,
            assumptions = assumptions,
            explanation = explanation,
            clarificationSuggestions = clarifications,
            usedFollowUpContext = usedFollowUp,
            usedMlRuntime = usedMl,
            inferenceMs = infMs,
        )
    }

    fun executeLocally(
        entries: List<RemoteEntryDto>,
        plan: SearchPlan,
        trips: List<DetectedTripDto>,
    ): Pair<List<RemoteEntryDto>, List<DetectedTripDto>> {
        val f = plan.filters
        val visibleTrips = trips.filter { it.status != "dismissed" }
        val matchedTrips = when (f.tripSelector) {
            "last" -> visibleTrips.take(1)
            "previous" -> visibleTrips.drop(1).take(1)
            "oldest" -> visibleTrips.takeLast(1)
            "pending_confirmation" -> visibleTrips.filter { it.status == "detected" || it.status == "suggested" }
            else -> if (f.locationTerms.isNotEmpty()) {
                visibleTrips.filter { t -> f.locationTerms.any { "${t.title} ${t.destination}".lowercase(Locale.US).contains(it) } }
            } else if (f.tripSelector != null) visibleTrips else emptyList()
        }

        val tripEntrySet = if (plan.intent == "trip_search" && matchedTrips.isNotEmpty()) {
            matchedTrips.flatMap { it.entryIds }.toSet()
        } else null

        val scored = entries.mapNotNull { item ->
            val kind = item.mediaKind.ifBlank { "other" }
            if (f.kind != null && kind != f.kind) return@mapNotNull null
            if (kind in f.excludedKinds) return@mapNotNull null
            if (f.isScreenshot && !item.isScreenshot) return@mapNotNull null
            if (f.excludeScreenshots && item.isScreenshot) return@mapNotNull null
            if (f.isFavorite && !item.isFavorite) return@mapNotNull null
            if (f.minSizeBytes != null && item.size < f.minSizeBytes) return@mapNotNull null
            if (f.orientation == "landscape" && item.width > 0 && item.height > 0 && item.width <= item.height) return@mapNotNull null
            if (f.orientation == "portrait" && item.width > 0 && item.height > 0 && item.height <= item.width) return@mapNotNull null
            if (tripEntrySet != null && item.entryId !in tripEntrySet) return@mapNotNull null

            val takenDay = item.takenAt.take(10)
            if (f.fromDate != null && takenDay.isNotBlank() && takenDay < f.fromDate) return@mapNotNull null
            if (f.toDate != null && takenDay.isNotBlank() && takenDay > f.toDate) return@mapNotNull null
            if (f.monthDay != null && takenDay.length >= 10 && !takenDay.endsWith("-${f.monthDay}")) return@mapNotNull null

            val tags = LocalVisualClassifier.classifyEntry(item, null)
            val hay = listOf(item.name, item.relativePath, item.locationLabel, item.cameraModel, tags.joinToString(" ")).joinToString(" ").lowercase(Locale.US)

            if (f.visualCategories.isNotEmpty()) {
                val hit = f.visualCategories.any { cat -> cat in tags || NlQueryParser.visualSynonyms[cat]?.any { hay.contains(it) } == true }
                if (!hit) return@mapNotNull null
            }
            if (f.excludedVisualCategories.any { it in tags }) return@mapNotNull null
            if (f.locationTerms.isNotEmpty()) {
                val hit = f.locationTerms.any { hay.contains(it) } || (tripEntrySet != null && item.entryId in tripEntrySet)
                if (!hit) return@mapNotNull null
            }
            if (f.keywords.isNotEmpty() && !f.keywords.all { hay.contains(it) }) return@mapNotNull null

            val score = 1.0 + (if (item.isFavorite) 0.2 else 0.0) + LocalModelRuntime.semanticSimilarity(plan.correctedQuery, hay) * 0.5
            item to score
        }

        val sorted = when (f.sortBy) {
            "size_desc" -> scored.sortedByDescending { it.first.size }
            "taken_asc" -> scored.sortedBy { it.first.takenAt.ifBlank { it.first.modifiedAt } }
            else -> scored.sortedByDescending { it.second }
        }
        return sorted.map { it.first } to matchedTrips
    }
}
