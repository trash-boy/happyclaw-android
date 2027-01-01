package io.happyclaw.domain

import io.happyclaw.domain.BriefingInboxItem.Kind
import io.happyclaw.kit.*
import org.junit.Assert.*
import org.junit.Test

class CarCommuteBriefingBuilderTest {
    private val builder = CarCommuteBriefingBuilder
    private val early = "2026-01-02T08:00:00+08:00"
    private val late = "2026-01-02T01:00:00Z"
    private val morning = AutomationItem("morning", "**研发晨报**", prompt = "不要朗读提示词")
    private val checkIn = AutomationItem("check", "签到")
    private fun result(id: String, text: String) = ChatMessage(id, "chat", "automation", "", text, late,
        sourceKind = "scheduled_task_result", automation = AutomationOrigin("morning", "晨报", id))

    @Test fun restUsesOpenStartClosedEndAndOnlyStillPendingApprovals() {
        val start = java.time.Instant.parse("2026-01-02T00:00:00Z").toEpochMilli()
        val item = WorkItem("1", "请确认", "waiting_human", updatedAt = late)
        val work = listOf(item, item.copy(id = "2", title = "进入时已有", updatedAt = early),
            item.copy(id = "3", updatedAt = null), item.copy(id = "4", updatedAt = "?") ,
            item.copy(id = "5", updatedAt = "2026-01-02T01:00:00.001Z"),
            item.copy(id = "6", status = "running"), item.copy(id = "7", stage = "answer"),
            item.copy(id = "8", updatedAt = "2026-01-02T08:01:00+08:00"),
            item.copy(id = "8", status = "ended"), item.copy(id = "9", stage = "ended"),
            item.copy(id = "10", status = "open", title = "新审批", stage = "approval", updatedAt = "2026-01-02T08:00:00.001+08:00"))
        fun pending(end: Long) = builder.duringRest(start, end, work, emptyList(), emptyMap(), emptyList())
        assertEquals(listOf("请确认", "新审批"), pending(start + 3_600_000).map { it.title })
        assertTrue(pending(start).isEmpty())
        assertTrue(pending(start - 1).isEmpty())
    }

    @Test fun restIncludesAnswersExactlyLikeBuildButExcludesResolvedAndOutOfWindowQuestions() {
        val end = java.time.Instant.parse(late).toEpochMilli()
        val question = WorkItem("q", "选择方案", status = "open", stage = "answer", updatedAt = late)
        val waiting = question.copy(id = "w", title = "补充信息", status = "waiting_human")
        val work = listOf(question, waiting, question.copy(id = "atStart", title = "旧问题", updatedAt = early),
            question.copy(id = "resolved", title = "已答", updatedAt = "2026-01-02T00:59:00Z"),
            question.copy(id = "resolved", stage = "working"),
            question.copy(id = "ended", title = "已结束", status = "completed"),
            question.copy(id = "invalid", title = "无时间", updatedAt = null))
        val digest = builder.duringRest(end - 3_600_000, end, work, emptyList(), emptyMap(), emptyList())
        assertEquals(listOf("选择方案", "补充信息"), digest.map { it.title })
        assertEquals(builder.build(workItems = listOf(question, waiting)), digest)
    }

    @Test fun restUsesCompletionTimeAndDoesNotReviveMutedOrOldRunsThroughTimeline() {
        val end = java.time.Instant.parse(late).toEpochMilli()
        val run = AutomationRunRecord("new", "success", early, late, "**任务完成**")
        val runs = mapOf(morning.id to listOf(run, run.copy(id = "muted", silenced = true),
            run.copy(id = "old", finishedAt = early), run.copy(id = "no", finishedAt = "bad"),
            run.copy(id = "reading", status = "running"), run.copy(id = "fail", status = "failed", summary = "未读"),
            run.copy(id = "read", status = "failed", readAt = late, summary = "已读")),
            "unknown" to listOf(run.copy(id = "fallback", startedAt = late, finishedAt = null, summary = "签到")))
        val messages = listOf("new", "muted", "old", "fail", "reading", "no").map { result(it, "忽略") } +
            result("other", "会话简报").copy(automation = AutomationOrigin("other", "会话", "other")) +
            result("prompt", "提示词").copy(sourceKind = "scheduled_task_prompt")
        val cards = builder.duringRest(end - 1000, end, emptyList(), listOf(morning), runs, messages)
        assertEquals(4, cards.size)
        assertTrue(cards.any { it.speech == "最新简报，研发晨报。任务完成。" })
        assertTrue(cards.any { "会话简报" in it.speech })
        assertTrue(cards.any { "签到" in it.speech })
        assertTrue(cards.any { "未读" in it.speech })
        assertTrue(builder.duringRest(end, end + 1, emptyList(), listOf(morning), runs, messages).isEmpty())
    }

