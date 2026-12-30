package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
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

    @Test fun emptySummaryCanReplay() = checkSummary(RestSummary(0, 1, emptyList()), false, "小憩结束，期间无紧急事项")

    @Test fun loadingSummaryCannotReplay() = checkSummary(null, true, "正在整理小憩期间的动态…")

    @Test fun failedSummaryDoesNotClaimAnEmptyInbox() = checkSummary(null, false, "暂时无法整理摘要，请在平台中心查看。")

    private fun checkSummary(summary: RestSummary?, loading: Boolean, expected: String) {
        var checked = false
        paparazzi.snapshot {
            SnapshotWindowInsets(onInsets = { _, _ -> }, onLayout = { root ->
                fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
                val nodes = descendants(root)
                val replay = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == "rest.replay" }
                assertEquals(summary == null, replay.config.contains(SemanticsProperties.Disabled))
                assertTrue(nodes.any { it.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text == expected })
                assertTrue(replay.boundsInRoot.height >= 60)
                checked = true
            }) {
                HappyClawTheme(AppearancePreferences(), carMode = true) {
                    CarRestContent("12:38", RestTimer.start(1, 0, 0).tick(60_000), false, false, null,
                        {}, {}, {}, {}, {}, {}, summary, loading)
                }
            }
        }
        assertTrue(checked)
    }

    @Test fun oneSecondTicksKeepStatusSemanticsAndBoundsQuietUntilIntervalOrAction() {
        val initial = RestTimer.start(20, wall = 0, elapsed = 0)
        var timer by mutableStateOf(initial)
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(AppearancePreferences(), carMode = true) {
                    CarRestContent("12:38", timer, true, false, null, {}, {}, {}, {}, {}, {})
                }
            }
        }
        fun statusNode(): SemanticsNode {
            fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
            return descendants((view.getChildAt(0) as ViewRootForTest).semanticsOwner.rootSemanticsNode)
                .single { it.config.getOrNull(SemanticsProperties.TestTag) == "rest.status" }
        }
        val texts = mutableListOf<String>()
        val bounds = mutableListOf<Rect>()
        var frame = 0
        val root = object : FrameLayout(paparazzi.context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                when (++frame) {
                    2 -> {
                        val node = statusNode()
                        texts += node.config[SemanticsProperties.Text].single().text
                        bounds += node.boundsInRoot
                        timer = initial.tick(1_000)
                    }
                    4 -> {
                        val node = statusNode()
                        texts += node.config[SemanticsProperties.Text].single().text
                        bounds += node.boundsInRoot
                        timer = initial.tick(3_000)
                    }
                    6 -> {
                        val node = statusNode()
                        texts += node.config[SemanticsProperties.Text].single().text
                        bounds += node.boundsInRoot
                        timer = initial.tick(4_000).toggle(4_000)
                    }
                    8 -> {
                        val node = statusNode()
                        texts += node.config[SemanticsProperties.Text].single().text
                        bounds += node.boundsInRoot
                    }
                }
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = 1_000L, fps = 10)
        assertEquals(listOf("剩余 20:00", "剩余 20:00", "剩余 19:57", "已暂停 19:56"), texts)
        assertEquals(bounds.first(), bounds[1])
        assertEquals(bounds.first(), bounds[2])
        assertEquals(bounds.first(), bounds[3])
    }
}
