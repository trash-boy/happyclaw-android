package io.happyclaw.android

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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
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

    @Test fun intercomEntryRequiresCarBuildAndCarThemeAndFullScreenControlsFit() {
        val state = designPreviewState()
        var open by mutableStateOf(false)
        val view = ComposeView(paparazzi.context).apply { setContent {
            val scope = rememberCoroutineScope()
            val store = remember { WorkflowStore({ null }, { scope }, { state }, {}, {}) }
            HappyClawTheme(preferences, carMode = car) {
                if (!open) {
                    Column(Modifier.fillMaxSize()) { ChatConversation(state, store, { _, _ -> }) }
                } else {
                    CarIntercomContent(IntercomCaptions("天气如何", "今天晴朗"), CarDictationUiState(),
                        speaking = true, error = null, toggle = {}, interrupt = {}, exit = {})
                }
            }
        } }
        var checked = 0
        frames(view) { frame ->
            if (frame == 4) {
                val entry = nodes(view).filter { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("驾驶语音对讲") == true }
                assertEquals(if (car && BuildConfig.JITUO) 1 else 0, entry.size)
                open = true
                checked++
            }
            if (frame == 11) {
                val all = nodes(view)
                val buttons = all.filter { it.config.contains(SemanticsActions.OnClick) }
                assertEquals(3, buttons.size)
                val mic = buttons.minBy { it.boundsInRoot.top }.boundsInRoot
                assertTrue(mic.width >= 96 && mic.height >= 96 && mic.center.x < view.width / 2)
                buttons.forEach {
                    val rect = it.boundsInRoot
                    assertTrue(rect.left >= 0 && rect.right <= view.width && rect.top >= 0 && rect.bottom <= view.height)
                    assertTrue(rect.height >= 64)
                }
                for ((label, minSize) in mapOf("天气如何" to 32f, "今天晴朗" to 32f, "打断播报" to 24f, "退出对讲" to 24f)) {
                    val node = all.single { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text.contains(label) } == true }
                    val layouts = mutableListOf<TextLayoutResult>()
                    assertTrue(node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
                    val layout = layouts.single()
                    assertTrue(layout.layoutInput.style.fontSize.value >= minSize)
                    assertFalse("$label overflow: ${layout.size}, ${layout.multiParagraph.width} x ${layout.multiParagraph.height}, ${layout.layoutInput.constraints}", layout.hasVisualOverflow)
                }
                checked++
            }
        }
        assertEquals(2, checked)
    }

    @Test fun intercomLargeTextAndHostInsetsKeepActionsReachableAcrossCaptureStates() {
        var phase by mutableStateOf(CarDictationPhase.Idle)
        var error by mutableStateOf<String?>(null)
        val view = ComposeView(paparazzi.context).apply { setContent {
            val density = androidx.compose.ui.unit.Density(LocalDensity.current.density, fontScale = 1.8f)
            CompositionLocalProvider(LocalDensity provides density) {
                HappyClawTheme(preferences.copy(textSize = HCTextSizeScale.extraLarge), carMode = car) {
                    CarIntercomContent(IntercomCaptions(), CarDictationUiState(phase), speaking = false, error = error,
                        toggle = {}, interrupt = {}, extraInsets = WindowInsets(top = 32, bottom = 64), exit = {})
                }
            }
        } }
        var checked = 0
        frames(view) { frame ->
            if (frame !in listOf(3, 6, 9, 12)) return@frames
            val all = nodes(view)
            fun control(tag: String) = all.single { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
            val mic = control("intercom_mic")
            val interrupt = control("intercom_interrupt")
            val exit = control("intercom_exit")
            assertTrue(mic.boundsInRoot.width >= 96 && mic.boundsInRoot.height >= 96)
            assertEquals(phase == CarDictationPhase.Transcribing, mic.config.contains(SemanticsProperties.Disabled))
            assertTrue(interrupt.config.contains(SemanticsProperties.Disabled))
            assertFalse(exit.config.contains(SemanticsProperties.Disabled))
            for (node in listOf(mic, interrupt, exit)) {
                val rect = node.boundsInRoot
                assertTrue("$rect in ${view.width}x${view.height}", rect.top >= 32 && rect.bottom <= view.height - 64)
                assertTrue(rect.height >= 64 && rect.left >= 0 && rect.right <= view.width)
            }
            val text = all.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.joinToString { it.text }
            when (frame) {
                3 -> { assertTrue(text.contains("点击麦克风")); phase = CarDictationPhase.Recording }
                6 -> { assertTrue(text.contains("正在收音")); phase = CarDictationPhase.Transcribing }
                9 -> { assertTrue(text.contains("正在转写")); phase = CarDictationPhase.Idle; error = "连接已断开" }
                12 -> assertTrue(text.contains("连接已断开"))
            }
            checked++
        }
        assertEquals(4, checked)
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
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = 500, fps = 30)
    }
}
