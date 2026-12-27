package io.happyclaw.android

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.BottomSheetScaffold
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetScaffoldState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import io.happyclaw.design.HappyClawTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalMaterial3Api::class)
class InsetBottomSheetPortraitUiTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = 393, screenHeight = 873, softButtons = false,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160,
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        snapshotHandler = HtmlReportWriter(),
    )

    @Test fun portraitInsetBottomSheetOpensFullyAndDismissesFromTheHandle() {
        val open = mutableStateOf(true)
        var dismissals = 0
        var dismissAccepted = false

        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme {
                    if (open.value) InsetBottomSheet(onDismissRequest = {
                        dismissals++
                        open.value = false
                    }) {
                        Spacer(Modifier.fillMaxWidth().height(640.dp).testTag("tallContent"))
                        // Material owns a separate window. Read its semantics from inside the sheet.
                        val sheetView = LocalView.current as ViewRootForTest
                        LaunchedEffect(sheetView) {
                            // Give Material one second at 30 fps to finish its opening animation.
                            repeat(30) { withFrameNanos { } }
                            assertEquals(0, dismissals)
                            dismissAccepted = dismissExpandedSheet(sheetView.semanticsOwner.unmergedRootSemanticsNode)
                        }
                    }
                }
            }
        }
        paparazzi.gif(view, end = 2400, fps = 30)
        assertTrue("Material's drag handle must accept dismissal", dismissAccepted)
        assertEquals(1, dismissals)
    }

    private fun dismissExpandedSheet(root: SemanticsNode): Boolean {
        fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        val nodes = descendants(root)
        val body = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == "tallContent" }.boundsInRoot
        assertEquals(640f, body.height, 1f)
        assertTrue(body.top >= 0f && body.bottom <= root.boundsInRoot.bottom + 1f)

        val handle = nodes.single { it.config.contains(SemanticsActions.Dismiss) }
        assertFalse(handle.config.contains(SemanticsActions.Expand))
        assertFalse(handle.config.contains(SemanticsActions.Collapse))
        return handle.config[SemanticsActions.Dismiss].action!!.invoke()
    }

    @Test fun productionStateOpensTallContentFully() = checkOpening(true, SheetValue.Expanded, 640f)

    @Test fun materialDefaultWouldStopHalfway() = checkOpening(false, SheetValue.PartiallyExpanded, 436f)

    // Use identical measured anchors to isolate the app state from the Material default.
    private fun checkOpening(useAppState: Boolean, expected: SheetValue, visibleHeight: Float) {
        var settled: SheetValue? = null
        var top = Float.NaN
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme {
                    val state = if (useAppState) rememberInsetBottomSheetState() else rememberModalBottomSheetState()
                    BottomSheetScaffold(
                        scaffoldState = rememberBottomSheetScaffoldState(bottomSheetState = state),
                        sheetPeekHeight = 436.dp,
                        sheetDragHandle = null,
                        sheetContent = { Spacer(Modifier.fillMaxWidth().height(640.dp)) },
                    ) {}
                    if (state.hasExpandedState) LaunchedEffect(state) {
                        state.show()
                        settled = state.currentValue
                        top = state.requireOffset()
                    }
                }
            }
        }
        paparazzi.gif(view, end = 1200, fps = 30)
        assertEquals(expected, settled)
        assertEquals(visibleHeight, 873f - top, 1f)
    }
}
