package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.CarDestination
import io.happyclaw.domain.HappyClawAppearanceMode
import io.happyclaw.kit.AutomationItem
import io.happyclaw.kit.AutomationRunRecord
import io.happyclaw.kit.ChatMessage
import io.happyclaw.kit.CockpitSnapshot
import io.happyclaw.kit.CockpitSnapshotStatus
import io.happyclaw.kit.ServerCapability
import io.happyclaw.kit.SessionInfo
import io.happyclaw.kit.UserPublic
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CockpitContextDeckUiTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = 1640, screenHeight = 960, orientation = ScreenOrientation.LANDSCAPE,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        snapshotHandler = HtmlReportWriter(),
    )

    @Test fun coldDeckLoadsOnceAfterVerificationAndShowsRadioTitleAndPendingCounts() {
        val release = CompletableDeferred<Unit>()
        val api = PlatformStoreTest.Fake().apply {
            automationList = listOf(AutomationItem("a", "今日晨报"), AutomationItem("b", "昨日晨报"))
            gate = { release.await() }
        }
        val service = object : AppService by api {
            override suspend fun runs(id: String): List<AutomationRunRecord> {
                api.hit("runs:$id")
                return listOf(AutomationRunRecord(id, "success", summary = "签到完成",
                    finishedAt = if (id == "a") java.time.Instant.now().toString() else "2000-01-01T00:00:00Z"))
            }
        }
        var state by mutableStateOf(AppState(connection = ConnectionState.connected, workspaceSync = WorkspaceSync.ready,
            data = StateSnapshot(sessionsByWorkspace = mapOf("ws" to listOf(SessionInfo("s", "会话")))),
            workflow = WorkflowState(unsupported = setOf(ServerCapability.cockpitSnapshot))))
        var mounts = 0
        render(4, {
            val scope = rememberCoroutineScope()
            val store = remember { PlatformStore({ service }, { scope }, { state }, { state = it(state) }, {}) }
            val actions = CockpitActions({}, {}) { identity, demo ->
                mounts++
                store.loadCockpitDeck(identity, demo)
            }
            HappyClawTheme(AppearancePreferences(appearanceMode = HappyClawAppearanceMode.dark), carMode = true) {
                CompositionLocalProvider(LocalCockpitActions provides actions) {
                    CockpitContextDeck(state, Modifier.width(348.dp), null, {}, {}, {})
                }
            }
        }) { step, nodes ->
            val texts = nodes.flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
            when (step) {
                0 -> {
                    assertEquals(0, mounts)
                    state = state.copy(currentUser = UserPublic("u", "alice"))
                }
                1 -> {
                    assertEquals(1, mounts)
                    assertTrue("正在加载" in texts)
                    assertFalse(texts.any { it.startsWith("0 条") || it == "0 项" })
                    release.complete(Unit)
                }
                else -> {
                    assertEquals(1, mounts)
                    assertEquals(mapOf("automations" to 1, "workItems" to 1, "runs:a" to 1, "runs:b" to 1,
                        "messages:ws" to 1), api.calls)
                    assertTrue(state.briefingSourcesReady)
                    assertTrue(texts.toString(), texts.any { it.startsWith("2 条") } && "今日晨报" in texts && "1 项" in texts)
                    state = state.copy(wsConnected = true)
                }
            }
        }
    }

    @Test fun mountedDeckReadsOnlyNewSessionsAndDistinguishesFailedSyncFromEmpty() {
        val api = PlatformStoreTest.Fake().apply {
            workList = emptyList()
            messageLists = mapOf("other" to listOf(ChatMessage("report", "other#agent:s", "bot", "Bot",
                "新增简报", java.time.Instant.now().toString(), true, sourceKind = "scheduled_task_result",
                turnId = "t", hasTrace = true)))
        }
        val original = mapOf("ws" to listOf(SessionInfo("s", "当前会话")))
        var state by mutableStateOf(AppState(connection = ConnectionState.connected, currentUser = UserPublic("u", "alice"),
            workspaceSync = WorkspaceSync.failed, data = StateSnapshot(sessionsByWorkspace = original,
                selectedWorkspaceJid = "ws", selectedSessionId = "s")))
        render(5, {
            val scope = rememberCoroutineScope()
            val store = remember { PlatformStore({ api }, { scope }, { state }, { state = it(state) }, {}) }
            HappyClawTheme(AppearancePreferences(appearanceMode = HappyClawAppearanceMode.dark), carMode = true) {
                CompositionLocalProvider(LocalCockpitActions provides CockpitActions({}, {}, store::loadCockpitDeck)) {
                    CockpitContextDeck(state, Modifier.width(348.dp), null, {}, {}, {})
                }
            }
        }) { step, nodes ->
            val texts = nodes.flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
            when (step) {
                0 -> {
                    assertTrue("请求失败，请稍后重试。" in texts)
                    assertFalse(texts.any { it.startsWith("0 条") || it == "0 项" })
                    assertNull(api.calls["messages:ws"])
                    state = state.copy(workspaceSync = WorkspaceSync.ready)
                }
                1 -> {
                    assertTrue(state.briefingSourcesReady)
                    assertTrue(texts.any { it.startsWith("0 条") } && "0 项" in texts)
                    state = state.copy(data = state.data.copy(sessionsByWorkspace = original +
                        ("other" to listOf(SessionInfo("s", "新会话")))))
                }
                else -> {
                    assertEquals("ws#agent:s", state.activeKey())
                    assertTrue(state.briefingSourcesReady)
                    assertTrue(texts.toString(), "Choose?" in texts && "1 项" in texts && texts.any { it.startsWith("2 条") })
                    assertEquals(mapOf("automations" to 1, "workItems" to 1, "messages:ws" to 1,
                        "messages:other" to 1, "trace" to 1), api.calls)
                    state = state.copy(data = state.data.copy(sessionsByWorkspace = mapOf(
                        "other" to listOf(SessionInfo("s", "改名 $step"))) + original))
                }
            }
        }
    }

    @Test fun deckRendersPartialSnapshotWithoutZeroesWorkspaceFallbackParkingAndReadOnlyInbox() {
        val base = designPreviewState().copy(isDemo = false, connection = ConnectionState.connected)
        var withPartialSnapshot by mutableStateOf(true)
        var hasMapApp by mutableStateOf(false)

        render(2, {
            val activeState = if (withPartialSnapshot) {
                base.copy(
                    platform = base.platform.copy(
                        cockpitSnapshot = CockpitSnapshot(
                            status = CockpitSnapshotStatus.Partial,
                            capturedAt = "2027-01-01T08:30:00Z",
                            socPercent = 68,
                            rangeKm = null,
                            tripDistanceKm = null,
                            energyKwhPer100Km = 16.2,
                        )
                    )
                )
            } else {
                base.copy(platform = base.platform.copy(cockpitSnapshot = null))
            }
            HappyClawTheme(AppearancePreferences(appearanceMode = HappyClawAppearanceMode.dark), carMode = true) {
                CompositionLocalProvider(LocalCockpitActions provides CockpitActions({}, {})) {
                    Box(Modifier.width(348.dp)) {
                        CockpitContextDeck(
                            state = activeState,
                            parkingMemo = ParkingSpotMemo("B2 层 C08 柱旁", 1_700_000_000_000L),
                            onOpenParkingEditor = {},
                            onReadParkingMemo = {},
                            onClearParkingMemo = {},
                        )
                        EvaNavigationCard(
                            destination = CarDestination("杭州东站", "30.29,120.21"),
                            hasContainerMap = hasMapApp,
                            onCopyDestination = {},
                            onOpenContainerMap = {},
                            onDismiss = {},
                        )
                    }
                }
            }
        }) { step, nodes ->
            fun List<SemanticsNode>.byTag(tag: String) = single { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
            fun SemanticsNode.allTexts(): List<String> =
                config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + children.flatMap { it.allTexts() }

            assertNotNull(nodes.byTag("chat.deck.briefingCard"))
            assertNotNull(nodes.byTag("chat.deck.parkingCard"))
            assertTrue(nodes.byTag("chat.deck.parking.note").allTexts().contains("B2 层 C08 柱旁"))
            // Inbox card must never expose blind approve or stop actions.
            val inboxTexts = nodes.byTag("chat.deck.inboxCard").allTexts()
            assertFalse(inboxTexts.any { it == "批准" || it == "停止工作项" })

            if (step == 0) {
                assertTrue(nodes.byTag("chat.deck.telemetry.soc").allTexts().contains("68%"))
                assertTrue(nodes.byTag("chat.deck.telemetry.range").allTexts().contains("--"))
                assertTrue(nodes.byTag("chat.deck.telemetry.trip").allTexts().contains("--"))
                // No map receiver in Jituo sandbox -> secondary map button hidden.
                assertFalse(nodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "eva.nav.map" })
                withPartialSnapshot = false
                hasMapApp = true
            } else {
                // Real account without vehicle connector -> Workspace posture card, zero fake car SOC.
                val telemetryTexts = nodes.byTag("chat.deck.telemetryCard").allTexts()
                assertTrue(telemetryTexts.contains("工作区态势"))
                assertFalse(telemetryTexts.contains("82%"))
                assertTrue(nodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "eva.nav.map" })
            }
        }
    }

    private fun render(steps: Int, content: @Composable () -> Unit, check: (Int, List<SemanticsNode>) -> Unit) {
        val view = ComposeView(paparazzi.context).apply { setContent { Box(Modifier.fillMaxSize()) { content() } } }
        fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
        var checks = 0
        val root = object : FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                if (++frame % 6 == 0 && checks < steps) {
                    val owner = (view.getChildAt(0) as ViewRootForTest).semanticsOwner
                    check(checks++, nodes(owner.unmergedRootSemanticsNode))
                }
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = steps * 200L + 100L, fps = 30)
        assertEquals(steps, checks)
    }
}
