package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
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
import io.happyclaw.domain.CarBriefingItem
import io.happyclaw.domain.HappyClawAppearanceMode
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CarBriefingV2UiTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = 1640, screenHeight = 960, orientation = ScreenOrientation.LANDSCAPE,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        snapshotHandler = HtmlReportWriter(),
    )

    @Test fun dualPaneQueueJumpSilentSummaryAndNarrowFoldWorkCleanly() {
        val cards = listOf(
            CarBriefingItem("研发晨报", "最新简报，研发晨报。构建全绿。", id = "report:morning:1",
                categoryLabel = "最新简报", bullets = listOf("构建全绿", "无阻断工单")),
            CarBriefingItem("发布确认", "待您确认，发布确认。请核对。", id = "work:2",
                categoryLabel = "待您确认", bullets = listOf("等待核对签名", "准备上线")),
            CarBriefingItem("巡检简报", "最新简报，巡检简报。服务健康。", id = "report:ops:3",
                categoryLabel = "最新简报"),
        )
        var selected by mutableIntStateOf(0)
        var wide by mutableStateOf(true)

        render(3, {
            HappyClawTheme(AppearancePreferences(appearanceMode = HappyClawAppearanceMode.dark), carMode = true) {
                Box(Modifier.size(if (wide) 1640.dp else 540.dp, 960.dp)) {
                    CarBriefingContent(
                        queue = cards,
                        state = BriefingPlayback(index = selected, silentMode = true, track = SpeechTrack.SilentSummary),
                        back = {},
                        toggle = {},
                        previous = { if (selected > 0) selected-- },
                        next = { if (selected < cards.lastIndex) selected++ },
                        speed = {},
                        selectItem = { selected = it },
                    )
                }
            }
        }) { step, nodes ->
            fun List<SemanticsNode>.byTag(tag: String) = single { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
            when (step) {
                0 -> {
                    val play = nodes.byTag("briefing.play")
                    val queue = nodes.byTag("briefing.queue")
                    assertNotNull(nodes.byTag("briefing.silent"))
                    assertFalse(nodes.any { node ->
                        node.config.getOrNull(SemanticsProperties.Text)?.any { "检查系统语音合成引擎" in it.text } == true
                    })
                    assertTrue(queue.boundsInRoot.left > play.boundsInRoot.right)
                    assertTrue(nodes.byTag("briefing.queue.2").config[SemanticsActions.OnClick].action!!.invoke())
                }
                1 -> {
                    assertTrue(nodes.byTag("briefing.progress").config[SemanticsProperties.Text].any { it.text == "3 / 3" })
                    wide = false
                }
                2 -> {
                    assertTrue(nodes.byTag("briefing.queue").boundsInRoot.top >= nodes.byTag("briefing.body").boundsInRoot.bottom)
                }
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
