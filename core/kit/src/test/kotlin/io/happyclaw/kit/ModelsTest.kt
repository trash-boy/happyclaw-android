package io.happyclaw.kit

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Cases ported from PlatformModelsTests and the durable message/trace API tests. */
class ModelsTest {
    @Test
    fun agentDefaults() {
        val p =
            HappyClawJson.decodeFromString<AgentProfile>(
                """{"id":"ag_01","name":"研究助手","avatar_emoji":"🧭","is_built_in":false,"workspace_count":3} """
            )
        assertEquals("🧭", p.avatarEmoji)
        assertEquals(3, p.workspaceCount)
        assertFalse(p.isBuiltIn)
        assertTrue(p.tags.isEmpty())
    }

    @Test
    fun realAgentAliases() {
        val p =
            HappyClawJson.decodeFromString<AgentProfile>(
                """{"id":"ag_main","name":"HappyClaw","is_default":true,"model":"gemini-4-argon-medium","updated_at":"2026-11-09T11:53:22.372Z"}"""
            )
        assertTrue(p.isBuiltIn)
        assertEquals("gemini-4-argon-medium", p.modelSummary)
    }

    @Test
    fun explicitAgentValuesWin() {
        val p =
            HappyClawJson.decodeFromString<AgentProfile>(
                """{"id":"a","name":"A","is_built_in":false,"is_default":true,"model_summary":"summary","model":"raw"}"""
            )
        assertFalse(p.isBuiltIn)
        assertEquals("summary", p.modelSummary)
    }

    @Test
    fun scheduleSummaries() {
        assertEquals(
            "0 9 * * 1-5",
            AutomationSchedule("cron", cronExpr = "0 9 * * 1-5").displaySummary,
        )
        assertEquals("每 15 分钟", AutomationSchedule("interval", intervalMs = 900000).displaySummary)
        assertEquals("每 1 分钟", AutomationSchedule("interval", intervalMs = 0).displaySummary)
        assertEquals("手动触发", AutomationSchedule("manual").displaySummary)
        assertEquals("单次执行", AutomationSchedule("once").displaySummary)
    }

    @Test
    fun automationServerAliases() {
        val p =
            HappyClawJson.decodeFromString<AutomationItem>(
                """{"id":"auto_1","name":"网关模型巡检","prompt":"","scriptCommand":"npx tsx check.ts","status":"active","silentWhenIdle":true,"nextFireAt":"next","lastFiredAt":"last"}"""
            )
        assertEquals("npx tsx check.ts", p.prompt)
        assertEquals("next", p.nextRunAt)
        assertEquals("last", p.lastRunAt)
        assertTrue(p.isActive)
    }

    @Test
    fun automationRunServerAliases() {
        val p =
            HappyClawJson.decodeFromString<AutomationRunRecord>(
                """{"id":"r","firedAt":"start","resultText":"所有检查通过","silenced":true}"""
            )
        assertEquals("start", p.startedAt)
        assertEquals("所有检查通过", p.summary)
        assertEquals("completed", p.status)
        assertTrue(p.silenced)
    }

    @Test
    fun memoryUnknownKindAndCamelDate() {
        val p =
            HappyClawJson.decodeFromString<WorkspaceMemoryItem>(
                """{"id":"m","kind":"future_kind","title":"future","updated_at":"old","updatedAt":"new"}"""
            )
        assertEquals(MemoryKind.fact, p.kind)
        assertEquals(1, p.revision)
        assertEquals("", p.content)
        assertEquals("new", p.updatedAt)
    }

    @Test
    fun sessionLatestMessageFallback() {
        val p =
            HappyClawJson.decodeFromString<SessionInfo>(
                """{"id":"s","name":"域名查询","latest_message":{"content":"已查到域名注册信息","timestamp":"2026-12-02T16:03:50.731Z"}}"""
            )
        assertEquals("已查到域名注册信息", p.lastMessagePreview)
        assertEquals("2026-12-02T16:03:50.731Z", p.lastActiveAt)
        assertEquals("", p.createdAt)
        assertEquals(
            p,
            HappyClawJson.decodeFromString<SessionInfo>(HappyClawJson.encodeToString(p)),
        )
    }

