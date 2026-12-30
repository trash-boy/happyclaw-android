package io.happyclaw.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.android.resources.Density
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.HappyClawFixtures
import io.happyclaw.kit.MarkdownAsset
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class MarkdownImageSnapshotTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(screenWidth = 393, screenHeight = 700, softButtons = false,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, locale = "zh"),
        theme = "android:style/Theme.Material.Light.NoActionBar", maxPercentDifference = 0.01)

    private val source = "output/zeekr-parking-example/A.jpg"
    private val message get() = HappyClawFixtures.initialMessages.first { it.isFromMe }.copy(
        chatJid = "web:main#agent:wt-1", timestamp = "2026-12-06T12:00:00Z", content = "停车位置如下：\n\n![停车俯视图]($source)\n\n[查看照片B](output/zeekr-parking-example/B.jpg)")

    private fun image(): LoadedMarkdownImage {
        val bitmap = Bitmap.createBitmap(1460, 1280, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(222, 229, 225))
        val paint = Paint().apply { color = Color.WHITE; strokeWidth = 12f; style = Paint.Style.STROKE }
        for (x in listOf(100f, 520f, 940f)) canvas.drawRect(x, 130f, x + 360f, 1100f, paint)
        paint.style = Paint.Style.FILL; paint.color = Color.rgb(57, 96, 82)
        canvas.drawRoundRect(575f, 300f, 820f, 940f, 45f, 45f, paint)
        return LoadedMarkdownImage(bitmap.asImageBitmap(), byteArrayOf(1))
    }
    private fun view(loader: MarkdownImageLoader) = ComposeView(paparazzi.context).apply { setContent {
        HappyClawTheme(AppearancePreferences()) {
            CompositionLocalProvider(LocalMarkdownMedia provides MarkdownMediaScope(message.chatJid, loader),
                LocalVisualTime provides java.time.Instant.parse("2026-12-06T12:01:00Z").toEpochMilli()) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.padding(16.dp)) { MessageSurface(message) { ChatMarkdown(message.content) } }
                }
            }
        }
    } }
    private class FakeLoader(private val image: LoadedMarkdownImage? = null) : MarkdownImageLoader {
        var calls = 0
        val requested = mutableListOf<MarkdownAsset>()
        override fun cached(asset: MarkdownAsset): LoadedMarkdownImage? {
            requested += asset
            return image
        }
        override suspend fun load(asset: MarkdownAsset, retry: Boolean): LoadedMarkdownImage {
            calls++
            assertEquals(requested.single(), asset)
            return image ?: error("Not found")
        }
        override suspend fun bytes(asset: MarkdownAsset) = byteArrayOf(1)
    }
    @Test fun messageWithLoadedWorkspaceImage() {
        val loader = FakeLoader(image())
        val view = view(loader)
        snapshot(view) {
            assertTrue(nodes(view).any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("停车俯视图") == true })
        }
        assertEquals(MarkdownAsset.Workspace("web:main", "wt-1", source), loader.requested.single())
        assertEquals("A warm image must never enter the loading coroutine", 0, loader.calls)
    }
    @Test fun messageWithFailedWorkspaceImage() {
        val loader = FakeLoader()
        val view = view(loader)
        snapshot(view) {
            assertTrue(nodes(view).any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "停车俯视图" } == true })
            assertTrue(nodes(view).any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("图片加载失败") == true })
            assertTrue(nodes(view).any { node -> node.config.contains(SemanticsActions.OnClick) &&
                (listOf(node) + node.children).any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "重试" } == true } })
        }
        assertEquals(1, loader.calls)
    }
    private fun snapshot(view: ComposeView, check: () -> Unit) {
        var checked = false
        val root = object : android.widget.FrameLayout(paparazzi.context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                check(); checked = true
            }
        }
        root.addView(view)
        paparazzi.snapshot(root)
        assertTrue(checked)
    }

    private fun nodes(view: ComposeView): List<SemanticsNode> {
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        return walk((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
    }
}
