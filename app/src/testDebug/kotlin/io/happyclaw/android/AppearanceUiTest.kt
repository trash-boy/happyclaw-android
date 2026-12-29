package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.design.LocalHappyClawTokens
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.HappyClawAppearanceMode
import io.happyclaw.domain.HappyClawColorScheme
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Renders production AppearanceScreen via layoutlib across narrow, breakpoint, and wide widths. */
@RunWith(Parameterized::class)
class AppearanceUiTest(
    private val widthDp: Int,
    private val heightDp: Int,
    private val expectedTwoPane: Boolean,
    private val expectedColumns: Int,
) {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = widthDp,
            screenHeight = heightDp,
            orientation = if (widthDp >= heightDp) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            density = Density.MEDIUM,
            xdpi = 160,
            ydpi = 160,
            softButtons = false,
            locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
    )

    @Test fun responsiveLayoutPaletteCardsAndLiveSelection() {
        var preferences by mutableStateOf(AppearancePreferences(appearanceMode = HappyClawAppearanceMode.light))
        var renderedScheme: HappyClawColorScheme? = null
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(preferences) {
                    val tokens = LocalHappyClawTokens.current
                    val cardShape = MaterialTheme.shapes.medium
                    val divider = MaterialTheme.colorScheme.outlineVariant
                    SideEffect {
                        assertFalse(tokens.isDark)
                        assertEquals(RoundedCornerShape(tokens.scheme.cardCornerRadius.dp), cardShape)
                        assertEquals(tokens.border.copy(alpha = tokens.scheme.borderOpacity.toFloat()), divider)
                        renderedScheme = tokens.scheme
                    }
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        AppearanceScreen(preferences, { preferences = it }, {})
                    }
                }
            }
        }
        var checks = 0
        var initialPreviewTop = 0f
        val root = object : FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                when (frame++) {
                    5 -> {
                        assertEquals(HappyClawColorScheme.orange, renderedScheme)
                        val all = nodes(view)
                        val previewTitle = textNode(all, "实时主题画廊")
                        val modeTitle = textNode(all, "明暗外观")
                        val scrollPanes = all
                            .filter { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
                            .sortedBy { it.boundsInRoot.left }
                        if (expectedTwoPane) {
                            assertEquals("Wide screen must render two independent scroll panes", 2, scrollPanes.size)
                            val (leftPane, rightPane) = scrollPanes
                            assertTrue(
                                "Left preview pane must stay strictly to the left of right controls pane",
                                leftPane.boundsInRoot.right <= rightPane.boundsInRoot.left,
                            )
                            assertTrue(
                                "Live preview title must be positioned to the left of controls",
                                previewTitle.boundsInRoot.right <= modeTitle.boundsInRoot.left,
                            )
                            initialPreviewTop = previewTitle.boundsInRoot.top
                        } else {
                            assertEquals("Narrow screen must keep a single scroll column", 1, scrollPanes.size)
                            assertTrue(
                                "Controls must appear below the preview card in single-column layout",
                                modeTitle.boundsInRoot.top >= previewTitle.boundsInRoot.bottom,
                            )
                        }

                        val cards = HappyClawColorScheme.entries.associateWith { scheme ->
                            paletteCard(all, scheme).also { card ->
                                assertTrue(
                                    "Palette card ${scheme.name} must render subtitle",
                                    containsText(card, scheme.subtitle),
                                )
                                assertEquals(
                                    scheme == HappyClawColorScheme.orange,
                                    card.config[SemanticsProperties.Selected],
                                )
                            }
                        }

                        val orange = cards.getValue(HappyClawColorScheme.orange).boundsInRoot
                        val teal = cards.getValue(HappyClawColorScheme.teal).boundsInRoot
                        val neutral = cards.getValue(HappyClawColorScheme.neutral).boundsInRoot
                        val paper = cards.getValue(HappyClawColorScheme.paper).boundsInRoot
                        assertTrue("First two palette cards must share row 0", abs(orange.top - teal.top) <= 1f)
                        assertTrue("Second palette card must sit to the right of first", teal.left > orange.right)
                        if (expectedColumns == 3) {
                            assertTrue("Third palette card must share row 0 in 3-column grid", abs(teal.top - neutral.top) <= 1f)
                            assertTrue("Third palette card must sit to the right of second", neutral.left > teal.right)
                            assertTrue("Fourth palette card must wrap to row 1", paper.top >= orange.bottom)
                        } else {
                            assertTrue("Third palette card must wrap to row 1 in 2-column grid", neutral.top >= orange.bottom)
                        }

                        val tealClick = all.last {
                            it.config.contains(SemanticsActions.OnClick) &&
                                containsText(it, HappyClawColorScheme.teal.displayName)
                        }.config[SemanticsActions.OnClick]
                        assertTrue(tealClick.action!!.invoke())
                        checks++
                    }
                    10 -> {
                        val all = nodes(view)
                        assertEquals(HappyClawColorScheme.teal, preferences.colorScheme)
                        assertEquals(HappyClawColorScheme.teal, renderedScheme)
                        assertTrue(paletteCard(all, HappyClawColorScheme.teal).config[SemanticsProperties.Selected])
                        assertFalse(paletteCard(all, HappyClawColorScheme.orange).config[SemanticsProperties.Selected])
                        assertEquals(
                            "Preview gallery and selected palette card must both show teal subtitle",
                            2,
                            all.count { hasText(it, HappyClawColorScheme.teal.subtitle) },
                        )
                        if (expectedTwoPane) {
                            val rightPane = all
                                .filter { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
                                .maxBy { it.boundsInRoot.left }
                            assertTrue(rightPane.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 300f))
                        }
                        checks++
                    }
                    18 -> {
                        if (expectedTwoPane) {
                            val all = nodes(view)
                            val rightPane = all
                                .filter { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
                                .maxBy { it.boundsInRoot.left }
                            val previewTitle = textNode(all, "实时主题画廊")
                            assertTrue(
                                "Right controls pane must scroll independently",
                                rightPane.config[SemanticsProperties.VerticalScrollAxisRange].value() > 0f,
                            )
                            assertEquals(
                                "Left preview card must stay fixed when right controls scroll",
                                initialPreviewTop,
                                previewTitle.boundsInRoot.top,
                                1f,
                            )
                        }
                        checks++
                    }
                }
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = 800, fps = 30)
        assertEquals(3, checks)
    }

    private fun nodes(view: ComposeView): List<SemanticsNode> {
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        return walk((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
    }

    private fun hasText(node: SemanticsNode, text: String): Boolean =
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true

    private fun containsText(node: SemanticsNode, text: String): Boolean =
        hasText(node, text) || node.children.any { containsText(it, text) }

    private fun textNode(all: List<SemanticsNode>, text: String): SemanticsNode =
        all.first { hasText(it, text) }

    private fun paletteCard(all: List<SemanticsNode>, scheme: HappyClawColorScheme): SemanticsNode =
        all.last { it.config.contains(SemanticsProperties.Selected) && containsText(it, scheme.displayName) }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "w={0}-h={1}-twoPane={2}-cols={3}")
        fun cases(): List<Array<Any>> = listOf(
            arrayOf<Any>(393, 873, false, 2),
            arrayOf<Any>(840, 800, true, 2),
            arrayOf<Any>(1100, 800, true, 3),
        )
    }
}
