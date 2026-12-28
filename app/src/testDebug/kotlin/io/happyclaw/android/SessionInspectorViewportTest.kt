package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.HappyClawAppearanceMode
import io.happyclaw.domain.HappyClawFixtures
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class SessionInspectorViewportTest(private val car: Boolean, private val dark: Boolean) {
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

    @Test fun compactHandleAndInspectorActionsFitBeforeScrolling() = checkInspector(fullHeight = false)

    @Test fun fullHeightSheetKeepsSystemBarsAndCutoutsOutsideTheHeader() = checkInspector(fullHeight = true)

    private fun checkInspector(fullHeight: Boolean) {
        val chat = designPreviewState().activeChat()
        val workspace = HappyClawFixtures.workspaces.first()
        val mode = if (dark) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.light
        var opened = false
        var status = -1
        val sideCutout = car && fullHeight
        val view = ComposeView(paparazzi.context).apply { setContent {
            SnapshotWindowInsets(landscape = sideCutout, onInsets = { top, _ -> status = top }) {
                HappyClawTheme(AppearancePreferences(appearanceMode = mode), carMode = car) {
                    // Check the raw value too, before the outer modifier consumes the top inset.
                    val contentInsets = sheetContentWindowInsets
                    assertEquals(0, contentInsets.getTop(LocalDensity.current))
                    Box(Modifier.fillMaxSize().sheetTopPadding(), contentAlignment = Alignment.BottomCenter) {
                        val size = Modifier.widthIn(max = 640.dp).fillMaxWidth()
                        Surface((if (fullHeight) size.fillMaxHeight() else size).testTag("sheet")) {
                            Column(Modifier.windowInsetsPadding(contentInsets).testTag("content"),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                SheetDragHandle()
                                SessionInspectorContent(workspace, chat, emptySet(), onDismiss = {}, onOpenModels = { opened = true })
                            }
                        }
                    }
                }
            }
        } }
        val root = object : FrameLayout(paparazzi.context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                if (status != 24) return // Wait for the synthetic system bars and cutout.
                val density = view.resources.displayMetrics.density
                val owner = (view.getChildAt(0) as ViewRootForTest).semanticsOwner
                val nodes = descendants(owner.unmergedRootSemanticsNode)
                val sheet = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == "sheet" }.boundsInRoot
                val content = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == "content" }.boundsInRoot
                val safeTop = if (sideCutout) 24f else 32f
                if (fullHeight) assertEquals(safeTop, sheet.top, 1f) else assertTrue(sheet.top > safeTop)
                assertEquals(view.height.toFloat(), sheet.bottom, 1f)
                assertEquals(24f, sheet.bottom - content.bottom, 1f)
                assertEquals(if (sideCutout) 32f else 0f, content.left - sheet.left, 1f)
                assertEquals(sheet.right, content.right, 1f)
                val handle = nodes.single {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(context.getString(R.string.sheet_drag_handle)) == true
                }.boundsInRoot
                if (!sideCutout) assertEquals(sheet.center.x, handle.center.x, 1f)
                assertEquals(content.center.x, handle.center.x, 1f)
                assertEquals(8f * density, handle.top - sheet.top, 1f)
                assertEquals(4f * density, handle.height, 1f)
                val pane = nodes.single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
                assertEquals(4f * density, pane.boundsInRoot.top - handle.bottom, 1f)
                assertEquals(0f, pane.config[SemanticsProperties.VerticalScrollAxisRange].value(), 0f)

                fun text(label: String) = nodes.single { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
                }
                val title = text("会话检查器")
                assertEquals(24f * density, title.boundsInRoot.center.y - pane.boundsInRoot.top, 1f)
                val usage = requireNotNull(chat.context).let {
                    text(context.getString(R.string.context_usage, it.usedTokens ?: 0, it.contextWindow ?: 0, it.percentage ?: 0.0))
                }
                val model = generateSequence(text(requireNotNull(chat.model).triggerLabel)) { it.parent }
                    .first { it.config.contains(SemanticsActions.OnClick) }
                val rows = listOf(title, usage, text(workspace.name), text(workspace.folder), model)
                for (node in rows) {
                    val bounds = node.boundsInRoot
                    assertTrue(bounds.width > 0f && bounds.height > 0f)
                    assertEquals("Clipped horizontally", node.size.width.toFloat(), bounds.width, 1f)
                    assertEquals("Clipped vertically", node.size.height.toFloat(), bounds.height, 1f)
                    assertTrue(bounds.top >= sheet.top && bounds.bottom <= sheet.bottom)
                    assertTrue(bounds.left >= content.left && bounds.right <= content.right && bounds.bottom <= content.bottom)
                }
                assertTrue(rows.zipWithNext().all { (a, b) -> a.boundsInRoot.bottom <= b.boundsInRoot.top })
                assertTrue(model.config[SemanticsActions.OnClick].action!!.invoke())
            }
        }
        root.addView(view)
        paparazzi.snapshot(root)
        assertEquals("Status bar inset", 24, status)
        assertTrue("The visible model button must open the picker", opened)
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
}
