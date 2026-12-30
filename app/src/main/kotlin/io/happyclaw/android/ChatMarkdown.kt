package io.happyclaw.android

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mikepenz.markdown.m3.*
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownCodeBlock
import com.mikepenz.markdown.compose.elements.MarkdownCodeFence
import io.happyclaw.design.LocalHappyClawTokens
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.kit.cjkFriendlyMarkdown
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.CompositeASTNode
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import com.mikepenz.markdown.compose.elements.MarkdownParagraph
import com.mikepenz.markdown.utils.getUnescapedTextInNode

internal val LocalChatAppearance = staticCompositionLocalOf { AppearancePreferences() }

@Composable
internal fun ChatMarkdown(content: String) {
    val tokens = LocalHappyClawTokens.current
    val preferences = LocalChatAppearance.current
    val baseBody = MaterialTheme.typography.bodyLarge
    val baseCode = MaterialTheme.typography.bodyMedium
    val isAssistant = LocalAssistantReading.current
    val codeStyle = remember(baseCode, preferences.codeFontSize) {
        baseCode.copy(fontFamily = FontFamily.Monospace, fontSize = preferences.codeFontSize.sp)
    }
    val bodyStyle = remember(baseBody, isAssistant, preferences.useAnthropicSerif) {
        baseBody.copy(
            fontFamily = if (isAssistant && preferences.useAnthropicSerif) FontFamily.Serif else baseBody.fontFamily,
            lineHeight = baseBody.fontSize * 1.65f,
        )
    }
    val clipboard = LocalClipboardManager.current
    val components = remember(tokens.codeBackground, preferences.wrapsCodeLines, codeStyle, clipboard) {
        val renderCode: @Composable (String, String?) -> Unit = { code, language ->
            var copied by remember(code) { mutableStateOf(false) }
            LaunchedEffect(copied) { if (copied) { kotlinx.coroutines.delay(1800); copied = false } }
            Column(Modifier.fillMaxWidth().background(tokens.codeBackground, MaterialTheme.shapes.small)) {
                Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    MetaChip(language?.takeIf { it.isNotBlank() } ?: "code")
                    Spacer(Modifier.weight(1f))
                    ActionIcon(if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy, stringResource(if (copied) R.string.code_copied else R.string.copy_code)) { clipboard.setText(AnnotatedString(code)); copied = true }
                }
                val scroll = if (preferences.wrapsCodeLines) Modifier else Modifier.horizontalScroll(rememberScrollState())
                Box(Modifier.fillMaxWidth().padding(12.dp)) {
                    Text(code, modifier = scroll.fillMaxWidth(), style = codeStyle, softWrap = preferences.wrapsCodeLines)
                }
            }
        }
        markdownComponents(
            paragraph = { model -> MarkdownParagraphImages(model.content, model.node) },
            image = { model -> MarkdownImageNode(model.content, model.node) },
            codeBlock = { MarkdownCodeBlock(it.content, it.node, renderCode) },
            codeFence = { MarkdownCodeFence(it.content, it.node, renderCode) },
        )
    }
    val markdown = rememberChatMarkdown(content)
    MarkdownMediaHost {
        Markdown(markdown, modifier = Modifier.fillMaxWidth(),
            colors = markdownColor(text = tokens.textPrimary, codeBackground = tokens.codeBackground, linkText = tokens.accent),
            typography = markdownTypography(text = bodyStyle, code = codeStyle),
            components = components)
    }
}

// Scoped to one timeline, so recycling a LazyColumn row does not discard its prepared text.
internal class ChatMarkdownCache : android.util.LruCache<String, String>(256 * 1024) {
    override fun sizeOf(key: String, value: String) = key.length + value.length + 1

    fun putIfFits(source: String, text: String) {
        // LruCache evicts older rows before discarding an oversized entry itself.
        if (sizeOf(source, text) <= maxSize()) put(source, text)
    }
}
internal val LocalChatMarkdownCache = staticCompositionLocalOf<ChatMarkdownCache?> { null }

@Composable
internal fun rememberChatMarkdown(content: String, dispatcher: CoroutineDispatcher = Dispatchers.Default): String {
    if (remember(content) { '*' !in content }) return content
    val media = LocalMarkdownMedia.current
    val cache = LocalChatMarkdownCache.current
    // A stream may advance faster than parsing. Each revision starts with its own raw text
    // and only accepts a prepared result for that exact source and session.
    var prepared by remember(media, cache, content) { mutableStateOf(cache?.get(content)) }
    if (prepared == null) {
        LaunchedEffect(media, cache, content, dispatcher) {
            val text = withContext(dispatcher) { cjkFriendlyMarkdown(content) }
            cache?.putIfFits(content, text)
            prepared = text
        }
    }
    return prepared ?: content
}

private fun ASTNode.markdownChild(type: IElementType): ASTNode? =
    children.firstOrNull { it.type == type } ?: children.firstNotNullOfOrNull { it.markdownChild(type) }

@Composable
private fun MarkdownImageNode(content: String, node: ASTNode) {
    val destination = node.markdownChild(MarkdownElementTypes.LINK_DESTINATION)
    val label = node.markdownChild(MarkdownElementTypes.LINK_TEXT)
    MarkdownImage(destination?.getUnescapedTextInNode(content).orEmpty().removeSurrounding("<", ">"),
        label?.getUnescapedTextInNode(content).orEmpty().removeSurrounding("[", "]"))
}

/** Render paragraph images as blocks so errors and retry controls have real layout space. */
@Composable
private fun MarkdownParagraphImages(content: String, node: ASTNode) {
    fun images(parent: ASTNode): List<ASTNode> = if (parent.type == MarkdownElementTypes.IMAGE) listOf(parent)
        else parent.children.flatMap(::images)
    val imageNodes = remember(content, node) { images(node) }
    if (imageNodes.isEmpty()) { MarkdownParagraph(content, node); return }
    fun clip(parent: ASTNode, start: Int, end: Int): ASTNode? {
        if (parent.endOffset <= start || parent.startOffset >= end) return null
        if (parent.children.isEmpty()) return parent
        val children = parent.children.mapNotNull { clip(it, start, end) }
        return if (children.isEmpty()) null else CompositeASTNode(parent.type, children)
    }
    var cursor = node.startOffset
    for (image in imageNodes) {
        clip(node, cursor, image.startOffset)?.let { MarkdownParagraph(content, it) }
        MarkdownImageNode(content, image)
        cursor = image.endOffset
    }
    clip(node, cursor, node.endOffset)?.let { MarkdownParagraph(content, it) }
}
