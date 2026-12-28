package io.happyclaw.android

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InsetBottomSheetPolicyTest {
    @Test fun landscapeSwitchesAt760DpIncludingShortCarWindows() {
        assertFalse(useWideSheetDialog(759.9.dp, 540.dp))
        assertTrue(useWideSheetDialog(760.dp, 540.dp))
        assertTrue(useWideSheetDialog(760.dp, 759.dp))
        assertTrue(useWideSheetDialog(1280.dp, 720.dp))
    }

    @Test fun phonesPortraitTabletsAndSquareWindowsKeepTheMaterialSheet() {
        assertFalse(useWideSheetDialog(393.dp, 873.dp))
        assertFalse(useWideSheetDialog(720.dp, 393.dp))
        assertFalse(useWideSheetDialog(800.dp, 1100.dp))
        assertFalse(useWideSheetDialog(760.dp, 760.dp))
        assertFalse(useWideSheetDialog(1280.dp, 0.dp))
    }

    @Test fun dialogWidthScalesBetweenLimitsAndRespectsTheSafeArea() {
        assertEquals(520.dp, wideSheetWidth(728.dp)) // 760dp window with a 32dp cutout
        assertEquals(560.dp, wideSheetWidth(800.dp))
        assertEquals(640.dp, wideSheetWidth(1280.dp))
        assertEquals(480.dp, wideSheetWidth(480.dp))
        assertEquals(0.dp, wideSheetWidth(0.dp))
    }
}
