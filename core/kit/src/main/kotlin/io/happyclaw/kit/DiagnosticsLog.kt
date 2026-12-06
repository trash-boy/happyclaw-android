package io.happyclaw.kit

import java.time.Instant
import java.util.UUID

data class HCDiagnosticEvent(
    val id: UUID = UUID.randomUUID(),
    val timestamp: Instant = Instant.now(),
    val category: Category,
    val level: Level,
    val title: String,
    val detail: String? = null,
    val durationMs: Int? = null,
    val statusCode: Int? = null,
) {
    enum class Category {
        http,
        websocket,
        network,
    }

    enum class Level {
        info,
        warning,
        error,
    }
}

/** Bounded, in-memory diagnostics. Callers supply metadata only, never headers or payloads. */
class HCDiagnosticsLog(capacity: Int = 120) {
    private val capacity = maxOf(16, capacity)
    private val lock = Any()
    private val entries = ArrayDeque<HCDiagnosticEvent>()

    fun record(
        category: HCDiagnosticEvent.Category,
        level: HCDiagnosticEvent.Level,
        title: String,
        detail: String? = null,
        durationMs: Int? = null,
        statusCode: Int? = null,
    ) {
        synchronized(lock) {
            entries.addFirst(
                HCDiagnosticEvent(
                    category = category,
                    level = level,
                    title = title,
                    detail = detail,
                    durationMs = durationMs,
                    statusCode = statusCode,
                )
            )
            while (entries.size > capacity) entries.removeLast()
        }
    }

    fun snapshot(limit: Int = 120): List<HCDiagnosticEvent> =
        synchronized(lock) { entries.take(limit.coerceAtLeast(0)) }

    fun clear() {
        synchronized(lock) { entries.clear() }
    }

    fun formattedReport(limit: Int = 60): String =
        snapshot(limit).joinToString("\n") {
            "[${it.timestamp}] [${it.category.name.uppercase(java.util.Locale.ROOT)}/${it.level.name.uppercase(java.util.Locale.ROOT)}] ${it.title}" +
                (it.statusCode?.let { code -> " HTTP $code" } ?: "") +
                (it.durationMs?.let { ms -> " (${ms}ms)" } ?: "") +
                (it.detail?.let { detail -> " — $detail" } ?: "")
        }

    companion object {
        val shared = HCDiagnosticsLog()
    }
}
