package io.happyclaw.kit

import org.intellij.markdown.MarkdownElementTypes as Elements
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser

/** Make punctuation next to emphasis CJK-friendly, preserving literal code and escaped stars. */
fun cjkFriendlyMarkdown(source: String): String {
    val protected = BooleanArray(source.length)
    fun visit(node: ASTNode) {
        if (node.type in setOf(Elements.CODE_SPAN, Elements.CODE_FENCE, Elements.CODE_BLOCK, Elements.LINK_DESTINATION, Elements.AUTOLINK)) {
            for (i in node.startOffset until node.endOffset) protected[i] = true
        } else node.children.forEach(::visit)
    }
    visit(MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(source))
    fun punctuation(c: Char) = Character.getType(c) in setOf(
        Character.CONNECTOR_PUNCTUATION.toInt(), Character.DASH_PUNCTUATION.toInt(),
        Character.START_PUNCTUATION.toInt(), Character.END_PUNCTUATION.toInt(),
        Character.INITIAL_QUOTE_PUNCTUATION.toInt(), Character.FINAL_QUOTE_PUNCTUATION.toInt(), Character.OTHER_PUNCTUATION.toInt())
    fun cjk(c: Char) = c.code in 0x2E80..0xA4CF || c.code in 0xAC00..0xD7AF || c.code in 0xF900..0xFAFF || c.code in 0xFF00..0xFFEF
    val result = StringBuilder()
    var i = 0
    while (i < source.length) {
        if (source[i] != '*' || protected[i] || source.take(i).takeLastWhile { it == '\\' }.length % 2 == 1) {
            result.append(source[i++]); continue
        }
        val start = i
        while (i < source.length && source[i] == '*' && !protected[i]) i++
        val before = source.getOrNull(start - 1)
        val after = source.getOrNull(i)
        // Closing punctuation followed by CJK text, or opening punctuation after CJK text.
        if (before != null && after != null && punctuation(before) && cjk(after)) result.append('\u200B')
        result.append(source.substring(start, i))
        if (before != null && after != null && cjk(before) && punctuation(after)) result.append('\u200B')
    }
    return result.toString()
}
