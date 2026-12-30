package io.happyclaw.kit

import org.junit.Assert.*
import org.junit.Test
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser

class CjkMarkdownTest {
    @Test fun cjkPunctuationParsesAsEmphasisAndStripsInPreview() {
        for ((source, expected) in listOf(
            "**10:00（北京时间）**自动签到" to "10:00（北京时间）自动签到",
            "请**（立即签到）**继续" to "请（立即签到）继续",
            "前文**中文。**后文" to "前文中文。后文",
            "前文*（强调）*后文" to "前文（强调）后文",
            "**中文！**继续，**中文？**结束" to "中文！继续，中文？结束",
            "普通 **bold** 中文" to "普通 bold 中文")) {
            val prepared = cjkFriendlyMarkdown(source)
            val root = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(prepared)
            fun emphasis(node: ASTNode): Boolean = node.type == MarkdownElementTypes.STRONG || node.type == MarkdownElementTypes.EMPH || node.children.any(::emphasis)
            assertTrue(source, emphasis(root))
            assertEquals(source, expected, plainTextPreview(source))
            assertEquals(prepared, cjkFriendlyMarkdown(prepared))
        }
    }
    @Test fun starScanIsLinearWithoutPrefixCopiesEvenForLongEscapeRuns() {
        val source = ("* **普通** 列表，**继续\n" + "\\".repeat(127) + "*文\n").repeat(4096)
        var reads = 0
        val input = object : CharSequence {
            override val length get() = source.length
            override fun get(index: Int): Char { reads++; return source[index] }
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = error("substring copy")
        }
        var insertions = 0
        forEachCjkInsertion(input) { _, _ -> insertions++ }
        assertEquals(4096, insertions)
        assertTrue("$reads reads for ${source.length} characters", reads <= 5 * source.length)
        assertEquals(4096, cjkFriendlyMarkdown(source).count { it == '\u200B' })
    }

    @Test fun noOpReturnsOriginalAndBackslashParityOnlyEscapesOneStar() {
        for (text in listOf("", "*", "**中文**", "* plain\n".repeat(10_000), "\\*中文", "\\\\\\*中文")) {
            assertSame(text, cjkFriendlyMarkdown(text))
        }
        assertEquals("\\\\\u200B*中文", cjkFriendlyMarkdown("\\\\*中文"))
        assertEquals("\\*\u200B*中文", cjkFriendlyMarkdown("\\**中文"))
        assertEquals("中***\u200B（例）\u200B***文", cjkFriendlyMarkdown("中***（例）***文"))
    }

    @Test fun protectsOnlyLiteralRangesWhenLiveEmphasisIsAlsoPresent() {
        val prefix = "[文](out/图）**继续.png) `例）**继续` "
        assertEquals(prefix + "例）\u200B**继续", cjkFriendlyMarkdown(prefix + "例）**继续"))
    }

    @Test fun codeAndEscapedStarsStayLiteral() {
        for (source in listOf("`**中文）**继续`", "`` **中文）**继续 ``", "```md\n**中文）**继续\n```", "~~~\n**中文）**继续\n~~~", "    **中文）**继续", "\\*\\*中文）\\*\\*继续")) {
            assertEquals(source, cjkFriendlyMarkdown(source))
        }
        assertEquals("**中文）**继续", plainTextPreview("`**中文）**继续`"))
        assertEquals("**中文）**继续", plainTextPreview("\\*\\*中文）\\*\\*继续"))
    }
}
