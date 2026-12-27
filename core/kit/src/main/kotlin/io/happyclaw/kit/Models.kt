package io.happyclaw.kit

import kotlinx.serialization.*
import kotlinx.serialization.json.*

@Serializable
enum class FollowUpMode {
    @SerialName("queue") queue,
    @SerialName("steer") steer;

    val rawValue
        get() =
            when (this) {
                queue -> "queue"
                steer -> "steer"
            }
}

@Serializable
enum class FollowUpQueueAction {
    @SerialName("steer") steer,
    @SerialName("cancel") cancel,
    @SerialName("edit") edit,
    @SerialName("move_up") moveUp,
    @SerialName("move_down") moveDown,
    @SerialName("interrupt_and_run") interruptAndRun;

    val rawValue
        get() =
            when (this) {
                steer -> "steer"
                cancel -> "cancel"
                edit -> "edit"
                moveUp -> "move_up"
                moveDown -> "move_down"
                interruptAndRun -> "interrupt_and_run"
            }
}

@Serializable
data class AuthStatusResponse(
    val initialized: Boolean,
    val deploymentMode: String? = null,
    val deploymentModeSource: String? = null,
) {}

@Serializable
data class UserPublic(
    val id: String,
    val username: String,
    @SerialName("display_name") val displayName: String? = null,
    val role: String = "admin",
    val status: String = "active",
    @SerialName("avatar_emoji") val avatarEmoji: String? = null,
    @SerialName("avatar_color") val avatarColor: String? = null,
    @SerialName("avatar_url") val avatarURL: String? = null,
) {}

@Serializable data class MeResponse(val user: UserPublic, val deploymentMode: String? = null) {}

@Serializable
data class WorkspaceGroup(
    val jid: String,
    val name: String,
    val folder: String,
    val addedAt: String? = null,
    val interactionMode: String? = "assistant",
    val workMode: String? = "single",
    val kind: String? = "web",
    val isHome: Boolean? = false,
    val isMyHome: Boolean? = false,
    val executionMode: String? = "host",
    val agentProfileName: String? = null,
    val agentProfileAvatarEmoji: String? = null,
    val pinnedAt: String? = null,
    val lastMessageTime: String? = null,
    val readOnly: Boolean? = false,
) {
    val id
        get() = jid

    val isPinned
        get() = !pinnedAt.isNullOrEmpty()

    fun withPinnedAt(value: String?) = copy(pinnedAt = value)
}

@Serializable
data class AutomationOrigin(val id: String = "", val name: String = "", val runId: String? = null)

@Serializable
data class SessionLatestMessage(
    val content: String = "",
    val timestamp: String? = null,
    val sender: String? = null,
    @SerialName("is_from_me") val isFromMe: Boolean? = null,
    @SerialName("source_kind") val sourceKind: String? = null,
    @SerialName("turn_id") val turnId: String? = null,
    @SerialName("automation_run_id") val automationRunId: String? = null,
)

@Serializable(with = SessionInfoSerializer::class)
data class SessionInfo(
    val id: String,
    val name: String,
    val kind: String? = "conversation",
    val status: String? = "idle",
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("last_active_at") val lastActiveAt: String? = null,
    @SerialName("pinned_at") val pinnedAt: String? = null,
    @SerialName("last_message_preview") val lastMessagePreview: String? = null,
    @SerialName("source_kind") val sourceKind: String? = null,
    @SerialName("latest_message") val latestMessage: SessionLatestMessage? = null,
    @SerialName("title_source") val titleSource: String? = null,
    @SerialName("thread_id") val threadId: String? = null,
    @SerialName("root_message_id") val rootMessageId: String? = null,
    @SerialName("automation_id") val automationId: String? = null,
    @SerialName("automation_name") val automationName: String? = null,
) {
    val isPinned
        get() = !pinnedAt.isNullOrEmpty()

    val canRename: Boolean
        get() = sourceKind !in setOf("native_thread", "feishu_thread") &&
            titleSource !in setOf("native_root", "feishu_root")

    val isRunning
        get() = status == "running"

    fun withPinnedAt(value: String?) = copy(pinnedAt = value)
}

