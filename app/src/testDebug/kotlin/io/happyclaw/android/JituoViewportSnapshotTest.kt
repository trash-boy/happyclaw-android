package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Edge-to-edge car windows at mdpi. The half window is taller than it is wide. */
@RunWith(Parameterized::class)
class JituoViewportSnapshotTest(viewport: Viewport) {
    data class Viewport(val width: Int, val dark: Boolean, val ime: Int, val height: Int = 720) {
        // JUnit uses MessageFormat with the host locale for numeric arguments. Keep the
        // existing 1,280 and 520 golden names, including ASCII digits for the IME inset.
        override fun toString() = String.format(Locale.ROOT, "%,dx%d-dark=%b-ime=%d", width, height, dark, ime)
    }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun cases() = listOf(1280, 520).flatMap { width ->
            listOf(false, true).flatMap { dark -> listOf(0, 300).map { ime -> Viewport(width, dark, ime) } }
        } + listOf(false, true).flatMap { dark ->
            listOf(Viewport(1280, dark, 0, 800), Viewport(1440, dark, 0, 900))
        }
    }

    private val width = viewport.width
    private val viewportHeight = viewport.height
    private val dark = viewport.dark
    private val ime = viewport.ime
    private val wide = width >= 600
    private val draft = if (ime > 0) "继续检查布局" else null

    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = width, screenHeight = viewportHeight,
            orientation = if (wide) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar", showSystemUi = false,
        maxPercentDifference = 0.0,
    )

    private lateinit var originalZone: TimeZone
    @Before fun fixTimeZone() {
        originalZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
    }
    @After fun restoreTimeZone() = TimeZone.setDefault(originalZone)

    @Test fun chat() = capture(PreviewScreen.ShellChat) { nodes, area ->
        val expectSidebar = wide && ime == 0
        val editors = nodes.filter { it.config.contains(SemanticsProperties.EditableText) }
        assertEquals("Wide window shows session search field when sidebar is open", if (expectSidebar) 2 else 1, editors.size)
        val editor = editors.maxBy { it.boundsInRoot.right }
        val input = editor.visible("composer", area)
        assertEquals(draft.orEmpty(), editor.config[SemanticsProperties.EditableText].text)
        val timeline = nodes.filter { it.config.contains(SemanticsActions.ScrollToIndex) }
            .maxBy { it.boundsInRoot.right }.visible("conversation", area)
        assertTrue(timeline.bottom <= input.top)
        if (expectSidebar) {
            val search = editors.minBy { it.boundsInRoot.left }.visible("session search", area)
            assertTrue(search.right <= timeline.left)
        }
        assertEquals("Only the narrow car toolbar is shown outside IME", !wide && ime == 0, nodes.any { it.hasText("小氪助手") })
        if (wide) {
            checkCarHeader(nodes, area, timeline)
        } else {
            assertTrue(nodes.none { it.hasText("日间") || it.hasText("夜间") })
            if (ime == 0) nodes.text("设置").action().visible("settings shortcut", area)
        }
        val attach = nodes.icon("图片").action().visible("attach", area)
        val voice = nodes.single { it.hasText("语音输入") }.action().visible("voice input", area)
        val stop = nodes.text("停止").action().visible("stop", area)
        assertTrue(voice.width >= 112f && voice.height >= 56f)
        assertTrue(voice.right <= attach.left && attach.right <= stop.left)
        if (wide) assertTrue(attach.right <= input.left && input.right <= stop.left)
        else assertTrue("Actions must stack below the split-screen editor", input.bottom <= minOf(voice.top, attach.top, stop.top))
        assertEquals(ime > 0, nodes.any { it.describes("收起键盘") })
        assertEquals("Only a nonempty draft has a send action", ime > 0, nodes.any { it.describes("排队发送") })
        if (ime > 0) {
            val hide = nodes.icon("收起键盘").action().visible("hide keyboard", area)
            val send = nodes.icon("排队发送").action().visible("send draft", area)
            assertTrue("Keyboard button overlaps its neighbor", (if (wide) input.right else attach.right) <= hide.left)
            assertTrue(voice.right <= hide.left && hide.right <= send.left && send.right <= stop.left)
        }
        val queue = nodes.text("排队发送").action().visible("queue", area)
        val steer = nodes.text("插队引导").action().visible("steer", area)
        assertTrue(stop.bottom <= queue.top && queue.right <= steer.left)
    }

    private fun checkCarHeader(nodes: List<SemanticsNode>, area: Rect, timeline: Rect) {
        val header = Rect(timeline.left, area.top, timeline.right, timeline.top)
        assertTrue("Leave at most one toolbar and the timeline gap above messages", header.height <= 76f)
        val toggle = nodes.single { it.describes(if (ime == 0) "收起会话列表" else "展开会话列表") }
            .action().visible("sidebar", header)
        val name = io.happyclaw.domain.HappyClawFixtures.sessions.first().name
        val title = nodes.single { it.hasText(name) && it.boundsInRoot.left >= header.left }.action().visible("session title", header)
        val ring = nodes.single { node -> node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            .any { it.startsWith("上下文：") } }.action().visible("context", header)
        val inspector = nodes.icon("会话检查器").action().visible("inspector", header)
        val chips = listOf("全部", "对话", "定时任务").mapNotNull { label ->
            nodes.singleOrNull { it.hasText(label) && it.boundsInRoot.left >= header.left && it.boundsInRoot.bottom <= header.bottom }
                ?.action()?.visible(label, header)
        }
        assertEquals(if (ime == 0) 3 else 0, chips.size)
        if (chips.isNotEmpty()) assertEquals(header.center.x, (chips.first().left + chips.last().right) / 2, 8f)
        val controls = listOf(toggle, title) + chips + listOf(ring, inspector)
        controls.zipWithNext().forEach { (left, right) ->
            assertTrue("Header controls overlap", left.right <= right.left)
            assertEquals("Header controls must share a row", left.center.y, right.center.y, 1f)
        }
    }

    @Test fun platform() = capture(PreviewScreen.ShellPlatform) { nodes, area ->
        val gridNode = nodes.single { it.config.contains(SemanticsActions.ScrollToIndex) }
        val grid = gridNode.visible("platform grid", area)
        val title = nodes.text("平台中心").visible("title", grid)
        val refresh = nodes.icon("刷新").action().visible("refresh", grid)
        val search = nodes.single { it.config.contains(SemanticsProperties.EditableText) }.visible("search", grid)
        val inbox = nodes.text("待处理收件箱").action().visible("inbox", grid)
        assertTrue(title.right <= refresh.left && refresh.bottom <= search.top && search.bottom <= inbox.top)
        val memory = nodes.text("工作区记忆").action().visible("memory", grid)
        assertTrue(inbox.bottom <= memory.top)
        if (wide) {
            val work = nodes.text("工作项队列").action().visible("work items", grid)
            assertEquals(memory.top, work.top, 1f)
            assertTrue(memory.right <= work.left)
            assertEquals("Three columns with 12dp gaps", (inbox.width - 24f) / 3, memory.width, 1f)
        } else {
            assertEquals(inbox.width, memory.width, 1f)
            // With the IME up the second row extends below the fold in the half window.
            if (ime == 0) {
                val work = nodes.text("工作项队列").action().visible("work items", grid)
                assertTrue(memory.bottom <= work.top)
            } else {
                assertTrue("Lower platform rows must be reachable", gridNode.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0f)
            }
        }
    }

    @Test fun settings() = capture(PreviewScreen.Account) { nodes, area ->
        val scroll = nodes.single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
        val pane = scroll.visible("settings pane", area)
        assertEquals(area.center.x, pane.center.x, 1f)
        assertEquals(minOf(720f, area.width - 32f), pane.width, 1f)
        val back = nodes.icon("返回").action().visible("back", pane)
        val title = nodes.text("账号与服务器设置").visible("settings title", pane)
        assertTrue(back.right <= title.left)
        val account = nodes.text("账号信息").visible("account", pane)
        val server = nodes.text("服务器与连接").visible("server", pane)
        assertTrue(title.bottom <= account.top && account.bottom <= server.top)
        // Lower actions can start below the fold, but the scroll range must expose them in full.
        val range = scroll.config[SemanticsProperties.VerticalScrollAxisRange]
        if (ime > 0) assertTrue("Settings must scroll above the keyboard", range.maxValue() > 0f)
        val actions = listOf(
            "paste link" to nodes.text("粘贴配对链接").action(),
            "recording preference" to nodes.single { it.config.contains(SemanticsProperties.ToggleableState) },
            "exit demo" to nodes.text("退出 Demo 并返回登录页").action(),
        )
        for ((label, node) in actions) {
            if (ime == 0) node.visible(label, pane)
            assertTrue("$label must fit in one viewport", node.size.height <= pane.height)
            val position = node.positionInRoot
            assertTrue("$label must have positive area", node.size.width > 0 && node.size.height > 0)
            assertTrue("$label must fit horizontally", position.x >= pane.left && position.x + node.size.width <= pane.right)
            assertTrue("$label must be reachable", position.y >= pane.top &&
                position.y + node.size.height <= pane.bottom + range.maxValue())
        }
    }

    private fun capture(screen: PreviewScreen, check: (List<SemanticsNode>, Rect) -> Unit) {
        var status = -1
        var keyboard = -1
        var checked = false
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                SnapshotWindowInsets(imeBottom = ime, landscape = wide, onInsets = { top, bottom ->
                    status = top
                    keyboard = bottom
                }) {
                    DesignPreview(screen, dark, previewDraft = if (screen == PreviewScreen.ShellChat) draft else null, carMode = true)
                }
            }
        }
        val root = object : FrameLayout(paparazzi.context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                // Skip the initial frame before Android has dispatched synthetic insets.
                if (status != 24 || keyboard != ime) return
                val owner = (view.getChildAt(0) as ViewRootForTest).semanticsOwner
                val tree = owner.unmergedRootSemanticsNode
                assertEquals(this@JituoViewportSnapshotTest.width, tree.size.width)
                assertEquals(viewportHeight, tree.size.height)
                val nodes = descendants(tree)
                check(nodes, contentArea(nodes, shell = screen != PreviewScreen.Account))
                checked = true
            }
        }
        root.addView(view)
        paparazzi.snapshot(root)
        assertEquals("Status bar inset", 24, status)
        assertEquals("IME inset", ime, keyboard)
        assertTrue("No frame with the requested insets", checked)
    }

    private fun contentArea(nodes: List<SemanticsNode>, shell: Boolean): Rect {
        // SnapshotWindowInsets supplies 24px system bars and a 32px left or top cutout.
        val safe = Rect(if (wide) 32f else 0f, if (wide) 24f else 32f, width.toFloat(), viewportHeight - 24f)
        val tabs = nodes.filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Tab }
        assertEquals("Keep rail, hide compact tabs during IME", if (shell && (wide || ime == 0)) 5 else 0, tabs.size)
        val nav = tabs.map { it.visible("navigation tab", safe) }
        val left = if (wide && shell) nav.maxOf { it.right } else safe.left
        if (wide && shell) {
            val shortcuts = listOf(if (dark) "日间" else "夜间", "外观", "设置", "刷新").map { label ->
                nodes.first { it.hasText(label) && it.positionInRoot.x < left }.action()
            }
            assertTrue("Demo refresh must be disabled", shortcuts.last().config.contains(SemanticsProperties.Disabled))
            if (ime == 0) {
                val rail = Rect(safe.left, nav.maxOf { it.bottom }, left, safe.bottom)
                val bounds = shortcuts.map { it.visible("rail shortcut", rail) }
                assertTrue(bounds.all { it.height >= 48 && it.width >= 48 })
                assertTrue(bounds.zipWithNext().all { (first, second) -> first.bottom <= second.top })
                assertTrue("Shortcuts should sit at the bottom", safe.bottom - bounds.last().bottom <= 12f)
            } else {
                val scroll = generateSequence(shortcuts.last()) { it.parent }.first { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
                val range = scroll.config[SemanticsProperties.VerticalScrollAxisRange]
                assertTrue("Footer must scroll above IME", shortcuts.last().positionInRoot.y + shortcuts.last().size.height <=
                    viewportHeight - ime + range.maxValue())
            }
        }
        val bottom = if (!wide && nav.isNotEmpty()) nav.minOf { it.top } else minOf(safe.bottom, (viewportHeight - ime).toFloat())
        return Rect(left, safe.top, safe.right, bottom)
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun SemanticsNode.hasText(label: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
    private fun SemanticsNode.describes(label: String) = config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
    private fun List<SemanticsNode>.text(label: String) = first { it.hasText(label) }
    private fun List<SemanticsNode>.icon(label: String) = first { it.describes(label) }
    private fun SemanticsNode.action() = generateSequence(this) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }

    private fun SemanticsNode.visible(label: String, area: Rect): Rect {
        // boundsInRoot alone can hide a regression because Compose clips it to ancestor bounds.
        val bounds = boundsInRoot
        assertTrue("$label must have positive area: $bounds", bounds.width > 0 && bounds.height > 0)
        assertEquals("$label clipped horizontally", size.width.toFloat(), bounds.width, 1f)
        assertEquals("$label clipped vertically", size.height.toFloat(), bounds.height, 1f)
        assertTrue("$label $bounds outside $area", bounds.left >= area.left && bounds.right <= area.right &&
            bounds.top >= area.top && bounds.bottom <= area.bottom)
        return bounds
    }
}
