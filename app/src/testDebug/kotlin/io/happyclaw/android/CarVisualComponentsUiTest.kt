package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.*
import io.happyclaw.kit.ContextUsage
import io.happyclaw.kit.SessionInfo
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class CarVisualComponentsUiTest(private val car: Boolean, private val wide: Boolean) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "car={0}, wideDarkCompact={1}")
        fun cases() = listOf(arrayOf(true, true), arrayOf(true, false), arrayOf(false, true), arrayOf(false, false))
    }

    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = if (wide) 1024 else 360, screenHeight = if (wide) 600 else 800,
            orientation = if (wide) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar", snapshotHandler = HtmlReportWriter(),
    )

    private val preferences = AppearancePreferences(
        appearanceMode = if (wide) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.light,
        textSize = if (wide) HCTextSizeScale.compact else HCTextSizeScale.standard,
    )

    @Test fun sizeWarningsAreVisibleInChatAndWorkspaceAcrossLayouts() {
        val base = designPreviewState()
        val chat = ChatSessionState(draft = "保留草稿", images = listOf(io.happyclaw.kit.OutgoingImageAttachment(data = "YQ==")))
        val state = base.copy(workflow = WorkflowState(chats = mapOf(base.composerKey()!! to chat)))
        var showFiles by mutableStateOf(false)
        val view = ComposeView(paparazzi.context).apply { setContent {
            val scope = rememberCoroutineScope()
            val store = remember { WorkflowStore({ null }, { scope }, { state }, {}, {}) }
            HappyClawTheme(preferences, carMode = car) {
                if (showFiles) {
                    FilesBrowserContent("", emptyList(), uploading = false, failed = true,
                        onNavigateParent = {}, onUpload = {}, onOpenEntry = {}, failureMessage = R.string.file_too_large)
                } else {
                    Column(Modifier.fillMaxSize()) {
                        ChatConversation(state, store, { _, _ -> }, pickError = R.string.image_budget_full)
                    }
                }
            }
        } }
        var checked = 0
        frames(view) { frame ->
            if (frame == 4 || frame == 11) {
                val expected = view.context.getString(if (frame == 4) R.string.image_budget_full else R.string.file_too_large)
                val warning = nodes(view).single { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == expected } == true
                }
                assertTrue(warning.boundsInRoot.height > 0f)
                assertTrue(warning.boundsInRoot.bottom <= view.height + 1f)
                if (frame == 4) {
                    assertTrue(nodes(view).any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == chat.draft })
                    showFiles = true
                }
                checked++
            }
        }
        assertEquals(2, checked)
    }

    @Test fun ringChipAndRenderedListMetadataRespectModeAndTextScale() {
        val ws = HappyClawFixtures.workspaces.first()
        val time = "2026-12-05T11:30:00Z"
        val session = SessionInfo("row", "会话标题", lastActiveAt = time, pinnedAt = time, lastMessagePreview = "会话预览")
        val state = AppState(data = StateSnapshot(listOf(ws), mapOf(ws.jid to listOf(session))))
        val notice = HappyClawFixtures.initialMessages.first().copy(sourceKind = "provider_fallback_notice")
        val view = ComposeView(paparazzi.context).apply { setContent {
            val scope = rememberCoroutineScope()
            val store = remember { WorkflowStore({ null }, { scope }, { state }, {}, {}) }
            HappyClawTheme(preferences, carMode = car) {
                CompositionLocalProvider(LocalVisualTime provides java.time.Instant.parse(time).toEpochMilli()) {
                    Column(Modifier.fillMaxSize()) {
                        Row {
                            ContextRing(ContextUsage(percentage = 100.0)) {}
                            ContextRing(ContextUsage()) {}
                        }
                        MetaChip("host", Icons.Rounded.Dns)
                        MetaChip("plain")
                        MessageSurface(notice) {}
                        WorkspacesScreen(state, store, { _, _ -> }, compact = true)
                    }
                }
            }
        } }
        var checked = false
        frames(view) { frame ->
            if (frame != 4) return@frames
            val all = nodes(view)
            val rings = all.filter { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) }
            assertEquals(2, rings.size)
            for (ring in rings) {
                assertEquals(if (car) 40f else 30f, ring.boundsInRoot.width, .5f)
                assertEquals(ring.boundsInRoot.width, ring.boundsInRoot.height, .5f)
            }
            fun text(label: String) = all.first { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
            }
            fun checkSize(label: String, expected: Float) {
                val layouts = mutableListOf<TextLayoutResult>()
                assertTrue(text(label).config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
                assertEquals(label, expected, layouts.single().layoutInput.style.fontSize.value, .01f)
            }
            for (digit in listOf("100", "0")) checkSize(digit, if (car) 12f else 9f)
            // The decorative icon has no accessibility node. Compare the text starts with and without it.
            val iconWidth = text("host").boundsInRoot.left - text("plain").boundsInRoot.left - 4f
            assertEquals(if (car) 16f else 14f, iconWidth, .5f)
            val scale = preferences.textSize.multiplier.toFloat()
            for (label in listOf("host", "plain", "刚刚", "置顶")) checkSize(label, if (car) 12f else 11f * scale)
            for (label in listOf("共 1 个会话", "运行通知", "会话预览")) checkSize(label, if (car) 12f else 12f * scale)
            val pin = all.first { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("已置顶") == true }
            assertEquals(if (car) 16f else 14f, pin.boundsInRoot.width, .5f)
            checked = true
        }
        assertTrue(checked)
    }

    @Test fun creatingSessionShowsProgressAndOnlyDisablesSendUntilRetry() {
        val ws = HappyClawFixtures.workspaces.first()
        val key = "${ws.jid}#draft"
        var sending by mutableStateOf(true)
        val view = ComposeView(paparazzi.context).apply { setContent {
            val scope = rememberCoroutineScope()
            val chat = ChatSessionState(draft = "继续输入", sending = sending)
            val state = AppState(data = StateSnapshot(workspaces = listOf(ws), selectedWorkspaceJid = ws.jid),
                workflow = WorkflowState(chats = mapOf(key to chat)))
            val store = remember { WorkflowStore({ null }, { scope }, { state }, {}, {}) }
            HappyClawTheme(preferences, carMode = car) {
                Column(Modifier.fillMaxSize()) { ChatConversation(state, store, { _, _ -> }, compactHeight = wide) }
            }
        } }
        var checks = 0
        frames(view) { frame ->
            if (frame != 4 && frame != 10) return@frames
            val all = nodes(view)
            fun label(value: String) = all.first { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true ||
                    node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(value) == true
            }
            fun disabled(value: String) = generateSequence(label(value)) { it.parent }
                .first { it.config.contains(SemanticsActions.OnClick) }.config.contains(SemanticsProperties.Disabled)
            assertEquals(frame == 4, all.any { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "正在创建会话…" } == true
            })
            assertEquals(frame == 4, disabled("发送"))
            assertFalse(disabled("图片"))
            if (BuildConfig.JITUO) assertFalse(disabled("语音输入"))
            assertTrue(all.any { it.config.contains(SemanticsActions.SetText) && !it.config.contains(SemanticsProperties.Disabled) })
            sending = false
            checks++
        }
        assertEquals(2, checks)
    }

    @Test fun sessionMenuUsesAnIndependentCarButtonAndKeepsRowGestures() {
        var selections = 0
        var expanded = false
        lateinit var dismiss: () -> Unit
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(preferences, carMode = car) {
                Box(Modifier.width(if (wide) 720.dp else 300.dp)) {
                    SessionRowContent(SessionInfo("id", "很长的会话名称".repeat(10)), true, { selections++ },
                        emptyList(), MaterialTheme.colorScheme.surfaceContainerLow) { open, close ->
                        // Observe the same state supplied to DropdownMenu without opening a layoutlib popup window.
                        SideEffect { expanded = open; dismiss = close }
                    }
                }
            }
        } }
        var checks = 0
        frames(view) { frame ->
            if (frame !in listOf(3, 6, 9, 12)) return@frames
            val all = nodes(view)
            val row = all.single { it.config.contains(SemanticsActions.OnLongClick) }
            val icon = all.singleOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("会话操作") == true }
            when (frame) {
                3 -> {
                    assertFalse(expanded)
                    if (car) {
                        val button = generateSequence(requireNotNull(icon)) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                        assertNotEquals(row.id, button.id)
                        assertTrue(button.boundsInRoot.width >= 48f && button.boundsInRoot.height >= 48f)
                        assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
                    } else {
                        assertNull(icon)
                        assertTrue(row.config[SemanticsActions.OnLongClick].action!!.invoke())
                    }
                }
                6 -> {
                    assertTrue(expanded)
                    assertEquals(0, selections)
                    dismiss()
                }
                9 -> {
                    assertFalse(expanded)
                    assertTrue(row.config[SemanticsActions.OnClick].action!!.invoke())
                    assertEquals(1, selections)
                    assertTrue(row.config[SemanticsActions.OnLongClick].action!!.invoke())
                }
                12 -> {
                    assertTrue(expanded)
                    assertEquals(1, selections)
                }
            }
            checks++
        }
        assertEquals(4, checks)
    }

    private fun nodes(view: ComposeView): List<SemanticsNode> {
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        return walk((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
    }

    private fun frames(view: ComposeView, check: (Int) -> Unit) {
        val root = object : FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                check(frame++)
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = 500, fps = 30)
    }
}
