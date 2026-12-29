package io.happyclaw.android

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.HCTextSizeScale
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CarRestLayoutUiTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(screenWidth = 427, screenHeight = 700,
            density = com.android.resources.Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh"),
        theme = "android:style/Theme.Material.Light.NoActionBar", showSystemUi = false,
        snapshotHandler = HtmlReportWriter(),
    )

    @Test fun narrowSplitKeepsExitVisibleWithLargeTextAndSystemBars() {
        var status = 0
        var checked = false
        paparazzi.snapshot {
            SnapshotWindowInsets(onInsets = { top, _ -> status = top }, onLayout = { root ->
                if (status == 24) {
                    fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
                    val nodes = descendants(root)
                    val exit = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == "rest.exit" }
                    assertTrue("Exit clipped: ${exit.boundsInRoot}, size ${exit.size}",
                        exit.boundsInRoot.height == exit.size.height.toFloat() && exit.boundsInRoot.bottom <= 676f)
                    assertTrue(exit.size.height >= 56)
                    assertEquals(0f, nodes.single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
                        .config[SemanticsProperties.VerticalScrollAxisRange].maxValue(), 0f)
                    checked = true
                }
            }) {
                CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                    HappyClawTheme(AppearancePreferences(textSize = HCTextSizeScale.extraLarge), carMode = true) {
                        CarRestContent("12:38", RestTimer.start(20, 0, 0).toggle(0), true, false, null,
                            {}, {}, {}, {}, {}, {})
                    }
                }
            }
        }
        assertTrue("Missing frame with system bars", checked)
    }
}
