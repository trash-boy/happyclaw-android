package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density as ComposeDensity
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.HappyClawAppearanceMode
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class JituoUpdateUiTest(private val width: Int, private val height: Int, private val dark: Boolean) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}x{1} dark={2}")
        fun cases() = listOf(arrayOf<Any>(1280, 720, true), arrayOf<Any>(640, 280, false), arrayOf<Any>(320, 620, true))
    }

    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = width, screenHeight = height, density = Density.MEDIUM,
            orientation = if (width > height) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar", snapshotHandler = HtmlReportWriter(),
    )

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun SemanticsNode.text() = config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text

    private fun assertAction(nodes: List<SemanticsNode>, tag: String, label: String) {
        val button = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
        assertTrue(button.config.contains(SemanticsActions.OnClick))
        assertTrue(descendants(button).any { it.text() == label })
    }

    private fun render(content: @Composable () -> Unit, verify: (List<SemanticsNode>) -> Unit) {
        val mode = if (dark) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.light
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(AppearancePreferences(appearanceMode = mode), carMode = true) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content() }
                }
            }
        }
        var checked = false
        val root = object : FrameLayout(paparazzi.context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                val owner = (view.getChildAt(0) as ViewRootForTest).semanticsOwner
                verify(descendants(owner.unmergedRootSemanticsNode))
                checked = true
            }
        }
        root.addView(view)
        paparazzi.snapshot(root)
        assertTrue(checked)
    }

    @Test fun longNotesScrollWhileBothLargeActionsRemainVisible() {
        val notes = "修复连接问题，优化车机布局。\n".repeat(48)
        val url = HttpUrl.Builder().scheme("https").host("localhost").build().toString()
        val manifest = JituoManifest(42, "4.2", url, "a".repeat(64), notes)
        render({ UpdatePrompt(manifest, {}, {}) }) { nodes ->
            val labels = nodes.mapNotNull { it.text() }
            assertTrue(labels.containsAll(listOf("发现新版本", "版本 4.2（42）", notes, "立即更新", "稍后再说")))
            assertTrue(nodes.any { (it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.maxValue() ?: 0f) > 0f })
            val buttons = nodes.filter { it.config.contains(SemanticsActions.OnClick) }
            assertEquals(2, buttons.size)
            assertAction(nodes, "jituo_update_download", "立即更新")
            assertAction(nodes, "jituo_update_later", "稍后再说")
            for (button in buttons) {
                val bounds = button.boundsInRoot
                assertTrue(bounds.height >= 64 && bounds.width >= 100)
                assertTrue(bounds.left >= 0 && bounds.right <= width && bounds.top >= 0 && bounds.bottom <= height)
                val label = descendants(button).single { it.text() != null }
                assertTrue(label.boundsInRoot.width > 0 && label.boundsInRoot.height > 0)
            }
        }
    }

    @Test fun progressDisplaysPercentOrByteCountAndAllowsCancellation() {
        val progress = if (dark) UpdateState.Downloading(1024, 4096) else UpdateState.Downloading(1024, -1)
        render({ UpdateProgress(progress, {}) }) { nodes ->
            val labels = nodes.mapNotNull { it.text() }
            assertTrue(labels.containsAll(listOf("正在下载更新", if (dark) "已下载 25%" else "已下载 1 KB", "取消")))
            assertTrue(nodes.single { it.config.contains(SemanticsActions.OnClick) }.boundsInRoot.height >= 64)
            assertAction(nodes, "jituo_update_cancel", "取消")
        }
    }

    @Test fun denialWaitsForExplicitChoiceWithThreeVisibleCarSizedActions() = verifyDenialActions(1f)

    @Test fun denialActionsRemainVisibleAndClickableAtDoubleFontScale() = verifyDenialActions(2f)

    private fun verifyDenialActions(fontScale: Float) {
        val actions = mutableListOf<String>()
        val expected = listOf("重新授权", "浏览器下载", "稍后处理")
        render({
            val density = ComposeDensity(LocalDensity.current.density, fontScale)
            CompositionLocalProvider(LocalDensity provides density) {
                UpdateBlockedPrompt(InstallBlock.PermissionDenied, { actions += "重新授权" },
                    { actions += "浏览器下载" }, { actions += "稍后处理" })
            }
        }) { nodes ->
            assertTrue(nodes.any { it.text()?.contains("未获得安装权限") == true && it.boundsInRoot.height > 0 })
            val buttons = nodes.filter { it.config.contains(SemanticsActions.OnClick) }
            assertEquals(3, buttons.size)
            assertAction(nodes, "jituo_update_retry_permission", "重新授权")
            assertAction(nodes, "jituo_update_browser", "浏览器下载")
            assertAction(nodes, "jituo_update_postpone", "稍后处理")
            for (button in buttons) {
                val label = descendants(button).single { it.text() != null }
                assertTrue(label.boundsInRoot.width > 0 && label.boundsInRoot.height > 0)
                val bounds = button.boundsInRoot
                assertTrue(bounds.height >= 64 && bounds.width >= 100)
                assertTrue(bounds.left >= 0 && bounds.right <= width && bounds.top >= 0 && bounds.bottom <= height)
            }
            if (actions.isEmpty()) {
                for (label in expected) {
                    val button = buttons.single { descendants(it).any { node -> node.text() == label } }
                    assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
                    assertEquals(label, actions.last())
                }
            }
        }
        assertEquals(expected, actions)
    }

    @Test fun missingSettingsInstallerAndCacheShowSpecificRecoveryOptions() {
        val (reason, message) = when (width) {
            1280 -> InstallBlock.SettingsUnavailable to "无法打开安装权限设置"
            640 -> InstallBlock.InstallerUnavailable to "无法打开系统安装程序"
            else -> InstallBlock.CacheEvicted to "缓存的安装包已被清理"
        }
        render({ UpdateBlockedPrompt(reason, { fail() }, { fail() }, { fail() }) }) { nodes ->
            val labels = nodes.mapNotNull { it.text() }
            assertTrue(labels.any { message in it })
            assertTrue(labels.containsAll(listOf("浏览器下载", "稍后处理")))
            assertEquals(reason == InstallBlock.SettingsUnavailable, "重新授权" in labels)
        }
    }

    @get:Rule val temp = TemporaryFolder()

    private fun assertUpdateDiagnostics(nodes: List<SemanticsNode>, enabled: Boolean) {
        val version = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == "settings.version" }
        val expected = if (BuildConfig.JITUO) "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})" else BuildConfig.VERSION_NAME
        assertEquals(expected, version.text())
        val missing = BuildConfig.JITUO && !enabled
        val hints = nodes.filter { it.config.getOrNull(SemanticsProperties.TestTag) == "jituo_update_unconfigured" }
        assertEquals(if (missing) 1 else 0, hints.size)
        assertEquals(missing, nodes.any { it.text() == "本地构建未配置更新源" })
        if (missing) {
            val hint = hints.single()
            assertEquals("本地构建未配置更新源", hint.text())
            assertFalse(hint.config.contains(SemanticsActions.OnClick))
            val pane = nodes.single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
            val range = pane.config[SemanticsProperties.VerticalScrollAxisRange]
            for (node in listOf(version, hint)) {
                assertTrue(node.size.width > 0 && node.size.height > 0)
                assertTrue(node.positionInRoot.x >= 0 && node.positionInRoot.x + node.size.width <= width)
                assertTrue(node.positionInRoot.y + node.size.height <= pane.boundsInRoot.bottom + range.maxValue())
            }
        }
    }

    @Test fun accountUsesTheBuiltVariantsUpdateConfiguration() = runTest {
        // Use the same defaults as AppContainer. Intercept before DNS, even for a real release URL.
        val url = updateHttpsUrl(BuildConfig.JITUO_UPDATE_URL)
        val enabled = BuildConfig.JITUO && url != null
        var requests = 0
        val updates = JituoUpdates.create(temp.root, client = {
            assertTrue(enabled)
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                assertEquals(url, chain.request().url)
                requests++
                throw IOException("offline")
            }.build()
            JituoUpdateClient(ApkArchiveVerifier({ error("unexpected install") }, { error("unexpected APK") }), http)
        }, scope = { this })
        assertEquals(enabled, updates != null)
        updates?.state?.first { it == UpdateState.Idle }
        assertEquals(if (enabled) 1 else 0, requests)

        var clicked = false
        render({
            AccountContent(AppState(), {}, null, {}, {}, false, {}, checkUpdates = updates?.let { it::checkManually })
        }) { nodes ->
            assertUpdateDiagnostics(nodes, enabled)
            val checks = nodes.filter { it.config.getOrNull(SemanticsProperties.TestTag) == "jituo_update_check" }
            assertEquals(if (enabled) 1 else 0, checks.size)
            if (enabled && !clicked) {
                assertTrue(checks.single().config[SemanticsActions.OnClick].action!!.invoke())
                clicked = true
            }
        }
        assertEquals(enabled, clicked)
        if (updates != null) {
            assertEquals(UpdateState.Notice(R.string.car_update_check_failed), updates.state.first { it is UpdateState.Notice })
        }
        assertEquals(if (enabled) 2 else 0, requests)
    }

    @Test fun settingsOnlyOffersManualCheckWhenConfigured() {
        val enabled = width == 1280
        render({
            CompositionLocalProvider(LocalDensity provides ComposeDensity(LocalDensity.current.density, 2f)) {
                AccountContent(AppState(), {}, null, {}, {}, false, {}, checkUpdates = if (enabled) ({}) else null)
            }
        }) { nodes ->
            assertUpdateDiagnostics(nodes, enabled)
            val checks = nodes.filter { it.text() == "检查更新" }
            assertEquals(if (enabled) 1 else 0, checks.size)
            if (enabled) assertAction(nodes, "jituo_update_check", "检查更新")
            else assertFalse(nodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "jituo_update_check" })
            if (enabled) assertTrue(nodes.any { node ->
                node.config.contains(SemanticsActions.OnClick) && node.size.height >= 60 &&
                    descendants(node).any { it.text() == "检查更新" }
            })
        }
    }
}
