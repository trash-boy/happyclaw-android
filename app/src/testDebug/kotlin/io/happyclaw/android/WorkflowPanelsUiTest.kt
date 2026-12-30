package io.happyclaw.android

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.HappyClawFixtures
import io.happyclaw.kit.FollowUpMode
import io.happyclaw.kit.ModelOptionItem
import io.happyclaw.kit.WorkspaceFileEntry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream

class WorkflowPanelsUiTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = 393,
            screenHeight = 873,
            softButtons = false,
            density = Density.MEDIUM,
            xdpi = 160,
            ydpi = 160,
            locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        snapshotHandler = HtmlReportWriter(),
    )

    @Test fun modelPickerShowsStructuredRowsStarButtonAndEffortChips() {
        val selectedEvents = mutableListOf<Triple<String?, String?, String?>>()
        val toggledFavorites = mutableListOf<ModelOptionItem>()
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                var model by remember { mutableStateOf(HappyClawFixtures.demoModelSelectionState) }
                var favorites by remember { mutableStateOf(emptyList<String>()) }
                HappyClawTheme(AppearancePreferences()) {
                    ModelPickerContent(
                        model = model,
                        favorites = favorites,
                        busy = false,
                        onSelectModel = { configId, name, effort ->
                            selectedEvents += Triple(configId, name, effort)
                            model = model.copy(
                                selectedModelConfigId = configId,
                                selectedModel = name,
                                selectedEffort = effort,
                            )
                        },
                        onToggleFavorite = { option ->
                            toggledFavorites += option
                            val key = favoriteModelKey(option)
                            favorites = if (key in favorites) favorites - key else listOf(key) + favorites
                        },
                        onDismiss = {},
                    )
                }
            }
        }
        var stage = 0
        frames(view, end = 1200) { frame ->
            when (stage) {
                0 -> if (frame >= 3) {
                    val all = nodes(view)
                    if (all.any { hasText(it, "Claude Opus 4.6") }) {
                        assertTrue(all.any { hasText(it, "Anthropic Official · 200k") })
                        assertFalse("Selected models must not rely on plain checkmark text", all.any { hasTextContaining(it, "✓") })
                        assertTrue(
                            "Selected state and OnClick must live on the same model row semantics node",
                            all.any {
                                it.config.getOrNull(SemanticsProperties.Selected) == true &&
                                    it.config.contains(SemanticsActions.OnClick) &&
                                    containsText(it, "Claude Opus 4.6")
                            },
                        )
                        assertTrue(
                            "Unselected model row must expose Selected=false alongside OnClick",
                            all.any {
                                it.config.getOrNull(SemanticsProperties.Selected) == false &&
                                    it.config.contains(SemanticsActions.OnClick) &&
                                    containsText(it, "Claude Sonnet 4.6")
                            },
                        )
                        assertTrue(all.any { it.config.getOrNull(SemanticsProperties.Selected) == true && it.config.contains(SemanticsActions.OnClick) && containsText(it, "high") })
                        assertFalse(all.any { it.config.getOrNull(SemanticsProperties.Selected) == true && it.config.contains(SemanticsActions.OnClick) && containsText(it, "medium") })
                        assertTrue(all.any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("收藏模型") == true })
                        clickText(view, "medium")
                        stage = 1
                    }
                }
                1 -> {
                    val all = nodes(view)
                    val switched = selectedEvents.lastOrNull() == Triple("conn-anthropic", "claude-opus-4-6", "medium") &&
                        all.any { it.config.getOrNull(SemanticsProperties.Selected) == true && it.config.contains(SemanticsActions.OnClick) && containsText(it, "medium") } &&
                        all.none { it.config.getOrNull(SemanticsProperties.Selected) == true && it.config.contains(SemanticsActions.OnClick) && containsText(it, "high") }
                    if (switched) {
                        clickContentDescription(view, "收藏模型")
                        stage = 2
                    }
                }
                2 -> {
                    if (toggledFavorites.size == 1 &&
                        nodes(view).any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("取消收藏") == true }
                    ) {
                        stage = 3
                    }
                }
            }
        }
        assertEquals("All bounded-frame model picker assertions must complete", 3, stage)
    }

    @Test fun modelPickerScrollsAndSelectsModelInConstrainedHeight() {
        val selectedEvents = mutableListOf<Triple<String?, String?, String?>>()
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                var model by remember { mutableStateOf(HappyClawFixtures.demoModelSelectionState) }
                HappyClawTheme(AppearancePreferences()) {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxWidth().height(160.dp)) {
                            ModelPickerContent(
                                model = model,
                                favorites = emptyList(),
                                busy = false,
                                onSelectModel = { configId, name, effort ->
                                    selectedEvents += Triple(configId, name, effort)
                                    model = model.copy(
                                        selectedModelConfigId = configId,
                                        selectedModel = name,
                                        selectedEffort = effort,
                                    )
                                },
                                onToggleFavorite = {},
                                onDismiss = {},
                            )
                        }
                    }
                }
            }
        }
        var stage = 0
        frames(view, end = 1400) { frame ->
            when (stage) {
                0 -> if (frame >= 3) {
                    val list = nodes(view).singleOrNull { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
                    if (list != null && list.boundsInRoot.height > 0f) {
                        assertEquals(
                            "Constrained viewport must keep LazyColumn at the full 160.dp height",
                            160f,
                            list.boundsInRoot.height,
                            1f,
                        )
                        assertTrue(
                            "Model picker must remain vertically scrollable in constrained height",
                            list.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0f,
                        )
                        assertTrue(list.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 260f))
                        stage = 1
                    }
                }
                1 -> if (frame >= 6) {
                    val all = nodes(view)
                    val list = all.single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
                    val sonnetRow = all.singleOrNull {
                        it.config.getOrNull(SemanticsProperties.Selected) == false &&
                            it.config.contains(SemanticsActions.OnClick) &&
                            containsText(it, "Claude Sonnet 4.6")
                    }
                    if (list.config[SemanticsProperties.VerticalScrollAxisRange].value() > 0f &&
                        sonnetRow != null &&
                        sonnetRow.boundsInRoot.overlaps(list.boundsInRoot)
                    ) {
                        assertTrue(sonnetRow.config[SemanticsActions.OnClick].action!!.invoke())
                        stage = 2
                    }
                }
                2 -> {
                    val all = nodes(view)
                    val updated = selectedEvents.lastOrNull() == Triple("conn-anthropic", "claude-sonnet-4-6", "medium") &&
                        all.any {
                            it.config.getOrNull(SemanticsProperties.Selected) == true &&
                                it.config.contains(SemanticsActions.OnClick) &&
                                containsText(it, "Claude Sonnet 4.6")
                        }
                    if (updated) {
                        stage = 3
                    }
                }
            }
        }
        assertEquals("All bounded-frame scroll & select assertions must complete", 3, stage)
    }

    @Test fun filesBrowserFormatsSizesAndOpensEntriesWithoutTrianglePrefix() {
        val entries = listOf(
            WorkspaceFileEntry(name = "Packages", path = "Packages", type = "directory", size = null),
            WorkspaceFileEntry(name = "tiny.txt", path = "tiny.txt", type = "file", size = 512),
            WorkspaceFileEntry(name = "project.yml", path = "project.yml", type = "file", size = 2480),
            WorkspaceFileEntry(name = "archive.zip", path = "archive.zip", type = "file", size = 1536 * 1024),
        )
        val opened = mutableListOf<WorkspaceFileEntry>()
        var navigatedParent = 0
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(AppearancePreferences()) {
                    FilesBrowserContent(
                        path = "src/main",
                        entries = entries,
                        uploading = false,
                        failed = false,
                        onNavigateParent = { navigatedParent++ },
                        onUpload = {},
                        onOpenEntry = { opened += it },
                    )
                }
            }
        }
        var stage = 0
        frames(view, end = 1200) { frame ->
            when (stage) {
                0 -> if (frame >= 3) {
                    val all = nodes(view)
                    if (all.any { hasText(it, "Packages") }) {
                        assertFalse("Directory rows must use icons instead of raw triangle text", all.any { hasTextContaining(it, "▸") })
                        assertTrue(all.any { hasText(it, "512 B") })
                        assertTrue(all.any { hasText(it, "2.4 KB") })
                        assertTrue(all.any { hasText(it, "1.5 MB") })
                        assertFalse("Raw byte counts must not be displayed", all.any { hasText(it, "2480") })
                        clickText(view, "Packages")
                        clickText(view, "上级目录")
                        stage = 1
                    }
                }
                1 -> if (opened.map { it.name } == listOf("Packages") && navigatedParent == 1) {
                    stage = 2
                }
            }
        }
        assertEquals("All bounded-frame files browser assertions must complete", 2, stage)
    }

    @Test fun chatCodecValidatesSmallImagesAndSamplesBeforeReencodingLargeOnes() {
        fun png(width: Int, height: Int): ByteArray {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val output = ByteArrayOutputStream()
            try {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                return output.toByteArray()
            } finally {
                bitmap.recycle()
            }
        }
        val small = png(64, 64)
        val encoded = requireNotNull(ChatImageCodec.encode(small))
        assertEquals("image/png", encoded.mimeType)
        assertArrayEquals(small, java.util.Base64.getDecoder().decode(encoded.data))
        assertEquals(encoded.data, ChatImageCodec.encode(small, encoded.data.length)?.data)
        assertThrows(ImageBudgetExceeded::class.java) { ChatImageCodec.encode(small, encoded.data.length - 1) }
        assertNull(ChatImageCodec.encode(byteArrayOf(1, 2, 3)))
        assertNull(ChatImageCodec.preview(byteArrayOf()))
        val large = png(4096, 1024)
        val scaled = requireNotNull(ChatImageCodec.encode(large))
        assertEquals("image/jpeg", scaled.mimeType)
        val result = java.util.Base64.getDecoder().decode(scaled.data)
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(result, 0, result.size, bounds)
        assertTrue(bounds.outWidth in 1..2048 && bounds.outHeight in 1..2048)
        assertTrue(bounds.outWidth.toLong() * bounds.outHeight <= 2 * 1024 * 1024)
        assertThrows(ImageBudgetExceeded::class.java) { ChatImageCodec.encode(large, 4) }
    }

    @Test fun originalImagePreviewUsesTopCloseIconInsteadOfTextButton() {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        val pngBytes = out.toByteArray()
        var dismissed = 0
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(AppearancePreferences()) {
                    Box(Modifier.fillMaxSize()) {
                        OriginalImagePreviewContent(bytes = pngBytes, dismiss = { dismissed++ })
                    }
                }
            }
        }
        var stage = 0
        frames(view, end = 1200) { frame ->
            when (stage) {
                0 -> if (frame >= 3) {
                    val all = nodes(view)
                    if (all.any { hasText(it, "查看原图") }) {
                        assertFalse("Original preview must use a close icon button instead of a text button", all.any { hasText(it, "关闭提示") })
                        assertTrue(all.any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("关闭提示") == true })
                        clickContentDescription(view, "关闭提示")
                        stage = 1
                    }
                }
                1 -> if (dismissed == 1) {
                    stage = 2
                }
            }
        }
        assertEquals("All bounded-frame original preview assertions must complete", 2, stage)
    }

    @Test fun autocompleteCardDisplaysOptionsAndAppliesReplacement() {
        val applied = mutableListOf<String>()
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(AppearancePreferences()) {
                    Autocomplete(
                        match = ComposerTrigger(slash = true, query = "c", start = 0) to listOf(
                            "/clear" to "/clear",
                            "/fresh" to "/fresh ",
                        ),
                        text = "/c",
                        apply = { applied += it },
                    )
                }
            }
        }
        var stage = 0
        frames(view, end = 1200) { frame ->
            when (stage) {
                0 -> if (frame >= 3) {
                    val all = nodes(view)
                    if (all.any { hasText(it, "/clear") }) {
                        assertTrue(all.any { hasText(it, "/fresh") })
                        clickText(view, "/clear")
                        stage = 1
                    }
                }
                1 -> if (applied == listOf("/clear")) {
                    stage = 2
                }
            }
        }
        assertEquals("All bounded-frame autocomplete assertions must complete", 2, stage)
    }

    @Test fun jumpToBottomPillRendersLabelWithoutUnicodeArrowAndInvokesClick() {
        var clicks = 0
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(AppearancePreferences()) {
                    Box(Modifier.fillMaxSize()) {
                        JumpToBottomButton(onClick = { clicks++ })
                    }
                }
            }
        }
        var stage = 0
        frames(view, end = 1200) { frame ->
            when (stage) {
                0 -> if (frame >= 3) {
                    val all = nodes(view)
                    if (all.any { hasText(it, "新消息") }) {
                        assertFalse("JumpToBottom must use vector icon instead of raw arrow text", all.any { hasTextContaining(it, "↓") })
                        clickText(view, "新消息")
                        stage = 1
                    }
                }
                1 -> if (clicks == 1) {
                    stage = 2
                }
            }
        }
        assertEquals("All bounded-frame jump-to-bottom assertions must complete", 2, stage)
    }

    @Test fun floatingComposerKeepsLocalEditsUntilEchoAndResetsSelectionOnSessionSwitch() {
        var target by mutableStateOf<String?>("first")
        var external by mutableStateOf("前后")
        val published = mutableListOf<String>()
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                val scope = rememberCoroutineScope()
                val store = remember { WorkflowStore({ null }, { scope }, { AppState() }, {}, {}) }
                HappyClawTheme(AppearancePreferences()) {
                    FloatingComposer(
                        chat = ChatSessionState(draft = external), store = store, target = target,
                        canSend = true, followUpsSupported = true, draft = { published += it },
                        attach = {}, send = {}, stop = {}, mode = {}, removeImage = {},
                    )
                }
            }
        }
        fun field() = nodes(view).single { it.config.contains(SemanticsProperties.EditableText) }.config
        fun fieldMatches(text: String, cursor: Int): Boolean {
            val f = field()
            return f[SemanticsProperties.EditableText].text == text &&
                f[SemanticsProperties.TextSelectionRange] == TextRange(cursor)
        }
        var stage = 0
        frames(view, end = 1200) { frame ->
            when (stage) {
                0 -> if (frame >= 2 && fieldMatches("前后", 2)) {
                    assertTrue(field()[SemanticsActions.SetText].action!!.invoke(AnnotatedString("前中后")))
                    stage = 1
                }
                1 -> if (fieldMatches("前中后", 3)) {
                    assertTrue(field()[SemanticsActions.SetSelection].action!!.invoke(2, 2, false))
                    stage = 2
                }
                2 -> if (fieldMatches("前中后", 2)) {
                    external = published.single()
                    stage = 3
                }
                3 -> if (fieldMatches("前中后", 2)) {
                    target = "second"
                    stage = 4
                }
                4 -> if (fieldMatches("前中后", 3)) {
                    target = null
                    external = ""
                    stage = 5
                }
                5 -> if (fieldMatches("", 0)) {
                    assertEquals(listOf("前中后"), published)
                    stage = 6
                }
            }
        }
        assertEquals("All bounded-frame draft/selection assertions must complete", 6, stage)
    }

    @Test fun floatingComposerQueueTogglePreservesLabelsAndSwitchesModeWithoutTabRole() {
        val selectedModes = mutableListOf<FollowUpMode>()
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                val scope = rememberCoroutineScope()
                val store = remember { WorkflowStore({ null }, { scope }, { AppState() }, {}, {}) }
                var chat by remember { mutableStateOf(ChatSessionState(streaming = true, mode = FollowUpMode.queue)) }
                HappyClawTheme(AppearancePreferences()) {
                    FloatingComposer(
                        chat = chat,
                        store = store,
                        target = "ws:session",
                        canSend = true,
                        followUpsSupported = true,
                        draft = {},
                        attach = {},
                        send = {},
                        stop = {},
                        mode = { next ->
                            selectedModes += next
                            chat = chat.copy(mode = next)
                        },
                        removeImage = {},
                    )
                }
            }
        }
        var stage = 0
        frames(view, end = 1200) { frame ->
            when (stage) {
                0 -> if (frame >= 3) {
                    val all = nodes(view)
                    if (all.any { hasText(it, "排队发送") }) {
                        assertTrue(all.any { hasText(it, "插队引导") })
                        assertEquals(
                            "Queue toggle segments must not use Role.Tab so shell tab counts stay accurate",
                            0,
                            all.count { it.config.getOrNull(SemanticsProperties.Role) == Role.Tab },
                        )
                        assertTrue(all.any { it.config.getOrNull(SemanticsProperties.Selected) == true && containsText(it, "排队发送") })
                        assertTrue(all.any { it.config.getOrNull(SemanticsProperties.Selected) == false && containsText(it, "插队引导") })
                        clickText(view, "插队引导")
                        stage = 1
                    }
                }
                1 -> {
                    val all = nodes(view)
                    val switched = selectedModes == listOf(FollowUpMode.steer) &&
                        all.any { it.config.getOrNull(SemanticsProperties.Selected) == true && containsText(it, "插队引导") } &&
                        all.any { it.config.getOrNull(SemanticsProperties.Selected) == false && containsText(it, "排队发送") }
                    if (switched) {
                        stage = 2
                    }
                }
            }
        }
        assertEquals("All bounded-frame queue toggle assertions must complete", 2, stage)
    }

    private fun nodes(view: ComposeView): List<SemanticsNode> {
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        return walk((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
    }

    private fun hasText(node: SemanticsNode, text: String) =
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true

    private fun hasTextContaining(node: SemanticsNode, text: String) =
        node.config.getOrNull(SemanticsProperties.Text)?.any { text in it.text } == true

    private fun containsText(node: SemanticsNode, text: String): Boolean =
        hasText(node, text) || node.children.any { containsText(it, text) }

    private fun clickText(view: ComposeView, text: String) {
        val action = nodes(view).last { it.config.contains(SemanticsActions.OnClick) && containsText(it, text) }
            .config[SemanticsActions.OnClick]
        assertTrue(action.action!!.invoke())
    }

    private fun clickContentDescription(view: ComposeView, label: String) {
        fun containsDesc(node: SemanticsNode): Boolean =
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
                node.children.any(::containsDesc)
        fun hasClickableDesc(node: SemanticsNode): Boolean =
            (node.config.contains(SemanticsActions.OnClick) && containsDesc(node)) ||
                node.children.any(::hasClickableDesc)
        val action = nodes(view).first { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                containsDesc(node) &&
                node.children.none(::hasClickableDesc)
        }.config[SemanticsActions.OnClick]
        assertTrue(action.action!!.invoke())
    }

    private fun frames(view: ComposeView, end: Long = 800, onFrame: (Int) -> Unit) {
        val root = object : android.widget.FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                onFrame(frame++)
                Snapshot.sendApplyNotifications()
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = end, fps = 30)
    }
}
