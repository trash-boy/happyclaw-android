package io.happyclaw.android

import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppTab
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.kit.CredentialStore
import io.happyclaw.kit.ServerCredentials
import java.time.Instant
import kotlin.math.abs
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Layout-rendered geometry checks for Zeekr Jituo car-mode UI over local layoutlib. */
class CarUiLayoutTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = 1280,
            screenHeight = 720,
            orientation = ScreenOrientation.LANDSCAPE,
            density = Density.MEDIUM,
            xdpi = 160,
            ydpi = 160,
            softButtons = false,
            locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        showSystemUi = false,
        // Semantic geometry checks only; do not introduce new golden PNG baselines.
        snapshotHandler = HtmlReportWriter(),
    )

    @Test fun shortLandscapeCarLoginFitsAllControlsWithoutScrolling() {
        val root = renderBox(widthDp = 900, heightDp = 280) {
            HappyClawTheme(defaultAppearancePreferences(jituo = true)) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    LoginContent(
                        state = AppState(serverURL = "https://claw.example"),
                        scan = {},
                        openAppearance = {},
                        signIn = { _, _, _ -> },
                        verify = {},
                        cancelTwoFactor = {},
                        enterDemo = {},
                        canScanQr = true,
                        jituo = true,
                    )
                }
            }
        }
        val all = descendants(root)
        val scrollables = all.filter { it.verticalScrollMax != null }
        assertTrue("Expected scrollable container in login layout", scrollables.isNotEmpty())
        scrollables.forEach { node ->
            assertEquals(
                "Short landscape car login must not require vertical scrolling",
                0f,
                requireNotNull(node.verticalScrollMax),
                0.5f,
            )
        }

        val viewport = Rect(0f, 0f, 900f, 280f)
        val title = textBounds(all, "小氪助手")
        val tagline = textBounds(all, "原生 Android 工作台")
        val scanButton = clickableWithText(all, "扫码配对或切换服务器").boundsInRoot
        val pasteButton = clickableWithText(all, "粘贴配对链接").boundsInRoot
        val demoButton = clickableWithText(all, "体验全功能 Demo（无需服务器）").boundsInRoot
        val loginButton = clickableWithText(all, "连接并登录").boundsInRoot
        val appearanceButton = clickableWithDescription(all, "外观与主题").boundsInRoot
        val fields = all.filter { it.hasEditableText }.map { it.boundsInRoot }

        assertEquals(3, fields.size)
        listOf(
            "title" to title,
            "tagline" to tagline,
            "scanButton" to scanButton,
            "pasteButton" to pasteButton,
            "demoButton" to demoButton,
            "loginButton" to loginButton,
            "appearanceButton" to appearanceButton,
        ).forEach { (name, bounds) ->
            assertInsideViewport(name, bounds, viewport)
        }
        fields.forEachIndexed { index, bounds ->
            assertInsideViewport("field[$index]", bounds, viewport)
        }

        assertTrue("Scan button must keep >= 48dp height (${scanButton.height})", scanButton.height >= 48f)
        assertTrue("Paste button must keep >= 48dp height (${pasteButton.height})", pasteButton.height >= 48f)
        assertTrue("Demo button must keep >= 48dp height (${demoButton.height})", demoButton.height >= 48f)
        assertTrue("Login button must keep >= 48dp height (${loginButton.height})", loginButton.height >= 48f)
        assertTrue("Left column controls must stay to the left of right column", demoButton.right <= loginButton.left)
        assertTrue("Pairing buttons should sit side-by-side in compact landscape", abs(scanButton.top - pasteButton.top) < 4f)
        assertFalse("Appearance button must not overlap login button", appearanceButton.overlaps(loginButton))
        assertFalse("Appearance button must not overlap server input", fields.any { appearanceButton.overlaps(it) })
    }

    @Test fun shortLandscapeCarLoginFitsBusyErrorStateWithoutScrolling() {
        val root = renderBox(widthDp = 900, heightDp = 280) {
            HappyClawTheme(defaultAppearancePreferences(jituo = true)) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    LoginContent(
                        state = AppState(
                            serverURL = "https://claw.example",
                            connection = ConnectionState.authenticating,
                            authError = AppMessage(R.string.auth_rejected),
                        ),
                        scan = {},
                        openAppearance = {},
                        signIn = { _, _, _ -> },
                        verify = {},
                        cancelTwoFactor = {},
                        enterDemo = {},
                        canScanQr = true,
                        jituo = true,
                    )
                }
            }
        }
        val all = descendants(root)
        val scrollables = all.filter { it.verticalScrollMax != null }
        assertTrue(scrollables.isNotEmpty())
        scrollables.forEach { node ->
            assertEquals(0f, requireNotNull(node.verticalScrollMax), 0.5f)
        }
        val viewport = Rect(0f, 0f, 900f, 280f)
        assertInsideViewport("connecting", textBounds(all, "正在连接 HappyClaw…"), viewport)
        assertInsideViewport("error", textBounds(all, "登录失败，请检查账号密码、验证码或配对码。"), viewport)
        assertInsideViewport("demo", clickableWithText(all, "体验全功能 Demo（无需服务器）").boundsInRoot, viewport)
        assertInsideViewport("login", clickableWithText(all, "连接并登录").boundsInRoot, viewport)
    }

    @Test fun shortLandscapeCarLoginMfaFitsWithoutScrolling() {
        val root = renderBox(widthDp = 900, heightDp = 280) {
            HappyClawTheme(defaultAppearancePreferences(jituo = true)) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    LoginContent(
                        state = AppState(serverURL = "https://claw.example", mfaChallenge = "mfa-token"),
                        scan = {},
                        openAppearance = {},
                        signIn = { _, _, _ -> },
                        verify = {},
                        cancelTwoFactor = {},
                        enterDemo = {},
                        canScanQr = true,
                        jituo = true,
                    )
                }
            }
        }
        val all = descendants(root)
        val scrollables = all.filter { it.verticalScrollMax != null }
        assertTrue(scrollables.isNotEmpty())
        scrollables.forEach { node ->
            assertEquals(0f, requireNotNull(node.verticalScrollMax), 0.5f)
        }
        val viewport = Rect(0f, 0f, 900f, 280f)
        val verifyButton = clickableWithText(all, "验证并登录").boundsInRoot
        val backButton = clickableWithText(all, "返回账号密码登录").boundsInRoot
        assertInsideViewport("twoFactor", textBounds(all, "双重验证"), viewport)
        assertInsideViewport("verify", verifyButton, viewport)
        assertInsideViewport("back", backButton, viewport)
        assertTrue(verifyButton.height >= 48f)
        assertTrue(backButton.height >= 48f)
    }

    @Test fun shortCarNavigationRailKeepsAllFiveTabsReachableWithFullTouchTargets() {
        val root = renderBox(widthDp = 960, heightDp = 400) {
            CarShellHost(
                state = designPreviewState().copy(selectedTab = AppTab.chat),
                appearance = defaultAppearancePreferences(jituo = true),
                jituo = true,
            )
        }
        val all = descendants(root)
        val orderedTabs = assertAllRailTabsFit(all, minTop = 0f, maxBottom = 400f)
        val platformBounds = orderedTabs.last()
        assertTrue("Platform tab touch target must be >= 48dp (${platformBounds.height})", platformBounds.height >= 48f)
        assertTrue("Platform tab bottom (${platformBounds.bottom}) must stay within 400dp", platformBounds.bottom <= 400f)
        // Confirm car mode still widens inter-tab pitch relative to standard 56dp + 4dp = 60dp spacing.
        val pitch = orderedTabs[1].top - orderedTabs[0].top
        assertTrue("Car rail pitch ($pitch) must exceed default 60dp spacing", pitch > 60f)
    }

    @Test fun carNavigationRailWithSystemInsetsAdaptsToUsableHeight() {
        var systemTop = -1
        var rootSnapshot: NodeSnapshot? = null
        paparazzi.snapshot {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopStart) {
                Box(Modifier.size(960.dp, 448.dp)) {
                    SnapshotWindowInsets(
                        landscape = true,
                        onInsets = { top, _ -> systemTop = top },
                        onLayout = { rootSnapshot = captureNode(it) },
                    ) {
                        CarShellHost(
                            state = designPreviewState().copy(selectedTab = AppTab.chat),
                            appearance = defaultAppearancePreferences(jituo = true),
                            jituo = true,
                        )
                    }
                }
            }
        }
        assertEquals("Simulated status bar inset must apply", 24, systemTop)
        val all = descendants(requireNotNull(rootSnapshot))
        // 448dp window minus 24dp status bar and 24dp navigation bar leaves a 400dp usable rail area [24, 424].
        assertAllRailTabsFit(all, minTop = 24f, maxBottom = 424f)
    }

    @Test fun tallCarShellShowsWidenedRailSpacingAndSingleRowChatHeader() {
        val root = renderBox(widthDp = 1280, heightDp = 720) {
            CarShellHost(
                state = designPreviewState().copy(selectedTab = AppTab.chat),
                appearance = defaultAppearancePreferences(jituo = true),
                jituo = true,
            )
        }
        val all = descendants(root)
        val orderedTabs = assertAllRailTabsFit(all, minTop = 0f, maxBottom = 720f)
        val pitch = orderedTabs[1].top - orderedTabs[0].top
        assertTrue("Tall car rail pitch ($pitch) should include full 8dp vertical padding", pitch >= 72f)

        val refresh = clickableWithText(all, "刷新").boundsInRoot
        val appearance = clickableWithText(all, "外观").boundsInRoot
        val settings = clickableWithText(all, "设置").boundsInRoot
        assertTrue("Refresh button must keep >= 48dp touch height", refresh.height >= 48f)
        assertTrue("Appearance button must keep >= 48dp touch height", appearance.height >= 48f)
        assertTrue("Settings button must keep >= 48dp touch height", settings.height >= 48f)
        assertTrue("Car header actions must sit on a single row", abs(refresh.top - appearance.top) < 4f)
        assertTrue("Car header actions must sit on a single row", abs(appearance.top - settings.top) < 4f)
    }

    @Composable
    private fun CarShellHost(state: AppState, appearance: AppearancePreferences, jituo: Boolean) {
        val scope = rememberCoroutineScope()
        val viewModelOwner = remember {
            object : ViewModelStoreOwner {
                override val viewModelStore = ViewModelStore()
            }
        }
        DisposableEffect(viewModelOwner) { onDispose { viewModelOwner.viewModelStore.clear() } }
        val appStore = remember {
            AppStore(
                credentials = object : CredentialStore {
                    override suspend fun read(): ServerCredentials? = null
                    override suspend fun save(credentials: ServerCredentials) {}
                    override suspend fun clear() {}
                },
                appearanceRepository = object : AppearanceRepository {
                    override val preferences = flowOf(appearance)
                    override suspend fun save(value: AppearancePreferences) {}
                },
                serviceFactory = { _, _ -> error("Offline UI layout test") },
                snapshots = object : StateSnapshotStore {
                    override suspend fun read(credentials: ServerCredentials): StateSnapshot? = null
                    override suspend fun save(credentials: ServerCredentials, value: StateSnapshot) {}
                    override suspend fun clear(credentials: ServerCredentials) {}
                },
                scope = scope,
                autoRestore = false,
                defaultAppearance = appearance,
            ).apply { enterDemoMode() }
        }
        HappyClawTheme(appearance) {
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides viewModelOwner,
                LocalChatAppearance provides appearance,
                LocalInspectionMode provides true,
                LocalVisualTime provides Instant.parse("2026-12-05T11:32:00Z").toEpochMilli(),
            ) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    MainShell(
                        model = remember { AppViewModel(appStore) },
                        state = state,
                        appearance = appearance,
                        scan = {},
                        jituo = jituo,
                    )
                }
            }
        }
    }

    private data class NodeSnapshot(
        val texts: List<String>,
        val contentDescriptions: List<String>,
        val role: Role?,
        val hasClick: Boolean,
        val hasEditableText: Boolean,
        val verticalScrollMax: Float?,
        val boundsInRoot: Rect,
        val children: List<NodeSnapshot>,
    )

    private fun captureNode(node: SemanticsNode): NodeSnapshot = NodeSnapshot(
        texts = node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty(),
        contentDescriptions = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty(),
        role = node.config.getOrNull(SemanticsProperties.Role),
        hasClick = node.config.contains(SemanticsActions.OnClick),
        hasEditableText = node.config.contains(SemanticsProperties.EditableText),
        verticalScrollMax = if (node.config.contains(SemanticsProperties.VerticalScrollAxisRange)) {
            node.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
        } else {
            null
        },
        boundsInRoot = node.boundsInRoot,
        children = node.children.map(::captureNode),
    )

    private fun renderBox(widthDp: Int, heightDp: Int, content: @Composable () -> Unit): NodeSnapshot {
        var rootSnapshot: NodeSnapshot? = null
        paparazzi.snapshot {
            val view = LocalView.current
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopStart) {
                Box(
                    Modifier.size(widthDp.dp, heightDp.dp).onGloballyPositioned {
                        rootSnapshot = captureNode((view as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
                    },
                ) {
                    content()
                }
            }
        }
        return requireNotNull(rootSnapshot)
    }

    private fun assertAllRailTabsFit(all: List<NodeSnapshot>, minTop: Float, maxBottom: Float): List<Rect> {
        val tabs = all.filter { it.role == Role.Tab && it.hasClick }
        assertEquals("NavigationRail must render all 5 tabs", 5, tabs.size)
        val expectedLabels = listOf("对话", "工作区", "智能体", "自动化", "平台")
        val ordered = expectedLabels.map { label ->
            val bounds = tabs.single { containsText(it, label) }.boundsInRoot
            assertTrue("$label top (${bounds.top}) must be >= $minTop", bounds.top >= minTop - 0.5f)
            assertTrue("$label bottom (${bounds.bottom}) must be <= $maxBottom", bounds.bottom <= maxBottom + 0.5f)
            assertTrue("$label height (${bounds.height}) must be >= 48dp", bounds.height >= 48f)
            bounds
        }
        for (i in 0 until ordered.lastIndex) {
            assertTrue(
                "Rail tab ${expectedLabels[i]} (${ordered[i].bottom}) must not overlap ${expectedLabels[i + 1]} (${ordered[i + 1].top})",
                ordered[i].bottom <= ordered[i + 1].top + 0.5f,
            )
        }
        return ordered
    }

    private fun assertInsideViewport(name: String, bounds: Rect, viewport: Rect) {
        assertTrue("$name must have positive size ($bounds)", bounds.width > 0f && bounds.height > 0f)
        assertTrue("$name left (${bounds.left}) outside viewport", bounds.left >= viewport.left - 0.5f)
        assertTrue("$name top (${bounds.top}) outside viewport", bounds.top >= viewport.top - 0.5f)
        assertTrue("$name right (${bounds.right}) outside viewport (${viewport.right})", bounds.right <= viewport.right + 0.5f)
        assertTrue("$name bottom (${bounds.bottom}) outside viewport (${viewport.bottom})", bounds.bottom <= viewport.bottom + 0.5f)
    }

    private fun descendants(node: NodeSnapshot): List<NodeSnapshot> =
        listOf(node) + node.children.flatMap(::descendants)

    private fun hasText(node: NodeSnapshot, text: String): Boolean =
        text in node.texts

    private fun containsText(node: NodeSnapshot, text: String): Boolean =
        hasText(node, text) || node.children.any { containsText(it, text) }

    private fun clickableWithText(nodes: List<NodeSnapshot>, text: String): NodeSnapshot =
        nodes.last { it.hasClick && containsText(it, text) }

    private fun textBounds(nodes: List<NodeSnapshot>, text: String): Rect =
        nodes.first { hasText(it, text) }.boundsInRoot

    private fun hasDescription(node: NodeSnapshot, description: String): Boolean =
        description in node.contentDescriptions

    private fun containsDescription(node: NodeSnapshot, description: String): Boolean =
        hasDescription(node, description) || node.children.any { containsDescription(it, description) }

    private fun clickableWithDescription(nodes: List<NodeSnapshot>, description: String): NodeSnapshot =
        nodes.last { it.hasClick && containsDescription(it, description) }
}
