package io.happyclaw.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.unit.dp
import io.happyclaw.design.HappyClawColorTokens
import io.happyclaw.domain.HappyClawColorScheme
import org.junit.Assert.assertEquals
import org.junit.Test

class FloatingSurfaceStyleTest {
    @Test fun liteUsesThePaletteBorderAndPhoneKeepsItsOriginalDepth() {
        for (scheme in HappyClawColorScheme.entries) for (dark in listOf(false, true)) {
            val tokens = HappyClawColorTokens.resolve(scheme, dark)
            for (surface in FloatingSurface.entries) {
                val lite = surface.style(tokens, lite = true)
                assertEquals(0.dp, lite.shadowElevation)
                assertEquals(BorderStroke(1.dp, tokens.border), lite.border)
            }
            fun phone(elevation: Int, alpha: Float?) = FloatingSurfaceStyle(elevation.dp,
                alpha?.let { BorderStroke(1.dp, tokens.border.copy(alpha = it)) })
            assertEquals(phone(4, null), FloatingSurface.Banner.style(tokens, false))
            assertEquals(phone(if (dark) 0 else 1, .75f), FloatingSurface.Composer.style(tokens, false))
            assertEquals(phone(if (dark) 2 else 3, .75f), FloatingSurface.JumpToBottom.style(tokens, false))
            assertEquals(phone(if (dark) 0 else 2, .7f), FloatingSurface.Autocomplete.style(tokens, false))
        }
    }
}
