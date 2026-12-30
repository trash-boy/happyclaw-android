package io.happyclaw.kit

import org.intellij.markdown.MarkdownElementTypes as Elements
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser

private fun punctuation(c: Char) = when (Character.getType(c)) {
    Character.CONNECTOR_PUNCTUATION.toInt(), Character.DASH_PUNCTUATION.toInt(),
    Character.START_PUNCTUATION.toInt(), Character.END_PUNCTUATION.toInt(),
    Character.INITIAL_QUOTE_PUNCTUATION.toInt(), Character.FINAL_QUOTE_PUNCTUATION.toInt(),
    Character.OTHER_PUNCTUATION.toInt() -> true
    else -> false
}

private fun cjk(c: Char) = c.code in 0x2E80..0xA4CF || c.code in 0xAC00..0xD7AF ||
    c.code in 0xF900..0xFAFF || c.code in 0xFF00..0xFFEF

/** Each backslash run is scanned at most once backwards. An escape consumes only the first star. */
internal fun forEachCjkInsertion(source: CharSequence, insert: (star: Int, position: Int) -> Unit) {
    var i = 0
    while (i < source.length) {
        if (source[i++] != '*') continue
        val start = i - 1
        var slashStart = start
        while (slashStart > 0 && source[slashStart - 1] == '\\') slashStart--
        if ((start - slashStart) % 2 != 0) continue
        while (i < source.length && source[i] == '*') i++
        if (start == 0 || i == source.length) continue
        val before = source[start - 1]
        val after = source[i]
        if (punctuation(before) && cjk(after)) insert(start, start)
        if (cjk(before) && punctuation(after)) insert(start, i)
    }
}

private fun protectedCharacters(source: String): BooleanArray {
    val protected = BooleanArray(source.length)
    fun visit(node: ASTNode) {
        when (node.type) {
            Elements.CODE_SPAN, Elements.CODE_FENCE, Elements.CODE_BLOCK, Elements.LINK_DESTINATION,
            Elements.AUTOLINK -> protected.fill(true, node.startOffset, node.endOffset)
            else -> node.children.forEach(::visit)
        }
    }
    visit(MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(source))
    return protected
}

/** Make punctuation next to emphasis CJK-friendly, preserving literal code and escaped stars. */
fun cjkFriendlyMarkdown(source: String): String {
    if ('*' !in source) return source
    // Only parse if a real insertion could be inside code, a link destination or an autolink.
    val protected by lazy(LazyThreadSafetyMode.NONE) {
        if ('`' in source || "~~~" in source || "    " in source || '\t' in source ||
            ']' in source || '<' in source) protectedCharacters(source) else null
    }
    var result: StringBuilder? = null
    var cursor = 0
    forEachCjkInsertion(source) { star, position ->
        if (protected?.get(star) != true) {
            val out = result ?: StringBuilder(source.length).also { result = it }
            out.append(source, cursor, position).append('\u200B')
            cursor = position
        }
    }
    return result?.append(source, cursor, source.length)?.toString() ?: source
}
