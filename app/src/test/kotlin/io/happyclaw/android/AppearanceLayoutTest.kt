package io.happyclaw.android

import io.happyclaw.domain.HappyClawColorScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppearanceLayoutTest {
    @Test fun wideBreakpointSwitchesToTwoPaneAt840Dp() {
        assertFalse(isAppearanceTwoPane(393f))
        assertFalse(isAppearanceTwoPane(600f))
        assertFalse(isAppearanceTwoPane(839.9f))
        assertTrue(isAppearanceTwoPane(840f))
        assertTrue(isAppearanceTwoPane(1020f))
        assertTrue(isAppearanceTwoPane(1100f))
        assertTrue(isAppearanceTwoPane(1280f))
    }

    @Test fun paletteGridUsesTwoOrThreeColumnsByAvailableWidth() {
        assertEquals(2, appearancePaletteColumns(361f))
        assertEquals(2, appearancePaletteColumns(484f))
        assertEquals(2, appearancePaletteColumns(559.9f))
        assertEquals(3, appearancePaletteColumns(560f))
        assertEquals(3, appearancePaletteColumns(588f))
        assertEquals(3, appearancePaletteColumns(637f))
        assertEquals(3, appearancePaletteColumns(800f))
    }

    @Test fun everyColorSchemeHasDistinctTitleAndSubtitleResources() {
        val labels = HappyClawColorScheme.entries.map { it.label() }
        val subtitles = HappyClawColorScheme.entries.map { it.subtitleLabel() }
        assertEquals(HappyClawColorScheme.entries.size, labels.toSet().size)
        assertEquals(HappyClawColorScheme.entries.size, subtitles.toSet().size)
        HappyClawColorScheme.entries.forEach { scheme ->
            assertTrue(scheme.subtitle.isNotBlank())
            assertNotEquals(scheme.label(), scheme.subtitleLabel())
        }
    }
}
