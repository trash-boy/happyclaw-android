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
import androidx.compose.ui.text.TextStyle
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import io.happyclaw.design.LocalCarMode
import io.happyclaw.design.LocalCockpitTypography
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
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
    val car = LocalCarMode.current
    val baseBody = if (car) LocalCockpitTypography.current.readingBody else MaterialTheme.typography.bodyLarge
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
    val components = remember(car, tokens.codeBackground, preferences.wrapsCodeLines, bodyStyle, codeStyle, clipboard) {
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
            table = if (car) { model -> CockpitTable(model.content, model.node, bodyStyle) } else markdownComponents().table,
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

private val quantity = Regex("""[约≈<>≤≥]?\s*[+−-]?[¥￥$€]?\s*(?:\d[\d,]*(?:\.\d+)?|\.\d+)\s*(?:(?:[%％°a-zA-Z²³]+|\p{IsHan}{1,3})(?:/\d*(?:[a-zA-Z²³]+|\p{IsHan}{1,3}))?)?""")

internal fun numericCell(value: String): Boolean = quantity.matches(value.trim().removeSurrounding("**").removeSurrounding("`"))

@Composable
private fun CockpitTable(content: String, node: ASTNode, bodyStyle: TextStyle) {
    val rows = remember(node, content) {
        node.children.map { row -> row.children.filter { it.type == GFMTokenTypes.CELL } }.filter { it.isNotEmpty() }
    }
    val columns = rows.maxOfOrNull { it.size } ?: return
    val numericColumns = remember(rows, content, columns) {
        BooleanArray(columns) { column ->
            val values = rows.drop(1).mapNotNull { row ->
                row.getOrNull(column)?.getUnescapedTextInNode(content)?.trim()
                    ?.takeIf { it.isNotEmpty() && it != "—" && it != "-" }
            }
            values.isNotEmpty() && values.all(::numericCell)
        }
    }
    val tokens = LocalHappyClawTokens.current
    val scroll = rememberScrollState()
    Box(Modifier.testTag("chat.table").drawWithContent {
        drawContent()
        if (scroll.canScrollForward) drawRect(Brush.horizontalGradient(
            listOf(tokens.canvas.copy(alpha = 0f), tokens.canvas),
            startX = (size.width - 24.dp.toPx()).coerceAtLeast(0f), endX = size.width))
    }.horizontalScroll(scroll)) {
        // Measure each column against its longest cell. A wide table scrolls as one unit,
        // while short tables never inherit the width of the surrounding message.
        Layout(content = {
            rows.forEachIndexed { index, row ->
                repeat(columns) { column ->
                    val cell = row.getOrNull(column)
                    val raw = cell?.getUnescapedTextInNode(content).orEmpty().trim()
                    val number = numericCell(raw)
                    val rightAlign = number || (index == 0 && numericColumns[column])
                    val bold = raw.startsWith("**") && raw.endsWith("**") && raw.length > 4
                    val base = if (index == 0) MaterialTheme.typography.labelLarge else bodyStyle
                    val style = when {
                        number -> base.copy(
                            textAlign = TextAlign.End,
                            fontFeatureSettings = "tnum",
                            fontWeight = if (bold) FontWeight.Bold else base.fontWeight,
                        )
                        rightAlign -> base.copy(textAlign = TextAlign.End)
                        else -> base
                    }
                    Box(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), propagateMinConstraints = true) {
                        if (cell != null && !number && raw.any { it in "[*`_~" }) {
                            MarkdownParagraph(content, cell, style = style)
                        } else Text(if (number) raw.removeSurrounding("**").removeSurrounding("`") else raw,
                            color = if (index == 0) tokens.textSecondary else tokens.textPrimary, style = style)
                    }
                }
                HorizontalDivider(color = if (index == 0) tokens.border else tokens.border.copy(alpha = .55f))
            }
        }) { cells, _ ->
            val stride = columns + 1
            val widths = IntArray(columns) { column ->
                rows.indices.maxOf { cells[it * stride + column].maxIntrinsicWidth(Constraints.Infinity) }
                    .coerceAtMost(320.dp.roundToPx())
            }
            val width = widths.sum()
            val measured = cells.mapIndexed { i, cell -> cell.measure(Constraints.fixedWidth(widths.getOrElse(i % stride) { width })) }
            val heights = IntArray(rows.size) { row -> widths.indices.maxOf { measured[row * stride + it].height } }
            val total = heights.indices.sumOf { heights[it] + measured[it * stride + columns].height }
            layout(width, total) {
                var y = 0
                heights.forEachIndexed { row, height ->
                    var x = 0
                    widths.forEachIndexed { column, w ->
                        measured[row * stride + column].placeRelative(x, y)
                        x += w
                    }
                    val divider = measured[row * stride + columns]
                    divider.placeRelative(0, y + height)
                    y += height + divider.height
                }
            }
        }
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