    @Test fun restUsesNestedRunIdWhenTheTopLevelIdIsBlank() {
        val end = java.time.Instant.parse(late).toEpochMilli()
        val muted = AutomationRunRecord("muted", "success", finishedAt = late, silenced = true)
        val old = AutomationRunRecord("old", "success", finishedAt = early)
        fun wake(message: ChatMessage) = builder.duringRest(end - 1000, end, emptyList(), listOf(morning),
            mapOf(morning.id to listOf(muted, old)), listOf(message))
        assertTrue(wake(result("muted", "静默结果").copy(automationRunId = "")).isEmpty())
        assertTrue(wake(result("old", "过期结果").copy(automationRunId = " ")).isEmpty())
        val fresh = result("new", "本次简报").copy(automationRunId = "")
        assertEquals("最新简报，研发晨报。本次简报。", wake(fresh).single().speech)
        assertTrue(wake(fresh.copy(automationRunId = "muted")).isEmpty())
    }

    @Test fun cleansFormattingAndLinksWithoutReadingCodeOrSwallowingFollowingSentences() {
        val url = "https://example.org/" + "x".repeat(200)
        val raw = "# **早安**\n> - [构建]($url) `通过`\n```kt\nsecret()\n```\n1. 详情 $url。请查收。\n~~~js\ncode\n~~~"
        assertEquals("早安 构建 通过 详情。请查收", builder.clean(raw, 140))
        assertEquals("说明", builder.clean("说明\n```未闭合\nsecret", 140))
        assertEquals("好…", builder.clean("好🚙结束", 2))
        assertEquals("", builder.clean(null, 40))
    }

    @Test fun skipsIndentedAndVariableLengthFencesWithoutDroppingFollowingSpeech() {
        for (block in listOf(
            "    println(\"CODE_ONLY\")\n    more()",
            "\tprintln(\"CODE_ONLY\")",
            "````kt\nval delimiter = \"```\"\n```\nprintln(\"CODE_ONLY\")\n````",
            "~~~~js\n~~~\nsecret()\n~~~~~",
        )) {
            val queue = builder.build(messages = listOf(result("r", "构建成功。\n\n$block\n\n继续验收。")))
            assertEquals(block, "最新简报，晨报。构建成功。 继续验收。", queue.single().speech)
        }
        assertTrue(builder.build(messages = listOf(result("r", "    codeOnly()"))).isEmpty())
        assertEquals("保留 行内 内容", builder.clean("保留 `行内` 内容", 140))
    }

    @Test fun keepsLinkLabelAndFollowingSentenceWhenDestinationContainsParentheses() {
        val path = "https://example.org/build(v2)/" + "x".repeat(180)
        val queue = builder.build(messages = listOf(result("r", "构建成功。\n\n[查看报告]($path)\n\n继续验收。")))
        assertEquals("最新简报，晨报。构建成功。 查看报告 继续验收。", queue.single().speech)
    }

    @Test fun emptyInboxContentDoesNotHideLaterActionableCardsWithTheSameWorkId() {
        val empty = BriefingInboxItem(Kind.Question, "**", "https://example.org", "a")
        val queue = builder.build(
            inbox = listOf(empty, empty.copy(workId = "b"), BriefingInboxItem(Kind.Approval, "确认合并", "", "b")),
            workItems = listOf(WorkItem("a", "部署", "running"), WorkItem("b", "重复", "waiting_human")),
        )
        assertEquals(listOf("确认合并", "部署"), queue.map { it.title })
    }

    @Test fun numericOffsetsCanWinOverUtcAndMalformedTimesForBothReportsAndWork() {
        val newest = "2026-01-02T09:30:00+08:00"
        val queue = builder.build(
            automations = listOf(morning), runs = mapOf(morning.id to listOf(
                AutomationRunRecord("invalid", "completed", finishedAt = "unknown", summary = "无时间"),
                AutomationRunRecord("utc", "completed", finishedAt = late, summary = "旧"),
                AutomationRunRecord("offset", "completed", finishedAt = newest, summary = "新"))),
            workItems = listOf(WorkItem("1", "无时间", "open", updatedAt = "unknown"),
                WorkItem("2", "旧工作", "open", updatedAt = late), WorkItem("3", "新工作", "open", updatedAt = newest)),
        )
        assertEquals("最新简报，研发晨报。新。", queue.first().speech)
        assertEquals(listOf("新工作", "旧工作", "无时间"), queue.drop(1).map { it.title })
    }

