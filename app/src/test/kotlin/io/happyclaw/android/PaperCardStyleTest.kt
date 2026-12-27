package io.happyclaw.android

import io.happyclaw.design.HappyClawColorTokens
import io.happyclaw.domain.HappyClawColorScheme
import org.junit.Assert.assertEquals
import org.junit.Test

class PaperCardStyleTest {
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