@Serializable
internal data class SessionInfoWire(
    val id: String,
    val name: String,
    val kind: String? = null,
    val status: String? = null,
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("last_active_at") val lastActiveAt: String? = null,
    @SerialName("pinned_at") val pinnedAt: String? = null,
    @SerialName("last_message_preview") val lastMessagePreview: String? = null,
    @SerialName("source_kind") val sourceKind: String? = null,
    @SerialName("latest_message") val latestMessage: SessionLatestMessage? = null,
    @SerialName("title_source") val titleSource: String? = null,
    @SerialName("thread_id") val threadId: String? = null,
    @SerialName("root_message_id") val rootMessageId: String? = null,
    @SerialName("automation_id") val automationId: String? = null,
    @SerialName("automation_name") val automationName: String? = null,
)

object SessionInfoSerializer : KSerializer<SessionInfo> {
    override val descriptor = SessionInfoWire.serializer().descriptor

    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): SessionInfo {
        val input = decoder as JsonDecoder
        val v =
            input.json.decodeFromJsonElement(
                SessionInfoWire.serializer(),
                normalizeModel("SessionInfo", input.decodeJsonElement()),
            )
        return SessionInfo(
            id = v.id,
            name = v.name,
            kind = v.kind,
            status = v.status,
            createdAt = v.createdAt,
            lastActiveAt = v.lastActiveAt,
            pinnedAt = v.pinnedAt,
            lastMessagePreview = v.lastMessagePreview,
            sourceKind = v.sourceKind,
            latestMessage = v.latestMessage,
            titleSource = v.titleSource, threadId = v.threadId, rootMessageId = v.rootMessageId,
            automationId = v.automationId, automationName = v.automationName,
        )
    }

    override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, v: SessionInfo) {
        encoder.encodeSerializableValue(
            SessionInfoWire.serializer(),
            SessionInfoWire(
                id = v.id,
                name = v.name,
                kind = v.kind,
                status = v.status,
                createdAt = v.createdAt,
                lastActiveAt = v.lastActiveAt,
                pinnedAt = v.pinnedAt,
                lastMessagePreview = v.lastMessagePreview,
                sourceKind = v.sourceKind,
                latestMessage = v.latestMessage,
                titleSource = v.titleSource, threadId = v.threadId, rootMessageId = v.rootMessageId,
                automationId = v.automationId, automationName = v.automationName,
            ),
        )
    }
}

@Serializable
data class MessageAttachment(
    val type: String = "image",
    val data: String,
    val mimeType: String? = "image/jpeg",
    val name: String? = null,
    val hasOriginal: Boolean? = null,
    val originalBytes: Int? = null,
) {
    val id
        get() = "$type:${mimeType.orEmpty()}:${data.take(24)}:${data.length}:${originalBytes ?: 0}"

    val isImage
        get() = type == "image" || mimeType?.startsWith("image/") == true

    val decodedData: ByteArray?
        get() = runCatching { java.util.Base64.getMimeDecoder().decode(data) }.getOrNull()
}

@Serializable
data class OutgoingImageAttachment(
    @Transient val id: String = java.util.UUID.randomUUID().toString(),
    val type: String = "image",
    val data: String,
    val mimeType: String = "image/jpeg",
    @Transient val fileName: String? = null,
) {
    fun asMessageAttachment() =
        MessageAttachment(type = type, data = data, mimeType = mimeType, name = fileName)
}

@Serializable
data class UploadedFileResult(val name: String, val path: String, val size: Int? = null) {}

