package io.happyclaw.android

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CockpitMetricsTest {
    @Test fun standardKeepsMaterialTargetAndExistingPhoneArtwork() {
        with(CockpitMetrics.Standard) {
            assertEquals(48.dp, touchTarget)
            assertEquals(20.dp, iconSize)
            assertEquals(32.dp, avatarSize)
            assertEquals(56.dp, sessionMinHeight)
            assertEquals(0.dp, actionGap)
        }
    }

    @Test fun cockpitTargetsLeaveRoomForArtworkAndSeparation() {
        with(CockpitMetrics.Cockpit) {
            assertTrue(touchTarget >= 56.dp)
            assertEquals(24.dp, iconSize)
            assertTrue(sessionMinHeight >= 64.dp)
            assertEquals(40.dp, avatarSize)
            assertTrue(sessionMinHeight >= avatarSize + 24.dp)
            assertTrue(actionGap > CockpitMetrics.Standard.actionGap)
        }
    }
}
