package io.happyclaw.android

import android.content.Context
import android.graphics.Canvas
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.HappyClawAppearanceMode
import io.happyclaw.kit.ServerCredentials
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
class CarDictationViewportTest(private val viewportWidth: Int, private val dark: Boolean) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}x720 dark={1}")
        fun cases() = listOf(1280, 520).flatMap { width -> listOf(false, true).map { arrayOf<Any>(width, it) } }
    }

    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = viewportWidth, screenHeight = 720, density = Density.MEDIUM,
            orientation = if (viewportWidth > 720) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar", snapshotHandler = HtmlReportWriter(),
    )

    // Layoutlib renders a single window. Give each simulated window a distinct Android
    // observer and dispatch the same hidden event that ViewRootImpl sends to that tree.
    private class WindowView(context: Context, private var windowFocused: Boolean) : FrameLayout(context) {
        override fun hasWindowFocus() = windowFocused

        fun focus(value: Boolean) {
            windowFocused = value
            ViewTreeObserver::class.java.getDeclaredMethod("dispatchOnWindowFocusChange", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(viewTreeObserver, value)
        }
    }

    @Test fun recordingControlsFitAndStayDismissedAfterNavigationAndReturn() {
        val scope = TestScope()
        val service = CarDictationTest.DictationFakeService()
        val appState = AppState(serverURL = "https://claw.example", data = StateSnapshot(selectedWorkspaceJid = "ws", selectedSessionId = "s1"))
        val target = requireNotNull(appState.composerKey())
        val store = WorkflowStore({ service }, { scope }, { appState }, {}, {})
        val file = File.createTempFile(CAR_DICTATION_TEMP_PREFIX, CAR_DICTATION_TEMP_SUFFIX)
        val recorder = CarDictationTest.FakeCarAudioRecorder(file)
        val notices = mutableListOf<Int>()
        val controller = CarDictationSessionController(
            store, recorder, scope, { target }, { "zh" }, { fail() }, { notices += it }, { fail(it) },
            ioDispatcher = StandardTestDispatcher(scope.testScheduler),
        )
        val mode = if (dark) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.light
        val host = WindowView(paparazzi.context, true)
        val dialog = WindowView(paparazzi.context, false)
        assertNotSame(host.viewTreeObserver, dialog.viewTreeObserver)
        controller.requestRecording(target, store.generation)
        scope.runCurrent()
        assertEquals(CarDictationPhase.Disclosure, controller.uiState.value.phase)
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(AppearancePreferences(appearanceMode = mode), carMode = true) {
                val state by controller.uiState.collectAsState()
                val scale = if (state.phase == CarDictationPhase.Disclosure) 2f else 1f
                CompositionLocalProvider(LocalView provides host,
                    androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, scale)) {
                    CarDictationDialog(state, controller) { _, content ->
                        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                            CompositionLocalProvider(LocalView provides dialog) { content() }
                        }
                    }
                }
            }
        } }
        var checks = 0
        val root = object : FrameLayout(paparazzi.context) {
            private var frame = -5 // Allow the disclosure to render before the focus handoff.
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                invalidate()
                val owner = (view.getChildAt(0) as ViewRootForTest).semanticsOwner
                val nodes = descendants(owner.unmergedRootSemanticsNode)
                val buttons = nodes.filter { it.config.contains(SemanticsActions.OnClick) }
                val labels = nodes.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
                when (frame++) {
                    -4 -> {
                        assertTrue(labels.any { it.contains("claw.example") && it.contains("60 秒") && it.contains("45 秒") })
                        assertEquals(setOf("dictation.confirm", "dictation.cancel"),
                            buttons.map { it.config[SemanticsProperties.TestTag] }.toSet())
                        assertTrue(nodes.any { it.config.contains(SemanticsActions.ScrollBy) })
                        assertEquals(0, recorder.startCalls)
                        controller.confirmUpload()
                    }
                    1 -> {
                        assertEquals(CarDictationPhase.AwaitingFocus, controller.uiState.value.phase)
                        assertEquals(0, recorder.startCalls)
                        assertTrue(labels.containsAll(listOf("正在准备麦克风…", "取消")))
                        assertEquals("dictation.cancel", buttons.single().config[SemanticsProperties.TestTag])
                        dialog.focus(true)
                        host.focus(false)
                        assertEquals(CarDictationPhase.Starting, controller.uiState.value.phase)
                        assertEquals(0, recorder.startCalls)
                        scope.runCurrent()
                        assertEquals(CarDictationPhase.Recording, controller.uiState.value.phase)
                        assertEquals(1, recorder.startCalls)
                        scope.advanceTimeBy(2_001)
                    }
                    6 -> {
                        assertEquals(viewportWidth, width)
                        assertEquals(720, height)
                        assertTrue(labels.containsAll(listOf("正在录音…", "00:02 / 01:00", "取消", "停止并转写")))
                        assertEquals(2, buttons.size)
                        for (button in buttons) {
                            val bounds = button.boundsInRoot
                            assertTrue(bounds.left >= 0 && bounds.right <= width && bounds.top >= 0 && bounds.bottom <= height)
                            assertTrue(bounds.width > 0 && bounds.height >= 56)
                        }
                        assertTrue(notices.isEmpty())
                        dialog.focus(false) // Navigation takes focus while the host stays resumed.
                        assertEquals(CarDictationUiState(), controller.uiState.value)
                        scope.runCurrent()
                        assertEquals(1, recorder.lastSession!!.cancelCalls)
                        checks++
                    }
                    11 -> {
                        assertTrue(buttons.isEmpty())
                        assertFalse(file.exists())
                        host.focus(true)
                        dialog.focus(true)
                        scope.advanceUntilIdle()
                        checks++
                    }
                    16 -> {
                        assertEquals(CarDictationUiState(), controller.uiState.value)
                        assertTrue(buttons.isEmpty())
                        assertEquals(1, recorder.startCalls)
                        assertEquals(listOf(R.string.car_voice_interrupted), notices)
                        assertNull(service.lastAudioBytes)
                        checks++

                        // Before the next composition, the old dialog must have no listener.
                        controller.requestRecording(target, store.generation)
                        scope.runCurrent()
                        dialog.focus(true)
                        assertEquals(CarDictationPhase.AwaitingFocus, controller.uiState.value.phase)
                        assertEquals(1, recorder.startCalls)
                    }
                    21 -> {
                        // Already focused on attach, so there is no further focus event.
                        assertEquals(CarDictationPhase.Starting, controller.uiState.value.phase)
                        assertEquals("dictation.cancel", buttons.single().config[SemanticsProperties.TestTag])
                        assertTrue(labels.contains("正在准备麦克风…"))
                        scope.runCurrent()
                        assertEquals(CarDictationPhase.Recording, controller.uiState.value.phase)
                        assertEquals(2, recorder.startCalls)
                        controller.cancel()
                        scope.runCurrent()
                        assertEquals(1, recorder.lastSession!!.cancelCalls)
                        assertEquals(listOf(R.string.car_voice_interrupted), notices)
                        assertNull(service.lastAudioBytes)
                        checks++
                    }
                }
            }
        }
        root.addView(view)
        try {
            paparazzi.gif(root, end = 1_000, fps = 30)
            assertEquals(4, checks)
        } finally {
            controller.cancel()
            scope.cancel()
            file.delete()
        }
    }

    @Test fun pendingBarFitsAndAllowsClearingEvenOffline() {
        val dir = Files.createTempDirectory("pending-bar").toFile()
        val queue = PendingDictationQueue(dir)
        queue.reset(ServerCredentials("https://claw.example", "alice", "tok"))
        kotlinx.coroutines.test.runTest {
            assertTrue(queue.enqueue(dir.resolve("test.wav").apply { writeBytes(byteArrayOf(1)) }, "ws#agent:s1"))
        }
        val scope = TestScope()
        val service = CarDictationTest.DictationFakeService()
        val state = AppState(data = StateSnapshot(selectedWorkspaceJid = "ws", selectedSessionId = "s1"))
        val store = WorkflowStore({ service }, { scope }, { state }, {}, {}, pendingDictations = queue)
        val connected = androidx.compose.runtime.mutableStateOf(false)
        val supported = androidx.compose.runtime.mutableStateOf(true)
        val mode = if (dark) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.light
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(AppearancePreferences(appearanceMode = mode), carMode = true) {
                val scale = if (viewportWidth > 720) 2f else 1f
                CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, scale)) {
                    Box(Modifier.fillMaxSize().padding(16.dp)) {
                        PendingDictationBar(store, state.composerKey(), store.generation, connected.value, supported.value) { _, content ->
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content() }
                        }
                    }
                }
            }
        } }
        var checks = 0
        val root = object : FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                invalidate()
                val owner = (view.getChildAt(0) as ViewRootForTest).semanticsOwner
                val nodes = descendants(owner.unmergedRootSemanticsNode)
                val actions = nodes.filter { it.config.contains(SemanticsActions.OnClick) }.sortedBy { it.boundsInRoot.left }
                when (frame++) {
                    4 -> {
                        val labels = nodes.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
                        assertTrue(labels.containsAll(listOf("有 1 条离线语音待转写", "补转写", "清除")))
                        assertEquals(2, actions.size)
                        assertEquals(listOf("pending_dictation.retry", "pending_dictation.clear"),
                            actions.map { it.config[SemanticsProperties.TestTag] })
                        assertTrue(actions.first().config.contains(SemanticsProperties.Disabled))
                        assertFalse(actions.last().config.contains(SemanticsProperties.Disabled))
                        assertTrue(actions.first().boundsInRoot.right + 24 <= actions.last().boundsInRoot.left)
                        assertTrue(actions.all { it.boundsInRoot.height >= 48 && it.boundsInRoot.right <= width })
                        connected.value = true
                        checks++
                    }
                    7 -> {
                        assertNull(service.lastAudioBytes)
                        assertFalse(actions.first().config.contains(SemanticsProperties.Disabled))
                        supported.value = false
                        checks++
                    }
                    10 -> {
                        assertTrue(actions.first().config.contains(SemanticsProperties.Disabled))
                        assertFalse(actions.last().config.contains(SemanticsProperties.Disabled))
                        supported.value = true
                        checks++
                    }
                    13 -> {
                        assertNull(service.lastAudioBytes)
                        assertFalse(actions.first().config.contains(SemanticsProperties.Disabled))
                        assertTrue(actions.last().config[SemanticsActions.OnClick].action!!.invoke())
                        checks++
                    }
                    16, 22 -> {
                        assertEquals(1, queue.count.value)
                        val buttons = actions.associateBy { it.config[SemanticsProperties.TestTag] }
                        assertTrue(buttons.keys.containsAll(listOf("pending_dictation.clear.cancel", "pending_dictation.clear.confirm")))
                        assertTrue(nodes.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                            .any { it.text == "清除 1 条暂存语音？" })
                        val choice = if (frame == 17) "cancel" else "confirm"
                        assertTrue(buttons.getValue("pending_dictation.clear.$choice").config[SemanticsActions.OnClick].action!!.invoke())
                        checks++
                    }
                    19 -> {
                        assertEquals(1, queue.count.value)
                        assertEquals(2, actions.size)
                        assertTrue(actions.last().config[SemanticsActions.OnClick].action!!.invoke())
                        checks++
                    }
                    25 -> {
                        assertTrue(actions.isEmpty())
                        assertEquals(0, queue.count.value)
                        assertNull(service.lastAudioBytes)
                        checks++
                    }
                }
            }
        }
        root.addView(view)
        try {
            paparazzi.gif(root, end = 1_000, fps = 30)
            assertEquals(8, checks)
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
}
