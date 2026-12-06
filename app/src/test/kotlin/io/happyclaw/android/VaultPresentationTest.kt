package io.happyclaw.android

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test

class VaultPresentationTest {
    @Test fun expiryDatesUseDeviceLocaleAndZoneWithMillisecondsOffsetsAndRollover() {
        val originalLocale = Locale.getDefault()
        val originalZone = TimeZone.getDefault()
        try {
            Locale.setDefault(Locale.CHINA)
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            val formatted = formatAbsoluteTime("2026-12-06T11:41:02.097Z")!!
            assertTrue(formatted, formatted.contains("12月6日"))
            assertTrue(formatted, formatted.contains("19:41") || (formatted.contains("下午") && formatted.contains("7:41")))
            assertEquals(formatted, formatAbsoluteTime("2026-12-06T06:41:02.097-05:00"))
            assertTrue(formatAbsoluteTime("2026-12-06T23:41:00Z")!!.contains("12月7日"))
            Locale.setDefault(Locale.US)
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            val english = formatAbsoluteTime("2026-12-06T11:41:02.097Z")!!
            assertTrue(english, english.contains("Dec 6, 2026"))
            assertTrue(english, english.contains("6:41"))
            assertTrue(formatAbsoluteTime("2026-07-01T12:00:00Z", Locale.US, ZoneId.of("America/New_York"))!!.contains("8:00"))
        } finally { Locale.setDefault(originalLocale); TimeZone.setDefault(originalZone) }
        assertNull(formatAbsoluteTime("not-a-date"))
        assertNull(formatAbsoluteTime(""))
    }

    @Test fun vaultRelativeLabelsShareAppClockAndHandleInvalidDates() {
        val now = Instant.parse("2026-12-06T11:44:02.097Z").toEpochMilli()
        assertEquals(R.string.time_minutes to 3L, relativeTimeLabel("2026-12-06T11:41:02.097Z", now))
        assertEquals(R.string.time_minutes to 3L, relativeTimeLabel("2026-12-06T19:41:02.097+08:00", now))
        assertEquals(R.string.time_now to 0L, relativeTimeLabel("2026-12-06T11:44:02.097Z", now))
        assertEquals(R.string.time_hours to 1L, relativeTimeLabel("2026-12-06T10:44:02.097Z", now))
        assertEquals(R.string.time_days to 1L, relativeTimeLabel("2026-12-05T11:44:02.097Z", now))
        assertNull(relativeTimeLabel(null, now)); assertNull(relativeTimeLabel("invalid", now))
    }
}