@Serializable(with = ChatMessageSerializer::class)
data class ChatMessage(
    val id: String,
    @SerialName("chat_jid") val chatJid: String,
    val sender: String,
    @SerialName("sender_name") val senderName: String,
    val content: String = "",
    val timestamp: String,
    @SerialName("is_from_me") val isFromMe: Boolean = false,
    @SerialName("turn_id") val turnId: String? = null,
    @SerialName("has_trace") val hasTrace: Boolean? = null,
    @SerialName("delivery_status") val deliveryStatus: String? = null,
    @SerialName("delivery_mode") val deliveryMode: String? = null,
    @SerialName("delivery_updated_at") val deliveryUpdatedAt: String? = null,
    @SerialName("delivery_run_id") val deliveryRunId: String? = null,
    @SerialName("source_kind") val sourceKind: String? = null,
    @SerialName("automation_run_id") val automationRunId: String? = null,
    val automation: AutomationOrigin? = null,
    @SerialName("source_jid") val sourceJid: String? = null,
    @SerialName("channel_context") val channelContext: kotlinx.serialization.json.JsonObject? = null,
    val steps: List<StreamingStep>? = null,
    val attachments: List<MessageAttachment>? = null,
    @SerialName("workflow_runs") val workflowRuns: List<WorkflowRunSnapshot>? = null,
    @SerialName("ingest_sequence") val ingestSequence: Long? = null,
    @SerialName("client_message_id") val clientMessageId: String? = null,
) {
    val isHiddenFollowUpInTimeline
        get() = !isFromMe && deliveryStatus in setOf("queued", "promoting", "cancelled", "subsumed")

    val displayTimestamp
        get() =
            if (!isFromMe && deliveryStatus == "released" && !deliveryUpdatedAt.isNullOrEmpty())
                deliveryUpdatedAt
            else timestamp
}

@Serializable
internal data class ChatMessageWire(
    val id: String,
    @SerialName("chat_jid") val chatJid: String,
    val sender: String,
    @SerialName("sender_name") val senderName: String,
    val content: String = "",
    val timestamp: String,
    @SerialName("is_from_me") val isFromMe: Boolean = false,
    @SerialName("turn_id") val turnId: String? = null,
    @SerialName("has_trace") val hasTrace: Boolean? = null,
    @SerialName("delivery_status") val deliveryStatus: String? = null,
    @SerialName("delivery_mode") val deliveryMode: String? = null,
    @SerialName("delivery_updated_at") val deliveryUpdatedAt: String? = null,
    @SerialName("delivery_run_id") val deliveryRunId: String? = null,
    @SerialName("source_kind") val sourceKind: String? = null,
    @SerialName("automation_run_id") val automationRunId: String? = null,
    val automation: AutomationOrigin? = null,
    @SerialName("source_jid") val sourceJid: String? = null,
    @SerialName("channel_context") val channelContext: kotlinx.serialization.json.JsonObject? = null,
    val steps: List<StreamingStep>? = null,
    val attachments: List<MessageAttachment>? = null,
    @SerialName("workflow_runs") val workflowRuns: List<WorkflowRunSnapshot>? = null,
    @SerialName("ingest_sequence") val ingestSequence: Long? = null,
    @SerialName("client_message_id") val clientMessageId: String? = null,
)

object ChatMessageSerializer : KSerializer<ChatMessage> {
    override val descriptor = ChatMessageWire.serializer().descriptor

    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): ChatMessage {
        val input = decoder as JsonDecoder
        val v =
            input.json.decodeFromJsonElement(
                ChatMessageWire.serializer(),
                normalizeModel("ChatMessage", input.decodeJsonElement()),
            )
        return ChatMessage(
            id = v.id,
            chatJid = v.chatJid,
            sender = v.sender,
            senderName = v.senderName,
            content = v.content,
            timestamp = v.timestamp,
            isFromMe = v.isFromMe,
            turnId = v.turnId,
            hasTrace = v.hasTrace,
            deliveryStatus = v.deliveryStatus,
            deliveryMode = v.deliveryMode,
            deliveryUpdatedAt = v.deliveryUpdatedAt,
            deliveryRunId = v.deliveryRunId,
            sourceKind = v.sourceKind,
            automationRunId = v.automationRunId,
            automation = v.automation,
            sourceJid = v.sourceJid,
            channelContext = v.channelContext,
            steps = v.steps,
            attachments = v.attachments,
            workflowRuns = v.workflowRuns,
            ingestSequence = v.ingestSequence,
            clientMessageId = v.clientMessageId,
        )
    }

    override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, v: ChatMessage) {
        encoder.encodeSerializableValue(
            ChatMessageWire.serializer(),
            ChatMessageWire(
                id = v.id,
                chatJid = v.chatJid,
                sender = v.sender,
                senderName = v.senderName,
                content = v.content,
                timestamp = v.timestamp,
                isFromMe = v.isFromMe,
                turnId = v.turnId,
                hasTrace = v.hasTrace,
                deliveryStatus = v.deliveryStatus,
                deliveryMode = v.deliveryMode,
                deliveryUpdatedAt = v.deliveryUpdatedAt,
                deliveryRunId = v.deliveryRunId,
                sourceKind = v.sourceKind,
                automationRunId = v.automationRunId,
                automation = v.automation,
                sourceJid = v.sourceJid,
                channelContext = v.channelContext,
                steps = v.steps,
                attachments = v.attachments,
                workflowRuns = v.workflowRuns,
                ingestSequence = v.ingestSequence,
                clientMessageId = v.clientMessageId,
            ),
        )
    }
}

