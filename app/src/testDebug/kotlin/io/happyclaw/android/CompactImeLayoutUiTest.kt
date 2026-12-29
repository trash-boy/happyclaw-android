package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.PlatformDestination
import io.happyclaw.domain.HCTextSizeScale
import io.happyclaw.domain.HappyClawAppearanceMode
import io.happyclaw.kit.QueuedFollowUp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CompactImeLayoutUiTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = 1100, screenHeight = 600, orientation = ScreenOrientation.LANDSCAPE,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar", snapshotHandler = HtmlReportWriter(),
    )

    @Test fun resizingTheSameShellRestoresSessionSearchAfterSinglePaneMode() {
        val widths = listOf(1100, 853, 427, 853, 1100)
        var width by mutableIntStateOf(widths.first())
        render(widths.size, {
            SnapshotWindowInsets(landscape = true) {
                Box(Modifier.width(width.dp)) {
                    DesignPreview(PreviewScreen.ShellChat, dark = true, previewDraft = "草稿", carMode = true)
                }
            }
        }) { step, nodes ->
            val fields = nodes.filter { it.config.contains(SemanticsProperties.EditableText) }.sortedBy { it.boundsInRoot.left }
            assertEquals(if (width == 427) 1 else 2, fields.size)
            assertEquals("草稿", fields.last().config[SemanticsProperties.EditableText].text)
            val tabs = nodes.filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Tab }
            assertEquals(5, tabs.size)
            if (width == 427) {
                assertTrue(tabs.all { it.boundsInRoot.top >= fields.last().boundsInRoot.bottom })
            } else {
                val search = fields.first()
                assertTrue(tabs.all { it.boundsInRoot.right <= search.boundsInRoot.left })
                if (step == 0) search.setText("主对话")
                else assertEquals("主对话", search.config[SemanticsProperties.EditableText].text)
            }
            widths.getOrNull(step + 1)?.let { width = it }
        }
    }

    @Test fun chatRestoresTheSelectedFilterAndOpenSidebarAfterTyping() {
        var ime by mutableIntStateOf(0)
        render(4, {
            SnapshotWindowInsets(imeBottom = ime, landscape = true) {
                Box(Modifier.width(920.dp)) { DesignPreview(PreviewScreen.Chat, dark = true) }
            }
        }) { step, nodes ->
            val timeline = nodes.filter { it.config.contains(SemanticsActions.ScrollToIndex) }.maxBy { it.boundsInRoot.right }.boundsInRoot
            val phase = nodes.single { it.text("调用工具中") }.boundsInRoot
            when (step) {
                0 -> {
                    assertTrue(nodes.any { it.description("收起会话列表") })
                    nodes.single { it.conversationChip() }.click()
                }
                1, 3 -> {
                    assertTrue(nodes.any { it.description("收起会话列表") })
                    assertTrue(nodes.single { it.conversationChip() }.ancestors().any { it.config.getOrNull(SemanticsProperties.Selected) == true })
                    assertTrue(phase.top >= timeline.bottom)
                    if (step == 1) ime = 300
                }
                2 -> {
                    assertFalse(nodes.any { it.conversationChip() })
                    assertTrue(nodes.any { it.description("展开会话列表") })
                    assertTrue("Status belongs in the header", phase.height > 0 && phase.bottom <= timeline.top)
                    assertTrue("Messages have room above the composer", timeline.height > 60 && timeline.width > 760)
                    val input = nodes.single { it.config.contains(SemanticsProperties.EditableText) }.boundsInRoot
                    assertTrue(input.height > 0 && input.top >= timeline.bottom && input.bottom <= 300)
                    ime = 0
                }
            }
        }
    }

    @Test fun temporarySidebarTogglesNeverOverwriteTheSavedCollapsedPreference() {
        var ime by mutableIntStateOf(0)
        render(9, {
            SnapshotWindowInsets(imeBottom = ime, landscape = true) {
                Box(Modifier.width(920.dp)) { DesignPreview(PreviewScreen.Chat, dark = false) }
            }
        }) { step, nodes ->
            assertEquals(ime == 0, nodes.any { it.conversationChip() })
            assertEquals(step !in listOf(0, 3, 7), nodes.any { it.description("展开会话列表") })
            when (step) {
                0, 3 -> nodes.first { it.description("收起会话列表") }.click()
                1, 5 -> ime = 300
                2, 6 -> nodes.first { it.description("展开会话列表") }.click()
                // Dismiss once after re-hiding the list and once with it temporarily expanded.
                4, 7 -> ime = 0
            }
        }
    }

    @Test fun sidebarSessionDialogsSurviveImeCollapseAndDoNotReopenAfterDismissal() {
        var state by mutableStateOf(designPreviewState())
        val jid = state.data.workspaces.first().jid
        val session = state.data.sessionsByWorkspace.getValue(jid).first()
        val initialSessions = state.data.sessionsByWorkspace
        var ime by mutableIntStateOf(0)
        var openings = 0
        var visible: SessionNameEditor? = null
        fun editor() = requireNotNull(visible)
        lateinit var startRename: () -> Unit
        render(13, {
            val scope = rememberCoroutineScope()
            val store = remember { WorkflowStore({ null }, { scope }, { state }, { state = it(state) }, {}) }
            SnapshotWindowInsets(imeBottom = ime, landscape = true) {
                HappyClawTheme(AppearancePreferences(), carMode = BuildConfig.JITUO) {
                    CompositionLocalProvider(LocalInspectionMode provides true) {
                        Box(Modifier.width(920.dp).windowInsetsPadding(appSystemInsets).imePadding()) {
                            // Layoutlib has no separate dialog window. Observe its lifetime and callbacks
                            // without giving the activity's sidebar focus when the IME opens.
                            SessionEditorHost(state, store, dialog = { current ->
                                DisposableEffect(Unit) {
                                    openings++
                                    onDispose { visible = null }
                                }
                                SideEffect { visible = current }
                            }) { editSession ->
                                SideEffect { startRename = { editSession(jid, session) } }
                                AdaptiveChatContent(state, store, { _, _ -> }, editSession)
                            }
                        }
                    }
                }
            }
        }) { step, nodes ->
            assertEquals(ime > 0, nodes.any { it.description("展开会话列表") })
            when (step) {
                0 -> nodes.first { it.description("新建会话") }.click()
                1 -> {
                    assertFalse(editor().renaming)
                    assertEquals("", editor().name)
                    editor().change("新会话草稿")
                    ime = 380
                }
                2 -> {
                    assertEquals("新会话草稿", editor().name)
                    assertEquals(1, openings)
                    editor().dismiss()
                }
                3 -> {
                    assertNull(visible)
                    ime = 0
                }
                4 -> {
                    assertNull(visible)
                    assertEquals(1, openings)
                    assertEquals(initialSessions, state.data.sessionsByWorkspace)
                    startRename()
                }
                5 -> {
                    assertTrue(editor().renaming)
                    assertEquals(session.name, editor().name)
                    ime = 300
                }
                6 -> {
                    assertEquals(session.name, editor().name)
                    editor().change("改".repeat(45))
                    ime = 0
                }
                7 -> {
                    assertEquals("改".repeat(40), editor().name)
                    assertEquals(2, openings)
                    ime = 380
                }
                8 -> {
                    assertEquals("改".repeat(40), editor().name)
                    editor().confirm()
                    ime = 0
                }
                9 -> {
                    assertNull(visible)
                    assertEquals(2, openings)
                    val sessions = state.data.sessionsByWorkspace.getValue(jid)
                    assertEquals(initialSessions.getValue(jid).size, sessions.size)
                    assertEquals("改".repeat(40), sessions.single { it.id == session.id }.name)
                    startRename()
                    ime = 300
                }
                10 -> {
                    assertEquals("改".repeat(40), editor().name)
                    state = state.copy(data = state.data.copy(workspaces = state.data.workspaces.map { it.copy(readOnly = true) }))
                }
                11 -> {
                    assertNull(visible)
                    state = state.copy(data = state.data.copy(workspaces = designPreviewState().data.workspaces))
                    ime = 0
                }
                12 -> {
                    assertNull(visible)
                    assertEquals(3, openings)
                }
            }
        }
    }

    @Test fun wideStandardPaneKeepsItsFixedSidebarAcrossTheCompactHeightBoundary() {
        var ime by mutableIntStateOf(216) // 600 - 24 status bar - 216 IME = 360dp
        render(2, {
            SnapshotWindowInsets(imeBottom = ime, landscape = true) { DesignPreview(PreviewScreen.Chat, dark = false) }
        }) { step, nodes ->
            assertEquals(!BuildConfig.JITUO && step == 0, nodes.any { it.conversationChip() })
            assertEquals(if (BuildConfig.JITUO) 1 else 2, nodes.count { it.config.contains(SemanticsProperties.EditableText) })
            assertEquals(BuildConfig.JITUO, nodes.any { it.description("展开会话列表") })
            ime = 217
        }
    }

    @Test fun wideSidebarUsesTheDisplayedTimelineAndItsRunningState() {
        val screens = listOf(PreviewScreen.Chat, PreviewScreen.ChatEmpty, PreviewScreen.ChatDraft,
            PreviewScreen.AutomationChat, PreviewScreen.MessageSources, PreviewScreen.LongUserMessage)
        var screen by mutableStateOf(screens.first())
        render(screens.size, {
            SnapshotWindowInsets(landscape = true) { key(screen) { DesignPreview(screen, dark = false) } }
        }) { step, nodes ->
            val selected = nodes.filter { node -> node.ancestors().any { it.config.getOrNull(SemanticsProperties.Selected) == true } }
            assertTrue(screen.name, selected.any { it.description("已置顶") })
            assertEquals(screen.name, screen == PreviewScreen.Chat, selected.any { it.description("执行中") })
            val automation = selected.any { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.startsWith("定时任务：") } }
            assertEquals(screen.name, screen == PreviewScreen.Chat || screen == PreviewScreen.AutomationChat, automation)
            screens.getOrNull(step + 1)?.let { screen = it }
        }
    }

    @Test fun oneThirdWindowReservesEditorAndActionBeforeQueueAndCompletions() {
        val base = designPreviewState()
        val key = base.composerKey()!!
        val queue = List(8) { QueuedFollowUp("q$it", key, content = "待处理消息 $it") }
        var ime by mutableIntStateOf(350)
        var streaming by mutableStateOf(true)
        val appearance = AppearancePreferences(appearanceMode = HappyClawAppearanceMode.dark, textSize = HCTextSizeScale.extraLarge)
        render(5, {
            val scope = rememberCoroutineScope()
            val chat = base.activeChat().copy(draft = "/", streaming = streaming, followUps = queue)
            val state = base.cacheSession(key, chat)
            val store = remember { WorkflowStore({ null }, { scope }, { state }, {}, {}) }
            SnapshotWindowInsets(imeBottom = ime, landscape = true) {
                HappyClawTheme(appearance, carMode = true) {
                    CompositionLocalProvider(LocalInspectionMode provides true) {
                        Box(Modifier.width(427.dp).windowInsetsPadding(appSystemInsets).imePadding()) {
                            AdaptiveChat(state, store) { _, _ -> }
                        }
                    }
                }
            }
        }, framesPerStep = 18) { step, nodes ->
            fun tagged(tag: String) = nodes.singleOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "composer.$tag" }
            val input = requireNotNull(tagged("input")).boundsInRoot
            val action = requireNotNull(tagged(if (streaming) "stop" else "send"))
            val bounds = action.boundsInRoot
            assertTrue(input.width > 80 && input.height > 0 && input.bottom <= 600 - ime)
            assertTrue(bounds.width >= 44 && bounds.height >= 44 && bounds.right <= 427 && bounds.bottom <= 600 - ime)
            assertTrue(action.config.contains(SemanticsActions.OnClick))
            when (step) {
                0 -> {
                    assertNull(tagged("queue.items"))
                    val list = requireNotNull(tagged("completions")).boundsInRoot
                    assertTrue(list.height > 0 && list.height < 156 && list.bottom <= input.top)
                    assertTrue(requireNotNull(tagged("followUp")).boundsInRoot.right <= bounds.left)
                    requireNotNull(tagged("queue.toggle")).click()
                }
                1 -> {
                    assertTrue(requireNotNull(tagged("queue.items")).boundsInRoot.bottom <= input.top)
                    ime = 410
                }
                2 -> streaming = false
                3 -> ime = 0
                4 -> assertTrue(requireNotNull(tagged("queue.items")).boundsInRoot.height > 0)
            }
        }
    }

    @Test fun multilineStreamingDraftLeavesMessagesVisibleInA196DpPane() {
        render(1, {
            SnapshotWindowInsets(imeBottom = 380, landscape = true) {
                Box(Modifier.width(920.dp)) {
                    DesignPreview(PreviewScreen.Chat, dark = false, previewDraft = "一\n二\n三\n四\n五\n六")
                }
            }
        }, framesPerStep = 24) { _, nodes ->
            val timeline = nodes.single { it.config.contains(SemanticsActions.ScrollToIndex) }.boundsInRoot
            val input = nodes.single { it.config.contains(SemanticsProperties.EditableText) }.boundsInRoot
            assertTrue(timeline.height > 24 && timeline.bottom <= input.top)
            assertTrue(input.height > 0 && input.bottom <= 220)
            val queue = nodes.first { it.text("排队发送") }.boundsInRoot
            assertTrue(queue.height > 0 && queue.bottom <= 220)
        }
    }

    @Test fun memorySearchKeepsLongMatchesAndEmptyResultsVisibleAndRestoresControls() {
        val query = "长搜索文本".repeat(100)
        val base = designPreviewState()
        val match = base.platform.memories.last().copy(content = query)
        val state = base.copy(platform = base.platform.copy(memories = listOf(base.platform.memories.first(), match)))
        var ime by mutableIntStateOf(0)
        render(5, {
            SnapshotWindowInsets(imeBottom = ime, landscape = true) { MemoryPage(state) }
        }) { step, nodes ->
            val field = nodes.single { it.config.contains(SemanticsProperties.EditableText) }
            val list = nodes.single { it.config.contains(SemanticsActions.ScrollToIndex) }.boundsInRoot
            assertEquals(ime == 0, nodes.any { it.text("全部分类") })
            assertEquals(ime == 0, nodes.any { it.text("新增记忆") })
            if (ime > 0) {
                assertTrue(nodes.any { it.description("搜索") })
                assertTrue(list.top >= field.boundsInRoot.bottom && list.height > 90 && list.bottom <= 600 - ime)
            }
            when (step) {
                0 -> ime = 380
                1 -> field.setText(query)
                2 -> {
                    val title = nodes.single { it.text(match.title) }.boundsInRoot
                    assertTrue("A long matching query cannot push the result below the IME", title.height > 0 && title.top >= list.top && title.bottom <= 220)
                    field.setText("无匹配项")
                }
                3 -> {
                    assertTrue(nodes.single { it.text("暂无数据") }.boundsInRoot.height > 0)
                    ime = 0
                }
                4 -> assertEquals("无匹配项", field.config[SemanticsProperties.EditableText].text)
            }
        }
    }

    @Test fun skillsSearchKeepsItsQueryAndCenteredResultsAcrossHeightChanges() {
        var ime by mutableIntStateOf(96) // 480dp still fits the regular search header.
        render(3, {
            SnapshotWindowInsets(imeBottom = ime, landscape = true) { DesignPreview(PreviewScreen.Skills, dark = true) }
        }) { step, nodes ->
            val field = nodes.single { it.config.contains(SemanticsProperties.EditableText) }
            if (step == 0) {
                assertEquals(!BuildConfig.JITUO, nodes.any { it.description("刷新") })
                field.setText("浏览器")
                ime = 380
            } else {
                val list = nodes.single { it.config.contains(SemanticsActions.ScrollToIndex) }.boundsInRoot
                assertEquals(960f, list.width, 1f)
                assertEquals("浏览器", field.config[SemanticsProperties.EditableText].text)
                assertEquals(step == 2, nodes.any { it.description("刷新") })
                val match = nodes.single { it.text("可视化浏览器操控") }.boundsInRoot
                assertTrue(match.height > 0 && match.top >= field.boundsInRoot.bottom && match.bottom <= 600 - ime)
                ime = 0
            }
        }
    }

    @Test fun missingWorkspaceAndLoadFailureKeepTheirMessagesInAShortPane() {
        val base = designPreviewState()
        var state by mutableStateOf(base.copy(data = base.data.copy(selectedWorkspaceJid = null)))
        render(2, {
            SnapshotWindowInsets(imeBottom = 300, landscape = true) { MemoryPage(state) }
        }) { step, nodes ->
            if (step == 0) {
                assertTrue(nodes.any { it.text("请先选择工作区") })
                assertFalse(nodes.any { it.description("搜索") })
                state = base.copy(platform = base.platform.copy(memories = emptyList(), errors = mapOf("memory" to AppMessage(R.string.request_failed))))
            } else {
                val error = nodes.single { it.text("请求失败，请稍后重试。") }
                assertTrue(error.ancestors().any { it.config.contains(SemanticsActions.ScrollToIndex) })
                assertTrue(nodes.single { it.text("暂无数据") }.boundsInRoot.height > 0)
            }
        }
    }

    @Composable
    private fun MemoryPage(state: AppState) {
        val scope = rememberCoroutineScope()
        val store = remember(state) { PlatformStore({ null }, { scope }, { state }, {}, {}) }
        HappyClawTheme(AppearancePreferences()) {
            Box(Modifier.fillMaxSize().windowInsetsPadding(appSystemInsets).imePadding()) {
                PlatformPage(PlatformDestination.memory, false, state, store, {}) { _, _ -> }
            }
        }
    }

    private fun SemanticsNode.text(label: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
    private fun SemanticsNode.description(label: String) = config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
    // The sidebar title also says 对话, but only the filter is selectable.
    private fun SemanticsNode.conversationChip() = text("对话") && ancestors().any { it.config.contains(SemanticsProperties.Selected) }
    private fun SemanticsNode.ancestors() = generateSequence(this) { it.parent }
    private fun SemanticsNode.click() {
        val button = ancestors().first { it.config.contains(SemanticsActions.OnClick) }
        assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
    }
    private fun SemanticsNode.setText(value: String) {
        assertTrue(config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value)))
    }

    private fun render(steps: Int, content: @Composable () -> Unit, framesPerStep: Int = 6, check: (Int, List<SemanticsNode>) -> Unit) {
        val view = ComposeView(paparazzi.context).apply { setContent(content) }
        fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
        var checks = 0
        val root = object : FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                if (++frame % framesPerStep == 0 && checks < steps) {
                    val owner = (view.getChildAt(0) as ViewRootForTest).semanticsOwner
                    check(checks++, nodes(owner.unmergedRootSemanticsNode))
                }
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = steps * framesPerStep * 1000L / 30 + 100L, fps = 30)
        assertEquals(steps, checks)
    }
}
