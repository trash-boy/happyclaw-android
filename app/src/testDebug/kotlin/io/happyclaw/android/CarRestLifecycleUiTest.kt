package io.happyclaw.android

import android.content.res.Configuration
import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.runtime.*
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CarRestLifecycleUiTest {
    @get:Rule val paparazzi = Paparazzi(snapshotHandler = HtmlReportWriter())

    @Test fun splitResizeAndNightSwitchKeepTheSessionUntilTheOverlayLeaves() = runTest {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val window = CarRestSessionTest.Window()
        var greetings = 0
        var stops = 0
        val now = { testScheduler.currentTime }
        val session = CarRestSession(backgroundScope, RestWindowLease(window), now, now) { _, _ ->
            greetings++
            try { awaitCancellation() } finally { stops++ }
        }
        var configuration by mutableStateOf(Configuration(paparazzi.context.resources.configuration).apply {
            screenWidthDp = 1280
            uiMode = Configuration.UI_MODE_NIGHT_NO
        })
        var visible by mutableStateOf(true)
        val view = ComposeView(paparazzi.context).apply { setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalConfiguration provides configuration) {
                if (visible) RestSessionEffects(session)
            }
        } }
        var frame = 0
        val root = object : FrameLayout(paparazzi.context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                when (++frame) {
                    3 -> {
                        advanceTimeBy(1_000)
                        assertEquals(0.025f, window.brightness)
                        window.fullscreen = false
                        configuration = Configuration(configuration).apply { screenWidthDp = 427 }
                    }
                    6 -> {
                        assertTrue(window.fullscreen && window.keepAwake)
                        assertEquals(0, window.releases)
                        assertEquals(0.025f, window.brightness)
                        advanceTimeBy(1_200_000)
                        assertEquals(1, greetings)
                        assertEquals(-1f, window.brightness)
                        window.fullscreen = false
                        configuration = Configuration(configuration).apply { uiMode = Configuration.UI_MODE_NIGHT_YES }
                    }
                    9 -> {
                        advanceTimeBy(2_000)
                        assertTrue(window.fullscreen && window.keepAwake && session.waking)
                        assertEquals(0, window.releases)
                        assertEquals(0, stops)
                        assertEquals(1, greetings)
                        visible = false
                    }
                }
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = 1_200L, fps = 10)
        runCurrent()
        assertTrue(frame >= 12)
        assertEquals(1, stops)
        assertEquals(1, window.releases)
        assertEquals(-1f, window.brightness)
        assertFalse(window.fullscreen || window.keepAwake || session.waking)
    }
}
