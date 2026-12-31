package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density as ComposeDensity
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

@RunWith(Parameterized::class)
class ShellShortcutUiTest(private val wide: Boolean, private val fontScale: Float) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "wideDark={0}, fontScale={1}")
        fun cases() = listOf(arrayOf<Any>(false, 1f), arrayOf<Any>(true, 1f), arrayOf<Any>(true, 2f))
    }

    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = if (wide) 1280 else 520, screenHeight = 720,
            orientation = if (wide) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        snapshotHandler = HtmlReportWriter(),
    )

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun SemanticsNode.hasText(text: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true

    @Test fun carShortcutsKeepChatSelectedInRailAndBottomBar() {
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                // The car toolbar and compact tabs both depend on IME visibility, even at zero height.
                SnapshotWindowInsets(imeBottom = 0, landscape = wide) {
                    CompositionLocalProvider(LocalDensity provides ComposeDensity(LocalDensity.current.density, fontScale)) {
                        DesignPreview(PreviewScreen.ShellChat, dark = wide, carMode = true)
                    }
                }
            }
        }
        val chat = "小氪助手"
        val titles = listOf(chat, "外观与主题", chat, "账号与服务器设置", chat)
        val maxDrawsPerStep = 12
        var step = 0
        val root = object : FrameLayout(paparazzi.context) {
            var frame = 0
            var waiting = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                invalidate()
                if (++frame < 5 || step == titles.size) return
                val all = nodes((view.getChildAt(0) as ViewRootForTest).semanticsOwner.rootSemanticsNode)
                val tabs = all.filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Tab }
                assertEquals("Shell tabs with IME closed at step $step", 5, tabs.size)
                val selected = tabs.single { it.config.getOrNull(SemanticsProperties.Selected) == true }
                assertTrue("Chat must remain highlighted at step $step", selected.hasText("对话"))
                assertEquals("nav.tab.chat", selected.config[SemanticsProperties.TestTag])

                // NavHost can compose both entries during a transition. Check the tab on every
                // draw, but only click once the outgoing entry has left the semantics tree.
                val title = titles[step]
                val previous = titles.getOrNull(step - 1)
                val arrived = all.any { it.hasText(title) }
                val leaving = previous != null && all.any { it.hasText(previous) }
                if ((!arrived || leaving) && ++waiting < maxDrawsPerStep) return
                assertTrue("Expected $title at step $step", arrived)
                assertFalse("Still showing $previous after opening $title at step $step", leaving)
                waiting = 0
                val action = if (title != chat) {
                    all.single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("返回") == true }
                } else {
                    val appearance = all.single { it.hasText("外观") && it.config.contains(SemanticsActions.OnClick) }
                    val settings = all.single { it.hasText("设置") && it.config.contains(SemanticsActions.OnClick) }
                    assertEquals("chat.appearance", appearance.config[SemanticsProperties.TestTag])
                    assertEquals("chat.settings", settings.config[SemanticsProperties.TestTag])
                    when (step) {
                        0 -> appearance
                        2 -> settings
                        else -> null
                    }
                }
                if (action != null) assertTrue(action.config[SemanticsActions.OnClick].action!!.invoke())
                step++
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = (5 + titles.size * maxDrawsPerStep) * 100L, fps = 10)
        assertEquals("Both shortcuts must open and return to Chat", 5, step)
    }
}
