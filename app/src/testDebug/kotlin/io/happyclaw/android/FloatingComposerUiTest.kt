package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import com.android.resources.Density
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Exercises the real FloatingComposer composable over layoutlib frames without a device. */
class FloatingComposerUiTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = 393, screenHeight = 873, softButtons = false,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        snapshotHandler = HtmlReportWriter(),
    )

    @Test fun continuousInputSurvivesLaggedDraftAndSupportsExternalClearAppendAndSessionSwitch() {
        var target by mutableStateOf("ws:s1")
        var chat by mutableStateOf(ChatSessionState(draft = ""))
        var draftSync by mutableStateOf(DraftSyncState())
        val dispatchedDrafts = mutableListOf<Pair<String, Long>>()

        val view = ComposeView(paparazzi.context).apply {
            setContent {
                val scope = rememberCoroutineScope()
                val store = remember { WorkflowStore({ null }, { scope }, { AppState() }, {}, {}) }
                HappyClawTheme(AppearancePreferences()) {
                    Column(Modifier.fillMaxSize()) {
                        FloatingComposer(
                            chat = chat,
                            store = store,
                            target = target,
                            canSend = true,
                            followUpsSupported = true,
                            // Deliberately do NOT update chat.draft synchronously to simulate StateFlow lag.
                            draft = { text, seq -> dispatchedDrafts += text to seq },
                            attach = {},
                            send = {},
                            stop = {},
                            mode = {},
                            removeImage = {},
                            draftSync = draftSync,
                        )
                    }
                }
            }
        }

        var checks = 0
        frames(view) { frame ->
            when (frame) {
                3 -> {
                    val input = editableNode(view)
                    assertTrue(input.config[SemanticsActions.InsertTextAtCursor].action!!.invoke(AnnotatedString("n")))
                    checks++
                }
                6 -> {
                    // chat.draft is still "" (lagged), yet BasicTextField must retain "n" rather than reverting.
                    val input = editableNode(view)
                    assertEquals("n", input.config[SemanticsProperties.EditableText].text)
                    assertTrue(input.config[SemanticsActions.InsertTextAtCursor].action!!.invoke(AnnotatedString("i")))
                    checks++
                }
                9 -> {
                    val input = editableNode(view)
                    assertEquals("ni", input.config[SemanticsProperties.EditableText].text)
                    assertEquals(listOf("n" to 1L, "ni" to 2L), dispatchedDrafts)
                    // Lagged StateFlow delivers seq 1 ("n") first — must NOT drop "i".
                    chat = chat.copy(draft = "n")
                    draftSync = draftSync.localEdit(1L)
                    checks++
                }
                12 -> {
                    val input = editableNode(view)
                    assertEquals("ni", input.config[SemanticsProperties.EditableText].text)
                    // StateFlow catches up to seq 2 ("ni"), then external dictation appends " 好".
                    chat = chat.copy(draft = "ni")
                    draftSync = draftSync.localEdit(2L)
                    checks++
                }
                15 -> {
                    chat = chat.copy(draft = "ni 好")
                    draftSync = draftSync.externalUpdate()
                    checks++
                }
                18 -> {
                    val input = editableNode(view)
                    assertEquals("ni 好", input.config[SemanticsProperties.EditableText].text)
                    assertEquals(TextRange(4), input.config[SemanticsProperties.TextSelectionRange])
                    // External clear after send.
                    chat = chat.copy(draft = "")
                    draftSync = draftSync.externalUpdate()
                    checks++
                }
                21 -> {
                    val input = editableNode(view)
                    assertEquals("", input.config[SemanticsProperties.EditableText].text)
                    assertEquals(TextRange(0), input.config[SemanticsProperties.TextSelectionRange])
                    // Switch session loads that session's draft with cursor at end.
                    target = "ws:s2"
                    chat = ChatSessionState(draft = "另一会话草稿")
                    draftSync = DraftSyncState()
                    checks++
                }
                24 -> {
                    val input = editableNode(view)
                    assertEquals("另一会话草稿", input.config[SemanticsProperties.EditableText].text)
                    assertEquals(TextRange(6), input.config[SemanticsProperties.TextSelectionRange])
                    checks++
                }
            }
        }
        assertEquals(8, checks)
    }

    @Test fun externalClearAfterSendResetsEvenAfterLocalClearAndRetype() {
        var chat by mutableStateOf(ChatSessionState(draft = "旧"))
        var draftSync by mutableStateOf(DraftSyncState())
        val dispatchedDrafts = mutableListOf<Pair<String, Long>>()

        val view = ComposeView(paparazzi.context).apply {
            setContent {
                val scope = rememberCoroutineScope()
                val store = remember { WorkflowStore({ null }, { scope }, { AppState() }, {}, {}) }
                HappyClawTheme(AppearancePreferences()) {
                    Column(Modifier.fillMaxSize()) {
                        FloatingComposer(
                            chat = chat,
                            store = store,
                            target = "ws:s1",
                            canSend = true,
                            followUpsSupported = true,
                            draft = { text, seq -> dispatchedDrafts += text to seq },
                            attach = {},
                            send = {},
                            stop = {},
                            mode = {},
                            removeImage = {},
                            draftSync = draftSync,
                        )
                    }
                }
            }
        }

        var checks = 0
        frames(view) { frame ->
            when (frame) {
                3 -> {
                    val input = editableNode(view)
                    assertTrue(input.config[SemanticsActions.SetSelection].action!!.invoke(0, 1, false))
                    checks++
                }
                6 -> {
                    // Delete all locally -> "" (seq 1) before StateFlow catches up.
                    val input = editableNode(view)
                    assertTrue(input.config[SemanticsActions.InsertTextAtCursor].action!!.invoke(AnnotatedString("")))
                    checks++
                }
                9 -> {
                    val input = editableNode(view)
                    assertEquals("", input.config[SemanticsProperties.EditableText].text)
                    assertTrue(input.config[SemanticsActions.InsertTextAtCursor].action!!.invoke(AnnotatedString("新")))
                    checks++
                }
                12 -> {
                    val input = editableNode(view)
                    assertEquals("新", input.config[SemanticsProperties.EditableText].text)
                    assertEquals(listOf("" to 1L, "新" to 2L), dispatchedDrafts)
                    // Send completes and StateFlow conflates intermediate edits, delivering only external clear "".
                    chat = chat.copy(draft = "")
                    draftSync = DraftSyncState(localSeq = 2L, externalVersion = 1L, lastWriteWasExternal = true)
                    checks++
                }
                15 -> {
                    val input = editableNode(view)
                    assertEquals("", input.config[SemanticsProperties.EditableText].text)
                    assertEquals(TextRange(0), input.config[SemanticsProperties.TextSelectionRange])
                    checks++
                }
            }
        }
        assertEquals(5, checks)
    }

    @Test fun middleInsertionThenDeleteIgnoresStaleAndDelayedEchoesAndKeepsCursor() {
        var chat by mutableStateOf(ChatSessionState(draft = "你好世界"))
        var draftSync by mutableStateOf(DraftSyncState())
        val dispatchedDrafts = mutableListOf<Pair<String, Long>>()

        val view = ComposeView(paparazzi.context).apply {
            setContent {
                val scope = rememberCoroutineScope()
                val store = remember { WorkflowStore({ null }, { scope }, { AppState() }, {}, {}) }
                HappyClawTheme(AppearancePreferences()) {
                    Column(Modifier.fillMaxSize()) {
                        FloatingComposer(
                            chat = chat,
                            store = store,
                            target = "ws:s1",
                            canSend = true,
                            followUpsSupported = true,
                            draft = { text, seq -> dispatchedDrafts += text to seq },
                            attach = {},
                            send = {},
                            stop = {},
                            mode = {},
                            removeImage = {},
                            draftSync = draftSync,
                        )
                    }
                }
            }
        }

        var checks = 0
        frames(view) { frame ->
            when (frame) {
                3 -> {
                    val input = editableNode(view)
                    assertTrue(input.config[SemanticsActions.SetSelection].action!!.invoke(2, 2, false))
                    checks++
                }
                6 -> {
                    val input = editableNode(view)
                    assertEquals(TextRange(2), input.config[SemanticsProperties.TextSelectionRange])
                    assertTrue(input.config[SemanticsActions.InsertTextAtCursor].action!!.invoke(AnnotatedString("小")))
                    checks++
                }
                9 -> {
                    val input = editableNode(view)
                    assertEquals("你好小世界", input.config[SemanticsProperties.EditableText].text)
                    assertEquals(TextRange(3), input.config[SemanticsProperties.TextSelectionRange])
                    // Select the newly inserted character to immediately delete it.
                    assertTrue(input.config[SemanticsActions.SetSelection].action!!.invoke(2, 3, false))
                    checks++
                }
                12 -> {
                    val input = editableNode(view)
                    assertTrue(input.config[SemanticsActions.InsertTextAtCursor].action!!.invoke(AnnotatedString("")))
                    checks++
                }
                15 -> {
                    val input = editableNode(view)
                    assertEquals("你好世界", input.config[SemanticsProperties.EditableText].text)
                    assertEquals(TextRange(2), input.config[SemanticsProperties.TextSelectionRange])
                    assertEquals(listOf("你好小世界" to 1L, "你好世界" to 2L), dispatchedDrafts)
                    // Trigger recomposition while store still carries the old pre-edit draft (localSeq = 0).
                    chat = chat.copy(sending = true)
                    checks++
                }
                18 -> {
                    val input = editableNode(view)
                    assertEquals("你好世界", input.config[SemanticsProperties.EditableText].text)
                    assertEquals(TextRange(2), input.config[SemanticsProperties.TextSelectionRange])
                    // Delayed intermediate echo ("你好小世界", seq 1) arrives — must NOT re-insert "小".
                    chat = chat.copy(draft = "你好小世界")
                    draftSync = draftSync.localEdit(1L)
                    checks++
                }
                21 -> {
                    val input = editableNode(view)
                    assertEquals("你好世界", input.config[SemanticsProperties.EditableText].text)
                    assertEquals(TextRange(2), input.config[SemanticsProperties.TextSelectionRange])
                    // Final echo ("你好世界", seq 2) arrives — cursor must stay at 2, never jump to 4.
                    chat = chat.copy(draft = "你好世界")
                    draftSync = draftSync.localEdit(2L)
                    checks++
                }
                24 -> {
                    val input = editableNode(view)
                    assertEquals("你好世界", input.config[SemanticsProperties.EditableText].text)
                    assertEquals(TextRange(2), input.config[SemanticsProperties.TextSelectionRange])
                    checks++
                }
            }
        }
        assertEquals(8, checks)
    }

    private fun editableNode(view: ComposeView): SemanticsNode {
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        return walk((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
            .single { it.config.contains(SemanticsProperties.EditableText) }
    }

    private fun frames(view: ComposeView, onFrame: (Int) -> Unit) {
        val root = object : FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                onFrame(frame++)
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = 1000, fps = 30)
    }
}
