package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.HappyClawAppearanceMode
import io.happyclaw.domain.PlatformDestination
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class PlatformHubUiTest(private val wide: Boolean) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "wideDark={0}")
        fun cases() = listOf(false, true)
    }

    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = if (wide) 1024 else 393,
            screenHeight = if (wide) 480 else 800,
            orientation = if (wide) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        snapshotHandler = HtmlReportWriter(),
    )

    private val opened = mutableListOf<String>()
    private val developer = "开发者与调试"
    private val registry = "官网能力映射表"

    @Test fun phoneOmitsRestEntry() {
        renderHub(false, { assertFalse(hasText("午休小憩 / 快充伴侣")) })
    }

    @Test fun carRestEntryHasALargeTouchTarget() {
        renderHub(true, {
            val entry = row("午休小憩 / 快充伴侣")
            assertEquals("rest.open", entry.config[SemanticsProperties.TestTag])
            assertTrue(entry.boundsInRoot.height >= 56f)
            click(entry)
        })
        assertEquals(listOf(REST_ROUTE), opened)
    }

    private val imeOpen = mutableStateOf(false)

    @Test fun hidingRestShortcutForKeyboardPreservesSearchEditor() {
        var editorId = -1
        renderHub(true,
            {
                assertTrue(hasText("午休小憩 / 快充伴侣"))
                editorId = search.id
                imeOpen.value = true
            },
            {
                assertFalse(hasText("午休小憩 / 快充伴侣"))
                assertEquals(editorId, search.id)
                assertTrue(search.config[SemanticsActions.SetText].action!!.invoke(androidx.compose.ui.text.AnnotatedString("记忆")))
            },
            {
                assertEquals("记忆", search.config[SemanticsProperties.EditableText].text)
                imeOpen.value = false
            },
            {
                assertTrue(hasText("午休小憩 / 快充伴侣"))
                assertEquals(editorId, search.id)
                assertEquals("记忆", search.config[SemanticsProperties.EditableText].text)
                assertTrue(opened.isEmpty())
            },
        )
    }

    @Test fun commuteBriefingOpensOnlyInCarMode() {
        renderHub(false, { assertFalse(hasText("今日通勤播报")) })
        renderHub(true, {
            val entry = row("今日通勤播报")
            assertEquals("briefing.open", entry.config[SemanticsProperties.TestTag])
            click(entry)
        })
        assertEquals(listOf(BRIEFING_ROUTE), opened)
    }

    @Test fun jituoFooterExpandsOpensRegistryAndCollapses() {
        renderHub(true,
            { scrollToBottom() },
            {
                assertAtBottom()
                val header = row(developer)
                assertTrue(row("主题、字体与阅读").boundsInRoot.bottom <= header.boundsInRoot.top)
                assertTrue(row("账号与服务器设置").boundsInRoot.bottom <= header.boundsInRoot.top)
                assertTrue(header.config[SemanticsProperties.ContentDescription].contains("展开"))
                assertFalse(hasText(registry))
                click(header)
            },
            // The new tile is appended beyond the old end of the viewport.
            { scrollToBottom() },
            {
                assertAtBottom()
                val header = row(developer)
                assertTrue(header.config[SemanticsProperties.ContentDescription].contains("收起"))
                val tile = row(registry)
                assertTrue(header.boundsInRoot.bottom <= tile.boundsInRoot.top)
                assertTrue(opened.isEmpty())
                click(tile)
            },
            {
                assertEquals(listOf(PlatformDestination.webParityRegistry.name), opened)
                click(row(developer))
            },
            {
                assertAtBottom()
                assertTrue(row(developer).config[SemanticsProperties.ContentDescription].contains("展开"))
                assertFalse(hasText(registry))
                assertEquals(listOf(PlatformDestination.webParityRegistry.name), opened)
            },
        )
    }

    @Test fun standardGridOpensRegistryDirectlyAfterSettings() {
        renderHub(false,
            { scrollToBottom() },
            {
                assertAtBottom()
                assertFalse(hasText(developer))
                val tile = row(registry)
                assertTrue(row("账号与服务器设置").boundsInRoot.bottom <= tile.boundsInRoot.top)
                click(tile)
            },
        )
        assertEquals(listOf(PlatformDestination.webParityRegistry.name), opened)
    }

    private class Hub(view: ComposeView) {
        private fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        private val nodes = walk((view.getChildAt(0) as ViewRootForTest).semanticsOwner.rootSemanticsNode)
        private val grid = nodes.single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
        val search get() = nodes.single { it.config.contains(SemanticsProperties.EditableText) }

        private fun SemanticsNode.matches(text: String) =
            config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true

        fun hasText(text: String) = nodes.any { it.matches(text) }

        fun row(text: String) = nodes.single { it.matches(text) }.also {
            assertTrue("$text must be visible in the grid", it.boundsInRoot.overlaps(grid.boundsInRoot))
        }

        fun click(row: SemanticsNode) = assertTrue(row.config[SemanticsActions.OnClick].action!!.invoke())

        fun scrollToBottom() {
            assertTrue(grid.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 5000f))
        }

        fun assertAtBottom() {
            val range = grid.config[SemanticsProperties.VerticalScrollAxisRange]
            assertTrue("The grid must have scrolled", range.value() > 0f)
            assertEquals("The grid must reach its last row", range.maxValue(), range.value(), 0f)
        }
    }

    private fun renderHub(jituo: Boolean, vararg steps: Hub.() -> Unit) {
        val mode = if (wide) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.light
        val state = AppState(isDemo = true)
        val query = mutableStateOf("")
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(AppearancePreferences(appearanceMode = mode)) {
                    PlatformHubContent(state, query.value, { query.value = it }, {}, open = { opened += it },
                        jituo = jituo, imeOpen = imeOpen.value)
                }
            }
        }
        var completed = 0
        val root = object : FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                // Allow layout and scrolling to settle, then read fresh merged semantics for each action.
                if (++frame % 5 == 0 && completed < steps.size) {
                    steps[completed].invoke(Hub(view))
                    completed++
                }
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = steps.size * 500L, fps = 10)
        assertEquals("All interaction steps must run", steps.size, completed)
    }
}
