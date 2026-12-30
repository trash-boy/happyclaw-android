package io.happyclaw.android

import android.graphics.Bitmap
import android.graphics.Canvas
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.happyclaw.domain.HappyClawAppearanceMode
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import com.android.resources.Density
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.kit.MarkdownAsset
import io.happyclaw.kit.cjkFriendlyMarkdown
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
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

    private fun frames(view: ComposeView, check: () -> Unit) {
        val root = object : android.widget.FrameLayout(paparazzi.context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                check()
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = 600, fps = 30)
    }

    @Test fun cachedImageNeverShowsPlaceholderWhenRowIsReused() {
        val image = LoadedMarkdownImage(Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).asImageBitmap(), byteArrayOf(1))
        val requests = mutableListOf<MarkdownAsset>()
        val loader = object : MarkdownImageLoader {
            override fun cached(asset: MarkdownAsset) = image.also { requests += asset }
            override suspend fun load(asset: MarkdownAsset, retry: Boolean) = throw AssertionError("Cache hit reloaded")
            override suspend fun bytes(asset: MarkdownAsset) = error("Unexpected file")
        }
        val row = mutableStateOf(0)
        val view = ComposeView(paparazzi.context).apply { setContent {
            HappyClawTheme {
                CompositionLocalProvider(LocalMarkdownMedia provides MarkdownMediaScope("web:main#agent:wt", loader)) {
                    key(row.value) { MarkdownImage("out/a.jpg", "缓存图") }
                }
            }
        } }
        var seen = 0
        frames(view) {
            val all = nodes(view)
            assertTrue(all.any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("缓存图") == true })
            assertFalse(all.any { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) })
            if (++seen == 2) row.value++
        }
        assertTrue(seen > 2)
        assertEquals(List(2) { MarkdownAsset.Workspace("web:main", "wt", "out/a.jpg") }, requests)
    }

    @Test fun recycledRowUsesPreparedBodyAndSessionChangeDropsIt() {
        val body = "请**（确认）**继续"
        val prepared = io.happyclaw.kit.cjkFriendlyMarkdown(body)
        val first = ChatMarkdownCache().apply { put(body, prepared) }
        val second = ChatMarkdownCache()
        val cache = mutableStateOf(first)
        val row = mutableStateOf(0)
        val view = ComposeView(paparazzi.context).apply { setContent {
            CompositionLocalProvider(LocalChatMarkdownCache provides cache.value) {
                key(row.value) { androidx.compose.material3.Text(rememberChatMarkdown(body)) }
            }
        } }
        var checks = 0
        frames(view) {
            val text = nodes(view).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.single().text
            when (checks) {
                0 -> { assertEquals(prepared, text); row.value++; checks++ }
                1 -> if (first.hitCount() >= 2) { assertEquals(prepared, text); cache.value = second; checks++ }
                2 -> if (second.putCount() > 0 && text == prepared) checks++
            }
        }
        assertEquals(3, checks)
        assertEquals(1, first.putCount())
        assertEquals(1, second.putCount())
        assertEquals(prepared, second.get(body))
    }

    @Test fun streamingShowsEveryAppendWhileParsingIsPausedAndReusesFinalPartial() {
        val dispatcher = StandardTestDispatcher()
        val cache = ChatMarkdownCache()
        val prefix = "请**（确认）**继续"
        val revisions = listOf("\n* 第一项", "\n* 第二项**（重点）**内容", "\n```kt\nval x = 2 * 3\n```")
            .runningFold(prefix, String::plus)
        val partial = mutableStateOf(prefix)
        val visible = mutableStateOf(true)
        var appliedSource: String? = null
        val view = ComposeView(paparazzi.context).apply { setContent {
            CompositionLocalProvider(LocalChatMarkdownCache provides cache) {
                androidx.compose.foundation.lazy.LazyColumn {
                    if (visible.value) item(key = "streaming") {
                        val source = partial.value
                        androidx.compose.material3.Text(rememberChatMarkdown(source, dispatcher))
                        // Layoutlib can draw twice before the next recomposition is applied.
                        androidx.compose.runtime.SideEffect { appliedSource = source }
                    }
                }
            }
        } }
        val first = cjkFriendlyMarkdown(prefix)
        val last = cjkFriendlyMarkdown(revisions.last())
        var stage = 0
        frames(view) {
            val shown = nodes(view).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.singleOrNull()?.text
            when (stage) {
                0 -> {
                    dispatcher.scheduler.runCurrent()
                    if (shown == first) { partial.value = revisions[1]; stage++ }
                }
                in 1..revisions.lastIndex -> if (appliedSource == revisions[stage]) {
                    // Hold all new jobs until every append has been rendered, including the code fence.
                    assertEquals(revisions[stage], shown)
                    if (++stage < revisions.size) partial.value = revisions[stage]
                }
                revisions.size -> {
                    dispatcher.scheduler.runCurrent()
                    if (shown == last) { visible.value = false; stage++ }
                }
                revisions.size + 1 -> if (shown == null) { visible.value = true; stage++ }
                revisions.size + 2 -> if (shown != null) { assertEquals(last, shown); stage++ }
            }
        }
        assertEquals(revisions.size + 3, stage)
        assertEquals(2, cache.putCount())
        assertEquals(1, cache.hitCount())
        assertEquals(setOf(prefix, revisions.last()), cache.snapshot().keys)
    }

    @Test fun oversizedBodyCannotEvictPreparedRowsAndExactLimitFits() {
        val cache = ChatMarkdownCache()
        val body = "请**（确认）**继续"
        val prepared = cjkFriendlyMarkdown(body)
        cache.putIfFits(body, prepared)
        val large = "*a".repeat(cache.maxSize() / 4)
        cache.putIfFits(large, large)
        assertEquals(prepared, cache.get(body))
        assertEquals(0, cache.evictionCount())
        assertEquals(1, cache.putCount())
        val exact = large.dropLast(1)
        cache.putIfFits(exact, large)
        assertEquals(cache.maxSize(), cache.size())
        assertEquals(large, cache.get(exact))
    }

    @Test fun zoomActionSwitchesToResetAndBack() {
        val image = Bitmap.createBitmap(100, 50, Bitmap.Config.ARGB_8888).asImageBitmap()
        val view = ComposeView(paparazzi.context).apply { setContent { HappyClawTheme { ZoomableMarkdownImage(image) } } }
        val labels = listOf("放大图片", "还原图片", "放大图片")
        var checks = 0
        frames(view) {
            val zoom = nodes(view).single { it.config.getOrNull(SemanticsProperties.TestTag) == "markdown.image.viewer" }
                .config[SemanticsActions.OnClick]
            if (checks < labels.size && zoom.label == labels[checks]) {
                if (++checks < labels.size) assertTrue(zoom.action!!.invoke())
            }
        }
        assertEquals(labels.size, checks)
    }

    @Test fun darkLargeFontPreviewShowsLimitAndKeepsDismissVisible() {
        val preview = decodeWorkspaceText(ByteArray(WORKSPACE_PREVIEW_BYTES + 1) { 65 })
        val view = ComposeView(paparazzi.context).apply { setContent {
            CompositionLocalProvider(LocalDensity provides androidx.compose.ui.unit.Density(1f, 2f)) {
                HappyClawTheme(AppearancePreferences(appearanceMode = HappyClawAppearanceMode.dark), carMode = BuildConfig.JITUO) {
                    // The ComposeView root has exact screen constraints. Give the preview a short child viewport.
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxWidth().height(320.dp)) {
                            WorkspacePreviewContent("a.txt", preview, false, {}, {}, {})
                        }
                    }
                }
            }
        } }
        var checked = false
        frames(view) {
            val all = nodes(view)
            val texts = all.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
            assertTrue(texts.any { it.text.contains("预览已截断") && it.text.contains("256") })
            assertTrue(texts.size < preview.blocks.size)
            val dismiss = all.single { it.config.getOrNull(SemanticsProperties.TestTag) == "workspace.preview.dismiss" }
            assertTrue(dismiss.boundsInRoot.height > 0f && dismiss.boundsInRoot.bottom <= 320f)
            checked = true
        }
        assertTrue(checked)
    }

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
