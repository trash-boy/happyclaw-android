package io.happyclaw.android

import android.graphics.Bitmap
import android.graphics.Canvas
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import com.android.resources.Density
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.kit.MarkdownAsset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

class MarkdownImageUiTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(screenWidth = 393, screenHeight = 700, softButtons = false,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, locale = "zh"),
        theme = "android:style/Theme.Material.Light.NoActionBar", snapshotHandler = HtmlReportWriter())

    @Test fun failedInlineImageRetriesAndRecovers() {
        val image = LoadedMarkdownImage(Bitmap.createBitmap(1460, 1280, Bitmap.Config.ARGB_8888).asImageBitmap(), byteArrayOf(1))
        var calls = 0
        val loader = object : MarkdownImageLoader {
            override suspend fun load(asset: MarkdownAsset, retry: Boolean): LoadedMarkdownImage {
                assertEquals(MarkdownAsset.Workspace("web:main", "wt", "out/a.jpg"), asset)
                calls++
                if (!retry) error("Not found")
                return image
            }
            override suspend fun bytes(asset: MarkdownAsset) = byteArrayOf(1)
        }
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme(AppearancePreferences()) {
                CompositionLocalProvider(LocalMarkdownMedia provides MarkdownMediaScope("web:main#agent:wt", loader)) {
                    Surface(Modifier.fillMaxSize()) { Column { ChatMarkdown("前面的文字 ![测试图片](./out/a.jpg) 后面的文字") } }
                }
            }
        } }
        var checks = 0
        val root = object : android.widget.FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                when (frame++) {
                    5 -> {
                        val all = nodes(view)
                        assertTrue(all.any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "测试图片" } == true })
                        val retry = all.last { node -> node.config.contains(SemanticsActions.OnClick) &&
                            (listOf(node) + node.children).any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "重试" } == true } }
                        assertTrue(retry.config[SemanticsActions.OnClick].action!!.invoke())
                        checks++
                    }
                    15 -> {
                        assertTrue(nodes(view).any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("测试图片") == true })
                        assertFalse(nodes(view).any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "重试" } == true })
                        assertEquals(2, calls)
                        checks++
                    }
                }
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = 700, fps = 30)
        assertEquals(2, checks)
    }

    @Test fun largePhotosAreDownsampledCachedAndPartitioned() = runBlocking {
        val namespace = "test-${UUID.randomUUID()}"
        val otherNamespace = "test-${UUID.randomUUID()}"
        val original = Bitmap.createBitmap(4096, 3072, Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        original.compress(Bitmap.CompressFormat.PNG, 100, output)
        original.recycle()
        val raw = output.toByteArray()
        var requests = 0
        val fetch: suspend (MarkdownAsset) -> ByteArray = { requests++; raw }
        val asset = MarkdownAsset.Workspace("web:main", "wt", "out/a.png")
        try {
            val first = CachedMarkdownImageLoader(paparazzi.context, namespace, fetch)
            val loaded = first.load(asset, false)
            assertTrue(loaded.bitmap.width <= 2048 && loaded.bitmap.height <= 2048)
            assertTrue(loaded.bitmap.width.toLong() * loaded.bitmap.height <= 4_000_000)
            assertSame(loaded, first.cached(asset))
            assertSame(loaded, first.load(asset, false))
            assertEquals(1, requests)
            first.clearMemory()
            assertTrue(first.cached(asset) == null)
            assertArrayEquals(raw, first.bytes(asset))
            assertEquals(1, requests)
            val second = CachedMarkdownImageLoader(paparazzi.context, namespace, fetch)
            assertArrayEquals(raw, second.bytes(asset))
            assertEquals(1, requests)
            val other = CachedMarkdownImageLoader(paparazzi.context, otherNamespace, fetch)
            other.bytes(asset)
            assertEquals(2, requests)
            second.load(asset, true)
            assertEquals(3, requests)
        } finally {
            File(paparazzi.context.cacheDir, "markdown-images/$namespace").deleteRecursively()
            File(paparazzi.context.cacheDir, "markdown-images/$otherNamespace").deleteRecursively()
        }
    }
    private fun nodes(view: ComposeView): List<SemanticsNode> {
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        return walk((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
    }
}
