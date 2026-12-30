package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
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

class PlatformAdaptiveUiTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = 1100, screenHeight = 800, orientation = ScreenOrientation.LANDSCAPE,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        snapshotHandler = HtmlReportWriter(),
    )

    @Test fun commuteBriefingReflowsLargeControlsAndShowsProgressAndEmptyState() {
        val cards = listOf(CarBriefingItem("晨报", "早安"), CarBriefingItem("安排", "请查收"))
        var step by mutableIntStateOf(0)
        render(3, {
            val wide = step == 0
            val mode = if (wide) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.light
            HappyClawTheme(AppearancePreferences(appearanceMode = mode), carMode = true) {
                Box(Modifier.width(if (wide) 1100.dp else 393.dp)) {
                    CarBriefingContent(if (step == 2) emptyList() else cards,
                        BriefingPlayback(index = step.coerceAtMost(1), playing = wide, rate = if (wide) 1f else 1.25f),
                        {}, {}, {}, { step++ }, { step++ })
                }
            }
        }) { frame, nodes ->
            val tags = nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
            assertTrue("briefing.back" in tags)
            if (frame == 2) {
                assertEquals(listOf("briefing.back"), tags)
                assertTrue(nodes.any { it.hasText("暂无待播内容，祝您一路顺风！") })
                assertFalse(nodes.any { it.hasText("播放") })
            } else {
                val wide = frame == 0
                assertTrue(nodes.any { it.hasText(if (wide) "1 / 2" else "2 / 2") })
                assertTrue(nodes.any { it.hasText(cards[frame].title) })
                val play = nodes.clickable(if (wide) "暂停" else "播放")
                val rate = nodes.clickable(if (wide) "语速 1.0x" else "语速 1.25x")
                val previous = nodes.clickable("上一条")
                val next = nodes.clickable("下一条")
                assertEquals(listOf("briefing.play", "briefing.rate", "briefing.previous", "briefing.next"),
                    listOf(play, rate, previous, next).map { it.config[SemanticsProperties.TestTag] })
                assertTrue(nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == "briefing.body" }
                    .hasText(cards[frame].speech))
                assertEquals(wide, previous.config.contains(SemanticsProperties.Disabled))
                assertEquals(!wide, next.config.contains(SemanticsProperties.Disabled))
                for (item in listOf(play, rate, previous, next)) {
                    assertTrue(item.boundsInRoot.height >= 80f)
                    assertTrue(item.boundsInRoot.right <= if (wide) 1100f else 393f)
                }
                if (wide) assertEquals(play.boundsInRoot.top, next.boundsInRoot.top, 1f)
                else assertTrue(next.boundsInRoot.top > play.boundsInRoot.bottom)
                assertTrue((if (wide) next else rate).config[SemanticsActions.OnClick].action!!.invoke())
            }
        }
    }

    @Test fun chatShortcutsKeepChatSelectedAndReturnToTheConversation() {
        render(5, { DesignPreview(PreviewScreen.ShellChat, carMode = true) }) { step, nodes ->
            fun tag(value: String) = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == value }
            assertTrue(tag("nav.tab.chat").config[SemanticsProperties.Selected])
            assertFalse(tag("nav.tab.platform").config[SemanticsProperties.Selected])
            assertFalse(nodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "shell.reconnect" })
            val button = when (step) {
                0 -> tag("chat.appearance")
                2 -> tag("chat.settings")
                4 -> { tag("composer.input"); return@render }
                else -> {
                    assertTrue(nodes.any { it.hasText(if (step == 1) "外观与主题" else "账号与服务器设置") })
                    val back = nodes.single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("返回") == true }
                    generateSequence(back) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                }
            }
            assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
        }
    }

    @Test fun hubReflowsWithinTheSameLandscapeWindow() {
        val state = designPreviewState()
        var width by mutableStateOf(599.dp)
        render(3, {
            HappyClawTheme(AppearancePreferences()) {
                Box(Modifier.width(width)) { PlatformHubContent(state, "", {}, {}, {}) }
            }
        }) { step, nodes ->
            if (step == 0) {
                val memory = nodes.clickable("工作区记忆").boundsInRoot
                val work = nodes.clickable("工作项队列").boundsInRoot
                assertEquals(memory.left, work.left, 1f)
                assertTrue(work.top >= memory.bottom)
                width = 800.dp
            } else {
                val vault = nodes.clickable("密码管理").boundsInRoot
                val skills = nodes.clickable("Skills 技能库").boundsInRoot
                val mcp = nodes.clickable("MCP 服务器").boundsInRoot
                assertEquals(vault.top, skills.top, 1f)
                assertTrue(skills.left > vault.right)
                if (step == 1) {
                    assertTrue(mcp.top >= vault.bottom)
                    width = 1100.dp
                } else {
                    assertEquals(vault.top, mcp.top, 1f)
                    assertTrue(mcp.left > skills.right)
                }
            }
        }
    }

    @Test fun agentBackClearsOnlyTheDetailInBothLayouts() {
        val owner = object : OnBackPressedDispatcherOwner {
            override val onBackPressedDispatcher = OnBackPressedDispatcher()
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val dispatcher = owner.onBackPressedDispatcher
        val state = designPreviewState()
        var width by mutableStateOf(1100.dp)
        render(6, {
            CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalOnBackPressedDispatcherOwner provides owner) {
                HappyClawTheme(AppearancePreferences()) { Box(Modifier.width(width)) { AgentsScreen(state) } }
            }
        }) { step, nodes ->
            val detail = nodes.firstOrNull { it.hasText("IDENTITY · 身份与职责") }
            val listVisible = nodes.any { it.hasText("⚡ 运维值守") }
            when (step) {
                0, 2 -> {
                    assertTrue(listVisible)
                    assertNull(detail)
                    assertFalse(dispatcher.hasEnabledCallbacks())
                    assertTrue(nodes.clickable("✦ 客户端架构师").config[SemanticsActions.OnClick].action!!.invoke())
                }
                1 -> {
                    assertTrue(listVisible)
                    assertTrue(detail!!.boundsInRoot.left > nodes.clickable("⚡ 运维值守").boundsInRoot.right)
                    assertTrue(dispatcher.hasEnabledCallbacks())
                    dispatcher.onBackPressed()
                }
                3 -> {
                    assertNotNull(detail)
                    width = 393.dp
                }
                4 -> {
                    assertFalse(listVisible)
                    assertNotNull(detail)
                    assertTrue(dispatcher.hasEnabledCallbacks())
                    dispatcher.onBackPressed()
                }
                5 -> {
                    assertTrue(listVisible)
                    assertNull(detail)
                    assertFalse(dispatcher.hasEnabledCallbacks())
                }
            }
        }
    }

    @Test fun automations() = checkList(PreviewScreen.Automations)
    @Test fun skills() = checkList(PreviewScreen.Skills)
    @Test fun mcp() = checkList(PreviewScreen.McpServers)
    @Test fun vault() = checkList(PreviewScreen.VaultList)
    @Test fun channels() = checkList(PreviewScreen.Channels)
    @Test fun inbox() = checkList(PreviewScreen.Inbox)

    private fun checkList(screen: PreviewScreen) {
        var width by mutableStateOf(1100.dp)
        render(2, {
            Box(Modifier.width(width)) { DesignPreview(screen, dark = width == 1100.dp) }
        }) { step, nodes ->
            val list = nodes.single { it.config.contains(SemanticsActions.ScrollToIndex) }.boundsInRoot
            assertEquals("$screen must be centered", width.value / 2, list.center.x, 1f)
            assertTrue("$screen must fit its pane", list.width <= minOf(960f, width.value))
            assertEquals("$screen must use the available reading width", minOf(960f, width.value - 32f), list.width, 1f)
            if (screen == PreviewScreen.Channels) {
                assertTrue(nodes.any { it.hasText("已连接") })
                assertTrue(nodes.any { it.hasText("已停用") })
                assertTrue(nodes.any { it.hasText("discord · 空闲 · 已挂载 1 个群/会话") })
                assertFalse(nodes.any { node -> node.config.getOrNull(SemanticsProperties.Text)?.any {
                    "connected" in it.text || "idle" in it.text
                } == true })
            }
            if (screen == PreviewScreen.Inbox) {
                assertTrue(nodes.any { it.hasText("待批准") })
                assertTrue(nodes.any { it.hasText("失败") })
                assertTrue(nodes.any { it.hasText("执行中") })
            }
            if (step == 0) width = 393.dp
        }
    }

    private fun SemanticsNode.hasText(label: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true

    private fun List<SemanticsNode>.clickable(label: String): SemanticsNode =
        generateSequence(first { it.hasText(label) }) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }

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