@Serializable(with = QueuedFollowUpSerializer::class)
data class QueuedFollowUp(
    val id: String,
    @SerialName("chat_jid") val chatJid: String = "",
    val sender: String = "",
    @SerialName("sender_name") val senderName: String = "",
    val content: String = "",
    val timestamp: String = "",
    @SerialName("delivery_status") val deliveryStatus: String = "queued",
    @SerialName("delivery_mode") val deliveryMode: String? = "queue",
    @SerialName("delivery_updated_at") val deliveryUpdatedAt: String? = null,
    val attachments: List<MessageAttachment>? = null,
) {
    val isPromoting
        get() = deliveryStatus == "promoting"
}

@Serializable
internal data class QueuedFollowUpWire(
    val id: String,
    @SerialName("chat_jid") val chatJid: String = "",
    val sender: String = "",
    @SerialName("sender_name") val senderName: String = "",
    val content: String = "",
    val timestamp: String = "",
    @SerialName("delivery_status") val deliveryStatus: String = "queued",
    @SerialName("delivery_mode") val deliveryMode: String? = null,
    @SerialName("delivery_updated_at") val deliveryUpdatedAt: String? = null,
    val attachments: List<MessageAttachment>? = null,
)

object QueuedFollowUpSerializer : KSerializer<QueuedFollowUp> {
    override val descriptor = QueuedFollowUpWire.serializer().descriptor

    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): QueuedFollowUp {
        val input = decoder as JsonDecoder
        val v =
            input.json.decodeFromJsonElement(
                QueuedFollowUpWire.serializer(),
                normalizeModel("QueuedFollowUp", input.decodeJsonElement()),
            )
        return QueuedFollowUp(
            id = v.id,
            chatJid = v.chatJid,
            sender = v.sender,
            senderName = v.senderName,
            content = v.content,
            timestamp = v.timestamp,
            deliveryStatus = v.deliveryStatus,
            deliveryMode = v.deliveryMode,
            deliveryUpdatedAt = v.deliveryUpdatedAt,
            attachments = v.attachments,
        )
    }

    override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, v: QueuedFollowUp) {
        encoder.encodeSerializableValue(
            QueuedFollowUpWire.serializer(),
            QueuedFollowUpWire(
                id = v.id,
                chatJid = v.chatJid,
                sender = v.sender,
                senderName = v.senderName,
                content = v.content,
                timestamp = v.timestamp,
                deliveryStatus = v.deliveryStatus,
                deliveryMode = v.deliveryMode,
                deliveryUpdatedAt = v.deliveryUpdatedAt,
                attachments = v.attachments,
            ),
        )
    }
}

@Serializable
data class FollowUpTransition(
    val id: String,
    @SerialName("delivery_status") val deliveryStatus: String,
    @SerialName("delivery_run_id") val deliveryRunId: String? = null,
    @SerialName("delivery_updated_at") val deliveryUpdatedAt: String,
) {}

@Serializable
data class FollowUpActionResponse(
    val ok: Boolean,
    val message: String? = null,
    val error: String? = null,
) {}

@Serializable
data class ActiveRunEntry(
    val chatJid: String,
    val runId: String,
    val startedAt: String? = null,
    val phase: String? = null,
) {}

@Serializable
data class StreamSnapshotActiveTool(
    val toolUseId: String,
    val toolName: String,
    val skillName: String? = null,
    val toolInputSummary: String? = null,
    val isNested: Boolean = false,
) {}

@Serializable
data class StreamSnapshotPayload(
    val partialText: String = "",
    val thinkingText: String = "",
    val thinkingDurationMs: Int? = null,
    val thinkingStartedAt: Double? = null,
    val isThinking: Boolean = false,
    val awaitingModel: Boolean = false,
    val activeTools: List<StreamSnapshotActiveTool> = emptyList(),
    val systemStatus: String? = null,
    val turnId: String? = null,
    val progress: List<String> = emptyList(),
) {}

