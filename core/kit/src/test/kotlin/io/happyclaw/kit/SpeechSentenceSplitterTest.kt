package io.happyclaw.kit

import org.junit.Assert.*
import org.junit.Test

class SpeechSentenceSplitterTest {
    @Test fun keepsProseAndLinkLabelsButNotCodeLinksOrTableSyntax() {
        val text = """
            ## **今天**天气好。Really?! Yes.
            ```kotlin
            secret()
            ```
            |项目|状态|
            |:---|---:|
            |[天气](https://example.org)|`晴`|
            > 1. ~~查看~~ https://example.org/${"a".repeat(200)}，再出发！
            ~~~
            unfinished code
        """.trimIndent()
        assertEquals(listOf("今天天气好。", "Really?!", "Yes.", "项目 状态", "天气 晴", "查看，再出发！"),
            SpeechSentenceSplitter.split(text))
    }

    @Test fun indentationIsInterpretedBeforeTrimming() {
        for (block in listOf("    private()", "\tprivate()", "    first()\n\n    second()", ">     private()")) {
            assertTrue(block, SpeechSentenceSplitter.split(block).isEmpty())
            assertEquals(block, listOf("开头。", "结尾。"), SpeechSentenceSplitter.split("开头。\n\n$block\n\n结尾。"))
        }
        assertEquals(listOf("保留正文。"), SpeechSentenceSplitter.split("   保留正文。"))
    }

    @Test fun onlyFencesInTheOpeningContainerCanCloseCode() {
        for (block in listOf(
            "```text\n> ```\nprivate()\n```",
            "```markdown\n> ```kotlin\n> private()\n> ```\n```",
            "~~~text\n- ~~~\nprivate()\n~~~~",
            "````\n```\nprivate()\n````",
            "> ```kotlin\n> private()\n> ```",
            "> ```text\n> > ```\n> private()\n> ```",
            "- ```text\n  private()\n  ```",
            "  ```text\n    ```\n# ```\nprivate()\n   ```   ",
            "> 1. ~~~text\n>    - ~~~\n>    private()\n>    ~~~",
        )) {
            assertEquals(block, listOf("开头。", "结尾。"), SpeechSentenceSplitter.split("开头。\n\n$block\n\n结尾。"))
        }
        assertTrue(SpeechSentenceSplitter.split("```text\r\n> ```\r\nprivate()").isEmpty())
    }

    @Test fun listContinuationIndentationAppliesToBothFenceEnds() {
        for (sample in listOf(
            "1. 安装。\n\n    ```sh\n   example()\n    ```",
            "- 安装。\n\n    ```sh\n  example()\n    ```",
            "- 安装。\n\n  ```sh\n  example()\n    ```",
            "1. **安装。**\n\n    ~~~sh\n    example()\n    ~~~",
            "> 1. 安装。\n>\n>     ```sh\n>    example()\n>     ```",
            "- 安装。\n\n  -\n    ```sh\n    example()\n    ```",
            "-\t安装。\n\n\t```sh\n\texample()\n\t```",
            "- 安装。\n\n      example()",
        )) {
            assertEquals(sample, listOf("安装。", "结尾。"), SpeechSentenceSplitter.split("$sample\n\n结尾。"))
        }
        assertTrue(SpeechSentenceSplitter.split("- \n    ```sh\n  example()\n    ```").isEmpty())
    }

    @Test fun containerEndAndInlineBackticksPreserveFollowingProse() {
        assertEquals(listOf("结尾。"), SpeechSentenceSplitter.split("> ```sh\n> example()\n\n结尾。"))
        for (prefix in listOf("", "- ", "> ", "1. ")) {
            val markdown = "${prefix}```flag``` 用于调试。\n下一段正文。"
            assertEquals(markdown, listOf("用于调试。", "下一段正文。"), SpeechSentenceSplitter.split(markdown))
        }
        assertEquals(listOf("标题", "正文"), SpeechSentenceSplitter.split("# 标题\r\n```sh\r\nexample()\r\n```\r\n正文"))
    }

    @Test fun decimalsQuotesAndSurrogatePairsStayTogether() {
        assertEquals(listOf("他说：“到啦！”", "It is 3.14.", "Ready?"),
            SpeechSentenceSplitter.split("他说：“到啦！”It is 3.14. Ready?"))
        val text = "a🚙b🚙🚙c。"
        for (limit in 2..7) {
            val chunks = SpeechSentenceSplitter.split(text, limit)
            assertEquals(text, chunks.joinToString(""))
            assertTrue(chunks.all { it.length <= limit && !it.first().isLowSurrogate() && !it.last().isHighSurrogate() })
        }
        assertTrue(SpeechSentenceSplitter.split(" \n```\nprivate\n```\n---").isEmpty())
        assertThrows(IllegalArgumentException::class.java) { SpeechSentenceSplitter.split(text, 1) }
    }
}
