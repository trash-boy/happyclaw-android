package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.HappyClawAppearanceMode
import io.happyclaw.kit.ServerVersion
import io.happyclaw.kit.UserPublic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class AccountUiTest(private val scenario: Scenario) {
    enum class Scenario(val width: Int, val height: Int, val dark: Boolean) {
        Phone(320, 820, false), Tablet(1100, 800, true), Car(1280, 720, true), ShortLandscape(752, 360, false),
    }

    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = scenario.width, screenHeight = scenario.height,
            orientation = if (scenario.width > scenario.height) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        maxPercentDifference = 0.01,
    )

    @Test fun centeredSectionsConnectionAndPairing() {
        val server = "https://workspace.example.invalid/" + "long-path-".repeat(5)
        val state = when (scenario) {
            Scenario.Phone -> AppState(
                currentUser = UserPublic("1", "account-name", displayName = "  ", role = "member"),
                serverURL = server, wsConnected = true,
                platform = PlatformState(serverVersion = ServerVersion("1.2.3", "abcdef123")),
            )
            Scenario.Tablet -> AppState(isDemo = true, wsConnected = true, currentUser = UserPublic("2", "demo", "体验用户"))
            Scenario.Car -> AppState(currentUser = UserPublic("3", "driver"), serverURL = "https://car.example.invalid")
            Scenario.ShortLandscape -> AppState(
                serverURL = "  ", banner = AppMessage(R.string.scanner_failed),
                platform = PlatformState(serverVersion = ServerVersion(version = " ")),
            )
        }
        val mode = if (scenario.dark) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.light
        val car = scenario == Scenario.Car
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(AppearancePreferences(appearanceMode = mode)) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        AccountContent(
                            state = state, back = {}, scan = if (car) null else ({}), openPaste = {}, requestLogout = {},
                            carPreferBuiltIn = if (car) false else null, onPreferBuiltInChange = {},
                        )
                    }
                }
            }
        }
        var checked = false
        val root = object : FrameLayout(paparazzi.context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                val owner = (view.getChildAt(0) as ViewRootForTest).semanticsOwner
                val nodes = descendants(owner.unmergedRootSemanticsNode)
                val version = descendants(owner.rootSemanticsNode).single {
                    it.config.getOrNull(SemanticsProperties.TestTag) == "settings.version"
                }
                val expectedVersion = if (BuildConfig.JITUO) {
                    "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
                } else BuildConfig.VERSION_NAME
                assertEquals(listOf(expectedVersion), version.texts())
                val pane = nodes.single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
                assertEquals(minOf(width - 32, 720).toFloat(), pane.boundsInRoot.width, 1f)
                assertEquals(width / 2f, pane.boundsInRoot.center.x, 1f)
                val headings = nodes.filter { it.config.contains(SemanticsProperties.Heading) }
                assertEquals(listOf("账号信息", "服务器与连接", "配对与退出"), headings.flatMap { it.texts() })
                assertTrue(headings.zipWithNext().all { (a, b) -> a.positionInRoot.y + a.size.height < b.positionInRoot.y })

                val texts = nodes.flatMap { it.texts() }
                assertTrue(texts.containsAll(listOf("当前账号", "角色权限", "服务器地址", "连接模式", expectedVersion)))
                assertEquals(BuildConfig.JITUO, "本地构建未配置更新源" in texts)
                assertFalse("检查更新" in texts)
                assertEquals(!car, "扫码配对或切换服务器" in texts)
                assertEquals(car || scenario == Scenario.ShortLandscape, "粘贴配对链接" in texts)
                assertEquals(car, "优先使用内置录音转写" in texts)
                assertEquals(car, nodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "settings.preferBuiltIn" &&
                    it.config.contains(SemanticsProperties.ToggleableState) })
                assertEquals(car && BuildConfig.JITUO && !state.isDemo, nodes.any {
                    it.config.getOrNull(SemanticsProperties.TestTag) == "settings.autoSendAndSpeakVoice" &&
                        it.config.getOrNull(SemanticsProperties.ToggleableState) == androidx.compose.ui.state.ToggleableState.Off
                })
                assertEquals(state.isDemo, "Demo 体验模式" in texts)
                assertEquals(!state.isDemo, "真实服务器" in texts)
                assertEquals(!state.isDemo, "WebSocket" in texts)
                assertEquals(scenario == Scenario.Phone, "已连接" in texts)
                assertEquals(car || scenario == Scenario.ShortLandscape, "重连中" in texts)
                assertEquals(scenario == Scenario.Phone, "服务端版本" in texts)
                val exit = if (state.isDemo) "退出 Demo 并返回登录页" else "退出当前账号"
                assertTrue(nodes.any { node ->
                    node.config.contains(SemanticsActions.OnClick) && descendants(node).any { exit in it.texts() }
                })
                when (scenario) {
                    Scenario.Phone -> {
                        assertTrue(texts.containsAll(listOf("account-name", "member", "1.2.3 · abcdef1")))
                        val url = nodes.single { server in it.texts() }
                        val label = nodes.single { "服务器地址" in it.texts() }
                        assertTrue(url.boundsInRoot.left > label.boundsInRoot.right)
                        assertTrue(url.size.height > label.size.height)
                    }
                    Scenario.Tablet -> {
                        assertTrue("体验用户" in texts)
                        assertFalse("demo" in texts)
                        assertFalse("退出当前账号" in texts)
                    }
                    Scenario.Car -> assertTrue(nodes.any { it.config.contains(SemanticsProperties.ToggleableState) })
                    Scenario.ShortLandscape -> {
                        assertTrue("未登录" in texts)
                        assertEquals(2, texts.count { it == "未设置" })
                        assertTrue(pane.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0f)
                    }
                }
                checked = true
            }
        }
        root.addView(view)
        paparazzi.snapshot(root)
        assertTrue(checked)
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun SemanticsNode.texts(): List<String> = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun cases(): List<Array<Any>> = Scenario.entries.map { arrayOf<Any>(it) }
    }
}
