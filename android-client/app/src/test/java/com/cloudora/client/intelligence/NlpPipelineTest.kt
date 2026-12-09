package com.cloudora.client.intelligence

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class NlpPipelineTest {
    private val refToday = LocalDate.of(2026, 12, 9)

    @Test
    fun parsesTyposAbbreviationsAndVisualSynonyms() {
        val plan = NlpPipeline.buildPlan("shw bech pics frm yday", today = refToday)
        assertTrue(plan.corrections.isNotEmpty())
        assertEquals("photo", plan.filters.kind)
        assertTrue("beaches" in plan.filters.visualCategories)
        assertEquals("2026-12-08", plan.filters.fromDate)
    }

    @Test
    fun parsesCompoundSizeAndNegationFilters() {
        val plan = NlpPipeline.buildPlan(
            "Show all videos from 2025 larger than 100 MB excluding screenshots",
            today = refToday,
        )
        assertEquals("video", plan.filters.kind)
        assertEquals(2025, plan.filters.year)
        assertEquals(100L * 1024L * 1024L, plan.filters.minSizeBytes)
        assertTrue(plan.filters.excludeScreenshots)
        assertEquals("high", plan.confidenceLevel)
    }

    @Test
    fun supportsMultiTurnConversationalRefinementAndUndo() {
        var ctx = SearchSessionContext()
        val p1 = NlpPipeline.buildPlan("Show photos from my last trip", today = refToday, context = ctx)
        assertEquals("trip_search", p1.intent)
        assertEquals("last", p1.filters.tripSelector)
        ctx = ctx.push("Show photos from my last trip", p1.intent, p1.filters)

        val p2 = NlpPipeline.buildPlan("Only videos", today = refToday, context = ctx)
        assertTrue(p2.usedFollowUpContext)
        assertEquals("video", p2.filters.kind)
        assertEquals("last", p2.filters.tripSelector)
        ctx = ctx.push("Only videos", p2.intent, p2.filters)

        val p3 = NlpPipeline.buildPlan("Now show the previous trip", today = refToday, context = ctx)
        assertEquals("previous", p3.filters.tripSelector)

        val undone = ctx.undo()
        assertEquals(1, undone.turns.size)
        assertEquals("photo", undone.turns.last().filters.kind)
    }

    @Test
    fun detectsContradictoryAndInvalidDateFilters() {
        val contra = NlpPipeline.buildPlan("Show screenshots excluding screenshots", today = refToday)
        assertEquals("contradictory_filters", contra.outcome)

        val badRange = NlpPipeline.buildPlan("Show photos between 2026-12-01 and 2025-01-01", today = refToday)
        assertEquals("invalid_date_range", badRange.outcome)
    }

    @Test
    fun rejectsUnsupportedFaceAndWeatherIntentsPrivately() {
        val face = NlpPipeline.buildPlan("Who is in my beach photos", today = refToday)
        assertEquals("unsupported_intent", face.outcome)

        val weather = NlpPipeline.buildPlan("What is the weather tomorrow", today = refToday)
        assertEquals("unsupported_intent", weather.outcome)
    }

    @Test
    fun rejectsCorruptedModelChecksumAndFallsBackSafely() {
        val bad = LocalModelRuntime.verifyAndInstallModel("corrupt".toByteArray(), "0000deadbeef")
        assertTrue(bad.isFailure)
        val fallback = NlpPipeline.buildPlan("Show photos not backed up", today = refToday)
        assertEquals("unbacked_only", fallback.filters.backupState)
    }
}
