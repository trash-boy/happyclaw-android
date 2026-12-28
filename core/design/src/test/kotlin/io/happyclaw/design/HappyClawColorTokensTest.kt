package io.happyclaw.design

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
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

    @Test
    fun darkPalettesKeepMutedTextAndOutlinesLegibleOnEverySurface() {
        for (scheme in HappyClawColorScheme.entries) {
            val t = HappyClawColorTokens.resolve(scheme, true)
            assertEquals(t.border, t.colorScheme().outline)
            assertEquals(t.border, t.colorScheme().outlineVariant)
            assertTrue("$scheme muted on canvas", contrast(t.textMuted, t.canvas) >= 7.0)
            assertTrue("$scheme text hierarchy", t.textMuted.luminance() < t.textSecondary.luminance())
            for (background in listOf(t.canvas, t.surface, t.elevated, t.codeBackground, t.userBubble)) {
                for (text in listOf(t.textPrimary, t.textSecondary, t.textMuted)) {
                    assertTrue("$scheme $text on $background", contrast(text, background) >= 4.5)
                }
                assertTrue("$scheme border on $background", contrast(t.border, background) >= 3.0)
            }
            assertTrue("$scheme selected card", contrast(t.textMuted, t.accentSoft.compositeOver(t.canvas)) >= 4.5)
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
