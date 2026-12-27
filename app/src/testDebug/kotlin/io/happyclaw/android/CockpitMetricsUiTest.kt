package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.layout.*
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
import io.happyclaw.domain.HappyClawAppearanceMode
import io.happyclaw.domain.HappyClawFixtures
import io.happyclaw.kit.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Inspect live, unmerged semantics at mdpi, including the icon inside its clickable parent. */
class CockpitMetricsUiTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = 960, screenHeight = 720, orientation = ScreenOrientation.LANDSCAPE,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar", snapshotHandler = HtmlReportWriter(),
    )

    @Test fun wideLightWindowKeepsStandardSizes() = sessionAndAutomation(CockpitMetrics.Standard)
    @Test fun wideDarkCockpitEnlargesEvenDisabledActions() = sessionAndAutomation(CockpitMetrics.Cockpit)

    private fun sessionAndAutomation(metrics: CockpitMetrics) {
        val car = metrics == CockpitMetrics.Cockpit
        inspect(metrics, content = {
            Column {
                SessionRow(HappyClawFixtures.workspaces.first(), SessionInfo("s", "Sample"), true, {}, {})
                AutomationCard(HappyClawFixtures.automations.first(), false, {}, {}, {}, {})
            }
        }) { nodes ->
            val session = nodes.action("Sample")
            assertTrue(session.config.contains(SemanticsActions.OnLongClick))
            assertTrue(session.boundsInRoot.height >= if (car) 64f else 56f)
            // The avatar sits between the 12dp leading inset and the 12dp title gap.
            val title = nodes.single { it.hasLabel("Sample") }
            assertEquals(if (car) 40f else 32f, title.boundsInRoot.left - session.boundsInRoot.left - 24f, 1f)
            val buttons = listOf("立即运行", "编辑", "删除").map { nodes.action(it) }
            assertTrue(buttons.first().config.contains(SemanticsProperties.Disabled))
            assertFalse(buttons.last().config.contains(SemanticsProperties.Disabled))
            for (button in buttons) {
                if (car) assertTarget(button)
                val icon = descendants(button).single { it.config.contains(SemanticsProperties.ContentDescription) }
                assertEquals(if (car) 24 else 20, icon.size.width)
                assertEquals(icon.size.width, icon.size.height)
            }
            for ((left, right) in buttons.zipWithNext()) {
                val distance = right.boundsInRoot.center.x - left.boundsInRoot.center.x
                if (car) assertTrue(distance >= 68f) else assertEquals(48f, distance, 1f)
            }
        }
    }

    @Test fun standardApprovalAndVaultKeepCompactControls() {
        val question = StepQuestion("选择", options = listOf("同意", "拒绝"))
        inspect(CockpitMetrics.Standard, content = {
            Row {
                Box(Modifier.weight(1f)) {
                    StepsDisclosure(listOf(StreamingStep("q", StepKind.tool, questions = listOf(question)))) {}
                }
                Box(Modifier.weight(1f)) { VaultContent(VaultState(busy = true)) }
            }
        }) { nodes ->
            val first = nodes.action("同意").boundsInRoot
            val second = nodes.action("拒绝").boundsInRoot
            assertTrue(first.height < 52f)
            assertEquals(8f, second.top - first.bottom, 1f)
            assertTrue(nodes.action("提交回答").boundsInRoot.height < 52f)
            val audit = nodes.action("审计记录")
            assertTrue(audit.config.contains(SemanticsProperties.Disabled))
            assertTrue(audit.boundsInRoot.height < 52f)
            assertFalse(nodes.any { it.hasLabel("批量更新") })
        }
    }

    @Test fun approvalTargetsIncludePaddingAndGrowForLongDescriptions() {
        val question = StepQuestion("选择", options = listOf("同意", "拒绝"), descriptions = listOf("说明\n第二行\n第三行"))
        inspect(CockpitMetrics.Cockpit, content = {
            StepsDisclosure(listOf(StreamingStep("q", StepKind.tool, questions = listOf(question)))) {}
        }) { nodes ->
            val first = nodes.action("同意")
            val second = nodes.action("拒绝")
            val submit = nodes.action("提交回答")
            listOf(first, second, submit).forEach(::assertTarget)
            assertTrue(first.boundsInRoot.height > second.boundsInRoot.height)
            assertTrue(second.boundsInRoot.top - first.boundsInRoot.bottom >= 12f)
            assertTrue(submit.config.contains(SemanticsProperties.Disabled))
        }
    }

    @Test fun narrowVaultWrapsWithoutLosingEntryActionsOrEnablingCopy() {
        val app = CredentialApp("a", "Vault", "vault", entries = listOf(CredentialEntry("e", "key")))
        inspect(CockpitMetrics.Cockpit, content = {
            Box(Modifier.width(240.dp)) { VaultContent(VaultState(selected = app)) }
        }) { nodes ->
            val top = listOf("添加条目", "批量更新", "审计记录").map { nodes.action(it) }
            val edit = nodes.action("编辑条目")
            val delete = nodes.action("删除")
            val copy = nodes.action("复制值")
            for (button in top + listOf(edit, delete, copy)) {
                assertTarget(button)
                assertTrue(button.boundsInRoot.right <= 240f)
            }
            assertTrue(top.last().boundsInRoot.top >= top.first().boundsInRoot.bottom + 12f)
            assertTrue(delete.boundsInRoot.left >= edit.boundsInRoot.right + 12f)
            assertTrue(copy.config.contains(SemanticsProperties.Disabled))
        }
    }

    @Test fun narrowStreamingComposerKeepsStopVisibleWithImeAndVoice() {
        var stops = 0
        inspect(CockpitMetrics.Cockpit, content = {
            val scope = rememberCoroutineScope()
            val store = remember { WorkflowStore({ null }, { scope }, { AppState() }, {}, {}) }
            SnapshotWindowInsets(imeBottom = 280, landscape = true) {
                // 256dp usable width after the composer's 8dp insets on each side.
                Box(Modifier.width(272.dp)) {
                    FloatingComposer(ChatSessionState(streaming = true, draft = "继续"), store, "s", true, false,
                        draft = {}, attach = {}, send = {}, stop = { stops++ }, mode = {}, removeImage = {})
                }
            }
        }) { nodes ->
            val buttons = listOf("图片", "收起键盘", "语音输入", "排队发送", "停止").map { nodes.action(it) }
            for (button in buttons) {
                assertTarget(button)
                val bounds = button.boundsInRoot
                assertTrue(bounds.left >= 8f && bounds.right <= 264f && bounds.bottom <= 440f)
            }
            assertTrue(buttons.last().boundsInRoot.top >= buttons.first().boundsInRoot.bottom)
            assertTrue(buttons.last().config[SemanticsActions.OnClick].action!!.invoke())
        }
        assertEquals(1, stops)
    }

    private fun assertTarget(node: SemanticsNode) {
        val bounds = node.boundsInRoot
        assertTrue("Expected a visible 56dp target, got $bounds", bounds.width >= 56f && bounds.height >= 56f)
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun SemanticsNode.hasLabel(label: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
            config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true

    private fun List<SemanticsNode>.action(label: String) = last { node ->
        node.config.contains(SemanticsActions.OnClick) && descendants(node).any { it.hasLabel(label) }
    }

    private fun inspect(metrics: CockpitMetrics, content: @Composable () -> Unit, check: (List<SemanticsNode>) -> Unit) {
        val mode = if (metrics == CockpitMetrics.Cockpit) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.light
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                assertEquals(if (BuildConfig.JITUO) CockpitMetrics.Cockpit else CockpitMetrics.Standard, LocalCockpitMetrics.current)
                CompositionLocalProvider(LocalCockpitMetrics provides metrics) {
                    HappyClawTheme(AppearancePreferences(appearanceMode = mode)) { Box(Modifier.fillMaxSize()) { content() } }
                }
            }
        }
        var checked = false
        val root = object : FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                if (frame++ == 10) {
                    val owner = (view.getChildAt(0) as ViewRootForTest).semanticsOwner
                    check(descendants(owner.unmergedRootSemanticsNode))
                    checked = true
                }
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = 500, fps = 30)
        assertTrue(checked)
    }
}
