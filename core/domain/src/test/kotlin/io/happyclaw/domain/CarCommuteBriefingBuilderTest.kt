package io.happyclaw.domain

import io.happyclaw.domain.BriefingInboxItem.Kind
import io.happyclaw.kit.*
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

class CarCommuteBriefingBuilderTest {
    private val clock = Clock.fixed(Instant.parse("2026-01-02T02:00:00Z"), ZoneOffset.UTC)
    private val builder = CarCommuteBriefingBuilder(clock, ZoneId.of("Asia/Shanghai"))
    private val early = "2026-01-02T08:00:00+08:00"
    private val late = "2026-01-02T01:00:00Z"
    private val morning = AutomationItem("morning", "**研发晨报**", prompt = "不要朗读提示词")
    private val checkIn = AutomationItem("check", "签到")
    private fun result(id: String, text: String) = ChatMessage(id, "chat", "automation", "", text, late,
        sourceKind = "scheduled_task_result", automation = AutomationOrigin("morning", "晨报", id))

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
        assertEquals(listOf("研发晨报", "签到", "继续吗？", "审批", "测试", "发布", "发布", "核对"), queue.map { it.title })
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

    @Test fun localMidnightAndYesterdayFallbackUseTheInjectedZoneForRunsAndTimeline() {
        val utc = CarCommuteBriefingBuilder(clock)
        val midnight = "2026-01-01T16:00:00Z"
        val before = "2026-01-01T23:59:59+08:00"
        val message = result("r", "跨日").copy(timestamp = midnight)
        assertEquals("最新简报，晨报。跨日。", builder.build(messages = listOf(message)).single().speech)
        assertEquals("2026年1月1日简报，晨报。跨日。", utc.build(messages = listOf(message)).single().speech)
        val run = AutomationRunRecord("a", "success", startedAt = before, summary = "昨日")
        fun speech(record: AutomationRunRecord) = builder.build(listOf(morning), mapOf(morning.id to listOf(record))).single().speech
        assertEquals("2026年1月1日简报，研发晨报。昨日。", speech(run))
        assertEquals("最新简报，研发晨报。今日。", speech(run.copy(finishedAt = midnight, summary = "今日")))
    }

    @Test fun onlyMissingOrBlankFinishTimesFallBackToTheStartTime() {
        val run = AutomationRunRecord("r", "success", startedAt = early, summary = "构建通过")
        fun queue(record: AutomationRunRecord) = builder.build(listOf(morning), mapOf(morning.id to listOf(record)))

        for (finish in listOf(null, "", " \t ")) {
            val record = run.copy(finishedAt = finish)
            assertEquals("最新简报，研发晨报。构建通过。", queue(record).single().speech)
            val yesterday = record.copy(startedAt = "2026-01-01T23:59:59+08:00")
            assertEquals("2026年1月1日简报，研发晨报。构建通过。", queue(yesterday).single().speech)
            assertTrue(queue(record.copy(startedAt = "2025-12-27T02:00:00Z")).isEmpty())
            assertTrue(queue(record.copy(startedAt = "bad")).isEmpty())
        }
        assertTrue(queue(run.copy(finishedAt = "bad")).isEmpty())
        assertTrue(queue(run.copy(finishedAt = "2026-01-02T02:00:01Z")).isEmpty())
    }

    @Test fun malformedFutureStaleAndRedeliveredReportsNeverBecomeTodaysDigest() {
        for (timestamp in listOf(null, "", "bad", "2026-02-30T01:00:00Z", "2026-01-02T02:00:01Z",
            "2025-12-27T02:00:00Z", "2025-12-31T15:59:59Z")) {
            val run = AutomationRunRecord("r", "success", finishedAt = timestamp, summary = "过时")
            assertTrue(builder.build(listOf(morning), mapOf(morning.id to listOf(run)), listOf(result("r", "重复"))).isEmpty())
            val delayed = result("msg", "旧简报").copy(timestamp = timestamp.orEmpty(), deliveryStatus = "released", deliveryUpdatedAt = late)
            assertTrue(builder.build(messages = listOf(delayed)).isEmpty())
        }
        val evening = CarCommuteBriefingBuilder(Clock.fixed(Instant.parse("2026-01-02T22:00:00Z"), ZoneOffset.UTC))
        val oldest = result("a", "简报").copy(timestamp = "2026-01-01T10:00:00Z")
        assertTrue(evening.build(messages = listOf(oldest)).single().speech.startsWith("2026年1月1日"))
        assertTrue(evening.build(messages = listOf(oldest.copy(timestamp = "2026-01-01T09:59:59Z"))).isEmpty())
    }

    @Test fun businessIdentitySurvivesIdenticalTruncationAndOnlyMissingIdsFallBackToText() {
        val prefix = "相".repeat(140)
        val work = WorkItem("one", "同名", "open", summary = prefix + "甲")
        val second = work.copy(id = "two", summary = prefix + "乙")
        val cards = builder.build(workItems = listOf(work, second, work.copy(title = "重复")))
        assertEquals(listOf("同名", "同名"), cards.map { it.title })
        assertEquals(cards.first().speech, cards.last().speech)
        val question = BriefingInboxItem(Kind.Question, "确认", "内容", businessId = "a")
        val anonymous = question.copy(businessId = null)
        val inbox = builder.build(inbox = listOf(question, question.copy(title = "重复"), question.copy(businessId = "b"),
            question.copy(kind = Kind.Failure), anonymous, anonymous.copy(businessId = " ")))
        assertEquals(List(4) { "确认" }, inbox.map { it.title })
        assertTrue(inbox.last().speech.startsWith("定时任务失败"))
        val run = AutomationRunRecord("r", "success", late, summary = "相同")
        assertEquals(2, builder.build(listOf(morning, morning.copy(id = "other")),
            mapOf(morning.id to listOf(run), "other" to listOf(run))).size)
        val sameRunId = result("r", "相同").copy(automation = AutomationOrigin("other", morning.name, "r"))
        assertEquals(2, builder.build(listOf(morning), mapOf(morning.id to listOf(run)), listOf(sameRunId)).size)
        val approval = BriefingInboxItem(Kind.Approval, work.title, "同名", workId = work.id)
        assertEquals(2, builder.build(inbox = listOf(approval, approval.copy(workId = second.id)),
            workItems = listOf(work, second)).size)
    }

    @Test fun emptyAndNonActionableDataDoNotProduceCards() {
        assertTrue(builder.build().isEmpty())
        assertTrue(builder.build(listOf(morning), mapOf(morning.id to listOf(
            AutomationRunRecord("r", "running", summary = "暂存"), AutomationRunRecord("done", "completed"))),
            listOf(result("x", "```code```")), listOf(BriefingInboxItem(Kind.Question, null, "  ")),
            listOf("ended", "completed", "cancelled", "unknown").map { WorkItem(it, "任务", it) }).isEmpty())
    }
}