    @Test fun onlyTheLatestUsableSummaryPerTaskIsReadBeforePendingInboxAndActiveWork() {
        val queue = builder.build(
            listOf(morning, checkIn), mapOf(
                morning.id to listOf(AutomationRunRecord("old", "success", early, summary = "过期"),
                    AutomationRunRecord("r", "completed", early, late, "**已通过**")),
                checkIn.id to listOf(AutomationRunRecord("b", "success", early, summary = "完成"))),
            listOf(result("r", "重复的会话消息")),
            listOf(BriefingInboxItem(Kind.Approval, "审批", "构建", "1"), BriefingInboxItem(Kind.Question, "继续吗？", "项目")),
            listOf(WorkItem("1", "审批", "waiting_human", summary = "不要读两次"),
                WorkItem("2", "发布", "open", updatedAt = early), WorkItem("3", "测试", "running", updatedAt = late),
                WorkItem("4", "**发布**", "running", updatedAt = "昨天"), WorkItem("5", "核对", "waiting_human")),
        )
        assertEquals(listOf("研发晨报", "签到", "继续吗？", "审批", "测试", "发布", "核对"), queue.map { it.title })
        assertEquals("最新简报，研发晨报。已通过。", queue.first().speech)
        assertTrue(queue.last().speech.startsWith("待您确认"))
    }

    @Test fun timelineFallbackSkipsPromptsSilencedAndFailedRunsAndCapsLength() {
        val messages = listOf(result("hidden", "保密"), result("fail", "失败"), result("p", "提示").copy(sourceKind = "scheduled_task_prompt"),
            result("normal", "聊天").copy(sourceKind = null), result("latest", "好".repeat(500)))
        val queue = builder.build(listOf(morning), mapOf(morning.id to listOf(
            AutomationRunRecord("hidden", "success", silenced = true, summary = "保密"),
            AutomationRunRecord("fail", "error", summary = "失败"))), messages)
        assertEquals("最新简报，研发晨报。${"好".repeat(140)}…", queue.single().speech)
    }

    @Test fun emptyAndNonActionableDataDoNotProduceCards() {
        assertTrue(builder.build().isEmpty())
        assertTrue(builder.build(listOf(morning), mapOf(morning.id to listOf(
            AutomationRunRecord("r", "running", summary = "暂存"), AutomationRunRecord("done", "completed"))),
            listOf(result("x", "```code```")), listOf(BriefingInboxItem(Kind.Question, null, "  ")),
            listOf("ended", "completed", "cancelled", "unknown").map { WorkItem(it, "任务", it) }).isEmpty())
    }

    @Test fun stableIdsSurviveSharedPrefixesAnd24HourWindowFiltersStaleReportsOnly() {
        val now = java.time.Instant.parse("2026-01-02T12:00:00Z")
        val freshTime = "2026-01-02T06:00:00Z"
        val staleTime = "2025-12-30T06:00:00Z"
        val sharedPrefix = "长标题前缀".repeat(10)
        val queue = builder.build(
            automations = listOf(morning, checkIn),
            runs = mapOf(
                morning.id to listOf(AutomationRunRecord("run-fresh", "completed", finishedAt = freshTime, summary = "第一要点。第二要点。第三要点。第四要点。")),
                checkIn.id to listOf(AutomationRunRecord("run-stale", "completed", finishedAt = staleTime, summary = "两天前的签到")),
            ),
            workItems = listOf(
                WorkItem("w-1", "$sharedPrefix-甲", "working", summary = "${"摘要".repeat(80)}A", updatedAt = freshTime),
                WorkItem("w-2", "$sharedPrefix-乙", "working", summary = "${"摘要".repeat(80)}B", updatedAt = freshTime),
                WorkItem("w-stale-work", "旧进行中", "working", summary = "超时", updatedAt = staleTime),
                WorkItem("w-stale-approval", "仍待批准", "waiting_human", summary = "必须保留", updatedAt = staleTime),
            ),
            now = now,
        )
        assertEquals(listOf("report:morning:run-fresh", "work:w-1", "work:w-2", "work:w-stale-approval"), queue.map { it.id })
        assertEquals(listOf("第一要点", "第二要点", "第三要点"), queue.first().bullets)
    }
}
