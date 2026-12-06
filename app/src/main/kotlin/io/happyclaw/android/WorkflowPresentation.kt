package io.happyclaw.android

import java.time.DateTimeException
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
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

/** Absolute dates use both the device locale and zone, including future expiry dates. */
internal fun formatAbsoluteTime(value: String, locale: Locale = Locale.getDefault(), zone: ZoneId = ZoneId.systemDefault()): String? =
    try {
        OffsetDateTime.parse(value).atZoneSameInstant(zone)
            .format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(locale))
    } catch (_: DateTimeException) { null }

internal fun relativeTimeLabel(value: String?, now: Long): Pair<Int, Long>? {
    val minutes = runCatching { java.time.Duration.between(java.time.Instant.parse(value), java.time.Instant.ofEpochMilli(now)).toMinutes().coerceAtLeast(0) }.getOrNull() ?: return null
    return when {
        minutes < 1 -> R.string.time_now to 0L
        minutes < 60 -> R.string.time_minutes to minutes
        minutes < 1440 -> R.string.time_hours to minutes / 60
        else -> R.string.time_days to minutes / 1440
    }
}

/** Recognize only unambiguous daily/weekday five-field crons; leave others verbatim. */
internal fun humanSchedule(expression: String?): Pair<String, Boolean>? {
    val parts = expression?.trim()?.split(Regex("\\s+")) ?: return null
    if (parts.size != 5 || parts[2] != "*" || parts[3] != "*" || parts[4] !in listOf("*", "1-5")) return null
    val minute = parts[0].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
    val hour = parts[1].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
    return String.format(Locale.ROOT, "%02d:%02d", hour, minute) to (parts[4] == "1-5")
}
