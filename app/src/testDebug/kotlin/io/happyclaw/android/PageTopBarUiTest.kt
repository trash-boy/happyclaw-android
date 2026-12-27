package io.happyclaw.android

import android.graphics.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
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
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.HappyClawFixtures
import io.happyclaw.domain.PlatformDestination
import io.happyclaw.domain.credentialApps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

class PageTopBarUiTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = 393,
            screenHeight = 873,
            softButtons = false,
            density = Density.MEDIUM,
            xdpi = 160,
            ydpi = 160,
            locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        snapshotHandler = HtmlReportWriter(),
    )

    @Test fun pageTopBarAlignsBackTitleAndActionsOnSingleRow() {
        var backClicks = 0
        var refreshClicks = 0
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(AppearancePreferences()) {
                    PageTopBar(title = "外观与主题", onBack = { backClicks++ }) {
                        ActionIcon(Icons.Rounded.Refresh, "刷新") { refreshClicks++ }
                    }
                }
            }
        }
        var checks = 0
        frames(view) { frame ->
            when (frame) {
                5 -> {
                    assertSingleLineTopBar(view, "外观与主题", expectedActionDesc = "刷新")
                    clickContentDescription(view, "返回")
                    clickContentDescription(view, "刷新")
                    checks++
                }
                10 -> {
                    assertEquals(1, backClicks)
                    assertEquals(1, refreshClicks)
                    checks++
                }
            }
        }
        assertEquals(2, checks)
    }

    @Test fun settingsAndAccountScreensUseSingleLinePageTopBar() {
        var appearanceBack = 0
        var accountBack = 0
        var showAccount by mutableStateOf(false)
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(AppearancePreferences()) {
                    if (!showAccount) {
                        AppearanceScreen(AppearancePreferences(), {}, { appearanceBack++ })
                    } else {
                        AccountScreen(designPreviewState(), {}, {}, { accountBack++ })
                    }
                }
            }
        }
        var checks = 0
        frames(view) { frame ->
            when (frame) {
                5 -> {
                    assertSingleLineTopBar(view, "外观与主题")
                    clickContentDescription(view, "返回")
                    showAccount = true
                    checks++
                }
                12 -> {
                    assertEquals(1, appearanceBack)
                    assertSingleLineTopBar(view, "账号与服务器设置")
                    clickContentDescription(view, "返回")
                    checks++
                }
                18 -> {
                    assertEquals(1, accountBack)
                    checks++
                }
            }
        }
        assertEquals(3, checks)
    }

    @Test fun platformScreensUseSingleLinePageTopBarWithoutTextBackButton() {
        var mode by mutableStateOf(0)
        var backCount = 0
        val memory = HappyClawFixtures.memories.first()
        val workItem = HappyClawFixtures.workItems.first()
        val automation = HappyClawFixtures.automations.first()
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                val scope = rememberCoroutineScope()
                var state by remember { mutableStateOf(designPreviewState()) }
                val store = remember { PlatformStore({ null }, { scope }, { state }, { state = it(state) }, {}) }
                HappyClawTheme(AppearancePreferences()) {
                    when (mode) {
                        0 -> PlatformPage(PlatformDestination.skills, false, state, store, { backCount++ }) { _, _ -> }
                        1 -> MemoryDetail(memory, state.data.selectedWorkspaceJid, state, store) { backCount++ }
                        2 -> WorkDetail(workItem, state, store, { backCount++ }) { _, _ -> }
                        else -> AutomationRunsPage(automation.id, state, store, { backCount++ }) { _, _ -> }
                    }
                }
            }
        }
        var checks = 0
        frames(view, end = 1200) { frame ->
            when (frame) {
                5 -> {
                    assertSingleLineTopBar(view, "Skills 技能库", expectedActionDesc = "刷新")
                    clickContentDescription(view, "返回")
                    mode = 1
                    checks++
                }
                12 -> {
                    assertEquals(1, backCount)
                    assertSingleLineTopBar(view, "记忆详情")
                    clickContentDescription(view, "返回")
                    mode = 2
                    checks++
                }
                19 -> {
                    assertEquals(2, backCount)
                    assertSingleLineTopBar(view, workItem.title)
                    clickContentDescription(view, "返回")
                    mode = 3
                    checks++
                }
                26 -> {
                    assertEquals(3, backCount)
                    assertSingleLineTopBar(view, automation.name, expectedActionDesc = "刷新")
                    clickContentDescription(view, "返回")
                    checks++
                }
                32 -> {
                    assertEquals(4, backCount)
                    checks++
                }
            }
        }
        assertEquals(5, checks)
    }

    @Test fun agentsDetailAndVaultUseSingleLinePageTopBar() {
        var showVault by mutableStateOf(false)
        var vaultBack = 0
        val firstAgent = HappyClawFixtures.agentProfiles.first()
        val expectedAgentTitle = listOfNotNull(firstAgent.avatarEmoji?.takeIf { it.isNotBlank() }, firstAgent.name).joinToString(" ")
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                val state = remember { designPreviewState() }
                HappyClawTheme(AppearancePreferences()) {
                    if (!showVault) {
                        Column(Modifier.fillMaxSize().padding(16.dp)) {
                            AgentsScreen(state)
                        }
                    } else {
                        VaultContent(VaultState(apps = HappyClawFixtures.credentialApps), back = { vaultBack++ })
                    }
                }
            }
        }
        var checks = 0
        frames(view, end = 1200) { frame ->
            when (frame) {
                5 -> {
                    clickText(view, expectedAgentTitle)
                    checks++
                }
                12 -> {
                    assertSingleLineTopBar(view, expectedAgentTitle)
                    clickContentDescription(view, "返回")
                    checks++
                }
                19 -> {
                    assertTrue(nodes(view).any { hasText(it, "✦ 客户端架构师") })
                    showVault = true
                    checks++
                }
                26 -> {
                    assertSingleLineTopBar(view, "密码管理", expectedActionDesc = "刷新")
                    clickContentDescription(view, "返回")
                    checks++
                }
                32 -> {
                    assertEquals(1, vaultBack)
                    checks++
                }
            }
        }
        assertEquals(5, checks)
    }

    private fun assertSingleLineTopBar(view: ComposeView, expectedTitle: String, expectedActionDesc: String? = null) {
        val all = nodes(view)
        assertFalse("Secondary page must not render a bare text back button", all.any { hasText(it, "返回") })
        val backNode = all.firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("返回") == true }
        assertTrue("Expected back icon button with contentDescription '返回'", backNode != null)
        val titleNode = all.firstOrNull { hasText(it, expectedTitle) }
        assertTrue("Expected title '$expectedTitle'", titleNode != null)
        assertTrue(
            "Back icon and title must be aligned on a single horizontal row",
            abs(backNode!!.boundsInRoot.center.y - titleNode!!.boundsInRoot.center.y) <= 6f,
        )
        assertTrue(
            "Title must be placed to the right of the back icon",
            titleNode.boundsInRoot.left >= backNode.boundsInRoot.right,
        )
        if (expectedActionDesc != null) {
            val actionNode = all.firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(expectedActionDesc) == true }
            assertTrue("Expected trailing action '$expectedActionDesc'", actionNode != null)
            assertTrue(
                "Trailing action must sit on the same horizontal row as title",
                abs(actionNode!!.boundsInRoot.center.y - titleNode.boundsInRoot.center.y) <= 6f,
            )
            assertTrue(
                "Trailing action must sit to the right of the back icon",
                actionNode.boundsInRoot.left > backNode.boundsInRoot.right,
            )
        }
    }

    private fun nodes(view: ComposeView): List<SemanticsNode> {
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        return walk((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
    }

    private fun hasText(node: SemanticsNode, text: String) =
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true

    private fun containsText(node: SemanticsNode, text: String): Boolean =
        hasText(node, text) || node.children.any { containsText(it, text) }

    private fun clickText(view: ComposeView, text: String) {
        val action = nodes(view).last { it.config.contains(SemanticsActions.OnClick) && containsText(it, text) }
            .config[SemanticsActions.OnClick]
        assertTrue(action.action!!.invoke())
    }

    private fun clickContentDescription(view: ComposeView, label: String) {
        fun containsDesc(node: SemanticsNode): Boolean =
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
                node.children.any(::containsDesc)
        fun hasClickableDesc(node: SemanticsNode): Boolean =
            (node.config.contains(SemanticsActions.OnClick) && containsDesc(node)) ||
                node.children.any(::hasClickableDesc)
        val action = nodes(view).first { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                containsDesc(node) &&
                node.children.none(::hasClickableDesc)
        }.config[SemanticsActions.OnClick]
        assertTrue(action.action!!.invoke())
    }

    private fun frames(view: ComposeView, end: Long = 800, onFrame: (Int) -> Unit) {
        val root = object : android.widget.FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                onFrame(frame++)
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = end, fps = 30)
    }
}
