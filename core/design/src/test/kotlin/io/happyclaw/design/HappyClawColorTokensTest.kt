package io.happyclaw.design

import androidx.compose.foundation.shape.RoundedCornerShape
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

    @Test
    fun surfaceContainersHaveFiveDistinctMonotonicLevels() {
        for (scheme in HappyClawColorScheme.entries) for (dark in listOf(false, true)) {
            val t = HappyClawColorTokens.resolve(scheme, dark)
            val material = t.colorScheme()
            val levels = listOf(
                material.surfaceContainerLowest,
                material.surfaceContainerLow,
                material.surfaceContainer,
                material.surfaceContainerHigh,
                material.surfaceContainerHighest,
            )
            assertEquals("$scheme dark=$dark must have 5 distinct surfaceContainer levels", 5, levels.distinct().size)
            val luminances = levels.map { it.luminance() }
            for (i in 0 until luminances.lastIndex) {
                if (dark) {
                    assertTrue(
                        "$scheme dark=true luminance must increase from level $i (${luminances[i]}) to ${i + 1} (${luminances[i + 1]})",
                        luminances[i] < luminances[i + 1],
                    )
                } else {
                    assertTrue(
                        "$scheme dark=false luminance must decrease from level $i (${luminances[i]}) to ${i + 1} (${luminances[i + 1]})",
                        luminances[i] > luminances[i + 1],
                    )
                }
            }
            assertTrue("$scheme dark=$dark primary on highest container", contrast(t.textPrimary, material.surfaceContainerHighest) >= 7.0)
            assertTrue("$scheme dark=$dark secondary on highest container", contrast(t.textSecondary, material.surfaceContainerHighest) >= 4.5)
        }
    }

    @Test
    fun outlineAndOutlineVariantAreLayeredAcrossAllSchemes() {
        for (scheme in HappyClawColorScheme.entries) for (dark in listOf(false, true)) {
            val material = HappyClawColorTokens.resolve(scheme, dark).colorScheme()
            assertNotEquals("$scheme dark=$dark outline must differ from outlineVariant", material.outline, material.outlineVariant)
            assertEquals("$scheme dark=$dark outline must be opaque", 1f, material.outline.alpha, 1e-4f)
            if (dark) {
                assertTrue(
                    "$scheme dark=true outline should be brighter than outlineVariant",
                    material.outline.luminance() > material.outlineVariant.luminance(),
                )
                assertTrue(
                    "$scheme dark=true outlineVariant should soften border alpha",
                    material.outlineVariant.alpha < 1f,
                )
            } else {
                assertTrue(
                    "$scheme dark=false outline should be darker than outlineVariant",
                    material.outline.luminance() < material.outlineVariant.luminance(),
                )
            }
        }
    }

    @Test
    fun themeGeometryAndBorderOpacityTokensAreWired() {
        for (scheme in HappyClawColorScheme.entries) for (dark in listOf(false, true)) {
            val t = HappyClawColorTokens.resolve(scheme, dark)
            assertEquals(scheme.cardCornerRadius.toFloat().dp, t.cardCornerRadius)
            assertEquals(scheme.bubbleCornerRadius.toFloat().dp, t.bubbleCornerRadius)
            assertEquals(scheme.borderOpacity.toFloat(), t.borderOpacity, 1e-4f)
            val shapes = t.shapes()
            assertEquals(RoundedCornerShape(t.cardCornerRadius), shapes.medium)
            assertEquals(RoundedCornerShape(t.bubbleCornerRadius), shapes.large)
            val expectedAlpha = if (dark) scheme.borderOpacity.toFloat() * 0.70f else scheme.borderOpacity.toFloat()
            assertEquals(t.border.copy(alpha = expectedAlpha), t.subtleBorder)
            assertEquals(expectedAlpha, t.subtleBorder.alpha, 1f / 255f)
        }
        val neutral = HappyClawColorTokens.resolve(HappyClawColorScheme.neutral, false)
        val orange = HappyClawColorTokens.resolve(HappyClawColorScheme.orange, false)
        val iris = HappyClawColorTokens.resolve(HappyClawColorScheme.iris, false)
        assertNotEquals(neutral.shapes(), orange.shapes())
        assertNotEquals(orange.shapes(), iris.shapes())
        assertTrue(neutral.subtleBorder.alpha > orange.subtleBorder.alpha)
        assertTrue(orange.subtleBorder.alpha > iris.subtleBorder.alpha)
    }
}