    @Test fun automationAndChannelMetadataSurviveRoundTrip() {
        val raw = """{"id":"automation-run-r1","chat_jid":"web:home#agent:main","sender":"automation","sender_name":"签到","timestamp":"2026-12-05T00:00:00Z","is_from_me":0,"source_kind":"automation_prompt","automation_run_id":"r1","automation":{"id":"a1","name":"每日签到","runId":"r1"},"source_jid":"feishu:group","channel_context":{"provider":"feishu","schemaVersion":1}}"""
        val message = HappyClawJson.decodeFromString<ChatMessage>(raw)
        assertEquals("r1", message.automationRunId)
        assertEquals("每日签到", message.automation?.name)
        assertEquals("feishu:group", message.sourceJid)
        assertEquals("feishu", message.channelContext?.get("provider")?.jsonPrimitive?.content)
        assertEquals(message, HappyClawJson.decodeFromString<ChatMessage>(HappyClawJson.encodeToString(message)))
    }

    @Test fun optionalSessionSenderAndAutomationPreviewMetadata() {
        val session = HappyClawJson.decodeFromString<SessionInfo>("""{"id":"s","name":"s","latest_message":{"content":"prompt","sender":"automation","source_kind":"automation_prompt","automation_run_id":"r","turn_id":"automation-run-r","is_from_me":false}}""")
        assertEquals("automation", session.latestMessage?.sender)
        assertEquals("r", session.latestMessage?.automationRunId)
        assertEquals(false, session.latestMessage?.isFromMe)
        val sqlite = HappyClawJson.decodeFromString<SessionInfo>("""{"id":"s","name":"s","latest_message":{"is_from_me":1}}""")
        assertEquals(true, sqlite.latestMessage?.isFromMe)
        assertEquals(session, HappyClawJson.decodeFromString<SessionInfo>(HappyClawJson.encodeToString(session)))
    }

    private val message =
        """{"id":"m","chat_jid":"web:home#agent:main","sender":"u1","sender_name":"Cosine","timestamp":"2026-12-06T08:00:00Z"}"""

    private fun message(vararg fields: Pair<String, JsonElement>): ChatMessage =
        HappyClawJson.decodeFromJsonElement(
            JsonObject(HappyClawJson.parseToJsonElement(message).jsonObject + fields)
        )

    @Test
    fun attachmentStringAndArray() {
        val raw = """[{"type":"image","data":"AQID","mimeType":"image/jpeg"}]"""
        for (value in listOf(JsonPrimitive(raw), HappyClawJson.parseToJsonElement(raw))) {
            val p = message("attachments" to value)
            assertEquals(1, p.attachments?.size)
            assertTrue(p.attachments!!.first().isImage)
            assertArrayEquals(byteArrayOf(1, 2, 3), p.attachments.first().decodedData)
        }
    }

    @Test
    fun invalidAttachmentsAreAbsent() {
        for (value in
            listOf(
                JsonPrimitive("not JSON"),
                JsonPrimitive("[]"),
                JsonArray(emptyList()),
                JsonNull,
                JsonPrimitive("[{}]"),
            )) assertNull(message("attachments" to value).attachments)
    }

    @Test
    fun sqliteBooleansAndDefaults() {
        val p = message("is_from_me" to JsonPrimitive(1), "has_trace" to JsonPrimitive(0))
        assertTrue(p.isFromMe)
        assertEquals(false, p.hasTrace)
        assertEquals("", p.content)
        assertFalse(message().isFromMe)
        assertNull(message().hasTrace)
    }

    @Test
    fun timelineFollowUpRules() {
        for (status in listOf("queued", "promoting", "cancelled", "subsumed")) {
            val p = message("delivery_status" to JsonPrimitive(status))
            assertTrue(p.isHiddenFollowUpInTimeline)
            assertFalse(p.copy(isFromMe = true).isHiddenFollowUpInTimeline)
        }
        assertEquals(
            "released-at",
            message(
                    "delivery_status" to JsonPrimitive("released"),
                    "delivery_updated_at" to JsonPrimitive("released-at"),
                )
                .displayTimestamp,
        )
    }

    @Test
    fun sparseQueuedFollowUpDefaultsAndAttachments() {
        val p =
            HappyClawJson.decodeFromString<QueuedFollowUp>(
                """{"id":"q","delivery_status":"promoting","attachments":"[{\"type\":\"image\",\"data\":\"AQID\"}]"}"""
            )
        assertEquals("", p.sender)
        assertTrue(p.isPromoting)
        assertEquals(1, p.attachments?.size)
    }

