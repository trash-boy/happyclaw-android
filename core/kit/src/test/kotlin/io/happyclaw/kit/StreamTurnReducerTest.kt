package io.happyclaw.kit

import org.junit.Assert.*
import org.junit.Test

class StreamTurnReducerTest {
    @Test
    fun reducesFullTurn() {
        val r = StreamTurnReducer()
        r.start(1000.0)
        r.apply(StreamEventPayload("thinking_start"), 1000.0)
        r.apply(StreamEventPayload("thinking_delta", text = "**检查鉴权中间件**\n先读取 auth.ts"), 1100.0)
        r.apply(StreamEventPayload("thinking_end", thinkingDurationMs = 420), 1420.0)
        r.apply(
            StreamEventPayload(
                "tool_use_start",
                toolUseId = "call_1",
                toolName = "Read",
                toolInputSummary = "src/middleware/auth.ts",
            ),
            1500.0,
        )
        r.apply(
            StreamEventPayload(
                "tool_result",
                toolUseId = "call_1",
                toolResultPreview = "170 lines read",
                isError = false,
            ),
            1700.0,
        )
        r.apply(StreamEventPayload("text_delta", text = "已完成 "), 1800.0)
        r.apply(StreamEventPayload("text_delta", text = "Bearer 认证改造。"), 1900.0)
        r.finish(2000.0)
        assertEquals("已完成 Bearer 认证改造。", r.partialText)
        assertFalse(r.isStreaming)
        assertEquals(2, r.steps.size)
        assertEquals(StepKind.thinking, r.steps[0].kind)
        assertEquals("检查鉴权中间件", r.steps[0].title)
        assertEquals(420, r.steps[0].durationMs)
        assertEquals("Read", r.steps[1].toolName)
        assertEquals(StepStatus.done, r.steps[1].status)
        assertEquals("170 lines read", r.steps[1].resultPreview)
    }

    @Test
    fun handlesTasksErrorsAndReset() {
        val r = StreamTurnReducer()
        r.apply(StreamEventPayload("commentary", text = "正在扫描仓库", progress = true), 100.0)
        r.apply(StreamEventPayload("task_start", taskId = "t1", taskDescription = "运行测试"), 200.0)
        r.apply(StreamEventPayload("task_progress", taskId = "t1", summary = "执行中 50%"), 300.0)
        r.apply(
            StreamEventPayload(
                "task_notification",
                taskId = "t1",
                taskStatus = "failed",
                summary = "退出码 1",
            ),
            400.0,
        )
        r.apply(StreamEventPayload("tool_use_start", toolUseId = "b1", toolName = "Bash"), 500.0)
        r.apply(
            StreamEventPayload(
                "tool_result",
                toolUseId = "b1",
                toolResultPreview = "Permission denied",
                isError = true,
            ),
            600.0,
        )
        assertEquals(3, r.steps.size)
        assertEquals(true, r.steps[0].progress)
        assertEquals(StepStatus.error, r.steps[1].status)
        assertEquals("退出码 1", r.steps[1].summary)
        assertEquals(StepStatus.error, r.steps[2].status)
        r.reset()
        assertTrue(r.steps.isEmpty())
        assertTrue(r.partialText.isEmpty())
        assertFalse(r.isStreaming)
        assertNull(r.runStartedAt)
    }

    @Test
    fun isolatesNestedSubagentThinking() {
        val r = StreamTurnReducer()
        r.start(1000.0)
        r.apply(StreamEventPayload("thinking_start"), 1000.0)
        r.apply(StreamEventPayload("thinking_delta", text = "**主任务分析**\n检查根因"), 1100.0)
        listOf(
                "thinking_start",
                "thinking_delta",
                "thinking_end",
                "text_delta",
                "commentary",
                "tool_use_start",
                "tool_progress",
                "tool_result",
            )
            .forEach {
                r.apply(
                    StreamEventPayload(
                        it,
                        text = "子任务内部思考",
                        parentToolUseId = "sub_1",
                        isNested = true,
                    ),
                    1250.0,
                )
            }
        assertTrue(r.isThinkingActive)
        assertEquals("", r.partialText)
        assertFalse(r.combinedThinkingText.contains("子任务内部思考"))
        assertEquals("主任务分析", r.latestThinkingTitle)
        assertEquals("思考中", r.phaseLabel)
        r.apply(StreamEventPayload("thinking_end", thinkingDurationMs = 500), 1500.0)
        assertFalse(r.isThinkingActive)
        assertEquals(500, r.totalThinkingDurationMs)
    }