@Serializable
data class TurnTraceEventRecord(
    val id: String? = null,
    val kind: String? = null,
    val at: Double? = null,
    val timestamp: Double? = null,
    val text: String? = null,
    val title: String? = null,
    @SerialName("tool_name") val toolName: String? = null,
    @SerialName("skill_name") val skillName: String? = null,
    val summary: String? = null,
    val detail: String? = null,
    @SerialName("result_preview") val resultPreview: String? = null,
    val taskId: String? = null,
    val toolUseId: String? = null,
    @SerialName("is_error") val isError: Boolean? = null,
    val status: String? = null,
) {}

@Serializable
data class TurnTraceData(
    @SerialName("turn_id") val turnId: String,
    val thinking: String? = null,
    @SerialName("thinking_duration_ms") val thinkingDurationMs: Int? = null,
    val steps: List<StreamingStep>? = null,
    val trace: List<TurnTraceEventRecord>? = null,
    @SerialName("steps_dropped") val stepsDropped: Int? = null,
    @SerialName("created_at") val createdAt: String? = null,
) {
    val resolvedSteps: List<StreamingStep>
        get() {
            val result = steps.orEmpty().toMutableList()
            val trimmed = thinking.orEmpty().trim()
            if (
                trimmed.isNotEmpty() &&
                    result.none { it.kind == StepKind.thinking && !it.text.isNullOrBlank() }
            ) {
                result.add(
                    0,
                    StreamingStep(
                        id = "trace-thinking-$turnId",
                        kind = StepKind.thinking,
                        at = 0.0,
                        status = StepStatus.done,
                        text = trimmed,
                        title = StreamTurnReducer.extractThinkingTitle(trimmed),
                        durationMs = thinkingDurationMs,
                    ),
                )
            } else if (result.isEmpty() && (thinkingDurationMs ?: 0) > 0)
                result.add(
                    StreamingStep(
                        id = "trace-thinking-summary-$turnId",
                        kind = StepKind.thinking,
                        at = 0.0,
                        status = StepStatus.done,
                        durationMs = thinkingDurationMs,
                    )
                )
            if (result.isEmpty())
                trace.orEmpty().forEachIndexed { i, t ->
                    val kind =
                        when (t.kind) {
                            "thinking" -> StepKind.thinking
                            "task",
                            "subagent" -> StepKind.task
                            "text",
                            "commentary",
                            "progress" -> StepKind.text
                            else -> StepKind.tool
                        }
                    val at = t.at ?: t.timestamp ?: i.toDouble()
                    result.add(
                        StreamingStep(
                            id = t.id ?: "trace-$i",
                            kind = kind,
                            at = at,
                            endedAt = at,
                            status = if (t.isError == true) StepStatus.error else StepStatus.done,
                            text = t.text,
                            title = t.title,
                            toolUseId = t.toolUseId,
                            toolName = t.toolName,
                            skillName = t.skillName,
                            summary = t.summary,
                            resultPreview = t.resultPreview ?: t.detail,
                            taskId = t.taskId,
                        )
                    )
                }
            return result
        }
}

@Serializable
data class MessageCreateResponse(
    val success: Boolean? = null,
    val messageId: String? = null,
    val timestamp: String? = null,
    val disposition: String? = null,
    val runId: String? = null,
    val deduplicated: Boolean? = null,
    val cleared: Boolean? = null,
) {}

@Serializable
data class ContextUsage(
    val usedTokens: Int? = null,
    val contextWindow: Int? = null,
    val percentage: Double? = null,
) {}

@Serializable
data class WorkspaceFileEntry(
    val name: String,
    val path: String,
    val type: String,
    val size: Int? = null,
    val modifiedAt: String? = null,
) {
    val id
        get() = path

    val isDirectory
        get() = type == "directory"
}

@Serializable
data class SessionModelSummary(
    val modelConfigId: String? = null,
    val connectionName: String? = null,
    val model: String,
    val effort: String? = null,
    val isCustomSelection: Boolean = false,
) {}
