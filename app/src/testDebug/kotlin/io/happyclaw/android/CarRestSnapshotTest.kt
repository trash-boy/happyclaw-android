package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.CarBriefingItem
import io.happyclaw.domain.HappyClawAppearanceMode
import java.util.Locale
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class CarRestSnapshotTest(viewport: Viewport) {
    data class Viewport(val width: Int, val dark: Boolean) {
        override fun toString() = String.format(Locale.ROOT, "width=%,d-dark=%b", width, dark)
    }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun cases() = listOf(1280, 853, 427).flatMap { width -> listOf(false, true).map { Viewport(width, it) } }
    }

    private val width = viewport.width
    private val dark = viewport.dark

    private val height = if (width == 1280) 800 else 700
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = width, screenHeight = height,
            orientation = if (width > height) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar", showSystemUi = false,
        maxPercentDifference = 0.01,
    )

    @Test fun countdown() = capture(finished = false)
    @Test fun wake() {
        capture(finished = true)
        val context = paparazzi.context
        assertEquals(listOf("小憩结束，期间无紧急事项"), context.restWakeLines(RestSummary(0, 1, emptyList())))
        val cards = (1..6).map { CarBriefingItem("任务", "摘要 $it") }
        assertEquals(listOf("小憩结束，慢慢醒来吧。休息期间有 1 条新动态。", "摘要 1"),
            context.restWakeLines(RestSummary(0, 1, cards.take(1))))
        assertEquals(listOf("小憩结束，慢慢醒来吧。休息期间有 6 条新动态。", "摘要 1", "摘要 2", "摘要 3", "摘要 4",
            "还有 2 条，请在平台中心查看。"), context.restWakeLines(RestSummary(0, 1, cards)))
    }

    private fun capture(finished: Boolean) {
        val mode = if (dark) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.light
        val start = RestTimer.start(20, 0, 0)
        val timer = when {
            finished -> start.tick(start.deadline)
            dark -> start.toggle(90_001)
            else -> start.tick(90_001)
        }
        val actions = mutableListOf<String>()
        val summary = if (finished) RestSummary(0, timer.deadline, listOf(
            "待您确认，选择发布方案。", "最新简报，构建已通过。", "最新简报，周报已生成。",
            "定时任务失败，签到超时。", "第五条不应显示。",
        ).map { CarBriefingItem("任务", it) }) else null
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                val density = androidx.compose.ui.unit.Density(LocalDensity.current.density, if (dark) 2f else 1f)
                CompositionLocalProvider(LocalDensity provides density) {
                    HappyClawTheme(AppearancePreferences(appearanceMode = mode), carMode = true) {
                        CarRestContent("12:38", timer, !finished, finished && !dark,
                            if (finished && dark) R.string.reply_speech_unavailable else null,
                            { actions += it.toString() }, { actions += "extend" }, { actions += "pause" },
                            { actions += "brightness" }, { actions += "mute" }, { actions += "exit" },
                            summary = summary, replay = { actions += "replay" })
                    }
                }
            }
        }
        var checked = false
        val root = object : FrameLayout(paparazzi.context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                val tree = (view.getChildAt(0) as ViewRootForTest).semanticsOwner.rootSemanticsNode
                fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
                val nodes = walk(tree)
                val tags = nodes.mapNotNull { node -> node.config.getOrNull(SemanticsProperties.TestTag)?.let { it to node } }.toMap()
                val controls = mutableListOf("charge", "nap", "lunch", "exit")
                if (!finished) controls += listOf("extend", "pause", "brightness")
                if (finished && !dark) controls += "mute"
                if (summary != null) {
                    val replay = tags.getValue("rest.replay")
                    assertEquals(!dark, replay.config.contains(SemanticsProperties.Disabled))
                    assertTrue(replay.boundsInRoot.height >= 60)
                    assertFalse(replay.boundsInRoot.overlaps(tags.getValue("rest.summary").boundsInRoot))
                    assertEquals(4, tags.keys.count { it.startsWith("rest.summary.") })
                    summary.highlights.forEachIndexed { index, item ->
                        assertEquals(item.speech, tags.getValue("rest.summary.$index").config[SemanticsProperties.Text].single().text)
                    }
                    val more = nodes.single { it.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text ==
                        "还有 1 条，请在平台中心查看。" }
                    if (!dark) assertEquals(more.size.height.toFloat(), more.boundsInRoot.height, 1f)
                    else assertTrue(nodes.any {
                        (it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.maxValue?.invoke() ?: 0f) > 0f
                    })
                } else {
                    assertFalse(tags.containsKey("rest.summary") || tags.containsKey("rest.replay"))
                }
                val clock = tags.getValue("rest.clock")
                assertEquals(width / 2f, clock.boundsInRoot.center.x, 1f)
                assertTrue(clock.size.height > 90)
                val status = tags.getValue("rest.status").config[SemanticsProperties.Text].single().text
                assertEquals(if (finished) "小憩结束" else if (dark) "已暂停 18:30" else "剩余 18:30", status)
                val checkedNodes = (controls + listOf("clock", "status")).map { tags.getValue("rest.$it") }
                for ((index, node) in checkedNodes.withIndex()) {
                    val bounds = node.boundsInRoot
                    assertEquals(node.size.width.toFloat(), bounds.width, 1f)
                    assertEquals(node.size.height.toFloat(), bounds.height, 1f)
                    assertTrue("Outside viewport: $bounds", bounds.top >= 0 && bounds.bottom <= height &&
                        bounds.left >= 0 && bounds.right <= width)
                    if (index < controls.size) {
                        assertTrue(node.config.contains(SemanticsActions.OnClick))
                        assertTrue(bounds.width >= 56 && bounds.height >= 56)
                    }
                    assertFalse(checkedNodes.take(index).any { it.boundsInRoot.overlaps(bounds) })
                }
                if (!checked) {
                    controls.forEach { id ->
                        assertTrue(tags.getValue("rest.$id").config[SemanticsActions.OnClick].action!!.invoke())
                    }
                    val expected = when {
                        finished && !dark -> List(controls.size) { "mute" }
                        finished -> listOf("10", "20", "30", "exit")
                        else -> listOf("10", "20", "30", "exit", "extend", "pause", "brightness")
                    }
                    assertEquals(expected, actions)
                    if (finished && dark) {
                        assertTrue(tags.getValue("rest.replay").config[SemanticsActions.OnClick].action!!.invoke())
                        assertEquals(expected + "replay", actions)
                    }
                }
                checked = true
            }
        }
        root.addView(view)
        paparazzi.snapshot(root)
        assertTrue(checked)
    }
}
