package io.happyclaw.android

import android.graphics.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ControlsUiTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = 1100,
            screenHeight = 800,
            orientation = ScreenOrientation.LANDSCAPE,
            softButtons = false,
            density = Density.MEDIUM,
            xdpi = 160,
            ydpi = 160,
            locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        snapshotHandler = HtmlReportWriter(),
    )

    @Test fun choicePickerRendersCompactInlineChipsWhenFourOrFewerChoices() {
        val options = listOf("系统字体", "圆润字体", "衬线阅读", "等宽字体")
        val selectedEvents = mutableListOf<String>()
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                var selected by remember { mutableStateOf(options.first()) }
                HappyClawTheme(AppearancePreferences()) {
                    Column(Modifier.fillMaxSize().padding(16.dp)) {
                        ChoicePicker(
                            title = "阅读字体",
                            selected = selected,
                            choices = options,
                            label = { it },
                        ) { next ->
                            selected = next
                            selectedEvents += next
                        }
                    }
                }
            }
        }
        var checks = 0
        frames(view) { frame ->
            when (frame) {
                5 -> {
                    val all = nodes(view)
                    assertFalse(
                        "ChoicePicker with <= 4 options must not render a dropdown trigger",
                        all.any { it.config.getOrNull(SemanticsProperties.Role) == Role.DropdownList },
                    )
                    val selectedChip = all.single {
                        it.config.getOrNull(SemanticsProperties.Selected) == true &&
                            it.config.contains(SemanticsActions.OnClick) &&
                            containsText(it, "系统字体")
                    }
                    val unselectedChip = all.single {
                        it.config.getOrNull(SemanticsProperties.Selected) == false &&
                            it.config.contains(SemanticsActions.OnClick) &&
                            containsText(it, "等宽字体")
                    }
                    assertTrue(
                        "Inline chips must remain compact on wide screens",
                        selectedChip.boundsInRoot.width < 320f && unselectedChip.boundsInRoot.width < 320f,
                    )
                    clickText(view, "等宽字体")
                    checks++
                }
                12 -> {
                    assertEquals(listOf("等宽字体"), selectedEvents)
                    val all = nodes(view)
                    assertTrue(
                        all.any {
                            it.config.getOrNull(SemanticsProperties.Selected) == true &&
                                it.config.contains(SemanticsActions.OnClick) &&
                                containsText(it, "等宽字体")
                        },
                    )
                    assertTrue(
                        all.any {
                            it.config.getOrNull(SemanticsProperties.Selected) == false &&
                                it.config.contains(SemanticsActions.OnClick) &&
                                containsText(it, "系统字体")
                        },
                    )
                    checks++
                }
            }
        }
        assertEquals(2, checks)
    }

    @Test fun choicePickerRendersBoundedDropdownTriggerWhenMoreThanFourChoices() {
        val options = listOf("紧凑", "标准", "舒适", "大字", "特大")
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(AppearancePreferences()) {
                    Column(Modifier.fillMaxSize().padding(16.dp)) {
                        ChoicePicker(
                            title = "全局阅读字号",
                            selected = "标准",
                            choices = options,
                            label = { it },
                            select = {},
                        )
                    }
                }
            }
        }
        var checks = 0
        frames(view) { frame ->
            if (frame == 5) {
                val all = nodes(view)
                val trigger = all.single {
                    it.config.getOrNull(SemanticsProperties.Role) == Role.DropdownList &&
                        it.config.contains(SemanticsActions.OnClick)
                }
                assertTrue(containsText(trigger, "标准"))
                assertTrue(
                    "Dropdown trigger width (${trigger.boundsInRoot.width}) must stay compact on wide screens",
                    trigger.boundsInRoot.width in 180f..320f,
                )
                assertFalse(all.any { hasText(it, "紧凑") })
                assertFalse(all.any { hasText(it, "特大") })
                checks++
            }
        }
        assertEquals(1, checks)
    }

    @Test fun searchFieldHidesClearButtonWhenEmpty() {
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(AppearancePreferences()) {
                    Column(Modifier.fillMaxSize().padding(16.dp)) {
                        SearchField(value = "", onChange = {}, label = "搜索平台能力与设置")
                    }
                }
            }
        }
        var checks = 0
        frames(view) { frame ->
            if (frame == 5) {
                val all = nodes(view)
                val field = all.single { it.config.contains(SemanticsProperties.EditableText) }
                assertEquals("", field.config[SemanticsProperties.EditableText].text)
                assertTrue(all.any { hasText(it, "搜索平台能力与设置") })
                assertFalse(
                    "Empty SearchField must not show a clear button",
                    all.any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("清空搜索") == true },
                )
                checks++
            }
        }
        assertEquals(1, checks)
    }

    @Test fun searchFieldShowsClearButtonWhenNonEmptyAndClearsValue() {
        val changes = mutableListOf<String>()
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                var query by remember { mutableStateOf("Claude") }
                HappyClawTheme(AppearancePreferences()) {
                    Column(Modifier.fillMaxSize().padding(16.dp)) {
                        SearchField(
                            value = query,
                            onChange = { next ->
                                query = next
                                changes += next
                            },
                            label = "搜索平台能力与设置",
                        )
                    }
                }
            }
        }
        var checks = 0
        frames(view) { frame ->
            when (frame) {
                5 -> {
                    val all = nodes(view)
                    val field = all.single { it.config.contains(SemanticsProperties.EditableText) }
                    assertEquals("Claude", field.config[SemanticsProperties.EditableText].text)
                    assertTrue(
                        "Non-empty SearchField must show a clear button",
                        all.any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("清空搜索") == true },
                    )
                    clickContentDescription(view, "清空搜索")
                    checks++
                }
                12 -> {
                    assertEquals(listOf(""), changes)
                    val all = nodes(view)
                    val field = all.single { it.config.contains(SemanticsProperties.EditableText) }
                    assertEquals("", field.config[SemanticsProperties.EditableText].text)
                    assertFalse(
                        "Clear button must disappear once SearchField is cleared",
                        all.any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("清空搜索") == true },
                    )
                    checks++
                }
            }
        }
        assertEquals(2, checks)
    }

    private fun nodes(view: ComposeView): List<SemanticsNode> {
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        return walk((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
    }

    private fun hasText(node: SemanticsNode, text: String) =
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true

    private fun containsText(node: SemanticsNode, text: String): Boolean =
        hasText(node, text) || node.children.any { containsText(it, text) }

    private fun clickText(view: ComposeView, text: String) {
        val action = nodes(view).last { it.config.contains(SemanticsActions.OnClick) && containsText(it, text) }
            .config[SemanticsActions.OnClick]
        assertTrue(action.action!!.invoke())
    }

    private fun clickContentDescription(view: ComposeView, label: String) {
        fun containsDesc(node: SemanticsNode): Boolean =
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
                node.children.any(::containsDesc)
        fun hasClickableDesc(node: SemanticsNode): Boolean =
            (node.config.contains(SemanticsActions.OnClick) && containsDesc(node)) ||
                node.children.any(::hasClickableDesc)
        val action = nodes(view).first { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                containsDesc(node) &&
                node.children.none(::hasClickableDesc)
        }.config[SemanticsActions.OnClick]
        assertTrue(action.action!!.invoke())
    }

    private fun frames(view: ComposeView, end: Long = 800, onFrame: (Int) -> Unit) {
        val root = object : android.widget.FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                onFrame(frame++)
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = end, fps = 30)
    }
}