    @Test
    fun snapshotHydrationIsIdempotent() {
        val r = StreamTurnReducer()
        val snapshot =
            StreamSnapshotPayload(
                partialText = "已定位到问题：",
                thinkingText = "**排查丢消息**\n核对 WS 路由",
                thinkingDurationMs = 1800,
                isThinking = true,
                activeTools =
                    listOf(
                        StreamSnapshotActiveTool(
                            "tool-1",
                            "Grep",
                            toolInputSummary = "new_message",
                        ),
                        StreamSnapshotActiveTool("nested", "Bash", isNested = true),
                    ),
                progress = listOf("检索关键代码"),
            )
        r.applySnapshot(snapshot, nowMs = 2000.0)
        r.applySnapshot(snapshot, nowMs = 2100.0)
        assertEquals(3, r.steps.size)
        assertTrue(r.isStreaming)
        assertTrue(r.combinedThinkingText.contains("排查丢消息"))
        assertEquals("Grep", r.activeToolSteps.single().toolName)
        r.applySnapshot(StreamSnapshotPayload(), nowMs = 2500.0)
        assertEquals("已定位到问题：", r.partialText)
    }

    @Test
    fun thinkingImplicitClosureAndFinishDuration() {
        val r = StreamTurnReducer()
        r.apply(StreamEventPayload("thinking_delta", text = "Reasoning"), 100.0)
        r.apply(StreamEventPayload("text_delta", text = "Answer"), 400.0)
        assertEquals(300, r.steps.single().durationMs)
        assertFalse(r.isThinkingActive)
        assertEquals("回复中", r.phaseLabel)
        r.apply(StreamEventPayload("thinking_start"), 500.0)
        r.finish(800.0)
        assertEquals(600, r.totalThinkingDurationMs)
    }

    @Test
    fun statusIdleAndSnapshotStartRules() {
        val r = StreamTurnReducer()
        r.apply(StreamEventPayload("status", statusText = "idle"), 1.0)
        assertFalse(r.isStreaming)
        r.applySnapshot(
            StreamSnapshotPayload(awaitingModel = true, thinkingStartedAt = 1000.0),
            nowMs = 2000.0,
        )
        assertEquals("等待模型响应", r.phaseLabel)
        assertEquals(1000.0, r.runStartedAt)
        r.applySnapshot(
            StreamSnapshotPayload(systemStatus = "compacting"),
            startedAt = 500.0,
            nowMs = 3000.0,
        )
        assertEquals(500.0, r.runStartedAt)
        assertEquals("压缩上下文中", r.phaseLabel)
    }

    @Test
    fun repeatedToolsMergeAndMissingToolIdFallsBack() {
        val r = StreamTurnReducer()
        r.apply(StreamEventPayload("tool_use_start", toolUseId = "t", toolName = "Read"), 1.0)
        r.apply(
            StreamEventPayload(
                "tool_use_start",
                toolUseId = "t",
                skillName = "review",
                toolInputSummary = "file",
            ),
            2.0,
        )
        assertEquals(1, r.steps.size)
        assertEquals("使用技能 review", r.phaseLabel)
        r.apply(
            StreamEventPayload("tool_progress", toolUseId = "t", toolInputSummary = "next file"),
            3.0,
        )
        r.apply(StreamEventPayload("tool_use_end"), 4.0)
        assertEquals("next file", r.steps.single().summary)
        assertEquals(StepStatus.done, r.steps.single().status)
    }

    @Test
    fun thinkingTitleFormatting() {
        assertEquals("Hello", StreamTurnReducer.extractThinkingTitle("\n ### **Hello**\nworld"))
        assertNull(StreamTurnReducer.extractThinkingTitle("\n# **  "))
        assertEquals("a".repeat(59) + "…", StreamTurnReducer.extractThinkingTitle("a".repeat(61)))
    }
}
