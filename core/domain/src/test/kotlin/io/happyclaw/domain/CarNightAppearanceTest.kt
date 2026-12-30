package io.happyclaw.domain

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class CarNightAppearanceTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val evening = Clock.fixed(Instant.parse("2026-01-01T10:30:00Z"), zone)

    @Test fun localNightIncludesStartAndMidnightButExcludesEnd() {
        val preferences = AppearancePreferences(carAutoNight = true, appearanceMode = HappyClawAppearanceMode.light)
        for ((instant, expected) in listOf(
            "2026-01-01T10:29:59Z" to false,
            "2026-01-01T10:30:00Z" to true,
            "2026-01-01T15:59:59Z" to true,
            "2026-01-01T16:00:00Z" to true,
            "2026-01-01T22:29:59Z" to true,
            "2026-01-01T22:30:00Z" to false,
        )) {
            val clock = Clock.fixed(Instant.parse(instant), zone)
            assertEquals(instant, expected, preferences.resolveDark(false, true, clock))
        }
        assertFalse(preferences.resolveDark(false, true, evening.withZone(ZoneId.of("UTC"))))
    }

    @Test fun disabledPhoneAndDaytimeRespectEachSelectedMode() {
        for (mode in HappyClawAppearanceMode.entries) for (system in listOf(false, true)) {
            val normal = mode == HappyClawAppearanceMode.dark || mode == HappyClawAppearanceMode.system && system
            val preferences = AppearancePreferences(appearanceMode = mode)
            assertEquals(normal, preferences.resolveDark(system, true, evening))
            val enabled = preferences.copy(carAutoNight = true)
            assertEquals(normal, enabled.resolveDark(system, false, evening))
            assertEquals(normal, enabled.resolveDark(system, true, evening.withZone(ZoneId.of("UTC"))))
            assertTrue(enabled.resolveDark(system, true, evening))
        }
    }

    @Test fun oldPreferencesOptOutAndNewSelectionRoundTrips() {
        val old = Json.decodeFromString<AppearancePreferences>("""{"appearanceMode":"light"}""")
        assertFalse(old.carAutoNight)
        val updated = old.copy(carAutoNight = true)
        assertEquals(updated, Json.decodeFromString<AppearancePreferences>(Json.encodeToString(updated)))
    }
}
