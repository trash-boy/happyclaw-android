package io.happyclaw.android

import io.happyclaw.kit.StreamEventPayload
import io.happyclaw.kit.StreamSnapshotPayload
import io.happyclaw.kit.StreamTurnReducer
import java.time.ZoneId
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test

class WorkflowPresentationTest {
    @Test fun localizesStatusEventsAndReconnectSnapshots() {
        val labels = mapOf(
            "requesting" to R.string.phase_awaiting,
            "compacting" to R.string.phase_compacting,
            "interrupted" to R.string.phase_interrupted,
            "truncation_continue_exhausted" to R.string.phase_truncated,
            "正在深入分析…" to R.string.phase_thinking,
            "new_server_phase" to R.string.phase_processing,
        )
        labels.forEach { (status, resource) ->
            val reducer = StreamTurnReducer()
            reducer.apply(StreamEventPayload("status", statusText = status), 1.0)
            assertEquals(status, resource, phaseLabelResource(reducer.phaseLabel))
            reducer.reset()
            reducer.applySnapshot(StreamSnapshotPayload(systemStatus = status), nowMs = 2.0)
            assertEquals(status, resource, phaseLabelResource(reducer.phaseLabel))
        }
    }

    @Test fun localizesEveryPhaseKindAndFallsBackForUnknownIds() {
        val labels = mapOf(
            "thinking" to R.string.phase_thinking, "deep-thinking" to R.string.phase_thinking,
            "replying" to R.string.phase_reply, "tool" to R.string.phase_tool,
            "awaiting_model" to R.string.phase_awaiting, "preparing" to R.string.status_pending,
            "idle" to R.string.status_pending, "stopping" to R.string.phase_stopping,
            "hook" to R.string.phase_hook, "sub-agent" to R.string.phase_sub_agent,
            "思考中" to R.string.phase_thinking, "回复中" to R.string.phase_reply,
            "等待模型响应" to R.string.phase_awaiting, "调用工具中" to R.string.phase_tool,
        )
        labels.forEach { (phase, resource) -> assertEquals(phase, resource, phaseLabelResource(phase)) }
        assertEquals(R.string.phase_processing, phaseLabelResource(""))
        assertEquals(R.string.phase_processing, phaseLabelResource("future_phase"))
    }

    @Test fun formatsIsoTimesInDeviceTimeZoneIncludingOffsetsAndDateRollover() {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            assertEquals("12月6日 20:00", formatAutomationTime("2026-12-06T12:00:00.000Z", "M月d日 HH:mm"))
            assertEquals("12月7日 07:30", formatAutomationTime("2026-12-06T23:30:00Z", "M月d日 HH:mm"))
            assertEquals("12月6日 20:00", formatAutomationTime("2026-12-06T07:00:00-05:00", "M月d日 HH:mm"))
        } finally { TimeZone.setDefault(previous) }
        assertEquals("7月1日 08:00", formatAutomationTime("2026-07-01T12:00:00Z", "M月d日 HH:mm", ZoneId.of("America/New_York")))
        assertNull(formatAutomationTime("not-a-date", "M月d日 HH:mm"))
        assertNull(formatAutomationTime("", "M月d日 HH:mm"))
    }

    @Test fun humanizesOnlyUnambiguousDailyAndWeekdayCrons() {
        assertEquals("20:00" to false, humanSchedule("0 20 * * *"))
        assertEquals("09:05" to true, humanSchedule("5 9 * * 1-5"))
        for (value in listOf(null, "", "*/5 * * * *", "0 20 * * 0", "0 24 * * *", "60 9 * * *", "0 0 9 * * *")) assertNull(humanSchedule(value))
    }

    @Test fun connectionRecoveryIsHiddenWhenHealthyOrInDemo() {
        for (demo in listOf(false, true)) for (connected in listOf(false, true)) for (failed in listOf(false, true)) {
            val state = AppState(isDemo = demo, wsConnected = connected,
                failedTabs = if (failed) setOf(io.happyclaw.domain.AppTab.workspaces) else emptySet())
            assertEquals(!demo && (!connected || failed), state.showConnectionRecovery)
        }
        assertFalse(AppState(wsConnected = true, banner = AppMessage(R.string.invalid_pairing)).showConnectionRecovery)
    }

    @Test fun formatsFileSizesIntoReadableUnits() {
        assertNull(formatFileSize(null as Int?))
        assertNull(formatFileSize(null as Long?))
        assertNull(formatFileSize(-1))
        assertNull(formatFileSize(-1024L))

        assertEquals("0 B", formatFileSize(0))
        assertEquals("1 B", formatFileSize(1))
        assertEquals("512 B", formatFileSize(512))
        assertEquals("1023 B", formatFileSize(1023))

        assertEquals("1 KB", formatFileSize(1024))
        assertEquals("1.5 KB", formatFileSize(1536))
        assertEquals("2.4 KB", formatFileSize(2480))
        assertEquals("6 KB", formatFileSize(6120))
        assertEquals("10 KB", formatFileSize(10 * 1024))

        // Boundary just under 1 MB promotes cleanly instead of rendering "1024.0 KB".
        assertEquals("1 MB", formatFileSize(1024 * 1024 - 1))
        assertEquals("1 MB", formatFileSize(1024 * 1024))
        assertEquals("1.5 MB", formatFileSize(1536 * 1024))
        assertEquals("5 MB", formatFileSize(5 * 1024 * 1024))

        assertEquals("1 GB", formatFileSize(1024L * 1024L * 1024L))
        assertEquals("2.5 GB", formatFileSize(2_684_354_560L))
    }
}
