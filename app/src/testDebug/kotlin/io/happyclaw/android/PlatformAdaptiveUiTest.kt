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
import androidx.compose.ui.text.TextLayoutResult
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
import io.happyclaw.kit.CredentialApp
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
            if (detail != null) nodes.checkTopBar("✦ 客户端架构师", refresh = false)
            else assertFalse(nodes.any { it.describes("返回") })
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

    @Test fun memoryDetail() = checkDetail(
        PreviewScreen.Memory, "工作区记忆", designPreviewState().platform.memories.first().title, "记忆详情",
    )

    @Test fun workDetail() = checkDetail(
        PreviewScreen.WorkItems, "工作项队列", designPreviewState().workflow.workItems.first().title,
    )

    @Test fun automationRuns() = checkDetail(
        PreviewScreen.Inbox, "待处理收件箱", designPreviewState().data.automations.first().name, refresh = true,
    )

    private fun checkDetail(screen: PreviewScreen, title: String, item: String, detail: String = item, refresh: Boolean = false) {
        var width by mutableStateOf(320.dp)
        render(4, { Box(Modifier.width(width)) { DesignPreview(screen, dark = true) } }) { step, nodes ->
            if (step == 1 || step == 2) {
                // The work and automation fixtures have long names. Both must fit in full after resizing.
                nodes.checkTopBar(detail, refresh, ellipsized = step == 1 && screen != PreviewScreen.Memory)
                assertFalse(nodes.any { it.config.contains(SemanticsProperties.EditableText) })
                if (step == 1) width = 1100.dp
                else assertTrue(nodes.iconButton("返回").config[SemanticsActions.OnClick].action!!.invoke())
            } else {
                nodes.checkTopBar(title, refresh = true)
                val card = nodes.clickable(item)
                if (step == 0) assertTrue(card.config[SemanticsActions.OnClick].action!!.invoke())
            }
        }
    }

    @Test fun vaultKeepsActionsVisibleForLongTitlesAndDisablesRefreshWhileBusy() {
        val name = "很长的应用名称".repeat(20)
        var busy by mutableStateOf(true)
        var backs = 0
        var refreshes = 0
        render(2, {
            HappyClawTheme(AppearancePreferences(), carMode = true) {
                Box(Modifier.width(320.dp)) {
                    VaultContent(
                        VaultState(selected = CredentialApp("id", name, "app"), busy = busy), audit = !busy,
                        back = { backs++ }, refresh = { refreshes++ },
                    )
                }
            }
        }) { step, nodes ->
            val loading = step == 0
            nodes.checkTopBar(if (loading) name else "审计记录", refresh = true, ellipsized = loading)
            val refresh = nodes.iconButton("刷新")
            assertEquals(loading, refresh.config.contains(SemanticsProperties.Disabled))
            assertTrue(refresh.boundsInRoot.right <= 320f)
            if (loading) {
                assertTrue(nodes.iconButton("返回").config[SemanticsActions.OnClick].action!!.invoke())
                busy = false
            } else {
                assertTrue(refresh.config[SemanticsActions.OnClick].action!!.invoke())
            }
        }
        assertEquals(1, backs)
        assertEquals(1, refreshes)
    }

    @Test fun settingsWithoutActionsFitBothPaneWidths() {
        var wide by mutableStateOf(true)
        render(2, {
            Box(Modifier.width(if (wide) 1100.dp else 320.dp)) {
                DesignPreview(PreviewScreen.Appearance, dark = wide)
            }
        }) { _, nodes ->
            nodes.checkTopBar("外观与主题", refresh = false)
            wide = false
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

    private fun List<SemanticsNode>.checkTopBar(title: String, refresh: Boolean, ellipsized: Boolean = false) {
        assertFalse(any { it.hasText("返回") })
        val back = iconButton("返回").boundsInRoot
        // In the two-pane agent view the selected list item has the same name as the title.
        val text = single { it.hasText(title) && it.boundsInRoot.left >= back.right }
        val bounds = text.boundsInRoot
        assertTrue(back.width > 0 && bounds.width > 0)
        assertEquals(back.center.y, bounds.center.y, 1f)
        val layouts = mutableListOf<TextLayoutResult>()
        assertTrue(text.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
        assertEquals(1, layouts.single().lineCount)
        assertEquals(ellipsized, layouts.single().isLineEllipsized(0))
        assertEquals(refresh, any { it.describes("刷新") })
        if (refresh) {
            val action = iconButton("刷新").boundsInRoot
            assertTrue(bounds.right <= action.left && action.width > 0)
            assertEquals(back.center.y, action.center.y, 1f)
        }
    }

    private fun SemanticsNode.describes(label: String) =
        config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true

    private fun List<SemanticsNode>.iconButton(label: String) =
        generateSequence(single { it.describes(label) }) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }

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
