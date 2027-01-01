package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.CarBriefingItem
import io.happyclaw.domain.CockpitHandedness
import io.happyclaw.domain.HappyClawAppearanceMode
import io.happyclaw.kit.HappyClawJson
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CockpitResizeUiTest {
    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = 1640,
            screenHeight = 960,
            orientation = ScreenOrientation.LANDSCAPE,
            density = Density.MEDIUM,
            xdpi = 160,
            ydpi = 160,
            softButtons = false,
            locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        snapshotHandler = HtmlReportWriter(),
    )

    @Test fun continuousResizeAndSunflowerSlotSwapPreserveIdentityLtrAndBriefingState() {
        // Verify DataStore JSON round-trip for CockpitHandedness
        val encoded = HappyClawJson.encodeToString(
            AppearancePreferences(cockpitHandedness = CockpitHandedness.PassengerRight)
        )
        assertEquals(CockpitHandedness.PassengerRight, decodeAppearance(encoded).cockpitHandedness)

        val steps = listOf(
            1640 to CockpitHandedness.DriverLeft,
            1640 to CockpitHandedness.PassengerRight,
            1280 to CockpitHandedness.DriverLeft,
            1080 to CockpitHandedness.DriverLeft,
            540 to CockpitHandedness.PassengerRight, // < 600dp must ignore PassengerRight
            1080 to CockpitHandedness.DriverLeft,
            1640 to CockpitHandedness.DriverLeft,
        )
        var stepIndex by mutableIntStateOf(0)
        var observedDirection: LayoutDirection? = null
        var initialIds: List<Int>? = null

        val testScope = TestScope()
        val briefingPlayer = CarBriefingPlayer(
            items = listOf(
                CarBriefingItem("早报", "第一条", id = "b1"),
                CarBriefingItem("路况", "第二条", id = "b2"),
            ),
            scope = testScope,
            focus = object : BriefingAudioFocus {
                override fun request(onLoss: () -> Unit) = true
                override fun abandon() {}
            },
            initialProgress = SavedBriefingProgress(lastItemId = "b2", playbackRate = 1.25f),
        ) {
            object : ReplySpeechEngine {
                override val maxLength = 4000
                override suspend fun awaitReady() = true
                override fun setRate(rate: Float) = true
                override suspend fun speak(text: String): Boolean {
                    kotlinx.coroutines.awaitCancellation()
                }
                override fun stop() {}
                override fun shutdown() {}
            }
        }
        briefingPlayer.toggle()

        render(steps.size, {
            val (width, handedness) = steps[stepIndex]
            SnapshotWindowInsets(landscape = width >= 840) {
                Box(Modifier.width(width.dp)) {
                    observedDirection = LocalLayoutDirection.current
                    DesignPreview(
                        screen = PreviewScreen.ShellChat,
                        dark = true,
                        previewDraft = "跨分屏草稿零丢失",
                        carMode = true,
                        cockpitHandedness = handedness,
                    )
                }
            }
        }) { nodes ->
            val (width, handedness) = steps[stepIndex]
            fun List<SemanticsNode>.byTag(tag: String) = single { it.config.getOrNull(SemanticsProperties.TestTag) == tag }

            // Layout direction must NEVER flip to RTL even in PassengerRight mode.
            assertEquals(LayoutDirection.Ltr, observedDirection)

            val timeline = nodes.byTag("chat.timeline")
            val editor = nodes.byTag("composer.input")
            val voice = nodes.byTag("composer.voice")
            val ids = listOf(timeline.id, editor.id)
            if (initialIds == null) initialIds = ids
            assertEquals("Node identity changed at step $stepIndex (${width}dp, $handedness)", initialIds, ids)
            assertEquals("跨分屏草稿零丢失", editor.config[SemanticsProperties.EditableText].text)

            // Briefing player state remains intact across every resize transition.
            assertTrue(briefingPlayer.state.value.playing)
            assertEquals(1, briefingPlayer.state.value.index)
            assertEquals(1.25f, briefingPlayer.state.value.rate, 0f)

            if (width == 1640 && handedness == CockpitHandedness.DriverLeft) {
                val rail = nodes.byTag("nav.tab.chat").boundsInRoot
                val sidebar = nodes.byTag("chat.sidebar").boundsInRoot
                val deck = nodes.byTag("chat.deck").boundsInRoot
                assertTrue(rail.right <= sidebar.left + 1f)
                assertTrue(sidebar.right <= timeline.boundsInRoot.left + 1f)
                assertTrue(timeline.boundsInRoot.right <= deck.left + 1f)
                assertTrue("DriverLeft voice button on left", voice.boundsInRoot.right <= editor.boundsInRoot.left + 1f)
            } else if (width == 1640 && handedness == CockpitHandedness.PassengerRight) {
                val rail = nodes.byTag("nav.tab.chat").boundsInRoot
                val sidebar = nodes.byTag("chat.sidebar").boundsInRoot
                val deck = nodes.byTag("chat.deck").boundsInRoot
                // Outer slots swapped: [ContextDeck] [MainStage] [SessionPane] [NavigationRail]
                assertTrue("Deck should lead on left in PassengerRight: $deck vs ${timeline.boundsInRoot}",
                    deck.right <= timeline.boundsInRoot.left + 1f)
                assertTrue("Sidebar should sit right of timeline in PassengerRight",
                    timeline.boundsInRoot.right <= sidebar.left + 1f)
                assertTrue("Rail should dock on far right in PassengerRight",
                    sidebar.right <= rail.left + 1f)
                assertTrue("PassengerRight voice button moves to passenger-near right side",
                    editor.boundsInRoot.right <= voice.boundsInRoot.left + 1f)
            } else if (width == 540) {
                // < 600dp ignores PassengerRight and uses compact bottom bar.
                assertFalse(nodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "chat.sidebar" })
                assertFalse(nodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "chat.deck" })
            }

            if (stepIndex < steps.lastIndex) stepIndex++
        }
        briefingPlayer.dispose()
    }

    private fun render(steps: Int, content: @Composable () -> Unit, check: (List<SemanticsNode>) -> Unit) {
        val view = ComposeView(paparazzi.context).apply { setContent { Box(Modifier.fillMaxSize()) { content() } } }
        fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
        var checks = 0
        val root = object : FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                if (++frame % 6 == 0 && checks < steps) {
                    val owner = (view.getChildAt(0) as ViewRootForTest).semanticsOwner
                    check(nodes(owner.unmergedRootSemanticsNode))
                    checks++
                }
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = steps * 200L + 100L, fps = 30)
        assertEquals(steps, checks)
    }
}
