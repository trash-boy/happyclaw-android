package io.happyclaw.android

import android.graphics.Canvas
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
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
import io.happyclaw.design.HappyClawColorTokens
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
        val session = SessionInfo("id", "很长的会话名称".repeat(10))
        var expanded = false
        lateinit var dismiss: () -> Unit
        var showItems by mutableStateOf(false)
        lateinit var anchor: Rect
        lateinit var menuStyle: SessionMenuStyle
        var appearance by mutableStateOf(preferences)
        var pins = 0
        fun assertMenuStyle(scheme: HappyClawColorScheme, dark: Boolean) {
            val tokens = HappyClawColorTokens.resolve(scheme, dark)
            assertEquals(RoundedCornerShape(12.dp), menuStyle.shape)
            assertEquals(tokens.elevated, menuStyle.containerColor)
            assertNotEquals(tokens.accentSoft, menuStyle.containerColor)
            assertEquals(0.dp, menuStyle.tonalElevation)
            assertEquals(BorderStroke(1.dp, tokens.border.copy(alpha = .6f)), menuStyle.border)
        }
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(appearance, carMode = car) {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.width(if (wide) 720.dp else 300.dp)) {
                        SessionRowContent(session, true, { selections++ }, emptyList(), MaterialTheme.colorScheme.surfaceContainerLow) { open, close, style ->
                            // Layoutlib renders items inline. Capture the same anchor and style passed to DropdownMenu.
                            Spacer(Modifier.size(1.dp).onGloballyPositioned {
                                anchor = requireNotNull(it.parentLayoutCoordinates).boundsInRoot()
                            })
                            SideEffect {
                                expanded = open
                                dismiss = close
                                menuStyle = style
                            }
                        }
                    }
                    if (showItems) {
                        Column(Modifier.width(IntrinsicSize.Max)) {
                            SessionMenuItems(HappyClawFixtures.workspaces.first(), session, dismiss, { pins++ }, { fail() })
                        }
                    }
                }
            }
        } }
        var checks = 0
        frames(view, end = 800) { frame ->
            // Publish the row's committed state from the frame callback. A write from SideEffect
            // can leave the sibling column a composition behind the row in layoutlib.
            if (showItems != expanded) showItems = expanded
            if (frame !in listOf(3, 8, 13, 18, 23)) return@frames
            val all = nodes(view)
            val row = all.single { it.config.contains(SemanticsActions.OnLongClick) }
            val icon = all.singleOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("会话操作") == true }
            fun item(label: String, iconName: String): SemanticsNode {
                val labels = all.filter { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == label } == true }
                assertEquals("Menu label $label at frame $frame", 1, labels.size)
                val text = labels.single()
                val button = generateSequence(text) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                val icons = all.filter { it.config.getOrNull(SemanticsProperties.TestTag) == iconName }
                assertEquals("Leading icon $iconName for $label at frame $frame", 1, icons.size)
                val leading = icons.single()
                assertTrue(generateSequence(leading) { it.parent }.any { it.id == button.id })
                assertTrue(button.boundsInRoot.height >= if (car) 52f else 48f)
                assertTrue(leading.boundsInRoot.left >= button.boundsInRoot.left + 16f)
                assertTrue(leading.boundsInRoot.right < text.boundsInRoot.left)
                assertEquals(button.boundsInRoot.center.y, leading.boundsInRoot.center.y, 1f)
                assertEquals(if (car) 24f else 20f, leading.boundsInRoot.width, .5f)
                assertFalse(leading.config.contains(SemanticsProperties.ContentDescription))
                return button
            }
            when (frame) {
                3 -> {
                    assertFalse(expanded)
                    if (car) {
                        val button = generateSequence(requireNotNull(icon)) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                        assertNotEquals(row.id, button.id)
                        assertTrue(button.boundsInRoot.width >= 48f && button.boundsInRoot.height >= 48f)
                        assertEquals(button.boundsInRoot, anchor)
                        assertTrue(anchor.left > row.boundsInRoot.center.x)
                        assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
                    } else {
                        assertNull(icon)
                        assertEquals(row.boundsInRoot.right - 12f, anchor.right, .5f)
                        assertTrue(anchor.left > row.boundsInRoot.center.x)
                        assertEquals(row.boundsInRoot.height, anchor.height, .5f)
                        assertTrue(row.config[SemanticsActions.OnLongClick].action!!.invoke())
                    }
                }
                8 -> {
                    assertTrue(expanded)
                    assertEquals(0, selections)
                    assertMenuStyle(preferences.colorScheme, dark = wide)
                    val pin = item("置顶", Icons.Outlined.PushPin.name)
                    val rename = item("重命名", Icons.Rounded.Edit.name)
                    assertTrue(pin.boundsInRoot.bottom <= rename.boundsInRoot.top)
                    dismiss()
                }
                13 -> {
                    assertFalse(expanded)
                    assertEquals(0, pins)
                    assertFalse(all.any { it.config.getOrNull(SemanticsProperties.TestTag) == Icons.Outlined.PushPin.name })
                    assertTrue(row.config[SemanticsActions.OnClick].action!!.invoke())
                    assertEquals(1, selections)
                    // Reopen the same selected row after switching palette and brightness.
                    appearance = preferences.copy(
                        colorScheme = HappyClawColorScheme.paper,
                        appearanceMode = if (wide) HappyClawAppearanceMode.light else HappyClawAppearanceMode.dark,
                    )
                    assertTrue(row.config[SemanticsActions.OnLongClick].action!!.invoke())
                }
                18 -> {
                    assertTrue(expanded)
                    assertEquals(1, selections)
                    assertMenuStyle(HappyClawColorScheme.paper, dark = !wide)
                    val pin = item("置顶", Icons.Outlined.PushPin.name)
                    assertTrue(pin.config[SemanticsActions.OnClick].action!!.invoke())
                    assertEquals(1, pins)
                    assertEquals(1, selections)
                }
                23 -> {
                    assertFalse(expanded)
                    assertFalse(all.any { it.config.getOrNull(SemanticsProperties.TestTag) == Icons.Outlined.PushPin.name })
                    assertFalse(all.any { it.config.getOrNull(SemanticsProperties.TestTag) == Icons.Rounded.Edit.name })
                    assertEquals(1, pins)
                    assertEquals(1, selections)
                }
            }
            checks++
        }
        assertEquals(5, checks)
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

    private fun nodes(view: ComposeView): List<SemanticsNode> {
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        return walk((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
    }

    private fun frames(view: ComposeView, end: Long = 500, check: (Int) -> Unit) {
        val root = object : FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                check(frame++)
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = end, fps = 30)
    }
}
