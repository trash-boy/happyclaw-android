package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.design.LocalCockpitColors
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.CockpitHandedness
import io.happyclaw.domain.HappyClawAppearanceMode
import io.happyclaw.kit.ChatMessage
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import app.cash.paparazzi.SnapshotVerifier
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import java.io.File
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * 16:10 cockpit viewport snapshot matrix (`1640×960` 3-pane, `1080×960` 2/3 split, `540×960` 1/3 split)
 * across day/night and 340dp software IME states.
 */
@RunWith(Parameterized::class)
class CockpitViewportSnapshotTest(private val viewport: Viewport) {
    data class Viewport(val width: Int, val dark: Boolean, val ime: Int) {
        override fun toString(): String =
            String.format(Locale.ROOT, "%dx%d-dark=%b-ime=%d", width, HEIGHT, dark, ime)
    }

    companion object {
        private const val HEIGHT = 960

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun cases(): List<Viewport> = listOf(1640, 1080, 540).flatMap { width ->
            listOf(false, true).flatMap { dark ->
                listOf(0, 340).map { ime -> Viewport(width, dark, ime) }
            }
        }
    }

    private val carGoldens = File(checkNotNull(System.getProperty("paparazzi.snapshot.dir")))
        .resolveSibling("snapshots-jituo")

    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = viewport.width,
            screenHeight = HEIGHT,
            orientation = if (viewport.width >= 840) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
            density = Density.MEDIUM,
            xdpi = 160,
            ydpi = 160,
            softButtons = false,
            locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        showSystemUi = false,
        snapshotHandler = if (java.lang.Boolean.getBoolean("paparazzi.test.verify")) {
            SnapshotVerifier(maxPercentDifference = 0.01, rootDirectory = carGoldens)
        } else {
            HtmlReportWriter(snapshotRootDirectory = carGoldens)
        },
    )

    private lateinit var originalZone: TimeZone

    @Before fun fixTimeZone() {
        originalZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
    }

    @After fun restoreTimeZone() = TimeZone.setDefault(originalZone)

    @Test fun cockpitChat() {
        val width = viewport.width
        val ime = viewport.ime
        val wide = width >= 840
        val draft = if (ime > 0) "驻车语音草稿保持校验" else null
        var status = -1
        var keyboard = -1
        var checked = false

        val view = ComposeView(paparazzi.context).apply {
            setContent {
                SnapshotWindowInsets(imeBottom = ime, landscape = wide, onInsets = { top, bottom ->
                    status = top
                    keyboard = bottom
                }) {
                    DesignPreview(PreviewScreen.ShellChat, dark = viewport.dark, previewDraft = draft, carMode = true)
                }
            }
        }
        val root = object : FrameLayout(paparazzi.context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                if (status != 24 || keyboard != ime) return
                val tree = (view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode
                assertEquals(width, tree.size.width)
                assertEquals(HEIGHT, tree.size.height)
                val nodes = descendants(tree)
                fun List<SemanticsNode>.byTag(tag: String) = single { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
                val timeline = nodes.byTag("chat.timeline").boundsInRoot
                val input = nodes.byTag("composer.input").boundsInRoot

                assertTrue("Timeline must sit above composer", timeline.bottom <= input.top + 1f)
                assertTrue("Composer must stay above IME", input.bottom <= HEIGHT - ime)

                val tabs = nodes.filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Tab }
                assertEquals(if (wide || ime == 0) 5 else 0, tabs.size)

                when (width) {
                    1640 -> {
                        val sidebar = nodes.byTag("chat.sidebar").boundsInRoot
                        val deck = nodes.byTag("chat.deck").boundsInRoot
                        assertTrue(sidebar.right <= timeline.left + 1f)
                        assertTrue(timeline.right <= deck.left + 1f)
                        assertTrue("Main stage must eliminate 720dp lock: ${timeline.width}", timeline.width >= 756f)
                    }
                    1080 -> {
                        val sidebar = nodes.byTag("chat.sidebar").boundsInRoot
                        assertTrue(sidebar.right <= timeline.left + 1f)
                        assertFalse(nodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "chat.deck" })
                        assertTrue(timeline.width >= 520f)
                    }
                    540 -> {
                        assertFalse(nodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "chat.sidebar" })
                        assertFalse(nodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "chat.deck" })
                    }
                }
                checked = true
            }
        }
        root.addView(view)
        paparazzi.snapshot(root)
        assertTrue("Expected inset frame to be verified", checked)
    }

    @Test fun drivingPad() {
        val right = viewport.width == 1080
        val preview = viewport.ime > 0
        val phase = if (preview) IntercomState.Preview("今天下班路上会下雨吗？", 2500) else IntercomState.Idle
        val chat = ChatSessionState(messages = listOf(
            ChatMessage("r", "s", "assistant", "助手", "**下午有小雨**，建议带伞。后续详细说明。", "2026-01-01", true),
            ChatMessage("u", "s", "u", "我", "后发的问题", "2026-01-02"),
        ))
        val mode = if (viewport.dark) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.light
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(AppearancePreferences(appearanceMode = mode), carMode = true) {
                    CompositionLocalProvider(
                        LocalCockpitHandedness provides if (right) CockpitHandedness.PassengerRight else CockpitHandedness.DriverLeft,
                        LocalDensity provides androidx.compose.ui.unit.Density(1f, if (viewport.dark && !preview) 2f else 1f),
                    ) {
                        Column(Modifier.fillMaxSize().background(LocalCockpitColors.current.canvas).padding(bottom = viewport.ime.dp)) {
                            if (phase is IntercomState.Preview) IntercomCancelBar(phase) {}
                            DrivingPadContent(chat, true, phase, null, false, false, {}, {}, {})
                        }
                    }
                }
            }
        }
        var checked = false
        val root = object : FrameLayout(paparazzi.context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                val nodes = descendants((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
                fun bounds(tag: String) = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == tag }.boundsInRoot
                val keys = listOf("talk", "briefing", "stop").map { bounds("chat.drivingPad.$it") }
                assertTrue(keys.all { it.height >= 88 && it.width >= 88 && it.bottom <= HEIGHT - viewport.ime })
                assertTrue(keys.zipWithNext().all { (a, b) -> a.bottom <= b.top })
                if (preview) assertTrue(bounds("chat.intercom.cancel").height >= 88)
                val card = bounds("chat.drivingPad.summary")
                when (viewport.width) {
                    1640 -> assertTrue(keys.first().right <= card.left)
                    1080 -> assertTrue(card.right <= keys.first().left)
                    540 -> assertTrue(keys.last().bottom <= card.top)
                }
                assertTrue(nodes.any { it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == "下午有小雨，建议带伞。" })
                checked = true
            }
        }
        root.addView(view)
        paparazzi.snapshot(root)
        assertTrue(checked)
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> =
        listOf(node) + node.children.flatMap(::descendants)
}
