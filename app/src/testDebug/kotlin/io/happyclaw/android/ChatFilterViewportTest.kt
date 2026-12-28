package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.HappyClawAppearanceMode
import io.happyclaw.domain.HappyClawFixtures
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class ChatFilterViewportTest(private val car: Boolean, private val dark: Boolean) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "car={0}, dark={1}")
        fun cases() = listOf(arrayOf(false, false), arrayOf(false, true), arrayOf(true, false), arrayOf(true, true))
    }

    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = if (car) 1280 else 1080, screenHeight = if (car) 720 else 2400,
            orientation = if (car) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            density = if (car) Density.MEDIUM else Density.XXHIGH,
            xdpi = if (car) 160 else 480, ydpi = if (car) 160 else 480, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar", snapshotHandler = HtmlReportWriter(),
    )

    @Test fun filtersStayClearOfScrolledHistoryDuringAndAfterSend() {
        val base = designPreviewState()
        val key = base.composerKey()!!
        val fixtures = HappyClawFixtures.initialMessages
        val history = fixtures.drop(2) + List(16) { i ->
            fixtures[1].copy(id = "history-$i", content = "已收到你的请求：「$i」", steps = emptyList(),
                timestamp = "2026-12-05T11:32:${i.toString().padStart(2, '0')}Z")
        }
        fun withChat(chat: ChatSessionState) = base.copy(workflow = WorkflowState(chats = mapOf(key to chat)))
        var state by mutableStateOf(withChat(ChatSessionState(messages = history)))
        val demo = TestScope()
        val store = WorkflowStore({ null }, { demo }, { state }, { state = it(state) }, {},
            text = { paparazzi.context.getString(it) })
        val mode = if (dark) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.light
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(AppearancePreferences(appearanceMode = mode), carMode = car) {
                CompositionLocalProvider(LocalInspectionMode provides true) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        AdaptiveChat(state, store) { _, _ -> }
                    }
                }
            }
        } }
        var checks = 0
        var initialFilters: Rect? = null
        fun checkViewport(expectFilters: Boolean = true) {
            val nodes = descendants((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
            // The wide layout has an independently scrolling session list on the left.
            val timeline = nodes.filter { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
                .maxBy { it.boundsInRoot.right }
            val filters = nodes.firstOrNull { node ->
                node.config.contains(SemanticsProperties.HorizontalScrollAxisRange) && descendants(node).any {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { label -> label.text == "全部" } == true
                }
            }
            val scroll = timeline.config[SemanticsProperties.VerticalScrollAxisRange]
            if (expectFilters) {
                val row = requireNotNull(filters).boundsInRoot
                if (initialFilters == null) initialFilters = row
                assertEquals("Filters must stay fixed", requireNotNull(initialFilters).top, row.top, 1f)
                assertEquals("Filter height must stay fixed", requireNotNull(initialFilters).bottom, row.bottom, 1f)
                assertTrue("History must overflow the viewport", scroll.value() > 0f)
                assertEquals("Follow the latest message", scroll.maxValue(), scroll.value(), 0f)
                val gap = (timeline.boundsInRoot.top - row.bottom) / view.resources.displayMetrics.density
                assertTrue("Expected a fixed 12 dp gap below the filters, got $gap dp", gap >= 12f)
            } else {
                assertNull("Plain history has no filter row", filters)
                val previous = requireNotNull(initialFilters)
                if (car) {
                    // The chips share the persistent title row. Only the 12dp gap disappears.
                    assertEquals("Plain history must start flush with the car header", previous.bottom, timeline.boundsInRoot.top, 0f)
                } else {
                    assertTrue("No reserved filter gap in plain history", timeline.boundsInRoot.top <= previous.top)
                }
                assertEquals(0f, scroll.value(), 0f)
            }
            checks++
        }
        val root = object : FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                invalidate()
                when (frame++) {
                    5 -> {
                        checkViewport()
                        assertNotNull(store.send("20261227"))
                    }
                    10 -> {
                        assertTrue(state.activeChat().streaming)
                        checkViewport()
                        demo.testScheduler.advanceUntilIdle()
                    }
                    16 -> {
                        assertFalse(state.activeChat().streaming)
                        assertTrue(state.activeChat().messages.any { "已收到你的请求" in it.content && "20261227" in it.content })
                        checkViewport()
                        state = withChat(ChatSessionState(messages = fixtures.take(1)))
                    }
                    21 -> checkViewport(expectFilters = false)
                }
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = 800, fps = 30)
        assertEquals(4, checks)
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
}
