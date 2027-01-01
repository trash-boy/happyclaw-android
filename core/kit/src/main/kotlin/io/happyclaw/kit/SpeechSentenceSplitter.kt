package io.happyclaw.kit

/** Produce plain, independently speakable sentences without sending fenced examples or link targets. */
object SpeechSentenceSplitter {
    private val quote = Regex(""" {0,3}> ?""")
    private val listItem = Regex(""" {0,3}(?:[-*+]|\d{1,9}[.)])(?= |$)""")
    private val delimiter = Regex(""" {0,3}(`{3,}|~{3,})""")
    private val heading = Regex("""^#{1,6}\s+""")
    private val links = Regex("""!?\[([^]\n]*)]\([^)]*\)""")
    private val url = Regex("""(?i)<?(?:https?://|www\.)[^\s<>，。！？；、）]+>?""")
    private val spaces = Regex("""\s+""")
    private val markers = Regex("""[*`~_|]""")
    private val beforePunctuation = Regex(""" +(?=[，。！？；、,.!?;])""")
    private const val ends = "。！？!?；;…"
    private const val closing = "’”\"'）)]】」』"

    private class Blocks {
        // A quote repeats '>' on each line. A list continues at its content column,
        // including across blank lines before a nested block.
        private val prefixes = mutableListOf<String>()
        private var fence: String? = null

        fun prose(raw: String): String? {
            val line = if ('\t' !in raw) raw else buildString {
                for (ch in raw) if (ch == '\t') repeat(4 - length % 4) { append(' ') } else append(ch)
            }
            val end = line.trimEnd(' ').length
            var offset = 0
            for (index in prefixes.indices) {
                val prefix = prefixes[index]
                val width = when {
                    prefix == ">" -> quote.matchAt(line, offset)?.value?.length
                    offset >= end -> 0
                    line.startsWith(prefix, offset) -> prefix.length
                    else -> null
                }
                if (width == null) {
                    // Leaving a container ends its unclosed fence. The remaining text
                    // belongs to the parent and can start a sibling item.
                    prefixes.subList(index, prefixes.size).clear()
                    fence = null
                    break
                }
                offset += width
            }
            if (offset >= end) return null
            val active = fence
            if (active != null) {
                // Extra quote/list markers inside a fence are literal code.
                val close = delimiter.matchAt(line, offset)
                if (close != null && close.groupValues[1].startsWith(active) && close.range.last + 1 == end) fence = null
                return null
            }
            while (offset < end) {
                val marker = quote.matchAt(line, offset)
                if (marker != null) {
                    prefixes += ">"
                    offset += marker.value.length
                    continue
                }
                val item = listItem.matchAt(line, offset) ?: break
                offset += item.value.length
                var padding = 0
                while (offset + padding < end && line[offset + padding] == ' ') padding++
                // Empty items and indented code after a marker use one column of padding.
                if (padding !in 1..4) padding = 1
                prefixes += " ".repeat(item.value.length + padding)
                offset += padding
            }
            if (offset >= end || line.startsWith("    ", offset)) return null
            val opening = delimiter.matchAt(line, offset)
            if (opening != null) {
                val marker = opening.groupValues[1]
                // A backtick fence cannot have backticks in its info string (CommonMark 4.5).
                if (marker.first() == '~' || line.indexOf('`', opening.range.last + 1) < 0) {
                    fence = marker
                    return null
                }
            }
            val text = line.substring(offset, end).trimStart().replaceFirst(heading, "")
            return if ("```" in text) plainTextPreview(text, omitCodeBlocks = true) else text
        }
    }

    fun split(markdown: String, maxLength: Int = 500): List<String> = buildList {
        require(maxLength >= 2)
        val blocks = Blocks()
        for (raw in markdown.lineSequence()) {
            val line = blocks.prose(raw) ?: continue
            if (line.all { it in "|:- \t*_=" }) continue
            val text = line.replace(links, "$1").replace(url, " ")
                .replace(markers) { if (it.value == "|") " " else "" }
                .replace(spaces, " ").replace(beforePunctuation, "").trim()
            var start = 0
            var i = 0
            while (i < text.length) {
                val ch = text[i]
                val next = i + Character.charCount(text.codePointAt(i))
                if (next - start > maxLength) {
                    text.substring(start, i).trim().takeIf(String::isNotEmpty)?.let(::add)
                    start = i
                }
                i = next
                if (ch in ends || (ch == '.' && (i == text.length || text[i].isWhitespace() || text[i] in closing))) {
                    while (i < text.length && i - start < maxLength && (text[i] in ends || text[i] in closing)) i++
                    text.substring(start, i).trim().takeIf(String::isNotEmpty)?.let(::add)
                    start = i
                }
            }
            text.substring(start).trim().takeIf(String::isNotEmpty)?.let(::add)
        }
    }
}
