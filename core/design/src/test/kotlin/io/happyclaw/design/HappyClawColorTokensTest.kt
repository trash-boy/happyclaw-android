package io.happyclaw.design

import androidx.compose.ui.graphics.Color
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
    fun darkTextAndOutlinesStayLegibleEvenOnLighterCardsAndBubbles() {
        for (scheme in HappyClawColorScheme.entries) {
            val t = HappyClawColorTokens.resolve(scheme, true)
            assertTrue("$scheme muted on canvas", contrast(t.textMuted, t.canvas) >= 7.0)
            assertTrue("$scheme muted hierarchy", t.textMuted.luminance() < t.textSecondary.luminance())
            for (background in listOf(t.canvas, t.surface, t.elevated, t.userBubble, t.codeBackground)) {
                for (text in listOf(t.textPrimary, t.textSecondary, t.textMuted)) {
                    val ratio = contrast(text, background)
                    assertTrue("$scheme $text on $background has contrast $ratio", ratio >= 4.5)
                }
                assertTrue("$scheme border on $background", contrast(t.border, background) >= 3.0)
            }
            val material = t.colorScheme()
            assertEquals(t.border, material.outline)
            assertEquals(t.border, material.outlineVariant)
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
