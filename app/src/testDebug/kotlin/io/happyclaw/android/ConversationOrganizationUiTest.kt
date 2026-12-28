package io.happyclaw.android

import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import com.android.resources.Density
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.*
import io.happyclaw.kit.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Production interactions over local layoutlib frames; no connected device is used. */
class ConversationOrganizationUiTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(screenWidth = 393, screenHeight = 873, softButtons = false,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, locale = "zh"),
        theme = "android:style/Theme.Material.Light.NoActionBar", snapshotHandler = HtmlReportWriter())

    @Test fun longHumanTextExpandsAndCollapses() {
        val message = HappyClawFixtures.initialMessages.first().copy(content = "用户消息内容".repeat(40))
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(AppearancePreferences()) { Column(Modifier.fillMaxSize()) { MessageSurface(message) { CollapsibleUserText(message) } } }
        } }
        var collapsedHeight = 0f
        var checks = 0
        frames(view) { frame ->
            when (frame) {
                5 -> {
                    val contentBounds = textNode(view, message.content).boundsInRoot
                    val expandBounds = textNode(view, "展开").boundsInRoot
                    val toggleBounds = clickableTextNode(view, "展开").boundsInRoot
                    collapsedHeight = contentBounds.height
                    assertEquals("Expand label must align left with message content", contentBounds.left, expandBounds.left, 1f)
                    val density = view.resources.displayMetrics.density
                    assertTrue("Expand toggle must stay below 36 dp", toggleBounds.height < 36f * density)
                    assertTrue("Gap between collapsed text and expand label must stay within 12 dp", expandBounds.top - contentBounds.bottom <= 12f * density)
                    clickText(view, "展开")
                    checks++
                }
                10 -> {
                    val contentBounds = textNode(view, message.content).boundsInRoot
                    val collapseBounds = textNode(view, "收起").boundsInRoot
                    assertTrue(contentBounds.height > collapsedHeight)
                    assertEquals("Collapse label must align left with message content", contentBounds.left, collapseBounds.left, 1f)
                    clickText(view, "收起")
                    checks++
                }
                15 -> {
                    assertEquals(collapsedHeight, textNode(view, message.content).boundsInRoot.height, .1f)
                    assertNotNull(textNode(view, "展开"))
                    checks++
                }
            }
        }
        assertEquals(3, checks)
    }

    @Test fun automationPromptExpandsInlineAndRepliesRemainInItsCard() {
        val rows = conversationRows(HappyClawFixtures.initialMessages.drop(2))
        val prompt = rows.first().message
        val view = ComposeView(paparazzi.context).apply { setContent {
            val scope = rememberCoroutineScope()
            val store = remember { WorkflowStore({ null }, { scope }, { AppState() }, {}, {}) }
            HappyClawTheme(AppearancePreferences()) { Column(Modifier.fillMaxSize()) { AutomationTurnCard(rows.first(), AppState(), store) } }
        } }
        var collapsedHeight = 0f
        var checks = 0
        frames(view) { frame -> when (frame) {
            5 -> { collapsedHeight = textNode(view, prompt.content).boundsInRoot.height; clickText(view, prompt.content); checks++ }
            10 -> { assertTrue(textNode(view, prompt.content).boundsInRoot.height > collapsedHeight); assertNotNull(textNodeContaining(view, "签到完成")); checks++ }
        } }
        assertEquals(2, checks)
    }

    @Test fun chatFiltersKeepWholeAutomationTurnsTogether() {
        val base = designPreviewState()
        val key = base.composerKey()!!
        val human = HappyClawFixtures.initialMessages.first().copy(content = "人工对话标记")
        val chat = ChatSessionState(messages = listOf(human) + HappyClawFixtures.initialMessages.takeLast(2))
        val state = base.copy(workflow = WorkflowState(chats = mapOf(key to chat)))
        val view = ComposeView(paparazzi.context).apply { setContent {
            val scope = rememberCoroutineScope()
            val store = remember { WorkflowStore({ null }, { scope }, { state }, {}, {}) }
            HappyClawTheme(AppearancePreferences()) { Column(Modifier.fillMaxSize()) { ChatConversation(state, store, { _, _ -> }) } }
        } }
        var checks = 0
        frames(view) { frame -> when (frame) {
            5 -> { clickText(view, "对话"); checks++ }
            10 -> { assertNotNull(textNode(view, human.content)); assertFalse(hasTextContaining(view, "今日重点")); clickText(view, "定时任务"); checks++ }
            18 -> { assertFalse(hasTextContaining(view, human.content)); assertNotNull(textNodeContaining(view, "今日重点")); checks++ }
        } }
        assertEquals(3, checks)
    }

    @Test fun sessionMenuDismissesBeforeActionsAndRespectsRenameRestrictions() {
        val pinned = SessionInfo("s", "会话", pinnedAt = "2026-12-05T11:30:00Z")
        var session by mutableStateOf(pinned)
        var workspace by mutableStateOf(HappyClawFixtures.workspaces.first().copy(readOnly = null))
        var open by mutableStateOf(true)
        val events = mutableListOf<String>()
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(AppearancePreferences(colorScheme = HappyClawColorScheme.paper)) {
                Column(Modifier.width(IntrinsicSize.Max)) {
                    if (open) SessionMenuItems(
                        workspace, session,
                        dismiss = { open = false; events.add("dismiss") },
                        pin = { events.add("pin") },
                        rename = { events.add("rename") },
                    )
                }
            }
        } }
        fun assertPinOnly() {
            assertTrue(hasText(view, "置顶"))
            assertFalse(hasText(view, "取消置顶"))
            assertFalse(hasText(view, "重命名"))
            assertEquals(1, nodes(view).count { it.config.contains(SemanticsActions.OnClick) })
        }
        var checks = 0
        frames(view) { frame ->
            when (frame) {
                3 -> {
                    assertFalse(hasText(view, "置顶"))
                    val unpin = clickableTextNode(view, "取消置顶")
                    assertTrue(descendants(unpin).any { it.config.getOrNull(SemanticsProperties.TestTag) == Icons.Rounded.PushPin.name })
                    assertTrue(hasText(view, "重命名"))
                    clickText(view, "取消置顶")
                    assertEquals(listOf("dismiss", "pin"), events)
                }
                6 -> {
                    assertFalse(hasText(view, "取消置顶"))
                    assertFalse(hasText(view, "重命名"))
                    session = pinned.copy(pinnedAt = "")
                    workspace = workspace.copy(readOnly = true)
                    open = true
                }
                9 -> {
                    assertPinOnly()
                    workspace = workspace.copy(readOnly = false)
                    session = session.copy(sourceKind = "native_thread")
                }
                12 -> {
                    assertPinOnly()
                    session = session.copy(sourceKind = null, titleSource = "feishu_root")
                }
                15 -> {
                    assertPinOnly()
                    session = session.copy(titleSource = null)
                }
                18 -> {
                    assertTrue(hasText(view, "置顶"))
                    clickText(view, "重命名")
                }
                21 -> {
                    assertFalse(hasText(view, "置顶"))
                    assertFalse(hasText(view, "重命名"))
                    assertEquals(listOf("dismiss", "pin", "dismiss", "rename"), events)
                }
                else -> return@frames
            }
            checks++
        }
        assertEquals(7, checks)
    }

    @Test fun sessionSearchRemainsAboveTheScrollingViewport() {
        val state = designPreviewState()
        val view = ComposeView(paparazzi.context).apply { setContent {
            val scope = rememberCoroutineScope()
            val store = remember { WorkflowStore({ null }, { scope }, { state }, {}, {}) }
            HappyClawTheme(AppearancePreferences()) { WorkspacesScreen(state, store, { _, _ -> }, compact = true) }
        } }
        fun checkBounds() {
            val all = nodes(view)
            val search = all.single { it.config.contains(SemanticsProperties.EditableText) }
            val list = all.single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
            assertTrue("Search must occupy space above the list", list.boundsInRoot.top >= search.boundsInRoot.bottom)
        }
        var checks = 0
        frames(view) { frame -> when (frame) {
            5 -> {
                checkBounds()
                val list = nodes(view).single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
                assertTrue(list.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 500f))
                checks++
            }
            18 -> { checkBounds(); assertTrue(nodes(view).single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }.config[SemanticsProperties.VerticalScrollAxisRange].value() > 0f); checks++ }
        } }
        assertEquals(2, checks)
    }

    @Test fun workspaceSectionsDeduplicateHeadersAndSessionAvatarsHandleRunningAndEmoji() {
        val state = designPreviewState()
        val view = ComposeView(paparazzi.context).apply { setContent {
            val scope = rememberCoroutineScope()
            val store = remember { WorkflowStore({ null }, { scope }, { state }, {}, {}) }
            CompositionLocalProvider(LocalVisualTime provides java.time.Instant.parse("2026-12-05T11:32:00Z").toEpochMilli()) {
                HappyClawTheme(AppearancePreferences()) { WorkspacesScreen(state, store, { _, _ -> }, compact = true) }
            }
        } }
        var checks = 0
        frames(view) { frame -> when (frame) {
            5 -> {
                assertFalse("Workspace bucket sticky headers must not repeat workspace name", hasTextContaining(view, "HappyClaw Home · "))
                assertNotNull(textNode(view, "置顶"))
                assertNotNull(textNode(view, "今天"))
                assertNotNull(textNode(view, "📋"))
                assertNotNull(textNode(view, "今日计划"))
                assertFalse("Leading emoji must not be repeated in title", hasText(view, "📋 今日计划"))
                // The pinned session is also running, so check both properties on this row.
                val title = textNode(view, "暖纸与悬浮控件视觉验收")
                val row = generateSequence(title) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                val rowNodes = descendants(row)
                assertTrue("Running session must retain its monogram", rowNodes.any { hasText(it, "暖") })
                assertTrue("暖纸 session must show its own running badge", rowNodes.any {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("执行中") == true
                })
                checks++
            }
        } }
        assertEquals(1, checks)
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun nodes(view: ComposeView) = descendants((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
    private fun hasText(node: SemanticsNode, text: String, exact: Boolean = true) = node.config.getOrNull(SemanticsProperties.Text)?.any {
        if (exact) it.text == text else text in it.text
    } == true
    private fun hasText(view: ComposeView, text: String) = nodes(view).any { hasText(it, text, true) }
    private fun textNode(view: ComposeView, text: String) = nodes(view).first { hasText(it, text) }
    private fun textNodeContaining(view: ComposeView, text: String) = nodes(view).first { hasText(it, text, false) }
    private fun hasTextContaining(view: ComposeView, text: String) = nodes(view).any { hasText(it, text, false) }
    private fun clickableTextNode(view: ComposeView, text: String): SemanticsNode {
        fun contains(node: SemanticsNode): Boolean = hasText(node, text) || node.children.any(::contains)
        return nodes(view).last { it.config.contains(SemanticsActions.OnClick) && contains(it) }
    }
    private fun clickText(view: ComposeView, text: String) {
        val action = clickableTextNode(view, text).config[SemanticsActions.OnClick]
        assertTrue(action.action!!.invoke())
    }
    private fun frames(view: ComposeView, onFrame: (Int) -> Unit) {
        val root = object : android.widget.FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: android.graphics.Canvas) { super.dispatchDraw(canvas); onFrame(frame++); invalidate() }
        }
        root.addView(view)
        paparazzi.gif(root, end = 800, fps = 30)
    }
}
