package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.awaitCancellation
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.*
import io.happyclaw.kit.SessionInfo
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class CarHandoffUiTest(private val width: Int, private val dark: Boolean) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "width={0}, dark={1}")
        fun cases() = listOf(1280, 853, 426).flatMap { listOf(arrayOf<Any>(it, false), arrayOf<Any>(it, true)) }
    }

    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = width, screenHeight = 720, density = Density.MEDIUM,
            orientation = if (width > 720) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar", snapshotHandler = HtmlReportWriter(),
    )

    private val now = Instant.parse("2026-12-30T04:00:00Z")
    private val ws = HappyClawFixtures.workspaces.first()
    private val session = SessionInfo("s", "项目调研", lastActiveAt = now.minusSeconds(120).toString(), lastMessagePreview = "已经整理好最新的数据和建议")
    private val state = AppState(data = StateSnapshot(listOf(ws), mapOf(ws.jid to listOf(session))))
    private val store = CarHandoffStore(Clock.fixed(now, ZoneOffset.UTC), { state }, { null }) {}.apply { synced() }

    private fun nodes(root: SemanticsNode): List<SemanticsNode> = listOf(root) + root.children.flatMap(::nodes)
    private fun SemanticsNode.text() = config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text

    private fun render(content: @Composable () -> Unit, verify: (List<SemanticsNode>) -> Unit) {
        val appearance = AppearancePreferences(
            appearanceMode = if (dark) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.light,
            textSize = if (dark) HCTextSizeScale.extraLarge else HCTextSizeScale.standard,
        )
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(appearance, carMode = true) {
                CompositionLocalProvider(LocalVisualTime provides now.toEpochMilli(), LocalReduceMotion provides true) {
                    Column(Modifier.fillMaxSize().padding(start = if (width > 720) 96.dp else 0.dp, top = 24.dp, bottom = 88.dp)) {
                        content()
                        Text("聊天区域", Modifier.weight(1f))
                    }
                }
            }
        } }
        var checked = false
        val root = object : FrameLayout(paparazzi.context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                val owner = (view.getChildAt(0) as ViewRootForTest).semanticsOwner
                verify(nodes(owner.unmergedRootSemanticsNode))
                checked = true
            }
        }
        root.addView(view)
        paparazzi.snapshot(root)
        assertTrue(checked)
    }

    @Test fun cardWrapsAboveConversationWithThreeReachableLargeActions() {
        val clicks = mutableSetOf<String>()
        render({
            CarHandoffCard(store.offer.value!!, now, false, false, null,
                { clicks += "continue" }, { clicks += "read" }, { clicks += "ignore" })
        }) { tree ->
            val labels = tree.mapNotNull { it.text() }
            assertTrue(labels.containsAll(listOf("继续刚才的会话", "立即续聊", "朗读最新回复", "忽略", session.lastMessagePreview!!)))
            assertTrue(labels.any { "项目调研" in it && ws.name in it && "2 分钟前" in it })
            val chat = tree.single { it.text() == "聊天区域" }.boundsInRoot
            assertTrue(chat.height > 300)
            for (name in listOf("continue", "read", "ignore")) {
                val node = tree.single { it.config.getOrNull(SemanticsProperties.TestTag) == "handoff_$name" }
                val bounds = node.boundsInRoot
                assertTrue("$name $bounds", bounds.width >= 56 && bounds.height >= 56)
                assertTrue(bounds.left >= 0 && bounds.right <= width && bounds.bottom <= chat.top)
                assertEquals(node.size.height.toFloat(), bounds.height, 1f)
                assertEquals(node.size.width.toFloat(), bounds.width, 1f)
                node.config[SemanticsActions.OnClick].action!!.invoke()
                assertTrue(name in clicks)
            }
        }
    }

    @Test fun loadingAndErrorRemainAccessibleWithLongText() {
        val item = store.offer.value!!.copy(title = "会话标题".repeat(5), summary = "调研结果".repeat(12))
        render({ CarHandoffCard(item, now, !dark, false, if (dark) R.string.handoff_failed else null, {}, {}, {}) }) { tree ->
            val read = tree.single { it.config.getOrNull(SemanticsProperties.TestTag) == "handoff_read" }
            assertEquals(!dark, read.config.contains(SemanticsProperties.Disabled))
            assertTrue(read.boundsInRoot.height >= 56)
            assertTrue(tree.any { it.text() == if (dark) "无法获取最新回复，请重试" else "正在获取回复…" })
        }
    }

    @Test fun groupedReplyIsViewedOnlyWhenItsRowAppearsInTheActiveFilter() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val chat = state.copy(data = state.data.copy(selectedWorkspaceJid = ws.jid, selectedSessionId = session.id))
        val key = chat.activeKey()!!
        val handoff = CarHandoffStore(Clock.fixed(now, ZoneOffset.UTC), { chat }, { null }) {}.apply { synced() }
        val human = HappyClawFixtures.initialMessages.first().copy(chatJid = key, timestamp = now.toString(), ingestSequence = 1)
        val prompt = human.copy(id = "task", sender = "automation", sourceKind = "automation_prompt", ingestSequence = 2)
        val reply = HappyClawFixtures.initialMessages[1].copy(chatJid = key, turnId = prompt.id,
            timestamp = session.lastActiveAt!!, ingestSequence = 3)
        val messages = listOf(prompt, reply, human)
        var filter by mutableStateOf(ConversationFilter.Conversation)
        val view = ComposeView(paparazzi.context).apply { setContent {
            val scope = rememberCoroutineScope()
            val ui = remember { CarHandoffUi(handoff, ReplySpeechController(scope, { error("unexpected speech") }, {})) }
            val list = rememberLazyListState()
            val rows = conversationRows(messages, filter)
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                ObserveHandoffTimeline(ui, key, list, rows, messages) { fail() }
                LazyColumn(state = list) { items(rows, key = { it.id }) { Text(it.id) } }
            }
        } }
        var frames = 0
        val root = object : FrameLayout(paparazzi.context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                if (++frames == 5) {
                    assertNotNull(handoff.offer.value)
                    filter = ConversationFilter.All
                    Snapshot.sendApplyNotifications()
                }
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = 600, fps = 30)
        assertNull(handoff.offer.value)
    }

    @Test fun readUsesTargetReplyAndRecordingStopsSpeechBeforeDismissal() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val item = store.offer.value!!
        val reply = HappyClawFixtures.initialMessages[1].copy(chatJid = item.revision.key, content = "**最新回复**")
        val demo = state.copy(isDemo = true, workflow = WorkflowState(chats = mapOf(
            item.revision.key to ChatSessionState(messages = listOf(reply)))))
        val handoff = CarHandoffStore(Clock.fixed(now, ZoneOffset.UTC), { demo }, { error("offline") }) {}.apply { synced() }
        val spoken = mutableListOf<String>()
        var released = false
        val voice = object : ReplySpeechEngine {
            override val maxLength = 100
            override suspend fun awaitReady() = true
            override suspend fun speak(text: String): Boolean { spoken += text; awaitCancellation() }
            override fun stop() = Unit
            override fun shutdown() { released = true }
        }
        lateinit var ui: CarHandoffUi
        val view = ComposeView(paparazzi.context).apply { setContent {
            val scope = rememberCoroutineScope()
            ui = remember { CarHandoffUi(handoff, ReplySpeechController(scope, { voice }, { fail() })) }
            CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalVisualTime provides now.toEpochMilli(), LocalReduceMotion provides true) {
                HappyClawTheme(AppearancePreferences(), carMode = true) {
                    Column(Modifier.fillMaxSize()) { CarHandoffHost(ui, demo, false) { fail() } }
                }
            }
        } }
        var step = 0
        val root = object : FrameLayout(paparazzi.context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                val tree = nodes((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
                fun tap(tag: String) = tree.singleOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
                    ?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true
                val visible = tree.any { it.text() == "继续刚才的会话" }
                when (step) {
                    0 -> if (tap("handoff_read")) step++
                    1 -> if (spoken.isNotEmpty()) { ui.recording = true; step++ }
                    2 -> if (released && !visible) { ui.recording = false; step++ }
                    3 -> if (tap("handoff_ignore")) step++
                    4 -> if (!visible && handoff.offer.value == null) step++
                }
                Snapshot.sendApplyNotifications()
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = 800, fps = 30)
        assertEquals(listOf("最新回复"), spoken)
        assertEquals(5, step)
    }

    @Test fun navigationFocusDoesNotBlockAndRetainedEditorFocusExpiresOnImeCloseOrPause() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val editor = FocusRequester()
        val navigation = FocusRequester()
        var navigationFocused = false
        var imeOpen by mutableStateOf(false)
        var renderedImeOpen = false
        lateinit var ui: CarHandoffUi
        val view = ComposeView(paparazzi.context).apply { setContent {
            val scope = rememberCoroutineScope()
            ui = remember { CarHandoffUi(store, ReplySpeechController(scope, { error("unexpected speech") }, {})) }
            CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalCarHandoff provides ui,
                LocalVisualTime provides now.toEpochMilli(), LocalReduceMotion provides true) {
                HappyClawTheme(AppearancePreferences(), carMode = true) {
                    Column(Modifier.fillMaxSize()) {
                        val visibleIme = imeOpen
                        CarHandoffHost(ui, state, visibleIme) { fail() }
                        // Paparazzi can draw twice before a pending recomposition is applied.
                        SideEffect { renderedImeOpen = visibleIme }
                        BasicTextField("draft", {}, Modifier.focusRequester(editor).handoffEditor("test_editor"))
                        Text("工作区", Modifier.focusRequester(navigation).onFocusChanged { navigationFocused = it.isFocused }.focusable())
                    }
                }
            }
        } }
        var step = 0
        val root = object : FrameLayout(paparazzi.context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                val tree = nodes((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
                val visible = tree.any { it.text() == "继续刚才的会话" }
                when (step) {
                    0 -> if (visible) { editor.requestFocus(); step++ }
                    1 -> if (ui.focused && !visible) { navigation.requestFocus(); step++ }
                    2 -> if (navigationFocused && visible) { editor.requestFocus(); step++ }
                    3 -> if (ui.focused && !visible) { imeOpen = true; step++ }
                    4 -> if (renderedImeOpen && !visible) { imeOpen = false; step++ }
                    5 -> if (!renderedImeOpen && !ui.focused && visible) { navigation.requestFocus(); step++ }
                    6 -> if (navigationFocused && visible) { editor.requestFocus(); step++ }
                    7 -> if (ui.focused && !visible) { owner.lifecycle.currentState = Lifecycle.State.STARTED; step++ }
                    8 -> if (!ui.focused && !visible) { owner.lifecycle.currentState = Lifecycle.State.RESUMED; step++ }
                    9 -> if (visible) step++
                }
                Snapshot.sendApplyNotifications()
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = 1200, fps = 30)
        assertEquals("IME=$renderedImeOpen editor=${ui.focused} nav=$navigationFocused lifecycle=${owner.lifecycle.currentState}", 10, step)
        assertNotNull(store.offer.value)
    }

    @Test fun imeRecordingAndHardwareFocusSuppressHostWithoutConsuming() {
        render({
            val scope = rememberCoroutineScope()
            val ui = remember {
                CarHandoffUi(store, ReplySpeechController(scope, { error("unexpected speech") }, {})).apply {
                    recording = width == 853
                    if (width == 426) focusedEditor = Any()
                }
            }
            CarHandoffHost(ui, state, imeOpen = width == 1280) { fail() }
        }) { tree ->
            assertFalse(tree.any { it.text() == "继续刚才的会话" })
            assertNotNull(store.offer.value)
        }
    }
}
