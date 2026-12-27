package io.happyclaw.design

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import io.happyclaw.domain.HCTextSizeScale
import org.junit.Assert.*
import org.junit.Test

class CarTypographyTest {
    @Test fun metadataFloorAppliesAfterPreferenceScalingAndPreservesLargerSizes() {
        for (size in HCTextSizeScale.entries) {
            val scale = size.multiplier.toFloat()
            val phone = happyClawTypography(FontFamily.Serif, scale)
            val car = happyClawTypography(FontFamily.Serif, scale, carMode = true)
            assertEquals(11f * scale, phone.labelSmall.fontSize.value, .001f)
            assertEquals(12f * scale, phone.labelMedium.fontSize.value, .001f)
            assertEquals(12f * scale, phone.bodySmall.fontSize.value, .001f)
            for ((original, adapted) in listOf(phone.labelSmall to car.labelSmall,
                phone.labelMedium to car.labelMedium, phone.bodySmall to car.bodySmall)) {
                assertTrue("$size", adapted.fontSize >= 12.sp)
                assertEquals(maxOf(12f, original.fontSize.value), adapted.fontSize.value, .001f)
                assertEquals(original.lineHeight.value / original.fontSize.value,
                    adapted.lineHeight.value / adapted.fontSize.value, .001f)
                assertEquals(FontFamily.Serif, adapted.fontFamily)
            }
            assertEquals(phone.titleSmall, car.titleSmall)
            assertEquals(phone.bodyLarge, car.bodyLarge)
        }
    }
}
