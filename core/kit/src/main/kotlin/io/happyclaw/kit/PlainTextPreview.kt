package io.happyclaw.kit

import org.intellij.markdown.MarkdownElementTypes as Elements
import org.intellij.markdown.MarkdownTokenTypes as Tokens
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.html.entities.Entities
import org.intellij.markdown.parser.MarkdownParser

/** Session previews retain code by default. Speech can omit blocks while keeping short inline spans. */
fun plainTextPreview(source: String, omitCodeBlocks: Boolean = false): String {
    val markdown = cjkFriendlyMarkdown(source)
    if (markdown.isBlank()) return ""
    val root = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(markdown)
    val plain = StringBuilder()
    fun raw(node: ASTNode) = markdown.substring(node.startOffset, node.endOffset)
    fun visit(node: ASTNode) {
        when (node.type) {
            Elements.LINK_DEFINITION, Elements.LINK_DESTINATION, Elements.LINK_TITLE,
            Tokens.HTML_TAG, Tokens.ATX_HEADER, Tokens.SETEXT_1, Tokens.SETEXT_2,
            Tokens.LIST_BULLET, Tokens.LIST_NUMBER, Tokens.BLOCK_QUOTE,
            Tokens.HORIZONTAL_RULE, GFMTokenTypes.CHECK_BOX, GFMTokenTypes.TABLE_SEPARATOR -> return
            Elements.INLINE_LINK, Elements.FULL_REFERENCE_LINK, Elements.SHORT_REFERENCE_LINK -> {
                node.children.firstOrNull { it.type == Elements.LINK_TEXT || it.type == Elements.LINK_LABEL }?.let(::visit)
                return
            }
            Elements.LINK_TEXT, Elements.LINK_LABEL -> {
                node.children.filterNot { it.type == Tokens.LBRACKET || it.type == Tokens.RBRACKET }.forEach(::visit)
                return
            }
            GFMTokenTypes.GFM_AUTOLINK -> {
                var source = raw(node)
                // GFM's bare-URL lexer can swallow closing emphasis followed by Chinese
                // punctuation. Repair only that token pair; code and escaped markup stay literal.
                for (delimiter in listOf("***", "___", "**", "__", "~~", "*", "_")) {
                    val start = node.startOffset - delimiter.length
                    if (start < 0 || !markdown.regionMatches(start, delimiter, 0, delimiter.length) || !plain.endsWith(delimiter)) continue
                    val slashes = markdown.take(start).takeLastWhile { it == '\\' }.length
                    if (slashes % 2 != 0 || (delimiter.startsWith('_') && start > 0 && markdown[start - 1].isLetterOrDigit())) continue
                    val closing = source.indexOf(delimiter)
                    if (closing < 0) continue
                    plain.setLength(plain.length - delimiter.length)
                    source = source.removeRange(closing, closing + delimiter.length)
                    break
                }
                plain.append(decodePreviewText(source)); return
            }
            Elements.AUTOLINK -> { plain.append(decodePreviewText(raw(node).removePrefix("<").removeSuffix(">"))); return }
            Elements.CODE_SPAN -> {
                val source = raw(node)
                val delimiterLength = source.takeWhile { it == '`' }.length
                // A single-line ```snippet``` is parsed as a span.
                if (omitCodeBlocks && delimiterLength >= 3) {
                    plain.append(' ')
                    return
                }
                val code = source.drop(delimiterLength).dropLast(delimiterLength).replace('\n', ' ')
                plain.append(if (code.startsWith(' ') && code.endsWith(' ') && code.isNotBlank()) code.drop(1).dropLast(1) else code)
                return
            }
            Elements.CODE_FENCE, Elements.CODE_BLOCK -> {
                if (!omitCodeBlocks) {
                    if (node.type == Elements.CODE_BLOCK) plain.append(raw(node))
                    else node.children.filter { it.type == Tokens.CODE_FENCE_CONTENT || it.type == Tokens.EOL }
                        .forEach { plain.append(raw(it)) }
                }
                plain.append(' ')
                return
            }
            Tokens.EMPH -> if (node.parent?.type == Elements.EMPH || node.parent?.type == Elements.STRONG) return
            GFMTokenTypes.TILDE -> if (node.parent?.type == org.intellij.markdown.flavours.gfm.GFMElementTypes.STRIKETHROUGH) return
            Tokens.EXCLAMATION_MARK -> if (node.parent?.type == Elements.IMAGE) return
        }
        if (node.children.isEmpty()) plain.append(decodePreviewText(raw(node)))
        else {
            node.children.forEach(::visit)
            if (node.type == Elements.PARAGRAPH || node.type == Elements.LIST_ITEM) plain.append(' ')
        }
    }
    visit(root)
    return plain.toString().replace("\u200B", "").replace(Regex("\\s+"), " ").trim()
}

private fun decodePreviewText(value: String): String {
    val unescaped = value.replace(Regex("""\\(\p{Punct})"""), "$1")
    return Regex("&(#(?:[xX][0-9a-fA-F]+|[0-9]+)|[a-zA-Z][a-zA-Z0-9]+);").replace(unescaped) { match ->
        val entity = match.groupValues[1]
        val codePoint = when {
            entity.startsWith("#x", ignoreCase = true) -> entity.drop(2).toIntOrNull(16)
            entity.startsWith('#') -> entity.drop(1).toIntOrNull()
            else -> Entities.map[match.value]
        }
        if (codePoint != null && Character.isValidCodePoint(codePoint) && codePoint !in 0xD800..0xDFFF) String(Character.toChars(codePoint)) else match.value
    }
}
