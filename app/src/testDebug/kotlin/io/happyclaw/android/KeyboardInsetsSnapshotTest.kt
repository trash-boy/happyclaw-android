package io.happyclaw.android

import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.geometry.Rect

@RunWith(Parameterized::class)
class KeyboardInsetsSnapshotTest(private val dark: Boolean, private val tablet: Boolean) {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = if (tablet) 1100 else 393, screenHeight = if (tablet) 800 else 873,
            orientation = if (tablet) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh"),
        theme = "android:style/Theme.Material.Light.NoActionBar", showSystemUi = false,
        maxPercentDifference = 0.01,
    )

    @Test fun keyboardOpen() {
        var observed = -1
        var geometry: ShellGeometry? = null
        paparazzi.snapshot {
            SnapshotWindowInsets(imeBottom = 300, landscape = tablet, onInsets = { _, ime -> observed = ime }, onLayout = { geometry = measureShell(it) }) {
                DesignPreview(PreviewScreen.ShellChat, dark)
            }
        }
        assertEquals(300, observed)
        assertGeometry(requireNotNull(geometry), keyboard = true)
    }

    @Test fun keyboardDismissed() {
        val observed = mutableListOf<Int>()
        var geometry: ShellGeometry? = null
        // Multiple frames let Compose lay out the open keyboard, then the close event on the same
        // shell instance. A single Paparazzi snapshot only drains two rendering passes.
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                SnapshotWindowInsets(imeBottom = 300, landscape = tablet, dismissIme = true, onInsets = { _, ime -> observed += ime }, onLayout = { geometry = measureShell(it) }) {
                    DesignPreview(PreviewScreen.ShellChat, dark)
                }
            }
        }
        paparazzi.gif(view, end = 100, fps = 30)
        assertTrue("The shell must first observe an open IME", 300 in observed)
        assertEquals("Closing IME must restore the navigation bar", 0, observed.last())
        assertGeometry(requireNotNull(geometry), keyboard = false)
    }

    @Test fun multilineComposerAboveKeyboard() {
        var geometry: ShellGeometry? = null
        paparazzi.snapshot {
            SnapshotWindowInsets(imeBottom = 300, landscape = tablet, onLayout = { geometry = measureShell(it) }) {
                DesignPreview(PreviewScreen.ShellChat, dark, previewDraft = "第一行\n第二行\n第三行\n第四行\n第五行\n第六行")
            }
        }
        assertGeometry(requireNotNull(geometry), keyboard = true)
    }

    private data class ShellGeometry(
        val tabs: Int, val input: Rect, val lowestControl: Float, val atBottom: () -> Boolean,
        val timeline: Rect, val composer: Rect,
    )

    private fun measureShell(root: SemanticsNode): ShellGeometry {
        fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        val nodes = descendants(root)
        val input = nodes.filter { it.config.contains(SemanticsProperties.EditableText) }.maxBy { it.boundsInRoot.right }
        val controls = nodes.filter { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text in listOf("排队发送", "插队引导") } == true }
        val timeline = nodes.filter { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
            .maxBy { it.boundsInRoot.right }
        val scroll = timeline.config[SemanticsProperties.VerticalScrollAxisRange]
        return ShellGeometry(
            nodes.count { it.config.getOrNull(SemanticsProperties.Role) == Role.Tab }, input.boundsInRoot,
            controls.maxOf { it.boundsInRoot.bottom }, { scroll.value() == scroll.maxValue() },
            timeline.boundsInRoot, requireNotNull(input.parent).boundsInRoot,
        )
    }

    private fun assertGeometry(value: ShellGeometry, keyboard: Boolean) {
        val availableBottom = (if (tablet) 800 else 873) - (if (keyboard) 300 else 24)
        assertEquals("Compact tabs hide only while IME occupies space", if (tablet || !keyboard) 5 else 0, value.tabs)
        assertTrue("Input must be fully visible above IME", value.input.top >= 24 && value.input.bottom <= availableBottom)
        assertTrue("Composer's bottom controls must be above IME", value.lowestControl <= availableBottom)
        assertTrue("Following chat must keep the latest message visible", value.atBottom())
        assertEquals(value.timeline.left, value.composer.left, 1f)
        assertEquals(value.timeline.right, value.composer.right, 1f)
        if (tablet) {
            // At the 1100dp breakpoint the restored sidebar must still leave room for reading.
            assertTrue("Tablet timeline width ${value.timeline.width}", value.timeline.width in 680f..720f)
        } else {
            assertEquals("Phone keeps both 16dp gutters", 393f - 32f, value.timeline.width, 1f)
        }
    }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "dark={0}-tablet={1}")
        fun cases(): List<Array<Any>> = listOf(false, true).flatMap { dark ->
            listOf(false, true).map { tablet -> arrayOf<Any>(dark, tablet) }
        }
    }
}
