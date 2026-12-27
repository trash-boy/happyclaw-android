package io.happyclaw.android

import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import app.cash.paparazzi.HtmlReportWriter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import com.android.resources.Density
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.kit.ChatMessage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Runs the production Compose timeline over real layout frames, locally through layoutlib.
 * No device, Robolectric runtime or new screenshot baselines are needed. */
class ChatRestoreScrollTest {
    private var onFrame: (Int) -> Unit = {}
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(screenWidth = 393, screenHeight = 873, softButtons = false,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        // These are semantic assertions over frames, not golden-image comparisons.
        snapshotHandler = HtmlReportWriter(),
    )

    @Test fun initialPinWaitsForFreshPageAndStableLayoutBeforeReleasing() {
        var chat by mutableStateOf(ChatSessionState())
        var initial by mutableStateOf(true)
        var tall by mutableStateOf(false)
        var checks = 0
        lateinit var list: androidx.compose.foundation.lazy.LazyListState
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                list = rememberLazyListState()
                ChatBottomPositioning("restored", list, chat, 61 + if (chat.hasMore) 1 else 0,
                    initial, following = false, freshPageReady = chat.latestPageLoaded) { initial = false }
                LazyColumn(Modifier.fillMaxSize(), state = list) {
                    if (chat.hasMore) item(key = "load-older") { Text("Load older") }
                    items(60, key = { "message-$it" }) { i ->
                        Text("Message $i", Modifier.height(if (tall && i == 59) 600.dp else 100.dp))
                    }
                    item(key = "conversation-bottom") { Text("Bottom") }
                }
            }
        }
        onFrame = { frame ->
            when (frame) {
                4 -> { assertTrue("Cache cannot finish initial positioning", initial); checks++ }
                8 -> chat = chat.copy(latestPageLoaded = true)
                9 -> { assertTrue("Fresh page must get a stable layout frame", initial); chat = chat.copy(hasMore = true); checks++ }
                10 -> tall = true
                18 -> {
                    assertFalse("Fresh, stable layout must release the initial pin", initial)
                    assertFalse("Last item must remain visible after header and height changes", list.canScrollForward)
                    assertEquals("conversation-bottom", list.layoutInfo.visibleItemsInfo.last().key)
                    checks++
                }
            }
        }
        renderFrames(view, end = 700)
        assertEquals(3, checks)
    }

    @Test fun restoredCacheThenFreshPageHeaderAndMarkdownStayAtLatestMessage() {
        val base = designPreviewState().copy(isDemo = false)
        val key = base.composerKey()!!
        fun messages(count: Int) = List(count) { i ->
            ChatMessage("restored-$i", key, "user", "User", "Message $i\n\n" + "Long cached paragraph. ".repeat(12), "2026-12-06T00:00:00Z", isFromMe = true)
        }
        var state by mutableStateOf(base.copy(workflow = WorkflowState(chats = mapOf(key to ChatSessionState(messages = messages(55))))))
        fun edit(block: (ChatSessionState) -> ChatSessionState) {
            state = state.copy(workflow = state.workflow.copy(chats = state.workflow.chats + (key to block(state.activeChat()))))
        }
        val view = conversation { state }
        var checks = 0
        var lastFrame = -1
        onFrame = { frame ->
            lastFrame = frame
            when (frame) {
                4 -> edit { it.copy(loading = true) }
                8 -> edit { it.copy(messages = messages(60), loading = false, latestPageLoaded = true) }
                // Header arrives a layout later, after a scroll could have used the old count.
                9 -> edit { it.copy(hasMore = true) }
                // A later markdown measure increases the last message height without changing count.
                14 -> { assertLatestVisible(view, "Long cached paragraph."); checks++ }
                16 -> edit { it.copy(messages = it.messages.dropLast(1) + it.messages.last().copy(
                    content = "# Restored answer\n\n" + "Measured markdown paragraph.\n\n".repeat(16) + "Latest restored message")) }
                24 -> { assertLatestVisible(view, "Latest restored message"); checks++ }
                // More geometry changes after initial positioning must keep following, too.
                26 -> edit { it.copy(messages = it.messages.dropLast(1) + it.messages.last().copy(
                    content = it.messages.last().content + "\n\nFinal measured line")) }
                34 -> { assertLatestVisible(view, "Final measured line"); checks++ }
            }
        }
        renderFrames(view, end = 1400)
        assertEquals("Last rendered frame: $lastFrame", 3, checks)
    }

    @Test fun switchingSessionsReplacesTheListStateAndItsGeometryObserver() {
        val base = designPreviewState().copy(isDemo = false)
        val key = base.composerKey()!!
        val secondId = "second-session"
        val secondKey = io.happyclaw.kit.SessionAddress.runtimeJid(base.data.selectedWorkspaceJid!!, secondId)
        fun chat(k: String, count: Int) = ChatSessionState(latestPageLoaded = true, hasMore = true,
            messages = List(count) { i -> ChatMessage("$k-$i", k, "user", "User", "Paragraph. ".repeat(50) + "\n\nSession message $i", "2026-12-06T00:00:00Z", isFromMe = true) })
        var state by mutableStateOf(base.copy(workflow = WorkflowState(chats = mapOf(key to chat(key, 60), secondKey to chat(secondKey, 70)))))
        val view = conversation { state }
        var checked = false
        onFrame = { frame ->
            if (frame == 8) state = state.copy(data = state.data.copy(selectedSessionId = secondId))
            if (frame == 18) { assertLatestVisible(view, "Session message 69"); checked = true }
        }
        renderFrames(view, end = 700)
        assertTrue(checked)
    }

    private fun conversation(state: () -> AppState) = ComposeView(paparazzi.context).apply {
        setContent {
            val scope = rememberCoroutineScope()
            val store = remember { WorkflowStore({ null }, { scope }, state, {}, {}) }
            HappyClawTheme(AppearancePreferences()) {
                Column(Modifier.fillMaxSize()) { ChatConversation(state(), store, { _, _ -> }) }
            }
        }
    }

    private fun renderFrames(view: ComposeView, end: Long) {
        val root = object : android.widget.FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: android.graphics.Canvas) {
                super.dispatchDraw(canvas)
                onFrame(frame++)
                // Keep layoutlib drawing even while the cached timeline is otherwise idle.
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = end, fps = 30)
    }

    private fun assertLatestVisible(view: ComposeView, text: String) {
        fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        val nodes = descendants((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
        val timeline = nodes.single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
        val range = timeline.config[SemanticsProperties.VerticalScrollAxisRange]
        assertEquals("Timeline must reach its bottom", range.maxValue(), range.value(), 0f)
        val latest = nodes.filter { it.config.getOrNull(SemanticsProperties.Text)?.any { value -> text in value.text } == true }
        assertTrue("Last message must be composed", latest.isNotEmpty())
        assertTrue("Last message must intersect the visible timeline", latest.any { it.boundsInRoot.overlaps(timeline.boundsInRoot) })
        assertFalse("Initial positioning must not expose the new messages FAB", nodes.any {
            it.config.getOrNull(SemanticsProperties.Text)?.any { value -> value.text == "新消息" || value.text == "↓ 新消息" } == true
        })
    }
}
