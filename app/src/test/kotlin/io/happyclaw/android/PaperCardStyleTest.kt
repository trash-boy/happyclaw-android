package io.happyclaw.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.happyclaw.design.HappyClawColorTokens
import io.happyclaw.domain.HappyClawColorScheme
import org.junit.Assert.assertEquals
import org.junit.Test

class PaperCardStyleTest {
    @Test
    fun cardAndBubbleStrokesFollowPaletteWithoutDimmingSelection() {
        for (scheme in HappyClawColorScheme.entries) for (dark in listOf(false, true)) {
            val tokens = HappyClawColorTokens.resolve(scheme, dark).copy(accent = Color.Cyan)
            val stroke = BorderStroke(1.dp, tokens.border.copy(alpha = .6f * scheme.borderOpacity.toFloat()))
            assertEquals(stroke, userBubbleBorder(tokens))
            for (level in PaperCardLevel.entries) {
                assertEquals(stroke, paperCardColors(tokens, level = level).stroke)
                val selected = paperCardColors(tokens, selected = true, level = level)
                assertEquals(tokens.accentSoft, selected.container)
                assertEquals(BorderStroke(1.dp, Color.Cyan.copy(alpha = .7f)), selected.stroke)
            }
        }
    }

    @Test
    fun bubbleKeepsItsTrailingTailAtBothRadiusExtremes() {
        for (scheme in listOf(HappyClawColorScheme.neutral, HappyClawColorScheme.iris)) {
            val radius = scheme.bubbleCornerRadius.dp
            val shapes = Shapes(large = RoundedCornerShape(radius))
            assertEquals(RoundedCornerShape(radius, radius, 4.dp, radius), userBubbleShape(shapes))
        }
    }

    @Test
    fun paperCardColorsResolveHierarchyAndSelectedStateAcrossPalettes() {
        for (scheme in HappyClawColorScheme.entries) {
            for (dark in listOf(false, true)) {
                val tokens = HappyClawColorTokens.resolve(scheme, dark)
                val elevated = paperCardColors(tokens)
                assertEquals(tokens.elevated, elevated.container)
                assertEquals(tokens.border.copy(alpha = .6f), elevated.border)

                val surface = paperCardColors(tokens, level = PaperCardLevel.Surface)
                assertEquals(tokens.surface, surface.container)
                assertEquals(tokens.border.copy(alpha = .6f), surface.border)

                val selected = paperCardColors(tokens, selected = true)
                assertEquals(tokens.accentSoft, selected.container)
                assertEquals(tokens.accent.copy(alpha = .7f), selected.border)
            }
        }
    }
}
