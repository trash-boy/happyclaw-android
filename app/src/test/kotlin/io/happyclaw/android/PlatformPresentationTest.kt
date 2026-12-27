package io.happyclaw.android

import io.happyclaw.domain.HappyClawFixtures
import io.happyclaw.kit.ChannelAccountItem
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

    @Test fun hubUsesFractionalPaneWidthAtBothBreakpoints() {
        for (width in listOf(0f, 393f, 599.99f)) assertEquals(1, platformHubColumns(width))
        for (width in listOf(600f, 840f, 1099.99f)) assertEquals(2, platformHubColumns(width))
        for (width in listOf(1100f, 1280f, 1920f)) assertEquals(3, platformHubColumns(width))
    }

    @Test fun agentPanesFitTheRemainingWidthAfterTheRail() {
        assertFalse(agentsTwoPane(393f))
        assertFalse(agentsTwoPane(759.99f))
        assertTrue(agentsTwoPane(760f))
        assertTrue(agentsTwoPane(1920f))
    }

    @Test fun inboxBadgesDistinguishActionsFromFailuresAndRunningSessions() {
        assertEquals(R.string.platform_stage_answer, InboxKind.question.badgeStatus().label)
        assertEquals(R.string.platform_stage_approval, InboxKind.approval.badgeStatus().label)
        assertEquals(R.string.platform_stage_failed, InboxKind.failure.badgeStatus().label)
        assertEquals(R.string.status_running, InboxKind.running.badgeStatus().label)
    }

    @Test fun channelStatusNormalizesWireValuesAndUsesAnUnknownLabelForUnexpectedInput() {
        fun label(value: String) = ChannelAccountItem("id", "im", "name", status = value).connectionStatus().label
        assertEquals(R.string.connected, label(" CONNECTED "))
        assertEquals(R.string.platform_channel_idle, label("idle"))
        assertEquals(R.string.platform_channel_connecting, label("connecting"))
        assertEquals(R.string.reconnecting, label("reconnecting"))
        assertEquals(R.string.platform_channel_disconnected, label("offline"))
        assertEquals(R.string.platform_channel_disconnected, label("disconnected"))
        assertEquals(R.string.platform_disabled, label("disabled"))
        assertEquals(R.string.platform_channel_error, label("error"))
        assertEquals(R.string.platform_channel_error, label("failed"))
        assertEquals(R.string.platform_channel_unknown, label("  "))
        assertEquals(R.string.platform_channel_unknown, label("future-server-state"))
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
