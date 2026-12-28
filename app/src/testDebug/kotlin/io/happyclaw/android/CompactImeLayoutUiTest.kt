package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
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
import io.happyclaw.domain.ConversationFilter
import io.happyclaw.domain.HappyClawAppearanceMode
import io.happyclaw.domain.HappyClawColorScheme
import io.happyclaw.domain.HCTextSizeScale
import io.happyclaw.kit.ContextUsage
import io.happyclaw.domain.PlatformDestination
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

    @Test fun carRailTogglesResolvedAppearanceAndDispatchesEachShortcut() {
        val original = AppearancePreferences(separateLightDarkThemes = true, darkColorScheme = HappyClawColorScheme.iris)
        var preferences by mutableStateOf(original)
        var refreshes by mutableIntStateOf(0)
        val routes = mutableListOf<String>()
        render(3, {
            val resolved = if (preferences.appearanceMode == HappyClawAppearanceMode.system)
                preferences.copy(appearanceMode = HappyClawAppearanceMode.dark) else preferences
            HappyClawTheme(resolved, carMode = true) {
                CarRailActions(preferences, { preferences = it }, { routes += it }, refreshes == 0) { refreshes++ }
            }
        }) { step, nodes ->
            val refresh = nodes.single { it.text("刷新") }
            assertEquals(step > 0, refresh.ancestors().any { it.config.contains(SemanticsProperties.Disabled) })
            when (step) {
                0 -> {
                    nodes.single { it.text("日间") }.click()
                    nodes.single { it.text("外观") }.click()
                    refresh.click()
                }
                1 -> {
                    assertEquals(original.copy(appearanceMode = HappyClawAppearanceMode.light), preferences)
                    nodes.single { it.text("夜间") }.click()
                    nodes.single { it.text("设置") }.click()
                }
                2 -> {
                    assertEquals(original.copy(appearanceMode = HappyClawAppearanceMode.dark), preferences)
                    assertEquals(listOf("appearance", "settings"), routes)
                    assertEquals(1, refreshes)
                }
            }
        }
    }

    @Composable
    private fun HeaderPane(width: Int, content: @Composable () -> Unit) {
        // ComposeView fills the 1100dp host. Relax its exact constraints before sizing the pane.
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.width(width.dp).testTag("headerPane")) { content() }
        }
    }

    private fun List<SemanticsNode>.assertHeaderWidth(expected: Int) {
        val pane = single { it.config.getOrNull(SemanticsProperties.TestTag) == "headerPane" }
        assertEquals("Header pane width at mdpi", expected, pane.size.width)
        assertEquals("Header pane must start at the left edge", 0f, pane.boundsInRoot.left, 0f)
    }

    @Test fun carFiltersFitAtRailAndSidebarThresholdsAndWithLargeText() {
        // Conversation widths after the cutout, rail, optional sidebar, dividers and margins.
        val widths = listOf(600 - 32 - 81 - 32, 760 - 281 - 32, 1280 - 32 - 81 - 321 - 32)
        var index by mutableIntStateOf(0)
        render(widths.size, {
            val scale = if (index == widths.lastIndex) HCTextSizeScale.extraLarge else HCTextSizeScale.standard
            HappyClawTheme(AppearancePreferences(textSize = scale), carMode = true) {
                val sidebar = if (index == 0) null else SplitSidebarState(false) {}
                CompositionLocalProvider(LocalSplitSidebar provides sidebar) {
                    HeaderPane(widths[index]) {
                        ConversationHeader("会话标题", "工作区", ContextUsage(), false, null, ConversationFilter.All, {}, {}, {})
                    }
                }
            }
        }) { step, nodes ->
            nodes.assertHeaderWidth(widths[step])
            fun SemanticsNode.actionBounds() = ancestors().first { it.config.contains(SemanticsActions.OnClick) }.boundsInRoot
            val filters = nodes.single { it.config.contains(SemanticsProperties.HorizontalScrollAxisRange) }
            assertEquals("Every chip must fit without scrolling", 0f, filters.config[SemanticsProperties.HorizontalScrollAxisRange].maxValue(), 0f)
            val chips = listOf("全部", "对话", "定时任务").map { label ->
                val text = nodes.single { it.text(label) }
                assertTrue(text.boundsInRoot.width > 0f)
                assertEquals(label, text.size.width.toFloat(), text.boundsInRoot.width, 0f)
                text.actionBounds()
            }
            val title = nodes.single { it.text("会话标题") }.actionBounds()
            val ring = nodes.single { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) }.actionBounds()
            val inspector = nodes.single { it.description("会话检查器") }.actionBounds()
            assertTrue("Title target too small at ${widths[step]}dp: $title", title.width >= 48f)
            assertTrue("Inspector outside ${widths[step]}dp pane: $inspector", inspector.right <= widths[step])
            (listOf(title) + chips + listOf(ring, inspector)).zipWithNext().forEach { (left, right) ->
                assertTrue(left.right <= right.left)
                assertEquals(left.center.y, right.center.y, 1f)
            }
            if (step < widths.lastIndex) index++
        }
    }

    @Test fun compactCarHeaderKeepsLongTitlesAndOptionalControlsIndependent() {
        val title = "很长的会话标题".repeat(30)
        var filter by mutableStateOf<ConversationFilter?>(ConversationFilter.All)
        var hidden by mutableStateOf(false)
        var sessions = 0
        var inspections = 0
        render(3, {
            HappyClawTheme(AppearancePreferences(), carMode = true) {
                CompositionLocalProvider(LocalSplitSidebar provides SplitSidebarState(hidden) { hidden = !hidden }) {
                    HeaderPane(600) {
                        ConversationHeader(title, "工作区", if (filter != null) ContextUsage() else null, false, null,
                            filter, { filter = it }, { sessions++ }, { inspections++ })
                    }
                }
            }
        }) { step, nodes ->
            nodes.assertHeaderWidth(600)
            val name = nodes.single { it.text(title) }
            val inspector = nodes.single { it.description("会话检查器") }
            assertTrue(name.boundsInRoot.width > 0 && name.boundsInRoot.height <= 30f)
            assertEquals(name.boundsInRoot.center.y, inspector.boundsInRoot.center.y, 1f)
            when (step) {
                0 -> {
                    assertTrue(name.boundsInRoot.right <= nodes.single { it.text("全部") }.boundsInRoot.left)
                    nodes.single { it.description("收起会话列表") }.click()
                    nodes.single { it.conversationChip() }.click()
                    name.click()
                    nodes.single { it.text("0") }.click()
                }
                1 -> {
                    assertEquals(1, sessions)
                    assertEquals(1, inspections)
                    assertEquals(ConversationFilter.Conversation, filter)
                    nodes.single { it.description("展开会话列表") }.click()
                    filter = null
                }
                2 -> {
                    assertFalse(hidden)
                    assertFalse(nodes.any { it.conversationChip() || it.config.contains(SemanticsProperties.ProgressBarRangeInfo) })
                    inspector.click()
                    assertEquals(2, inspections)
                }
            }
        }
    }

    @Test fun narrowCarImeKeepsVoiceFirstAndMakesOverflowingActionsReachable() {
        var width by mutableIntStateOf(344)
        render(2, {
            SnapshotWindowInsets(imeBottom = 240) {
                Box(Modifier.width(width.dp)) {
                    DesignPreview(PreviewScreen.Chat, dark = true, previewDraft = "继续", carMode = true)
                }
            }
        }) { step, nodes ->
            fun SemanticsNode.button() = ancestors().first { it.config.contains(SemanticsActions.OnClick) }
            val voice = nodes.single { it.description("语音输入") }.button()
            val attach = nodes.single { it.description("图片") }.button()
            val hide = nodes.single { it.description("收起键盘") }.button()
            val queue = nodes.single { it.description("排队发送") }.button()
            val stop = nodes.single { it.text("停止") }.button()
            assertTrue(voice.boundsInRoot.width >= 56f && voice.boundsInRoot.height >= 48f)
            listOf(voice, attach, hide, queue, stop).zipWithNext().forEach { (left, right) ->
                assertTrue(left.positionInRoot.x + left.size.width <= right.positionInRoot.x)
            }
            val scroll = stop.ancestors().firstOrNull { it.config.contains(SemanticsProperties.HorizontalScrollAxisRange) }
            if (step == 0) {
                assertNull(scroll)
                assertTrue(stop.boundsInRoot.width >= 48f && stop.boundsInRoot.right <= width)
                width = 300
            } else {
                val range = requireNotNull(scroll).config[SemanticsProperties.HorizontalScrollAxisRange]
                assertTrue(range.maxValue() > 0f)
                assertTrue(stop.positionInRoot.x + stop.size.width <= scroll.boundsInRoot.right + range.maxValue())
            }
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
