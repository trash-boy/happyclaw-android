package io.happyclaw.android

import android.content.res.Configuration
import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.kit.SessionInfo
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CockpitChatUiTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(screenWidth = 1640, screenHeight = 960,
            orientation = ScreenOrientation.LANDSCAPE, density = Density.MEDIUM,
            xdpi = 160, ydpi = 160, softButtons = false, locale = "zh"),
        theme = "android:style/Theme.Material.Light.NoActionBar", snapshotHandler = HtmlReportWriter(),
    )

    @Test fun oneConversationSurvivesDeckTogglesResizeAndExtremeIme() {
        val widths = listOf(1640, 1640, 1640, 1280, 1080, 520, 520, 1640)
        val expected = listOf(836, 1184, 836, 852, 720, 488, 488, 836)
        var step by mutableIntStateOf(0)
        var identity: List<Int>? = null
        render(widths.size, {
            SnapshotWindowInsets(imeBottom = if (step == 6) 732 else 0) {
                Box(Modifier.width(widths[step].dp)) {
                    DesignPreview(PreviewScreen.ShellChat, dark = true, previewDraft = "未发草稿", carMode = true)
                }
            }
        }) { nodes ->
            val timeline = nodes.tag("chat.timeline")
            val editor = nodes.tag("composer.input")
            val ids = listOf(timeline.id, editor.id)
            if (identity == null) identity = ids
            assertEquals("Composition changed at step $step", identity, ids)
            assertEquals("未发草稿", editor.config[SemanticsProperties.EditableText].text)
            assertEquals("Reading budget at step $step", expected[step].toFloat(), timeline.boundsInRoot.width, 1f)
            assertEquals(step in listOf(0, 2, 7), nodes.any { it.tag() == "chat.deck" })
            assertEquals(if (step == 6) 44f else 60f, nodes.tag("chat.topBar").boundsInRoot.height, 1f)
            assertTrue(nodes.tag("chat.briefing").boundsInRoot.left >= nodes.tag("chat.session").boundsInRoot.right)
            val voice = nodes.tag("composer.voice").boundsInRoot
            val attach = nodes.tag("composer.attach").boundsInRoot
            assertTrue("Voice $voice must precede attachment $attach at step $step",
                voice.width > 0 && attach.width > 0 && voice.right <= attach.left)
            if (step == 6) {
                assertTrue(timeline.boundsInRoot.height > 0)
                for (tag in listOf("composer.hideKeyboard", "composer.action")) {
                    val rect = nodes.tag(tag).boundsInRoot
                    assertTrue("$tag must fit the 196dp pane: $rect", rect.height >= 48 && rect.bottom <= 228)
                }
            }
            if (step <= 1) assertTrue(nodes.tag("chat.deck.toggle").config[SemanticsActions.OnClick].action!!.invoke())
            if (step < widths.lastIndex) step++
        }
    }

    @Test fun oneTapPadHidesSidePanesMirrorsKeysAndRestoresTheDraft() {
        var step by mutableIntStateOf(0)
        render(5, {
            val right = step in 2..3
            DesignPreview(PreviewScreen.ShellChat, dark = true, previewDraft = "原草稿", carMode = true,
                cockpitHandedness = if (right) io.happyclaw.domain.CockpitHandedness.PassengerRight
                    else io.happyclaw.domain.CockpitHandedness.DriverLeft)
        }) { nodes ->
            val toggle = nodes.tag("chat.drivingPad.toggle")
            val session = nodes.tag("chat.session").boundsInRoot
            if (step in 2..3) assertTrue(toggle.boundsInRoot.left >= session.right)
            else assertTrue(toggle.boundsInRoot.right <= session.left)
            if (step in 1..3) {
                assertFalse(nodes.any { it.tag() in setOf("chat.timeline", "chat.sidebar", "chat.deck", "composer.input") })
                val mic = nodes.tag("chat.drivingPad.talk").boundsInRoot
                val card = nodes.tag("chat.drivingPad.summary").boundsInRoot
                assertTrue(if (step == 1) mic.right <= card.left else mic.left >= card.right)
            } else {
                for (tag in listOf("chat.timeline", "chat.sidebar", "chat.deck", "composer.voice", "composer.action")) nodes.tag(tag)
                assertEquals("原草稿", nodes.tag("composer.input").config[SemanticsProperties.EditableText].text)
            }
            if (step == 0 || step == 3) assertTrue(toggle.config[SemanticsActions.OnClick].action!!.invoke())
            if (step < 4) step++
        }
    }

    @Test fun sidebarTitleOwnsFirstLineEvenWithTimeAndMenu() {
        val title = "车机音频协调器重构任务"
        render(1, {
            HappyClawTheme(carMode = true) {
                Column(Modifier.width(248.dp).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SessionRowContent(
                        SessionInfo("id", title, status = "running", lastActiveAt = "2026-12-01T00:00:00Z",
                            pinnedAt = "2026-12-01T00:00:00Z", lastMessagePreview = "摘要"),
                        true, {}, emptyList(), MaterialTheme.colorScheme.surface,
                    ) { _, _ -> }
                    SessionRowContent(
                        SessionInfo("blank", "  ", lastActiveAt = "2026-12-01T00:00:00Z"),
                        false, {}, emptyList(), MaterialTheme.colorScheme.surface,
                    ) { _, _ -> }
                }
            }
        }) { nodes ->
            val first = nodes.tag("session.title.id")
            assertFalse(first.layout().isLineEllipsized(0))
            assertTrue(first.boundsInRoot.bottom <= nodes.tag("session.time.id").boundsInRoot.top)
            assertTrue(first.boundsInRoot.bottom <= nodes.tag("session.menu.id").boundsInRoot.top)
            assertTrue(nodes.tag("session.title.blank").text("新建会话"))
        }
    }

    @Test fun threeTierTopBarAdaptsActionsAcrossWidthsAndLargeFontScale() {
        val cases = listOf(1640 to 1f, 1080 to 1f, 480 to 1f, 1280 to 2f)
        var step by mutableIntStateOf(0)
        render(cases.size, {
            val (width, scale) = cases[step]
            SnapshotWindowInsets(landscape = width >= 840) {
                CompositionLocalProvider(
                    LocalDensity provides androidx.compose.ui.unit.Density(LocalDensity.current.density, scale),
                ) {
                    Box(Modifier.width(width.dp)) {
                        DesignPreview(PreviewScreen.ShellChat, dark = step % 2 == 0, carMode = true)
                    }
                }
            }
        }) { nodes ->
            val (width, scale) = cases[step]
            assertTrue(nodes.any { it.text("小氪助手") })
            assertTrue(nodes.any { it.tag() == "chat.appearance" })
            assertTrue(nodes.any { it.tag() == "chat.settings" })
            assertTrue(nodes.any { it.tag() == "chat.briefing" })
            when {
                width == 1640 -> {
                    assertTrue(nodes.any { it.tag() == "chat.refresh" })
                    assertTrue(nodes.any { it.tag() == "chat.deck.toggle" })
                    assertTrue(nodes.any { it.tag() == "chat.inspector" })
                    assertFalse(nodes.any { it.tag() == "chat.more" })
                }
                width == 1080 -> {
                    assertFalse(nodes.any { it.tag() == "chat.refresh" })
                    assertTrue(nodes.any { it.tag() == "chat.deck.toggle" })
                    assertTrue(nodes.any { it.tag() == "chat.more" })
                }
                width == 480 -> {
                    assertFalse(nodes.any { it.tag() == "chat.refresh" })
                    assertFalse(nodes.any { it.tag() == "chat.deck.toggle" })
                    assertTrue(nodes.any { it.tag() == "chat.more" })
                }
                scale == 2f -> {
                    assertTrue(nodes.any { it.tag() == "chat.refresh" })
                    assertTrue(nodes.any { it.tag() == "chat.inspector" })
                }
            }
            if (step < cases.lastIndex) step++
        }
    }

    @Test fun compactQuantitiesAndScrollableWideTable() {
        render(1, {
            HappyClawTheme(carMode = true) {
                Column(Modifier.fillMaxSize().wrapContentSize(androidx.compose.ui.Alignment.TopStart).width(520.dp)) {
                    ChatMarkdown("| 项目 | 数值 |\n| --- | --- |\n| 电量 | 91% |\n| 均耗 | 16.2 kWh/100km |\n| 里程 | **38.6 km** |")
                    ChatMarkdown("| 第一列很长的内容 | 第二列很长的内容 | 第三列很长的内容 | 第四列很长的内容 |\n| --- | --- | --- | --- |\n| 一 | 二 |")
                }
            }
        }) { nodes ->
            val tables = nodes.filter { it.tag() == "chat.table" }
            assertEquals(2, tables.size)
            assertTrue(tables.first().boundsInRoot.width in 1f..320f)
            assertEquals(TextAlign.End, nodes.single { it.text("数值") }.layout().layoutInput.style.textAlign)
            val consumption = nodes.single { it.text("16.2 kWh/100km") }.layout().layoutInput.style
            assertEquals(TextAlign.End, consumption.textAlign)
            assertEquals("tnum", consumption.fontFeatureSettings)
            val number = nodes.single { it.text("38.6 km") }.layout().layoutInput.style
            assertEquals(TextAlign.End, number.textAlign)
            assertEquals("tnum", number.fontFeatureSettings)
            assertEquals(androidx.compose.ui.text.font.FontWeight.Bold, number.fontWeight)
            assertTrue(tables.last().boundsInRoot.right <= 520f)
            assertTrue(tables.last().config[SemanticsProperties.HorizontalScrollAxisRange].maxValue() > 0)
        }
    }

    @Test fun mixedTableCellsFollowAssistantReadingPreferences() {
        var serif by mutableStateOf(false)
        render(2, {
            HappyClawTheme(carMode = true) {
                CompositionLocalProvider(LocalChatAppearance provides LocalChatAppearance.current.copy(useAnthropicSerif = serif)) {
                    ChatMarkdown("| 项目 | 数值 | 来源 |\n| --- | --- | --- |\n| 电量 | 91% | **快照** |")
                }
            }
        }) { nodes ->
            // The Markdown paragraph retains separator padding from the source cell.
            val textCells = nodes.mapNotNull { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text?.trim()?.let { it to node }
            }.toMap()
            assertTrue("Expected formatted cell in ${textCells.keys}", "快照" in textCells)
            val formatted = textCells.getValue("快照").layout().layoutInput.style
            assertEquals(serif, formatted.fontFamily == FontFamily.Serif)
            for (label in listOf("电量", "91%")) {
                val cell = nodes.single { it.text(label) }.layout().layoutInput.style
                assertEquals(formatted.fontFamily, cell.fontFamily)
                assertEquals(formatted.fontSize, cell.fontSize)
                assertEquals(formatted.lineHeight, cell.lineHeight)
            }
            assertEquals(0f, nodes.tag("chat.table").config[SemanticsProperties.HorizontalScrollAxisRange].maxValue())
            serif = true
        }
    }

    @Test fun phoneVariantLeavesChatTopBarVoiceAndTableUnchanged() {
        render(1, {
            SnapshotWindowInsets(landscape = true) {
                Box(Modifier.width(1280.dp)) {
                    DesignPreview(PreviewScreen.ShellChat, dark = false, carMode = false)
                }
            }
        }) { nodes ->
            assertFalse(nodes.any { it.tag() == "chat.topBar" })
            assertFalse(nodes.any { it.tag() == "chat.deck" })
            assertFalse(nodes.any { it.tag() == "composer.voice" })
            assertEquals(720f, nodes.tag("chat.timeline").boundsInRoot.width, 1f)
        }
    }

    @Test fun viewportTracksConfigurationAndIsAbsentOnPhone() {
        var step by mutableIntStateOf(0)
        render(3, {
            val config = Configuration(LocalConfiguration.current).apply {
                screenWidthDp = if (step == 0) 1640 else 520
                screenHeightDp = 720
                densityDpi = if (step == 0) 320 else 160
            }
            CompositionLocalProvider(LocalConfiguration provides config) {
                DesignPreview(PreviewScreen.Account, dark = step == 0, carMode = step < 2)
            }
        }) { nodes ->
            if (step == 2) assertFalse(nodes.any { it.tag() == "settings.viewport" })
            else assertTrue(nodes.tag("settings.viewport").text(if (step == 0) "当前视口: 1640×720 dp (320 dpi)" else "当前视口: 520×720 dp (160 dpi)"))
            if (step < 2) step++
        }
    }

    private fun SemanticsNode.tag() = config.getOrNull(SemanticsProperties.TestTag)
    private fun List<SemanticsNode>.tag(value: String) = single { it.tag() == value }
    private fun SemanticsNode.text(value: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true
    private fun SemanticsNode.layout(): TextLayoutResult = mutableListOf<TextLayoutResult>().also {
        assertTrue(config[SemanticsActions.GetTextLayoutResult].action!!.invoke(it))
    }.single()

    private fun render(count: Int, content: @Composable () -> Unit, check: (List<SemanticsNode>) -> Unit) {
        val view = ComposeView(paparazzi.context).apply { setContent(content) }
        fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
        var checks = 0
        val root = object : FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                invalidate()
                if (++frame % 5 == 0 && checks < count) {
                    check(nodes((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode))
                    checks++
                }
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = (count * 5 + 1) * 50L, fps = 20)
        assertEquals(count, checks)
    }
}
