package io.happyclaw.android

import io.happyclaw.domain.HappyClawFixtures
import io.happyclaw.kit.HCDiagnosticEvent
import io.happyclaw.kit.UsageSummary
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformPresentationTest {
    private val timestamp = "2026-12-05T11:32:00Z"
    private val event = HCDiagnosticEvent(
        timestamp = Instant.parse(timestamp),
        category = HCDiagnosticEvent.Category.http,
        level = HCDiagnosticEvent.Level.info,
        title = "GET",
    )

    @Test fun logMetadataIncludesOnlyPresentFieldsInOrder() {
        assertEquals(timestamp, event.logMetadata())
        assertEquals("$timestamp · 503", event.copy(statusCode = 503).logMetadata())
        assertEquals("$timestamp · 17 ms", event.copy(durationMs = 17).logMetadata())
        assertEquals("$timestamp · 200 · 17 ms", event.copy(statusCode = 200, durationMs = 17).logMetadata())
    }

    @Test fun logMetadataPreservesZeroAndFractionalTimestamp() {
        val time = "2026-12-05T11:32:00.123Z"
        val instant = event.copy(timestamp = Instant.parse(time), durationMs = 0, statusCode = 0)
        assertEquals("$time · 0 · 0 ms", instant.logMetadata())
    }

    @Test fun metricCardsUseAvailableWidthEvenInLandscapeOrSplitScreen() {
        for (width in listOf(320f, 393f, 719.9f)) assertEquals(1, platformMetricColumns(width))
        for (width in listOf(720f, 1068f, 1920f)) assertEquals(2, platformMetricColumns(width))
    }

    @Test fun missingUsageWaitsForInitialLoadsButNotUnrelatedRequests() {
        val empty = PlatformState()
        assertFalse(empty.loadingUsage)
        assertFalse(empty.copy(busy = setOf("monitor")).loadingUsage)
        assertTrue(empty.copy(busy = setOf("usage")).loadingUsage)
        assertTrue(empty.copy(busy = setOf("billing")).loadingUsage)
        val billingOnly = empty.copy(billing = HappyClawFixtures.billingBalance)
        assertFalse(billingOnly.loadingUsage)
        assertTrue(billingOnly.copy(busy = setOf("usage")).loadingUsage)
    }

    @Test fun zeroTotalsRemainVisibleDuringRefresh() {
        val state = PlatformState(usage = UsageSummary(0, 0), busy = setOf("usage", "billing"))
        assertFalse(state.loadingUsage)
    }
}
