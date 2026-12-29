package io.happyclaw.android

import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import org.junit.Before
import org.junit.After
import java.util.TimeZone
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import org.junit.Assert.assertEquals

/** Production screens and full navigation shells in both appearances and window classes.
 * Synthetic platform insets exercise the production Compose inset listeners even though layoutlib
 * has no system bars/IME window. Insets are included inside the captured edge-to-edge viewport.
 */
@RunWith(Parameterized::class)
class DesignSnapshotTest(private val screen: PreviewScreen, private val dark: Boolean, private val tablet: Boolean) {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = if (tablet) 1100 else 393,
            screenHeight = if (tablet) 800 else 873,
            orientation = if (tablet) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh"),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        showSystemUi = false,
        maxPercentDifference = 0.01,
    )

    private lateinit var originalZone: TimeZone
    @Before fun fixedTimeZone() { originalZone = TimeZone.getDefault(); TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai")) }
    @After fun restoreTimeZone() { TimeZone.setDefault(originalZone) }

    @Test fun screen() {
        var systemTop = -1
        paparazzi.snapshot {
            SnapshotWindowInsets(landscape = tablet, onInsets = { top, _ -> systemTop = top }) { DesignPreview(screen, dark) }
        }
        assertEquals("Compose must receive the simulated status bar", 24, systemTop)
    }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}-dark={1}-tablet={2}")
        fun cases(): List<Array<Any>> = PreviewScreen.entries.flatMap { screen ->
            listOf(false, true).flatMap { dark -> listOf(false, true).map { tablet -> arrayOf<Any>(screen, dark, tablet) } }
        }
    }
}
