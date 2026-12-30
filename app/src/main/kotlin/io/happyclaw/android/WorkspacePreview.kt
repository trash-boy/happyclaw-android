package io.happyclaw.android

import io.happyclaw.kit.MarkdownAsset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

internal const val WORKSPACE_PREVIEW_BYTES = 256 * 1024
private const val BLOCK_CHARS = 2048
private val textExtensions = setOf("txt", "md", "json", "csv", "kt", "ts", "js", "py", "log", "yaml", "yml", "xml", "html", "css")

internal sealed interface WorkspacePreview {
    data object Loading : WorkspacePreview
    data object Failed : WorkspacePreview
    data class Text(val blocks: List<String>, val truncated: Boolean) : WorkspacePreview
    data class External(val bytes: ByteArray, val extension: String) : WorkspacePreview
}

internal suspend fun loadWorkspacePreview(asset: MarkdownAsset.Workspace, loader: MarkdownImageLoader?): WorkspacePreview = try {
    val bytes = requireNotNull(loader).bytes(asset)
    val extension = asset.path.substringAfterLast('.').lowercase()
    if (extension in textExtensions) withContext(Dispatchers.Default) { decodeWorkspaceText(bytes) }
    else WorkspacePreview.External(bytes, extension)
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    WorkspacePreview.Failed
}

internal fun decodeWorkspaceText(bytes: ByteArray): WorkspacePreview.Text {
    val length = minOf(bytes.size, WORKSPACE_PREVIEW_BYTES)
    val truncated = length < bytes.size
    val chars = CharBuffer.allocate(length)
    // Leave an incomplete trailing sequence in the input only when the preview cut it off.
    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE)
        .decode(ByteBuffer.wrap(bytes, 0, length), chars, !truncated)
    chars.flip()
    val text = chars.toString()
    val blocks = buildList {
        var start = 0
        while (text.length - start > BLOCK_CHARS) {
            var end = start + BLOCK_CHARS
            // Prefer a line break, but also bound layout work for minified JSON or a single long line.
            while (end > start + BLOCK_CHARS / 2 && text[end] != '\n') end--
            if (text[end] == '\n') {
                add(text.substring(start, if (text[end - 1] == '\r') end - 1 else end))
                start = end + 1
            } else {
                end = start + BLOCK_CHARS
                if (text[end].isLowSurrogate()) end--
                add(text.substring(start, end))
                start = end
            }
        }
        if (start < text.length) add(text.substring(start))
    }
    return WorkspacePreview.Text(blocks, truncated)
}
