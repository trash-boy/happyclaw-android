package io.happyclaw.android

import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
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
import io.happyclaw.domain.*
import io.happyclaw.kit.ContextUsage
import io.happyclaw.kit.CredentialApp
import io.happyclaw.kit.CredentialEntry
import io.happyclaw.kit.SessionInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

    @Test fun carNightSwitchOverridesLightAtNightAndLeavesPhoneUnchanged() {
        var selection by mutableStateOf(preferences.copy(appearanceMode = HappyClawAppearanceMode.light))
        val night = java.time.Clock.fixed(java.time.Instant.parse("2026-01-01T18:30:00Z"), java.time.ZoneOffset.UTC)
        var dark = false
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(selection, carMode = car, clock = night) {
                dark = io.happyclaw.design.LocalHappyClawTokens.current.isDark
                AppearanceScreen(selection, { selection = it }, {})
            }
        } }
        var checks = 0
        frames(view) { frame ->
            if (frame == 4) {
                val all = nodes(view)
                val title = view.context.getString(R.string.car_auto_night)
                assertEquals(car, all.any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == title } == true })
                assertEquals(car, all.any { it.config.getOrNull(SemanticsProperties.TestTag) == "appearance.autoNight" })
                assertTrue(all.any { it.config.getOrNull(SemanticsProperties.TestTag) == "appearance.preview.light" })
                assertFalse(dark)
                if (car) {
                    val toggle = all.first { it.config.getOrNull(SemanticsProperties.Role) == Role.Switch }
                    assertTrue(toggle.config[SemanticsActions.OnClick].action!!.invoke())
                } else selection = selection.copy(carAutoNight = true)
                checks++
            } else if (frame == 11) {
                assertTrue(selection.carAutoNight)
                assertEquals(car, dark)
                assertEquals(HappyClawAppearanceMode.light, selection.appearanceMode)
                checks++
            }
        }
        assertEquals(2, checks)
    }

    @Test fun liteIndicatorsStayStillAndContextAndRecoveryChangeImmediately() {
        var updated by mutableStateOf(false)
        val view = ComposeView(paparazzi.context).apply { setContent {
            assertEquals(BuildConfig.JITUO, LocalCarLiteRender.current)
            assertEquals(BuildConfig.JITUO, LocalReduceMotion.current)
            CompositionLocalProvider(LocalCarLiteRender provides false, LocalSystemReduceMotion provides true) {
                assertTrue(LocalReduceMotion.current)
                assertFalse(LocalCarLiteRender.current)
            }
            HappyClawTheme(preferences.copy(textSize = HCTextSizeScale.extraLarge), carMode = car) {
                CompositionLocalProvider(LocalCarLiteRender provides car) {
                    assertEquals(car, LocalReduceMotion.current)
                    assertEquals(car, Modifier.animateSizeIfEnabled() === Modifier)
                    Column(Modifier.fillMaxSize()) {
                        SessionRowContent(SessionInfo("id", "运行会话", status = "running"), false, {}, emptyList(),
                            MaterialTheme.colorScheme.surface) { _, _ -> }
                        StatusDot(true)
                        ShimmerBadge()
                        LoadingSkeleton()
                        ContextRing(ContextUsage(percentage = if (updated) 95.0 else null)) {}
                        RecoveryVisibility(!updated) { androidx.compose.material3.Text("连接失败") }
                    }
                }
            }
        } }
        fun pixels(): IntArray {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            try {
                view.draw(Canvas(bitmap))
                return IntArray(view.width * view.height).also {
                    bitmap.getPixels(it, 0, view.width, 0, 0, view.width, view.height)
                }
            } finally { bitmap.recycle() }
        }
        var first = intArrayOf()
        var checked = false
        frames(view) { frame ->
            if (frame == 3 && car) first = pixels()
            if (frame != 9 && frame != 12) return@frames
            val all = nodes(view)
            fun described(label: String) = all.filter { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
            assertTrue(described("执行中").single().boundsInRoot.width > 0f)
            assertEquals(2, described("正在加载").count { it.boundsInRoot.height > 0f })
            if (car) {
                val ring = all.mapNotNull { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) }.single()
                assertEquals(if (updated) .95f else 0f, ring.current, .001f)
                assertEquals(!updated, all.any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "连接失败" } == true })
                if (!updated) assertArrayEquals("Loading and running indicators should stay still", first, pixels())
            }
            if (frame == 9) updated = true else checked = true
        }
        assertTrue(checked)
    }

    @Test fun liteStreamingChatKeepsEditorCompletionAndJumpActionVisible() {
        val base = designPreviewState()
        val chat = ChatSessionState(streaming = true, partial = "流式回复", phase = "回复中", draft = "/cl")
        var state by mutableStateOf(base.copy(workflow = WorkflowState(chats = mapOf(base.composerKey()!! to chat))))
        var jumps = 0
        val view = ComposeView(paparazzi.context).apply { setContent {
            val scope = rememberCoroutineScope()
            val store = remember { WorkflowStore({ null }, { scope }, { state }, { state = it(state) }, {}) }
            HappyClawTheme(preferences.copy(textSize = HCTextSizeScale.extraLarge), carMode = car) {
                CompositionLocalProvider(LocalCarLiteRender provides car) {
                    Column(Modifier.fillMaxSize()) {
                        JumpToBottomButton(onClick = { jumps++ })
                        ChatConversation(state, store, { _, _ -> })
                    }
                }
            }
        } }
        var stage = 0
        var clickedAt = -1
        frames(view) { frame ->
            val all = nodes(view)
            fun visible(node: SemanticsNode) {
                val bounds = node.boundsInRoot
                assertTrue(bounds.width > 0f && bounds.height > 0f)
                assertTrue(bounds.left >= 0f && bounds.right <= view.width + 1f)
                assertTrue(bounds.top >= 0f && bounds.bottom <= view.height + 1f)
            }
            fun labelOrNull(value: String) = all.firstOrNull { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == value } == true }
            fun label(value: String) = all.first { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == value } == true }
            fun tag(value: String) = all.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == value }
            when (stage) {
                0 -> if (frame >= 3 && labelOrNull("/clear") != null && tag("chat.autocomplete.0") != null) {
                    visible(label("流式回复"))
                    visible(label("回复中"))
                    visible(label("新消息"))
                    val editor = all.single { it.config.contains(SemanticsProperties.EditableText) }
                    visible(editor)
                    assertTrue(editor.config.contains(SemanticsActions.SetText))
                    assertEquals("/cl", editor.config[SemanticsProperties.EditableText].text)
                    visible(label("/clear"))
                    assertTrue(tag("chat.jumpToBottom")!!.config[SemanticsActions.OnClick].action!!.invoke())
                    assertTrue(tag("chat.autocomplete.0")!!.config[SemanticsActions.OnClick].action!!.invoke())
                    clickedAt = frame
                    stage = 1
                }
                1 -> if (frame > clickedAt) {
                    val editor = all.single { it.config.contains(SemanticsProperties.EditableText) }
                    if (editor.config[SemanticsProperties.EditableText].text == "/clear" && tag("chat.autocomplete.0") == null) {
                        visible(label("流式回复"))
                        visible(label("回复中"))
                        visible(label("新消息"))
                        visible(editor)
                        assertTrue(editor.config.contains(SemanticsActions.SetText))
                        assertEquals(1, jumps)
                        assertEquals("/clear", editor.config[SemanticsProperties.EditableText].text)
                        assertNull(tag("chat.autocomplete.0"))
                        stage = 2
                    }
                }
            }
        }
        assertEquals(2, stage)
    }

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
            if (car) assertFalse(disabled("语音输入"))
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

    // Layoutlib has no WindowManager to dispatch the framework's tree event.
    private fun dispatchFocus(view: View, focused: Boolean) {
        val dispatch = ViewTreeObserver::class.java.getDeclaredMethod("dispatchOnWindowFocusChange", java.lang.Boolean.TYPE)
        dispatch.isAccessible = true
        dispatch.invoke(view.viewTreeObserver, focused)
    }

    @Test fun vaultExpiryUsesThemeTextAndPrioritizesExpiredOverExpiringSoon() {
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(preferences.copy(textSize = HCTextSizeScale.extraLarge), carMode = car) {
                Column {
                    VaultExpiry(expired = false, soon = false, date = null)
                    VaultExpiry(expired = false, soon = true, date = null)
                    VaultExpiry(expired = true, soon = true, date = null)
                }
            }
        } }
        val colors = io.happyclaw.design.HappyClawColorTokens.resolve(preferences.resolvedScheme(wide), wide).colorScheme()
        var checked = false
        frames(view) { frame ->
            if (frame != 4) return@frames
            val labels = nodes(view).filter { it.config.contains(SemanticsProperties.Text) }
            assertEquals(2, labels.size)
            val expected = listOf(R.string.vault_expiring to colors.onSurface, R.string.vault_expired to colors.onErrorContainer)
            labels.zip(expected).forEach { (node, badge) ->
                val layouts = mutableListOf<TextLayoutResult>()
                assertTrue(node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
                val layout = layouts.single()
                assertEquals(view.context.getString(badge.first, ""), layout.layoutInput.text.text)
                assertEquals(badge.second, layout.layoutInput.style.color)
                // Semantics can report the entire available paragraph width for wrap-content text.
                // Check the rendered lines against the badge's actual visible bounds.
                val bounds = node.boundsInRoot
                assertFalse(layout.multiParagraph.didExceedMaxLines)
                assertEquals(layout.layoutInput.text.length, layout.getLineEnd(layout.lineCount - 1))
                for (line in 0 until layout.lineCount) {
                    assertFalse(layout.isLineEllipsized(line))
                    assertTrue(layout.getLineLeft(line) >= 0f)
                    assertTrue(layout.getLineRight(line) <= bounds.width + 1f)
                    assertTrue(layout.getLineBottom(line) <= bounds.height + 1f)
                }
            }
            checked = true
        }
        assertTrue(checked)
    }

    @Test fun vaultAndPairFieldsUseTheirOwnWindowAndPreserveDraftsAcrossFocusChanges() {
        val activity = View(paparazzi.context)
        val dialog = View(paparazzi.context)
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(preferences.copy(textSize = HCTextSizeScale.extraLarge), carMode = car) {
                CompositionLocalProvider(LocalView provides activity) {
                    CompositionLocalProvider(LocalView provides dialog) {
                        Column {
                            VaultBulkField("KEY=test", false) {}
                            PairLinkField("pair-test") {}
                        }
                    }
                }
            }
        } }
        var checks = 0
        frames(view) { frame ->
            when (frame) {
                2 -> { dispatchFocus(activity, false); dispatchFocus(dialog, true) }
                5, 8, 11 -> {
                    val fields = nodes(view).filter { it.config.contains(SemanticsProperties.EditableText) }
                    assertEquals(2, fields.size)
                    fields.forEach { assertEquals(frame == 8, it.config.contains(SemanticsProperties.Password)) }
                    if (frame != 8) assertEquals(listOf("KEY=test", "pair-test"), fields.map { it.config[SemanticsProperties.EditableText].text })
                    if (frame == 5) { dispatchFocus(dialog, false); dispatchFocus(activity, true) }
                    if (frame == 8) dispatchFocus(dialog, true)
                    checks++
                }
            }
        }
        assertEquals(3, checks)
    }

    @Test fun loginPasswordResetsEvenIfFocusReturnsInTheSameFrame() {
        val activity = View(paparazzi.context)
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(preferences, carMode = car) {
                CompositionLocalProvider(LocalView provides activity) {
                    LoginContent(AppState(), {}, {}, { _, _, _ -> }, {}, {}, {})
                }
            }
        } }
        var checks = 0
        frames(view) { frame ->
            if (frame == 2) dispatchFocus(activity, true)
            if (frame !in listOf(5, 8, 11)) return@frames
            val all = nodes(view)
            val field = all.filter { it.config.contains(SemanticsProperties.EditableText) }.last()
            assertEquals(frame != 8, field.config.contains(SemanticsProperties.Password))
            if (frame == 5) {
                assertTrue(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("test-pass")))
                val icon = all.single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("显示密码") == true }
                val button = generateSequence(icon) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
            }
            if (frame == 8) {
                assertEquals("test-pass", field.config[SemanticsProperties.EditableText].text)
                dispatchFocus(activity, false)
                dispatchFocus(activity, true)
            }
            checks++
        }
        assertEquals(3, checks)
    }

    @Test fun loginPasswordIgnoresAQueuedRevealBetweenFocusLossAndRedraw() {
        val activity = View(paparazzi.context)
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(preferences.copy(textSize = HCTextSizeScale.extraLarge), carMode = car) {
                CompositionLocalProvider(LocalView provides activity) {
                    LoginContent(AppState(), {}, {}, { _, _, _ -> }, {}, {}, {})
                }
            }
        } }
        var checks = 0
        frames(view) { frame ->
            if (frame == 2) dispatchFocus(activity, true)
            if (frame !in listOf(5, 8, 11)) return@frames
            val all = nodes(view)
            val field = all.single { it.config.getOrNull(SemanticsProperties.TestTag) == "login_password" }
            assertEquals(frame != 11, field.config.contains(SemanticsProperties.Password))
            if (frame != 11) {
                val icon = all.single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("显示密码") == true }
                val button = generateSequence(icon) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                if (frame == 5) dispatchFocus(activity, false)
                assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
                if (frame == 5) dispatchFocus(activity, true)
            }
            checks++
        }
        assertEquals(3, checks)
    }

    @Test fun vaultLoginMasksCodeOnBlurAndNeverRevealsCookieOrReusesASessionDraft() {
        val prompt = io.happyclaw.kit.CredentialLoginEvent("prompt", 1, id = "sms_code", label = "验证码", kind = "code")
        var login by mutableStateOf(VaultLoginState("a", "first", prompts = listOf(prompt)))
        var active by mutableStateOf(true)
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(preferences.copy(textSize = HCTextSizeScale.extraLarge), carMode = car) {
                VaultContent(VaultState(login = login), windowFocused = active)
            }
        } }
        var checks = 0
        frames(view) { frame ->
            if (frame !in listOf(2, 4, 6, 8, 10, 12, 14)) return@frames
            val field = nodes(view).single { it.config.contains(SemanticsProperties.EditableText) }.config
            assertEquals(frame == 6 || frame >= 10, field.contains(SemanticsProperties.Password))
            when (frame) {
                2 -> assertTrue(field[SemanticsActions.SetText].action!!.invoke(AnnotatedString("234567")))
                4 -> { assertEquals("234567", field[SemanticsProperties.EditableText].text); active = false }
                6 -> active = true
                8 -> {
                    assertEquals("234567", field[SemanticsProperties.EditableText].text)
                    login = login.copy(sessionId = "second", prompts = listOf(prompt.copy(id = "cookie", kind = "password")))
                }
                10 -> {
                    assertEquals("", field[SemanticsProperties.EditableText].text)
                    assertTrue(field[SemanticsActions.SetText].action!!.invoke(AnnotatedString("key=test")))
                }
                12 -> active = false
            }
            checks++
        }
        assertEquals(7, checks)
    }

    @Test fun vaultClipUsesTheBackwardCompatibleSensitivityFlag() {
        val extras = vaultClipExtras()
        assertTrue(extras.getBoolean("android.content.extra.IS_SENSITIVE"))
        assertEquals(1, extras.size())
    }

    @Test fun activityAndDialogFocusRetryTheSharedClipboardAndDetachOnDismiss() {
        val owner = object : androidx.lifecycle.LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        // Separate view trees model the activity and the dialog without a layoutlib popup.
        class WindowView : View(paparazzi.context) {
            var active = false
            override fun hasWindowFocus() = active
        }
        val activity = WindowView()
        val dialog = WindowView()
        val fake = VaultClipboardTest.FakeClipboard()
        var dialogOpen by mutableStateOf(true)
        val view = ComposeView(paparazzi.context).apply { setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalView provides activity) {
                VaultClipboardFocus(fake.clipboard)
                if (dialogOpen) CompositionLocalProvider(LocalView provides dialog) {
                    VaultClipboardFocus(fake.clipboard)
                }
            }
        } }
        fun expireWithoutAccess() {
            fake.clipboard.copy("test-value")
            fake.time += 60_000
            fake.readable = false
            fake.timers.last().run()
            fake.readable = true
        }
        var checks = 0
        frames(view) { frame ->
            when (frame) {
                3 -> {
                    expireWithoutAccess()
                    dispatchFocus(activity, false)
                    assertEquals(0, fake.clears)
                    dispatchFocus(dialog, true)
                    assertEquals(1, fake.clears)
                    dialogOpen = false
                    checks++
                }
                6 -> {
                    expireWithoutAccess()
                    dispatchFocus(dialog, true)
                    assertEquals(1, fake.clears)
                    dispatchFocus(activity, true)
                    assertEquals(2, fake.clears)
                    checks++
                }
                9 -> {
                    expireWithoutAccess()
                    owner.lifecycle.currentState = Lifecycle.State.STARTED
                    owner.lifecycle.currentState = Lifecycle.State.RESUMED
                    assertEquals(2, fake.clears)
                    activity.active = true
                    owner.lifecycle.currentState = Lifecycle.State.STARTED
                    owner.lifecycle.currentState = Lifecycle.State.RESUMED
                    assertEquals(3, fake.clears)
                    checks++
                }
            }
        }
        assertEquals(3, checks)
    }

    @Test fun emptyConversationCardsFillTheComposerOnlyInCarMode() {
        val base = designPreviewState()
        var state by mutableStateOf(base.copy(workflow = WorkflowState(),
            data = base.data.copy(selectedSessionId = if (wide) null else base.data.selectedSessionId)))
        val view = ComposeView(paparazzi.context).apply { setContent {
            val scope = rememberCoroutineScope()
            val store = remember { WorkflowStore({ null }, { scope }, { state }, { state = it(state) }, {}) }
            HappyClawTheme(preferences, carMode = car) {
                Column(Modifier.fillMaxSize()) { ChatConversation(state, store, { _, _ -> }) }
            }
        } }
        val commands = listOf("今日晨报" to R.string.car_quick_briefing_prompt, "查待办" to R.string.car_quick_todos_prompt,
            "语音记事" to R.string.car_quick_note_prompt, "定时任务状态" to R.string.car_quick_tasks_prompt)
        var checks = 0
        frames(view) { frame ->
            when (frame) {
                3 -> {
                    val all = nodes(view)
                    val cards = commands.flatMap { all.buttons(it.first) }
                    assertEquals(if (car) 4 else 0, cards.size)
                    if (car) {
                        assertTrue(cards.all { it.boundsInRoot.height >= 80f })
                        val first = cards[0].boundsInRoot
                        val second = cards[1].boundsInRoot
                        if (wide) assertTrue(first.top == second.top && first.right < second.left)
                        else assertTrue(first.bottom < second.top)
                        val prompts = mutableListOf<String>()
                        cards.forEachIndexed { index, card ->
                            assertTrue(card.config[SemanticsActions.OnClick].action!!.invoke())
                            prompts += paparazzi.context.getString(commands[index].second)
                            assertEquals(ChatSessionState(draft = prompts.joinToString("\n")), state.activeChat())
                        }
                    } else assertTrue(state.activeChat().draft.isEmpty())
                    checks++
                }
                8 -> {
                    val field = nodes(view).single { it.config.contains(SemanticsProperties.EditableText) }
                    assertEquals(state.activeChat().draft, field.config[SemanticsProperties.EditableText].text)
                    state = base
                    checks++
                }
                13 -> {
                    val all = nodes(view)
                    assertTrue(commands.all { all.buttons(it.first).isEmpty() })
                    checks++
                }
            }
        }
        assertEquals(3, checks)
    }

    @Test fun vaultWindowListenerMasksEvenWhenFocusReturnsWithinOneFrame() {
        val owner = object : OnBackPressedDispatcherOwner {
            override val onBackPressedDispatcher = OnBackPressedDispatcher()
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val app = AppStore(MemoryCredentials(), MemoryAppearance(), { _, _ -> error("offline") }, MemorySnapshots(),
            scope = CoroutineScope(Dispatchers.Unconfined), autoRestore = false)
        try {
            app.enterDemoMode()
            val model = AppViewModel(app)
            val vault = model.vaultStore()
            vault.select(CredentialApp("a", "Tools", "tools", entries = listOf(CredentialEntry("e", "KEY"))))
            var showVault by mutableStateOf(true)
            val view = ComposeView(paparazzi.context).apply { setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalOnBackPressedDispatcherOwner provides owner) {
                    HappyClawTheme(preferences, carMode = car) {
                        if (showVault) VaultScreen(model, app.state.value.identity) {}
                    }
                }
            } }
            fun focus(value: Boolean) { dispatchFocus(view, value) }
            var checks = 0
            frames(view) { frame ->
                when (frame) {
                    3 -> {
                        focus(true)
                        val request = checkNotNull(vault.reveal("e"))
                        assertEquals("demo-value", vault.state.value.revealed["e"])
                        focus(false)
                        assertTrue(request.isCancelled)
                        assertTrue(vault.state.value.revealed.isEmpty())
                        assertNull(vault.reveal("e"))
                        focus(true)
                        assertTrue(vault.state.value.revealed.isEmpty())
                        checks++
                    }
                    6 -> {
                        assertTrue(vault.state.value.revealed.isEmpty())
                        assertNotNull(vault.reveal("e"))
                        owner.lifecycle.currentState = Lifecycle.State.CREATED
                        focus(true)
                        assertTrue(vault.state.value.revealed.isEmpty())
                        assertNull(vault.reveal("e"))
                        owner.lifecycle.currentState = Lifecycle.State.RESUMED
                        focus(true)
                        assertNotNull(vault.reveal("e"))
                        showVault = false
                        checks++
                    }
                    10 -> {
                        assertTrue(vault.state.value.revealed.isEmpty())
                        vault.resumeLogin()
                        focus(true)
                        assertNull(vault.reveal("e"))
                        checks++
                    }
                }
            }
            assertEquals(3, checks)
        } finally {
            app.close()
        }
    }

    @Test fun vaultMasksStaleRevealsAndDisablesCopyAsSoonAsFocusLeaves() {
        val app = CredentialApp("a", "Tools", "tools", entries = listOf(CredentialEntry("e", "KEY")))
        var state by mutableStateOf(VaultState(selected = app, revealed = mapOf("e" to "demo-value")))
        var focused by mutableStateOf(true)
        val registry = SaveableStateRegistry(restoredValues = null, canBeSaved = { true })
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(preferences, carMode = car) {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    VaultContent(state, windowFocused = focused)
                }
            }
        } }
        var checks = 0
        frames(view) { frame ->
            if (frame !in listOf(3, 6, 9)) return@frames
            val all = nodes(view)
            val texts = all.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
            val icon = all.single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("复制值") == true }
            val button = generateSequence(icon) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
            assertEquals(frame == 3, "demo-value" in texts)
            assertFalse(registry.performSave().toString().contains("demo-value"))
            assertEquals(frame != 3, "••••" in texts)
            assertEquals(frame != 3, button.config.contains(SemanticsProperties.Disabled))
            when (frame) {
                3 -> focused = false // Keep the stale flow value for the next frame.
                6 -> {
                    state = state.copy(revealed = emptyMap())
                    focused = true
                }
            }
            checks++
        }
        assertEquals(3, checks)
    }

    @Test fun navigationOnlyAppearsOnCarAssistantRepliesAndOpensTheSelectedPlace() {
        val intents = mutableListOf<Intent>()
        val context = object : ContextWrapper(paparazzi.context) {
            override fun startActivity(intent: Intent) { intents += intent }
        }
        val speech = ReplySpeechController(kotlinx.coroutines.test.TestScope(), { error("Unexpected speech") }) { fail() }
        val address = "滨江路 8 号 A+B 座 #1" + "地下停车场东侧".repeat(5)
        var reply by mutableStateOf(HappyClawFixtures.initialMessages[1].copy(
            content = "地址：$address\n[东站](geo:30.2,120.1)\n地点：第三站"))
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(preferences, carMode = car) {
                CompositionLocalProvider(LocalContext provides context) {
                    Column(Modifier.fillMaxSize()) {
                        ReplyActions(HappyClawFixtures.initialMessages.first().copy(content = "地点：用户输入"), speech)
                        ReplyActions(reply.copy(sourceKind = "provider_fallback_notice"), speech)
                        ReplyActions(reply, speech)
                    }
                }
            }
        } }
        var checks = 0
        frames(view) { frame ->
            if (frame != 4 && frame != 10) return@frames
            val all = nodes(view)
            val labels = all.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                .map { it.text }.filter { it.startsWith("去这里") }
            assertEquals(1, all.buttons("朗读").size)
            if (car && frame == 4) {
                assertEquals(listOf("去这里 · $address", "去这里 · 东站"), labels)
                labels.forEach { label ->
                    val button = all.buttons(label).single()
                    assertTrue(button.boundsInRoot.height >= 64f)
                    assertTrue(button.boundsInRoot.left >= 0f && button.boundsInRoot.right <= view.width)
                    assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
                }
                assertEquals(listOf(Intent.ACTION_VIEW, Intent.ACTION_VIEW), intents.map { it.action })
                assertEquals(CarDestination(address, address).geoUri, intents.first().dataString)
                assertEquals("geo:30.2,120.1?q=30.2,120.1(%E4%B8%9C%E7%AB%99)", intents.last().dataString)
            } else assertTrue(labels.isEmpty())
            if (frame == 4) reply = reply.copy(content = "普通回复")
            checks++
        }
        speech.dispose()
        assertEquals(2, checks)
    }

    @Test fun onlyAssistantTextHasActionsAndPlaybackSelectionMovesBetweenReplies() {
        val scope = kotlinx.coroutines.test.TestScope()
        val spoken = mutableListOf<String>()
        val voice = object : ReplySpeechEngine {
            override val maxLength = 4000
            override suspend fun awaitReady() = true
            override suspend fun speak(text: String): Boolean {
                spoken += text
                kotlinx.coroutines.awaitCancellation()
            }
            override fun stop() = Unit
            override fun shutdown() = Unit
        }
        val speech = ReplySpeechController(scope, { voice }) { fail("Unexpected error") }
        val first = HappyClawFixtures.initialMessages[1].copy(content = "**完整回复**\n第二行")
        val second = first.copy(id = "other", content = "另一条回复")
        var copied: String? = null
        val view = ComposeView(paparazzi.context).apply { setContent {
            val original = LocalClipboardManager.current
            val clipboard = remember { object : ClipboardManager by original {
                override fun setText(annotatedString: AnnotatedString) { copied = annotatedString.text }
            } }
            HappyClawTheme(preferences, carMode = car) {
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    Column(Modifier.fillMaxSize()) {
                        ReplyActions(HappyClawFixtures.initialMessages.first(), speech)
                        ReplyActions(first.copy(sourceKind = "provider_fallback_notice"), speech)
                        ReplyActions(first.copy(content = "  "), speech)
                        ReplyActions(first, speech)
                        ReplyActions(second, speech)
                    }
                }
            }
        } }
        var checks = 0
        frames(view) { frame ->
            if (frame !in listOf(3, 6, 9, 12)) return@frames
            val all = nodes(view)
            val read = all.buttons("朗读")
            val stop = all.buttons("停止朗读")
            when (frame) {
                3 -> {
                    val copy = all.buttons("复制")
                    assertEquals(2, read.size)
                    assertEquals(2, copy.size)
                    assertEquals(listOf(first, second).map { "reply.read.${it.id}" },
                        read.map { it.config[SemanticsProperties.TestTag] })
                    assertEquals(listOf(first, second).map { "reply.copy.${it.id}" },
                        copy.map { it.config[SemanticsProperties.TestTag] })
                    assertTrue((read + copy).all { it.boundsInRoot.height >= (if (car) 64f else 48f) })
                    assertTrue(spoken.isEmpty())
                    assertTrue(copy.first().config[SemanticsActions.OnClick].action!!.invoke())
                    assertEquals(first.content, copied)
                    assertNull(speech.activeId.value)
                    assertTrue(read.first().config[SemanticsActions.OnClick].action!!.invoke())
                }
                6 -> {
                    assertEquals(first.id, speech.activeId.value)
                    assertTrue(stop.single().config[SemanticsProperties.Selected])
                    assertEquals(1, all.buttons("已复制").size)
                    assertEquals("reply.read.${first.id}", stop.single().config[SemanticsProperties.TestTag])
                    assertEquals("reply.copy.${first.id}", all.buttons("已复制").single().config[SemanticsProperties.TestTag])
                    assertEquals("reply.copy.${second.id}", all.buttons("复制").single().config[SemanticsProperties.TestTag])
                    assertTrue(read.single().config[SemanticsActions.OnClick].action!!.invoke())
                }
                9 -> {
                    assertEquals(second.id, speech.activeId.value)
                    assertEquals(listOf(first.content, second.content), spoken)
                    assertTrue(stop.single().boundsInRoot.top > read.single().boundsInRoot.top)
                    assertTrue(stop.single().config[SemanticsActions.OnClick].action!!.invoke())
                }
                12 -> {
                    assertNull(speech.activeId.value)
                    assertEquals(2, read.size)
                    assertTrue(stop.isEmpty())
                }
            }
            scope.testScheduler.runCurrent()
            checks++
        }
        speech.dispose()
        assertEquals(4, checks)
    }

    private fun List<SemanticsNode>.buttons(label: String) = filter { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
    }.mapNotNull { labelNode ->
        generateSequence(labelNode) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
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
                Snapshot.sendApplyNotifications()
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = 500, fps = 30)
    }
}
