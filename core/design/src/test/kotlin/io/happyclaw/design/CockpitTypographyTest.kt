package io.happyclaw.design

import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import io.happyclaw.domain.HCTextSizeScale
import org.junit.Assert.*
import org.junit.Test

class CockpitTypographyTest {
    @Test fun cockpitRolesDoNotReplaceGlobalMaterialStyles() {
        val local = CockpitTypography()
        assertEquals(18.sp, local.readingBody.fontSize)
        assertEquals(20.sp, local.cardTitle.fontSize)
        assertTrue(local.briefingPoint.fontSize >= 20.sp && local.briefingPoint.fontSize <= 22.sp)
        assertEquals(28.sp, local.instrumentNumber.fontSize)
        val global = happyClawTypography(FontFamily.Default, 1f, carMode = true)
        assertEquals(16.sp, global.bodyLarge.fontSize)
        assertEquals(14.sp, global.titleSmall.fontSize)
    }

    @Test fun drivingKeysUseTheCockpitContrastPairAndLargeReadingRole() {
        val ratio = (CockpitTokens.accent.luminance() + .05f) / (CockpitTokens.drivingOnAccent.luminance() + .05f)
        assertTrue(ratio > 9.8f)
        assertEquals(24.sp, CockpitTypography().drivingConclusion.fontSize)
        assertEquals(36.sp, CockpitTypography(scale = 1.5f).drivingConclusion.fontSize)
    }

    @Test fun preferenceScalesSpacingWhileInstrumentDigitsRemainTabular() {
        for (size in HCTextSizeScale.entries) {
            val scale = size.multiplier.toFloat()
            val local = CockpitTypography(FontFamily.Serif, scale)
            assertEquals(FontFamily.Serif, local.readingBody.fontFamily)
            assertEquals(FontFamily.Serif, local.cardTitle.fontFamily)
            assertEquals(FontFamily.Serif, local.briefingPoint.fontFamily)
            assertEquals(FontFamily.Monospace, local.instrumentNumber.fontFamily)
            assertEquals("tnum", local.instrumentNumber.fontFeatureSettings)
            assertEquals(18.sp * scale, local.readingBody.fontSize)
            assertEquals(28.sp * scale, local.readingBody.lineHeight)
            assertEquals(20.sp * scale, local.cardTitle.fontSize)
            assertEquals(20.sp * scale, local.briefingPoint.fontSize)
            assertEquals(31.sp * scale, local.briefingPoint.lineHeight)
            assertEquals(28.sp * scale, local.instrumentNumber.fontSize)
        }
    }
}
