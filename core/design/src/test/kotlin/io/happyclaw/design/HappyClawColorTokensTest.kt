package io.happyclaw.design

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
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

    @Test
    fun containersHaveFiveOpaqueOrderedTonesAndSubtleDividers() {
        for (scheme in HappyClawColorScheme.entries) for (dark in listOf(false, true)) {
            val tokens = HappyClawColorTokens.resolve(scheme, dark)
            val material = tokens.colorScheme()
            val levels = listOf(
                material.surfaceContainerLowest, material.surfaceContainerLow, material.surfaceContainer,
                material.surfaceContainerHigh, material.surfaceContainerHighest,
            )
            val label = "$scheme dark=$dark"
            assertEquals(label, 5, levels.distinct().size)
            assertEquals(label, tokens.surface, material.surfaceContainer)
            for ((lower, higher) in levels.zipWithNext()) {
                val difference = higher.luminance() - lower.luminance()
                assertTrue("$label $lower -> $higher", if (dark) difference > 0 else difference < 0)
            }
            assertEquals(label, tokens.border.copy(alpha = scheme.borderOpacity.toFloat()), material.outlineVariant)
            for (level in levels) {
                assertEquals(label, 1f, level.alpha, 0f)
                assertTrue(label, contrast(material.onSurface, level) >= 7.0)
                val divider = material.outlineVariant.compositeOver(level)
                assertTrue("$label $level", contrast(material.outline, level) > contrast(divider, level))
                assertNotEquals(label, level, divider)
            }
        }
    }

    @Test
    fun paletteShapesAndOpacitySurviveAccentOverrides() {
        for (scheme in HappyClawColorScheme.entries) for (dark in listOf(false, true)) {
            val tokens = HappyClawColorTokens.resolve(scheme, dark).copy(accent = Color.Magenta)
            assertEquals(scheme.cardCornerRadius.dp, tokens.cardCornerRadius)
            assertEquals(scheme.bubbleCornerRadius.dp, tokens.bubbleCornerRadius)
            assertEquals(scheme.borderOpacity.toFloat(), tokens.borderOpacity, 0f)
            val shapes = tokens.shapes()
            assertEquals(RoundedCornerShape(scheme.cardCornerRadius.dp), shapes.medium)
            assertEquals(RoundedCornerShape(scheme.bubbleCornerRadius.dp), shapes.large)
            assertNotEquals(shapes.medium, shapes.large)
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
