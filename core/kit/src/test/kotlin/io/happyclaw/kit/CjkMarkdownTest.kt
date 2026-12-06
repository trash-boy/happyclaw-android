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
    @Test fun codeAndEscapedStarsStayLiteral() {
        for (source in listOf("`**中文）**继续`", "`` **中文）**继续 ``", "```md\n**中文）**继续\n```", "~~~\n**中文）**继续\n~~~", "    **中文）**继续", "\\*\\*中文）\\*\\*继续")) {
            assertEquals(source, cjkFriendlyMarkdown(source))
        }
        assertEquals("**中文）**继续", plainTextPreview("`**中文）**继续`"))
        assertEquals("**中文）**继续", plainTextPreview("\\*\\*中文）\\*\\*继续"))
    }
}
