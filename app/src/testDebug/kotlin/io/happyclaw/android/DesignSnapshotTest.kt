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

/** The same six composables as @Preview, in both appearances and window classes. */
@RunWith(Parameterized::class)
class DesignSnapshotTest(private val screen: PreviewScreen, private val dark: Boolean, private val tablet: Boolean) {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = if (tablet) 1100 else 390,
            screenHeight = if (tablet) 800 else 900,
            orientation = if (tablet) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh"),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        showSystemUi = false,
        maxPercentDifference = 0.0,
    )

    private lateinit var originalZone: TimeZone
    @Before fun fixedTimeZone() { originalZone = TimeZone.getDefault(); TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai")) }
    @After fun restoreTimeZone() { TimeZone.setDefault(originalZone) }

    @Test fun screen() { paparazzi.snapshot { DesignPreview(screen, dark) } }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}-dark={1}-tablet={2}")
        fun cases(): List<Array<Any>> = PreviewScreen.entries.flatMap { screen ->
            listOf(false, true).flatMap { dark -> listOf(false, true).map { tablet -> arrayOf<Any>(screen, dark, tablet) } }
        }
    }
}
