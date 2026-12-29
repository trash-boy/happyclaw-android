package io.happyclaw.kit

import org.junit.Assert.assertEquals
import org.junit.Test

class PlainTextPreviewTest {
    @Test fun removesFormattingAndKeepsLinkLabels() {
        assertEquals("HappyClaw 使用 file_name，访问 文档。", plainTextPreview("**HappyClaw** 使用 `file_name`，访问 [文档](https://example.com \"title\")。"))
        assertEquals("粗体 斜体 删除", plainTextPreview("__粗体__ *斜体* ~~删除~~"))
    }

    @Test fun keepsCodePunctuationButRemovesFencesAndLanguage() {
        assertEquals("示例 val x = a * b; `value`", plainTextPreview("示例\n\n```kotlin\nval x = a * b;\n```\n\n`` `value` ``"))
    }

    @Test fun omittingBlocksForSpeechPreservesInlineTextAndLeavesSessionPreviewsUnchanged() {
        val markdown = "检查 `main`\n\n    debug()\n\n```kt\nrun()\n```\n\n完成 ```trace```"
        assertEquals("检查 main 完成", plainTextPreview(markdown, omitCodeBlocks = true))
        assertEquals("检查 main debug() run() 完成 trace", plainTextPreview(markdown))
    }

    @Test fun flattensHeadingsQuotesListsAndWhitespace() {
        assertEquals("标题 引用 第一项 第二项", plainTextPreview("# 标题\n\n> 引用\n\n- 第一项\n- 第二项\n"))
        assertEquals("待办 完成", plainTextPreview("- [ ] 待办\n- [x] 完成"))
    }

    @Test fun handlesImagesReferenceLinksAndAutolinks() {
        assertEquals("截图 说明 https://example.com", plainTextPreview("![截图](image.png) [说明][doc] <https://example.com>\n\n[doc]: https://example.com"))
    }

    @Test fun stripsEmphasisAroundBareUrlsWithoutChangingUrlPunctuation() {
        val url = "https://chat.example.com/docs/"
        assertEquals(url, plainTextPreview("**$url**"))
        assertEquals("访问 $url。", plainTextPreview("访问 **$url**。"))
        assertEquals(url, plainTextPreview("__${url}__"))
        assertEquals("访问 $url。", plainTextPreview("访问 __${url}__。"))
        assertEquals("$url https://example.com/file_name?a=1&b=2", plainTextPreview("**$url** **https://example.com/file_name?a=1&b=2**"))
        assertEquals("**$url**", plainTextPreview("`**$url**`"))
        assertEquals("**$url**。", plainTextPreview("\\*\\*$url\\*\\*。"))
    }

    @Test fun preservesPlainTextEscapesAndEntities() {
        assertEquals("file_name 2 * 3 < 4 & > 1", plainTextPreview("file_name 2 * 3 < 4 & > 1"))
        assertEquals("*literal* & 中文", plainTextPreview("\\*literal\\* &amp; &#20013;文"))
        assertEquals("", plainTextPreview(" \n\t"))
    }
}
