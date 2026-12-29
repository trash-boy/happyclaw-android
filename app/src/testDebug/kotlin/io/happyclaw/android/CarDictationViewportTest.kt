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
import io.happyclaw.kit.Pcm16WavCodec
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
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

    @Test fun noteFinishAndUndoRemainVisibleWithALongTranscript() {
        val scope = TestScope()
        val service = CarDictationTest.DictationFakeService().apply {
            transcribeResponse = io.happyclaw.kit.AudioTranscribeResponse(text = "明天整理会议记录。".repeat(100))
        }
        val appState = AppState(data = StateSnapshot(selectedWorkspaceJid = "ws"))
        val store = WorkflowStore({ service }, { scope }, { appState }, {}, {})
        val file = File.createTempFile(CAR_DICTATION_TEMP_PREFIX, CAR_DICTATION_TEMP_SUFFIX).apply {
            writeBytes(Pcm16WavCodec.encodeWav(ByteArray(3_200) { 1 }))
        }
        val controller = CarDictationSessionController(store, CarDictationTest.FakeCarAudioRecorder(file), scope,
            { appState.composerKey() }, { "zh" }, { fail() }, { fail() }, { fail(it) },
            ioDispatcher = kotlinx.coroutines.test.StandardTestDispatcher(scope.testScheduler), saveNote = { fail() })
        val mode = if (dark) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.light
        val dialog = WindowView(paparazzi.context, true)
        controller.requestRecording(requireNotNull(appState.composerKey()), store.generation)
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(AppearancePreferences(appearanceMode = mode), carMode = true) {
                val state by controller.uiState.collectAsState()
                CarDictationDialog(state, controller) { _, content ->
                    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        CompositionLocalProvider(LocalView provides dialog) { content() }
                    }
                }
            }
        } }
        var checks = 0
        val root = object : FrameLayout(paparazzi.context) {
            private var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                invalidate()
                val all = descendants((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
                fun label(value: String) = all.single { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true
                }
                fun action(value: String) = generateSequence(label(value)) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                when (frame++) {
                    4 -> {
                        action("完成速记").config[SemanticsActions.OnClick].action!!.invoke()
                        scope.advanceTimeBy(1)
                        checks++
                    }
                    10 -> {
                        assertFalse(file.exists())
                        label("5 秒后保存到工作区记忆")
                        assertTrue(label(service.transcribeResponse.text).boundsInRoot.height > 0f)
                        val undo = action("撤销").boundsInRoot
                        val save = action("立即保存").boundsInRoot
                        assertTrue(undo.height >= 80f && undo.width > save.width)
                        assertTrue(undo.left >= 0 && undo.right <= save.left && save.right <= width)
                        assertTrue(undo.bottom <= height && save.bottom <= height)
                        scope.advanceTimeBy(4_999)
                        checks++
                    }
                    16 -> {
                        label("1 秒后保存到工作区记忆")
                        action("撤销").config[SemanticsActions.OnClick].action!!.invoke()
                        scope.advanceUntilIdle()
                        assertEquals(CarDictationUiState(), controller.uiState.value)
                        checks++
                    }
                }
            }
        }
        root.addView(view)
        try {
            paparazzi.gif(root, end = 800, fps = 30)
            assertEquals(3, checks)
        } finally {
            controller.cancel()
            scope.cancel()
            file.delete()
        }
    }

    @Test fun recordingControlsFitAndStayDismissedAfterNavigationAndReturn() {
        val scope = TestScope()
        val service = CarDictationTest.DictationFakeService()
        val appState = AppState(data = StateSnapshot(selectedWorkspaceJid = "ws", selectedSessionId = "s1"))
        val target = requireNotNull(appState.composerKey())
        val store = WorkflowStore({ service }, { scope }, { appState }, {}, {})
        val file = File.createTempFile(CAR_DICTATION_TEMP_PREFIX, CAR_DICTATION_TEMP_SUFFIX)
        val recorder = CarDictationTest.FakeCarAudioRecorder(file)
        val notices = mutableListOf<Int>()
        val controller = CarDictationSessionController(
            store, recorder, scope, { target }, { "zh" }, { fail() }, { notices += it }, { fail(it) },
        )
        val mode = if (dark) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.light
        val host = WindowView(paparazzi.context, true)
        val dialog = WindowView(paparazzi.context, false)
        assertNotSame(host.viewTreeObserver, dialog.viewTreeObserver)
        controller.requestRecording(target, store.generation)
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(AppearancePreferences(appearanceMode = mode), carMode = true) {
                val state by controller.uiState.collectAsState()
                CompositionLocalProvider(LocalView provides host) {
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
            private var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                invalidate()
                val owner = (view.getChildAt(0) as ViewRootForTest).semanticsOwner
                val nodes = descendants(owner.unmergedRootSemanticsNode)
                val buttons = nodes.filter { it.config.contains(SemanticsActions.OnClick) }
                val labels = nodes.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
                when (frame++) {
                    1 -> {
                        assertEquals(CarDictationPhase.AwaitingFocus, controller.uiState.value.phase)
                        assertEquals(0, recorder.startCalls)
                        dialog.focus(true)
                        host.focus(false)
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
                        dialog.focus(true)
                        assertEquals(CarDictationPhase.AwaitingFocus, controller.uiState.value.phase)
                        assertEquals(1, recorder.startCalls)
                    }
                    21 -> {
                        // Already focused on attach, so there is no further focus event.
                        assertEquals(CarDictationPhase.Recording, controller.uiState.value.phase)
                        assertEquals(2, recorder.startCalls)
                        controller.cancel()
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
            paparazzi.gif(root, end = 800, fps = 30)
            assertEquals(4, checks)
        } finally {
            controller.cancel()
            scope.cancel()
            file.delete()
        }
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
}
