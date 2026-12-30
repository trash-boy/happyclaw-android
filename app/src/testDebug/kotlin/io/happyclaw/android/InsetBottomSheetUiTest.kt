package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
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

class InsetBottomSheetUiTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = 1024, screenHeight = 540, orientation = ScreenOrientation.LANDSCAPE,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        snapshotHandler = HtmlReportWriter(),
    )

    @Test fun modelPickerResizesWithKeyboardInDarkCarMode() = checkDialog(HappyClawAppearanceMode.dark) {
        ModelPickerContent(
            model = HappyClawFixtures.demoModelSelectionState, favorites = emptyList(), busy = false,
            onSelectModel = { _, _, _ -> }, onToggleFavorite = {}, onDismiss = {},
        )
    }

    @Test fun sessionSearchAndListStayAboveKeyboard() = checkDialog(HappyClawAppearanceMode.light) {
        val state = remember { designPreviewState() }
        val scope = rememberCoroutineScope()
        val store = remember { WorkflowStore({ null }, { scope }, { state }, {}, {}) }
        Column(Modifier.fillMaxWidth().heightIn(max = 560.dp).padding(16.dp)) {
            WorkspacesScreen(state, store, { _, _ -> }, compact = true)
        }
    }

    @Test fun inspectorCloseTargetsHeaderInsteadOfEquallyNamedBackdrop() {
        var closed = false
        var backdropTapped = false
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(AppearancePreferences(appearanceMode = HappyClawAppearanceMode.dark), carMode = true) {
                    WideSheetDialogContent(onDismissRequest = { backdropTapped = true }) {
                        InspectorHeader { closed = true }
                    }
                }
            }
        }
        val root = object : FrameLayout(paparazzi.context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                if (closed) return
                val tree = (view.getChildAt(0) as ViewRootForTest).semanticsOwner.rootSemanticsNode
                val dismissals = descendants(tree).filter {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("关闭提示") == true &&
                        it.config.contains(SemanticsActions.OnClick)
                }
                assertEquals(2, dismissals.size)
                val close = dismissals.single { it.config.getOrNull(SemanticsProperties.TestTag) == "inspector.close" }
                assertTrue(close.config[SemanticsActions.OnClick].action!!.invoke())
            }
        }
        root.addView(view)
        paparazzi.snapshot(root)
        assertTrue(closed)
        assertFalse(backdropTapped)
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    private fun checkDialog(mode: HappyClawAppearanceMode, content: @Composable () -> Unit) {
        var ime by mutableIntStateOf(0)
        var observedIme = -1
        var dismissals = 0
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(AppearancePreferences(appearanceMode = mode), carMode = true) {
                    SnapshotWindowInsets(imeBottom = ime, landscape = true, onInsets = { _, value -> observedIme = value }) {
                        WideSheetDialogContent(onDismissRequest = { dismissals++ }) {
                            Box(Modifier.fillMaxSize().testTag("panel")) { content() }
                        }
                    }
                }
            }
        }
        var checks = 0
        val root = object : FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                invalidate()
                if (++frame !in listOf(6, 12, 18)) return
                assertEquals(ime, observedIme)
                val owner = (view.getChildAt(0) as ViewRootForTest).semanticsOwner
                val nodes = descendants(owner.unmergedRootSemanticsNode)
                val tagged = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == "panel" }
                @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
                val exported = generateSequence(tagged) { it.parent }.any {
                    it.config.getOrNull(SemanticsPropertiesAndroid.TestTagsAsResourceId) == true
                }
                assertTrue(exported)
                val panel = tagged.boundsInRoot
                val bottom = 540 - maxOf(24, ime)
                assertEquals(640f, panel.width, 1f)
                assertEquals((32 + 1024) / 2f, panel.center.x, 1f)
                assertEquals((24 + bottom) / 2f, panel.center.y, 1f)
                assertEquals(((bottom - 24) * .85f).toInt().toFloat(), panel.height, .1f)
                val search = nodes.single { it.config.contains(SemanticsProperties.EditableText) }.boundsInRoot
                assertTrue(search.height >= 48f && search.top >= panel.top && search.bottom <= panel.bottom)
                val list = nodes.single { it.config.contains(SemanticsActions.ScrollToIndex) }
                assertTrue(list.boundsInRoot.height > 0f && list.boundsInRoot.bottom <= bottom)
                assertTrue(list.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0f)
                assertEquals(0, dismissals)
                when (frame) {
                    6 -> ime = 240
                    12 -> ime = 0
                    18 -> {
                        val backdrop = nodes.single { it.config.contains(SemanticsActions.OnClick) && it.boundsInRoot.width > panel.width }
                        assertTrue(backdrop.config[SemanticsActions.OnClick].action!!.invoke())
                    }
                }
                checks++
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = 700, fps = 30)
        assertEquals(3, checks)
        assertEquals(1, dismissals)
    }
}
