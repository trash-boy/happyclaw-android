package io.happyclaw.android

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import io.happyclaw.kit.MarkdownAsset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class MarkdownPreviewTest {
    private val wide = IntSize(1200, 400)
    private val tall = IntSize(400, 1200)
    private val far = Offset(20_000f, -20_000f)

    @Test fun zoomAndPanClampAtBothEndsAndResetOnDoubleTap() {
        val fit = MarkdownImageTransform()
        assertEquals(fit, fit.change(wide, wide, zoom = .25f, pan = far))
        val zoomed = fit.toggleZoom().change(wide, wide, pan = far)
        assertEquals(MarkdownImageTransform(2f, Offset(600f, -200f)), zoomed)
        assertEquals(fit, zoomed.toggleZoom())
        assertEquals(fit, zoomed.change(wide, wide, zoom = .5f))
        assertEquals(MarkdownImageTransform(8f, Offset(-4200f, 1400f)), zoomed.change(wide, wide, 10f, -far))
        assertEquals(Offset(300f, -100f), zoomed.change(wide, wide, zoom = .75f).offset)
    }

    @Test fun resizeReclampsAndLetterboxedAxesStayCentered() {
        val pose = MarkdownImageTransform().change(wide, wide, 2f, far)
        assertEquals(Offset(200f, 0f), pose.change(tall, wide).offset)
        assertEquals(Offset(0f, -200f), pose.change(wide, tall).offset)
        assertEquals(Offset.Zero, pose.change(IntSize.Zero, wide).offset)
        assertEquals(Offset.Zero, pose.change(wide, IntSize.Zero).offset)
        assertEquals(Offset(21f, -7f), MarkdownImageTransform(2f).change(tall, tall, pan = Offset(21f, -7f)).offset)
    }

    @Test fun largeSingleLinePreviewBoundsDecodeAndIndividualLayoutBlocks() {
        val bytes = ByteArray(MarkdownAsset.MAX_BYTES) { 'a'.code.toByte() }
        bytes[WORKSPACE_PREVIEW_BYTES] = 'b'.code.toByte()
        val preview = decodeWorkspaceText(bytes)
        assertTrue(preview.truncated)
        assertTrue(preview.blocks.all { it.length <= 2048 })
        assertEquals("a".repeat(WORKSPACE_PREVIEW_BYTES), preview.blocks.joinToString(""))
        assertFalse(decodeWorkspaceText(bytes.copyOf(WORKSPACE_PREVIEW_BYTES)).truncated)
        assertEquals(WorkspacePreview.Text(emptyList(), false), decodeWorkspaceText(byteArrayOf()))
    }

    @Test fun utf8CutoffAndBlockEdgesNeverSplitValidCharacters() {
        for (symbol in listOf("é", "图", "🚗")) {
            val width = symbol.encodeToByteArray().size
            for (remaining in 1..width) {
                val prefix = "a".repeat(WORKSPACE_PREVIEW_BYTES - remaining)
                val preview = decodeWorkspaceText((prefix + symbol + "!").encodeToByteArray())
                assertTrue(preview.truncated)
                assertEquals(if (remaining == width) prefix + symbol else prefix, preview.blocks.joinToString(""))
            }
        }
        val line = "a".repeat(2047) + "🚗"
        val blocks = decodeWorkspaceText(line.encodeToByteArray()).blocks
        assertEquals(listOf("a".repeat(2047), "🚗"), blocks)
        assertEquals(listOf("�"), decodeWorkspaceText(byteArrayOf(0xe2.toByte())).blocks)
        val lines = "hello\r\n".repeat(512) + "末尾"
        assertEquals(lines, decodeWorkspaceText(lines.encodeToByteArray()).blocks.joinToString("\r\n"))
    }

    private val text = MarkdownAsset.Workspace("web:main", null, "file.MD")
    private fun loader(read: suspend () -> ByteArray) = object : MarkdownImageLoader {
        override suspend fun bytes(asset: MarkdownAsset) = read()
        override suspend fun load(asset: MarkdownAsset, retry: Boolean) = error("Unexpected image load")
    }

    @Test fun previewRetriesAndLeavesNonTextBytesIntact() = runBlocking {
        val bytes = "预览".encodeToByteArray()
        var calls = 0
        val loader = loader { if (++calls == 1) error("offline") else bytes }
        assertEquals(WorkspacePreview.Failed, loadWorkspacePreview(text, null))
        assertEquals(WorkspacePreview.Failed, loadWorkspacePreview(text, loader))
        assertEquals(WorkspacePreview.Text(listOf("预览"), false), loadWorkspacePreview(text, loader))
        val external = loadWorkspacePreview(text.copy(path = "file.PDF"), loader) as WorkspacePreview.External
        assertSame(bytes, external.bytes)
        assertEquals("pdf", external.extension)
    }

    @Test fun cancellationDoesNotBecomeFailureOrOverwriteNextPreview() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var current: WorkspacePreview = WorkspacePreview.Loading
        val slow = async {
            current = loadWorkspacePreview(text, loader { started.complete(Unit); awaitCancellation() })
        }
        started.await()
        current = loadWorkspacePreview(text.copy(path = "next.txt"), loader { "next".encodeToByteArray() })
        slow.cancelAndJoin()
        assertTrue(slow.isCancelled)
        assertEquals(WorkspacePreview.Text(listOf("next"), false), current)
        try {
            loadWorkspacePreview(text, loader { throw CancellationException() })
            fail("Cancellation must propagate")
        } catch (_: CancellationException) { /* Expected. */ }
    }
}
