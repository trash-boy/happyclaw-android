package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.CarDestination
import io.happyclaw.domain.HappyClawAppearanceMode
import io.happyclaw.kit.CockpitSnapshot
import io.happyclaw.kit.CockpitSnapshotStatus
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CockpitContextDeckUiTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = 1640, screenHeight = 960, orientation = ScreenOrientation.LANDSCAPE,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        snapshotHandler = HtmlReportWriter(),
    )

    @Test fun deckRendersPartialSnapshotWithoutZeroesWorkspaceFallbackParkingAndReadOnlyInbox() {
        val base = designPreviewState().copy(isDemo = false, connection = ConnectionState.connected)
        var withPartialSnapshot by mutableStateOf(true)
        var hasMapApp by mutableStateOf(false)

        render(2, {
            val activeState = if (withPartialSnapshot) {
                base.copy(
                    platform = base.platform.copy(
                        cockpitSnapshot = CockpitSnapshot(
                            status = CockpitSnapshotStatus.Partial,
                            capturedAt = "2027-01-01T08:30:00Z",
                            socPercent = 68,
                            rangeKm = null,
                            tripDistanceKm = null,
                            energyKwhPer100Km = 16.2,
                        )
                    )
                )
            } else {
                base.copy(platform = base.platform.copy(cockpitSnapshot = null))
            }
            HappyClawTheme(AppearancePreferences(appearanceMode = HappyClawAppearanceMode.dark), carMode = true) {
                CompositionLocalProvider(LocalCockpitActions provides CockpitActions({}, {})) {
                    Box(Modifier.width(348.dp)) {
                        CockpitContextDeck(
                            state = activeState,
                            parkingMemo = ParkingSpotMemo("B2 层 C08 柱旁", 1_700_000_000_000L),
                            onOpenParkingEditor = {},
                            onReadParkingMemo = {},
                            onClearParkingMemo = {},
                        )
                        EvaNavigationDialog(
                            destination = CarDestination("杭州东站", "30.29,120.21"),
                            hasContainerMap = hasMapApp,
                            onCopyDestination = {},
                            onOpenContainerMap = {},
                            onDismiss = {},
                        )
                    }
                }
            }
        }) { step, nodes ->
            fun List<SemanticsNode>.byTag(tag: String) = single { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
            fun SemanticsNode.allTexts(): List<String> =
                config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + children.flatMap { it.allTexts() }

            assertNotNull(nodes.byTag("chat.deck.briefingCard"))
            assertNotNull(nodes.byTag("chat.deck.parkingCard"))
            assertTrue(nodes.byTag("chat.deck.parking.note").allTexts().contains("B2 层 C08 柱旁"))
            // Inbox card must never expose blind approve or stop actions.
            val inboxTexts = nodes.byTag("chat.deck.inboxCard").allTexts()
            assertFalse(inboxTexts.any { it == "批准" || it == "停止工作项" })

            if (step == 0) {
                assertTrue(nodes.byTag("chat.deck.telemetry.soc").allTexts().contains("68%"))
                assertTrue(nodes.byTag("chat.deck.telemetry.range").allTexts().contains("--"))
                assertTrue(nodes.byTag("chat.deck.telemetry.trip").allTexts().contains("--"))
                // No map receiver in Jituo sandbox -> secondary map button hidden.
                assertFalse(nodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "eva.nav.map" })
                withPartialSnapshot = false
                hasMapApp = true
            } else {
                // Real account without vehicle connector -> Workspace posture card, zero fake car SOC.
                val telemetryTexts = nodes.byTag("chat.deck.telemetryCard").allTexts()
                assertTrue(telemetryTexts.contains("工作区态势"))
                assertFalse(telemetryTexts.contains("82%"))
                assertTrue(nodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "eva.nav.map" })
            }
        }
    }

    private fun render(steps: Int, content: @Composable () -> Unit, check: (Int, List<SemanticsNode>) -> Unit) {
        val view = ComposeView(paparazzi.context).apply { setContent { Box(Modifier.fillMaxSize()) { content() } } }
        fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
        var checks = 0
        val root = object : FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                if (++frame % 6 == 0 && checks < steps) {
                    val owner = (view.getChildAt(0) as ViewRootForTest).semanticsOwner
                    check(checks++, nodes(owner.unmergedRootSemanticsNode))
                }
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = steps * 200L + 100L, fps = 30)
        assertEquals(steps, checks)
    }
}
