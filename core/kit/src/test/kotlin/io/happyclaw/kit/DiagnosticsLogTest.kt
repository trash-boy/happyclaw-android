package io.happyclaw.kit

import org.junit.Assert.*
import org.junit.Test

class DiagnosticsLogTest {
    @Test
    fun boundedRingAndReport() {
        val log = HCDiagnosticsLog(4)
        repeat(20) {
            log.record(
                HCDiagnosticEvent.Category.http,
                HCDiagnosticEvent.Level.info,
                "GET /api/status $it",
                durationMs = 12,
                statusCode = 200,
            )
        }
        assertEquals(16, log.snapshot().size)
        assertTrue(log.snapshot().first().title.endsWith("19"))
        assertEquals(2, log.snapshot(2).size)
        assertTrue(log.formattedReport().contains("[HTTP/INFO]"))
        assertTrue(log.formattedReport().contains("HTTP 200 (12ms)"))
        log.clear()
        assertTrue(log.snapshot().isEmpty())
    }
}