    @Test
    fun outgoingAttachmentOmitsLocalMetadata() {
        val p = OutgoingImageAttachment(data = "AQID", fileName = "private.jpg")
        val json = HappyClawJson.encodeToJsonElement(p).jsonObject
        assertEquals(setOf("type", "data", "mimeType"), json.keys)
        assertEquals("private.jpg", p.asMessageAttachment().name)
    }

    @Test
    fun traceThinkingAndFallbacks() {
        val trace =
            TurnTraceData(
                turnId = "t",
                thinking = " **复盘日志**\n定位到缓冲边界 ",
                thinkingDurationMs = 950,
                steps =
                    listOf(
                        StreamingStep(
                            id = "tool",
                            kind = StepKind.tool,
                            at = 1000.0,
                            status = StepStatus.done,
                        )
                    ),
            )
        assertEquals(2, trace.resolvedSteps.size)
        assertEquals("复盘日志", trace.resolvedSteps.first().title)
        val duration = TurnTraceData(turnId = "t", thinkingDurationMs = 300).resolvedSteps.single()
        assertEquals(300, duration.durationMs)
        assertNull(duration.text)
        val legacy =
            TurnTraceData(
                    turnId = "t",
                    trace =
                        listOf(
                            TurnTraceEventRecord(
                                kind = "subagent",
                                isError = true,
                                detail = "failed",
                            )
                        ),
                )
                .resolvedSteps
                .single()
        assertEquals(StepKind.task, legacy.kind)
        assertEquals(StepStatus.error, legacy.status)
        assertEquals("failed", legacy.resultPreview)
    }

    @Test
    fun traceDoesNotDuplicatePersistedThinking() {
        val step = StreamingStep(id = "t", kind = StepKind.thinking, at = 0.0, text = "persisted")
        assertEquals(
            listOf(step),
            TurnTraceData(turnId = "t", thinking = "duplicate", steps = listOf(step)).resolvedSteps,
        )
    }

    @Test
    fun usageTotalsAndIdentity() {
        val p = UsageModelStat("claude-sonnet-4-6", 1200, 800, 0.02)
        assertEquals(2000, p.totalTokens)
        assertEquals(p.model, p.id)
    }

    @Test
    fun workflowSnapshotDecoding() {
        val p =
            HappyClawJson.decodeFromString<WorkflowRunSnapshot>(
                """{"taskId":"t","summary":"summary","agents":[{"index":0,"label":"research","state":"done"}],"phases":[{"index":0,"title":"Review"}]}"""
            )
        assertEquals("t", p.id)
        assertEquals("0-research", p.agents.single().id)
        assertEquals(0, p.phases.single().id)
    }

    @Test
    fun modelSelectionWebParity() {
        val official =
            ModelOptionItem(
                model = "claude-opus-4-6",
                displayName = "Claude Opus 4.6",
                modelConfigId = "official",
                contextWindow = 1000000,
                efforts = listOf("low", "medium", "high", "max"),
                defaultEffort = "high",
            )
        val relay =
            ModelOptionItem(
                model = "",
                displayName = "由中转站决定",
                provider = "团队中转",
                modelConfigId = "relay",
                connectionKind = ModelConnectionKind.thirdParty,
            )
        val connections =
            listOf(
                ModelConnectionOption(
                    "official",
                    "Anthropic",
                    ModelConnectionKind.official,
                    models = listOf(official),
                ),
                ModelConnectionOption(
                    "relay",
                    "团队中转",
                    ModelConnectionKind.thirdParty,
                    models = listOf(relay),
                ),
            )
        val state =
            SessionModelSelectionState(
                defaultSource = ModelDefaultSource.agent,
                defaultModelConfigId = "official",
                defaultModel = "claude-opus-4-6",
                connections = connections,
                options = listOf(official, relay),
            )
        assertEquals("1M", official.formattedContextWindow)
        assertEquals("Claude Opus 4.6", state.triggerLabel)
        assertEquals("high", state.effectiveEffort)
        assertEquals(official.efforts, state.availableEfforts)
        val selected = state.copy(selectedModelConfigId = "relay", selectedModel = "")
        assertTrue(selected.isCustomSelection)
        assertTrue(selected.isSelected(relay))
        assertEquals("团队中转", selected.triggerLabel)
        assertEquals("默认连接失效", state.copy(defaultConnectionMissing = true).triggerLabel)
    }
}
