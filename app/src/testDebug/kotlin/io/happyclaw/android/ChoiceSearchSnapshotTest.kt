package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.HappyClawAppearanceMode
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class ChoiceSearchSnapshotTest(private val wide: Boolean) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "wideDarkCar={0}")
        fun cases() = listOf(false, true)
    }

    private val width = if (wide) 1280 else 320
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = width, screenHeight = 720,
            orientation = if (wide) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar", showSystemUi = false,
        maxPercentDifference = 0.0,
    )

    @Test fun compactChoicesAndClearActions() {
        val mode = if (wide) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.light
        val options = listOf(null, "圆润字体", "Claude 衬线阅读", "等宽字体")
        val selections = mutableListOf<String?>()
        val cleared = mutableListOf<Pair<String, String>>()
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(AppearancePreferences(appearanceMode = mode), carMode = wide) {
                    Surface(Modifier.fillMaxSize()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            ChoicePicker("空列表", null, emptyList<String?>(), { error("No label expected") }) { fail() }
                            ChoicePicker("字体", options[1], options, { it ?: "系统字体" }) { selections += it }
                            ChoicePicker("分类", null, listOf(null, "事实", "决策", "经验", "待办"), { it ?: "全部分类" }) { fail() }
                            listOf("", "工作区", " ").forEach { query ->
                                SearchField(query, { cleared += query to it }, "搜索工作区或会话")
                            }
                        }
                    }
                }
            }
        }
        val root = object : FrameLayout(paparazzi.context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                if (selections.isNotEmpty()) return
                val nodes = descendants((view.getChildAt(0) as ViewRootForTest).semanticsOwner.rootSemanticsNode)
                fun text(label: String) = nodes.single { it.hasText(label) }
                assertFalse(nodes.any { it.hasText("空列表") || it.hasText("待办") })
                val chips = options.map { text(it ?: "系统字体") }
                assertEquals(listOf(false, true, false, false), chips.map { it.config[SemanticsProperties.Selected] })
                assertEquals("Wrap only on the narrow screen", !wide, chips.last().boundsInRoot.top > chips.first().boundsInRoot.top)
                val dropdown = text("全部分类")
                assertEquals(listOf(dropdown.id), nodes.filter { it.describes("展开") }.map { it.id })
                for (control in chips + dropdown) {
                    assertTrue(control.config.contains(SemanticsActions.OnClick))
                    assertTrue(control.size.width in 1 until width - 32)
                    assertEquals(control.size.width.toFloat(), control.boundsInRoot.width, 1f)
                }
                chips.first().click()
                chips.last().click()

                val editors = nodes.filter { it.config.contains(SemanticsProperties.EditableText) }
                assertEquals(listOf("", "工作区", " "), editors.map { it.config[SemanticsProperties.EditableText].text })
                val buttons = nodes.filter { it.describes("清空搜索") }
                assertEquals(2, buttons.size)
                buttons.zip(editors.drop(1)).forEach { (button, editor) ->
                    assertTrue(editor.boundsInRoot.contains(button.boundsInRoot.center))
                    assertTrue(button.size.width >= 48 && button.size.height >= 48)
                    button.click()
                }
            }
        }
        root.addView(view)
        paparazzi.snapshot(root)
        assertEquals(listOf(null, "等宽字体"), selections)
        assertEquals(listOf("工作区" to "", " " to ""), cleared)
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun SemanticsNode.hasText(label: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
    private fun SemanticsNode.describes(label: String) = config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
    private fun SemanticsNode.click() = assertTrue(config[SemanticsActions.OnClick].action!!.invoke())
}
