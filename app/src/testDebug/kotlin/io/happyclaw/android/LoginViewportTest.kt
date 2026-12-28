package io.happyclaw.android

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawColorTokens
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.HappyClawAppearanceMode
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class LoginViewportTest(private val scenario: Scenario) {
    enum class Scenario(
        val width: Int, val height: Int, val split: Boolean, val dark: Boolean = false,
        val car: Boolean = false, val dpi: Int = 160, val ime: Int = 0,
    ) {
        Zeekr(1280, 720, true, car = true, dpi = 213),
        ZeekrDark(1280, 720, true, dark = true, car = true, dpi = 213),
        Scanner(1280, 720, true, dpi = 213),
        Keyboard(1280, 720, true, car = true, dpi = 213, ime = 400),
        Phone(393, 873, false),
        PhoneDark(393, 873, false, dark = true),
        // Landscape cutout takes 32 px and the two system bars take 48 px at mdpi.
        Threshold(872, 768, true),
        Narrow(871, 768, false),
        Tall(872, 769, false),
    }

    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = scenario.width, screenHeight = scenario.height,
            orientation = if (scenario.width > scenario.height) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            density = if (scenario.dpi == 213) Density.TV else Density.MEDIUM,
            xdpi = scenario.dpi, ydpi = scenario.dpi, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar", showSystemUi = false, maxPercentDifference = 0.0,
    )

    @Test fun loginControlsFitTheInitialViewport() {
        // Layoutlib runs in system day mode even when Compose explicitly previews a dark palette.
        val startup = HappyClawColorTokens.resolve(AppearancePreferences().colorScheme, isDark = BuildConfig.JITUO)
        assertEquals(startup.canvas.toArgb(), paparazzi.context.getColor(R.color.startup_window_background))
        val mode = if (scenario.dark) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.light
        var density = 0f
        var checked = false
        var requestedMode: HappyClawAppearanceMode? = null
        paparazzi.snapshot {
            density = LocalDensity.current.density
            SnapshotWindowInsets(landscape = scenario.width > scenario.height, imeBottom = scenario.ime, onLayout = { root ->
                val nodes = descendants(root)
                val pane = nodes.single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
                // Ignore the first pass before Android dispatches the synthetic insets.
                if (pane.boundsInRoot.bottom == (scenario.height - maxOf(24, scenario.ime)).toFloat()) {
                    checkControls(nodes, pane)
                    val shortcuts = nodes.filter { node ->
                        node.config.getOrNull(SemanticsProperties.ContentDescription)?.any {
                            it == "切换到日间模式" || it == "切换到夜间模式"
                        } == true
                    }
                    assertEquals(if (scenario.car) 1 else 0, shortcuts.size)
                    if (scenario.car && !checked) {
                        val icon = shortcuts.single()
                        assertEquals(if (scenario.dark) "切换到日间模式" else "切换到夜间模式",
                            icon.config[SemanticsProperties.ContentDescription].single())
                        val button = generateSequence(icon) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                        assertTrue(button.boundsInRoot.width > 0 && button.boundsInRoot.height > 0)
                        assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
                        assertEquals(if (scenario.dark) HappyClawAppearanceMode.light else HappyClawAppearanceMode.dark, requestedMode)
                    }
                    checked = true
                }
            }) {
                HappyClawTheme(AppearancePreferences(appearanceMode = mode), carMode = scenario.car) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Box(Modifier.fillMaxSize().windowInsetsPadding(appSystemInsets).imePadding()) {
                            LoginContent(AppState(), {}, {}, { _, _, _ -> }, {}, {}, {}, canScanQr = !scenario.car,
                                onModeChange = { requestedMode = it })
                        }
                    }
                }
            }
        }
        assertEquals(scenario.dpi / 160f, density, .001f)
        assertTrue("Expected layout with system bars and IME applied", checked)
    }

    private fun checkControls(nodes: List<SemanticsNode>, pane: SemanticsNode) {
        fun text(label: String) = nodes.single { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
        }
        fun button(label: String) = generateSequence(text(label)) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
        val title = text(if (scenario.car) "小氪助手" else "HappyClaw")
        val fields = nodes.filter { it.config.contains(SemanticsProperties.EditableText) }.sortedBy { it.positionInRoot.y }
        val labels = listOf("服务器地址", "用户名", "密码").map { text(it) }
        assertEquals(labels.size, fields.size)
        val login = button("连接并登录")
        val pair = button("扫码配对或切换服务器")
        val demo = button("体验全功能 Demo（无需服务器）")
        if (scenario.car) assertEquals(pair.id, button("本机仅支持粘贴配对链接").id)
        assertTrue(login.config.contains(SemanticsProperties.Disabled))
        assertFalse(pair.config.contains(SemanticsProperties.Disabled))
        assertFalse(demo.config.contains(SemanticsProperties.Disabled))
        val scroll = pane.config[SemanticsProperties.VerticalScrollAxisRange]
        assertEquals(0f, scroll.value(), 0f)
        if (scenario.ime > 0) {
            assertTrue("The form remains scrollable above the keyboard", scroll.maxValue() > 0f)
            return
        }
        assertEquals("No scrolling needed", 0f, scroll.maxValue(), 0f)
        val viewport = pane.boundsInRoot
        for (control in fields + labels + listOf(title, login, pair, demo)) {
            val bounds = control.boundsInRoot
            assertTrue(bounds.width > 0 && bounds.height > 0)
            assertEquals("Clipped width", control.size.width.toFloat(), bounds.width, 1f)
            assertEquals("Clipped height", control.size.height.toFloat(), bounds.height, 1f)
            assertTrue(bounds.left >= viewport.left && bounds.right <= viewport.right)
            assertTrue(bounds.top >= viewport.top && bounds.bottom <= viewport.bottom)
        }
        fun ordered(controls: List<SemanticsNode>) = controls.zipWithNext().all { (a, b) -> a.boundsInRoot.bottom <= b.boundsInRoot.top }
        if (scenario.split) {
            val shortcuts = listOf(title, pair, demo)
            val form = fields + login
            assertTrue(ordered(shortcuts) && ordered(form))
            assertTrue(shortcuts.maxOf { it.boundsInRoot.right } < form.minOf { it.boundsInRoot.left })
        } else {
            assertTrue(ordered(listOf(title) + fields + listOf(login, pair, demo)))
        }
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun cases(): List<Array<Any>> = Scenario.entries.map { arrayOf<Any>(it) }
    }
}
