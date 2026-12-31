package io.happyclaw.design

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import io.happyclaw.domain.HappyClawColorScheme
import org.junit.Assert.*
import org.junit.Test

class HappyClawColorTokensTest {
    private fun contrast(a: Color, b: Color): Double {
        val x = a.luminance().toDouble()
        val y = b.luminance().toDouble()
        return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05)
    }

    @Test
    fun allSchemesMeetSwiftReadabilityThresholds() {
        for (scheme in HappyClawColorScheme.entries) for (dark in listOf(false, true)) {
            val t = HappyClawColorTokens.resolve(scheme, dark)
            assertTrue("$scheme dark=$dark primary", contrast(t.textPrimary, t.canvas) >= 7.0)
            assertTrue("$scheme dark=$dark secondary", contrast(t.textSecondary, t.elevated) >= 4.5)
            val material = t.colorScheme()
            assertEquals(t.canvas, material.background)
            assertEquals(t.accent, material.primary)
            assertEquals(t.textPrimary, material.onSurface)
        }
    }

    @Test fun cockpitOverridesOnlyDarkCarContent() {
        for (scheme in HappyClawColorScheme.entries) {
            val light = HappyClawColorTokens.resolve(scheme, false)
            val dark = HappyClawColorTokens.resolve(scheme, true)
            assertSame(light, CockpitTokens.resolve(light, carMode = true))
            assertSame(light, CockpitTokens.resolve(light, carMode = false))
            assertSame(dark, CockpitTokens.resolve(dark, carMode = false))
            assertSame(CockpitTokens.obsidian, CockpitTokens.resolve(dark, carMode = true))
        }
    }

    @Test fun obsidianSurfacesAndMaterialForegroundsMeetCockpitContrast() {
        val t = CockpitTokens.obsidian
        val material = t.colorScheme()
        assertTrue(t.isDark)
        assertEquals(Color(0xFF080B10), material.background)
        assertEquals(Color(0xFF101620), material.surface)
        assertEquals(Color(0xFF161E2C), material.surfaceContainerHigh)
        assertEquals(Color(0xFF263346), material.outline)
        assertEquals(1.dp, CockpitTokens.borderWidth)
        assertEquals(Color(0xFF18D2C4), material.primary)
        assertEquals(t.onAccent, material.onPrimary)
        assertTrue(contrast(material.primary, material.onPrimary) >= 10.0)
        assertTrue(contrast(material.primary, Color.White) < 4.5)
        assertTrue(contrast(t.warning, CockpitTokens.warningBackground) >= 8.9)
        for (surface in listOf(t.canvas, t.surface, t.elevated)) {
            assertTrue(contrast(t.textPrimary, surface) >= 14.0)
            assertTrue(contrast(t.textSecondary, surface) >= 9.0)
            assertTrue(contrast(t.textMuted, surface) >= 5.8)
        }
    }

    @Test
    fun officialClaudePaperTokensAndMonochromeForeground() {
        val t = HappyClawColorTokens.resolve(HappyClawColorScheme.orange, false)
        assertEquals(Color(0xFFFAF9F5), t.canvas)
        assertEquals(Color(0xFFC96442), t.accent)
        assertEquals(
            Color(0xFF0C0C0E),
            HappyClawColorTokens.resolve(HappyClawColorScheme.neutral, true).colorScheme().onPrimary,
        )
    }
}
