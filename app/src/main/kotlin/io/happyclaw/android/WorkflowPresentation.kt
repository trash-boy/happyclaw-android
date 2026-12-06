package io.happyclaw.android

import java.time.DateTimeException
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Swift reducer labels plus the lifecycle/status IDs emitted by older and current runners. */
internal fun phaseLabelResource(value: String): Int = when (value) {
    "compacting", "压缩上下文中" -> R.string.phase_compacting
    "thinking", "deep-thinking", "思考中", "正在深入分析…" -> R.string.phase_thinking
    "replying", "回复中" -> R.string.phase_reply
    "requesting", "awaiting_model", "等待模型响应" -> R.string.phase_awaiting
    "tool", "调用工具中" -> R.string.phase_tool
    "idle", "preparing" -> R.string.status_pending
    "stopping" -> R.string.phase_stopping
    "interrupted" -> R.string.phase_interrupted
    "truncation_continue_exhausted" -> R.string.phase_truncated
    "hook" -> R.string.phase_hook
    "sub-agent" -> R.string.phase_sub_agent
    else -> R.string.phase_processing
}

/** Offset/Z timestamps are instants; always display them in the device's current time zone. */
internal fun formatAutomationTime(value: String, pattern: String, zone: ZoneId = ZoneId.systemDefault()): String? =
    try {
        OffsetDateTime.parse(value).atZoneSameInstant(zone).format(DateTimeFormatter.ofPattern(pattern, Locale.CHINA))
    } catch (_: DateTimeException) { null }
