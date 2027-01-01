package io.happyclaw.android

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Measure the production shell at mdpi, including a landscape cutout and the navigation rail. */
@RunWith(Parameterized::class)
class ZeekrChatLayoutTest(private val width: Int, private val height: Int, private val dark: Boolean) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}x{1} dark={2}")
        fun cases() = listOf(1280 to 800, 853 to 700, 427 to 700).flatMap { (width, height) ->
            listOf(false, true).map { arrayOf<Any>(width, height, it) }
        }
    }

    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = width, screenHeight = height, density = Density.MEDIUM,
            orientation = if (width > height) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar", snapshotHandler = HtmlReportWriter(),
    )

    @Test fun chatWithNavigation() = measureChat(ime = 0)
    @Test fun typingWithStreamingDraft() = measureChat(ime = 300)

    private fun measureChat(ime: Int) {
        var checked = false
        var insetsReady = false
        paparazzi.snapshot {
            SnapshotWindowInsets(imeBottom = ime, landscape = width > height,
                onInsets = { top, bottom -> insetsReady = top == 24 && bottom == ime },
                onLayout = { root ->
                    if (insetsReady) {
                        assertEquals(width, root.size.width)
                        assertEquals(height, root.size.height)
                        checkLayout(descendants(root), ime)
                        checked = true
                    }
                },
            ) {
                DesignPreview(PreviewScreen.ShellChat, dark, previewDraft = if (ime > 0) "继续检查布局" else null, carMode = true)
            }
        }
        assertTrue("Expected layout with system insets", checked)
    }

    private fun checkLayout(nodes: List<SemanticsNode>, ime: Int) {
        val tabNodes = nodes.filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Tab }
        val expectedTabs = if (width == 427 && ime > 0) emptySet() else
            setOf("nav.tab.chat", "nav.tab.workspaces", "nav.tab.agents", "nav.tab.automations", "nav.tab.platform")
        assertEquals(expectedTabs, tabNodes.map { it.config[SemanticsProperties.TestTag] }.toSet())
        val tabs = tabNodes.map { it.boundsInRoot }
        val lists = nodes.filter { it.config.contains(SemanticsActions.ScrollToIndex) }.sortedBy { it.boundsInRoot.left }
        val sidebar = width >= 840 && height - 24 - maxOf(24, ime) >= 420
        assertEquals(if (sidebar) 2 else 1, lists.size)
        assertEquals(sidebar, nodes.any { it.describes("收起会话列表") })
        assertEquals(width >= 840 && !sidebar, nodes.any { it.describes("展开会话列表") })
        val timeline = lists.last().boundsInRoot
        val editorNode = nodes.filter { it.config.contains(SemanticsProperties.EditableText) }.maxBy { it.boundsInRoot.right }
        assertEquals("composer.input", editorNode.config[SemanticsProperties.TestTag])
        assertEquals(nodes.single { it.hasText("语音输入") }.buttonBounds(),
            nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == "composer.voice" }.boundsInRoot)
        val editor = editorNode.boundsInRoot
        val composer = requireNotNull(editorNode.parent).boundsInRoot
        val attach = nodes.single { it.describes("图片") }.buttonBounds()
        val voice = nodes.single { it.hasText("语音输入") }.buttonBounds()
        val stop = nodes.single { it.hasText("停止") }.buttonBounds()
        assertTrue(timeline.height > 0 && timeline.bottom <= editor.top)
        assertTrue(voice.right <= attach.left && attach.right <= stop.left && stop.bottom <= height - ime)
        assertEquals(composer.left + 8, voice.left, 1f)
        assertEquals(timeline.left, composer.left, 1f)
        assertEquals(timeline.right, composer.right, 1f)
        assertTrue(timeline.bottom <= composer.top && composer.bottom <= height - ime)
        if (width == 427) {
            assertEquals(if (ime == 0) 5 else 0, tabs.size)
            assertTrue(tabs.all { it.top >= stop.bottom && it.bottom <= height - 24 })
            assertEquals(395f, timeline.width, 1f)
            assertTrue(editor.bottom <= voice.top && voice.height >= 56 && voice.width >= 112)
        } else {
            assertEquals(5, tabs.size)
            assertTrue(tabs.all { it.right <= lists.first().boundsInRoot.left })
            val paneStart = if (sidebar) {
                val sessions = lists.first().boundsInRoot
                assertEquals(if (width == 853) 248f else 300f, sessions.width + 24, 1f)
                sessions.right + 12 // divider is inside the pane
            } else tabs.maxOf { it.right }
            assertEquals((paneStart + width) / 2, timeline.center.x, 1f)
            assertEquals(when {
                width == 1280 -> 820f // 32 cutout, 80 rail, 300 list, 48 gutters
                sidebar -> 501f // the cutout consumes the gutters first
                else -> 709f
            }, timeline.width, 1f)
        }
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun SemanticsNode.describes(label: String) = config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
    private fun SemanticsNode.hasText(label: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
    private fun SemanticsNode.buttonBounds() = generateSequence(this) { it.parent }
        .first { it.config.contains(SemanticsActions.OnClick) }.boundsInRoot
}
