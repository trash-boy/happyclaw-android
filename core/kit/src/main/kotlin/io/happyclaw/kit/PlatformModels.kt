package io.happyclaw.kit

import kotlinx.serialization.*
import kotlinx.serialization.json.*

@Serializable
enum class MemoryKind {
    @SerialName("fact") fact,
    @SerialName("decision") decision,
    @SerialName("lesson") lesson,
    @SerialName("open_loop") openLoop;

    val rawValue
        get() =
            when (this) {
                fact -> "fact"
                decision -> "decision"
                lesson -> "lesson"
                openLoop -> "open_loop"
            }

    val displayName
        get() =
            when (this) {
                fact -> "事实"
                decision -> "决策"
                lesson -> "经验"
                openLoop -> "待办"
            }
}

@Serializable
enum class ModelConnectionKind {
    @SerialName("official") official,
    @SerialName("third_party") thirdParty,
    @SerialName("codex") codex;

    val rawValue
        get() =
            when (this) {
                official -> "official"
                thirdParty -> "third_party"
                codex -> "codex"
            }

    val badgeTitle
        get() =
            when (this) {
                official -> "官方"
                thirdParty -> "中转"
                codex -> "Codex"
            }
}

@Serializable
enum class ModelDefaultSource {
    @SerialName("agent") agent,
    @SerialName("owner_main") ownerMain,
    @SerialName("system_main") systemMain,
    @SerialName("workspace_env") workspaceEnv,
    @SerialName("none") none;

    val rawValue
        get() =
            when (this) {
                agent -> "agent"
                ownerMain -> "owner_main"
                systemMain -> "system_main"
                workspaceEnv -> "workspace_env"
                none -> "none"
            }

    val displayLabel
        get() =
            when (this) {
                agent -> "智能体默认"
                ownerMain -> "跟随主智能体"
                systemMain -> "跟随主 HappyClaw"
                workspaceEnv -> "工作区环境变量"
                none -> "未选择模型"
            }
}

@Serializable(with = AgentProfileSerializer::class)
data class AgentProfile(
    val id: String,
    val name: String,
    @SerialName("avatar_emoji") val avatarEmoji: String? = "✦",
    @SerialName("avatar_color") val avatarColor: String? = null,
    @SerialName("identity_prompt") val identityPrompt: String? = null,
    @SerialName("soul_prompt") val soulPrompt: String? = null,
    @SerialName("agents_prompt") val agentsPrompt: String? = null,
    @SerialName("tools_prompt") val toolsPrompt: String? = null,
    @SerialName("is_built_in") val isBuiltIn: Boolean = false,
    @SerialName("workspace_count") val workspaceCount: Int = 0,
    @SerialName("model_summary") val modelSummary: String? = null,
    val tags: List<String> = emptyList(),
    @SerialName("updated_at") val updatedAt: String? = null,
) {}

@Serializable
internal data class AgentProfileWire(
    val id: String,
    val name: String,
    @SerialName("avatar_emoji") val avatarEmoji: String? = null,
    @SerialName("avatar_color") val avatarColor: String? = null,
    @SerialName("identity_prompt") val identityPrompt: String? = null,
    @SerialName("soul_prompt") val soulPrompt: String? = null,
    @SerialName("agents_prompt") val agentsPrompt: String? = null,
    @SerialName("tools_prompt") val toolsPrompt: String? = null,
    @SerialName("is_built_in") val isBuiltIn: Boolean = false,
    @SerialName("workspace_count") val workspaceCount: Int = 0,
    @SerialName("model_summary") val modelSummary: String? = null,
    val tags: List<String> = emptyList(),
    @SerialName("updated_at") val updatedAt: String? = null,
)

object AgentProfileSerializer : KSerializer<AgentProfile> {
    override val descriptor = AgentProfileWire.serializer().descriptor

    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): AgentProfile {
        val input = decoder as JsonDecoder
        val v =
            input.json.decodeFromJsonElement(
                AgentProfileWire.serializer(),
                normalizeModel("AgentProfile", input.decodeJsonElement()),
            )
        return AgentProfile(
            id = v.id,
            name = v.name,
            avatarEmoji = v.avatarEmoji,
            avatarColor = v.avatarColor,
            identityPrompt = v.identityPrompt,
            soulPrompt = v.soulPrompt,
            agentsPrompt = v.agentsPrompt,
            toolsPrompt = v.toolsPrompt,
            isBuiltIn = v.isBuiltIn,
            workspaceCount = v.workspaceCount,
            modelSummary = v.modelSummary,
            tags = v.tags,
            updatedAt = v.updatedAt,
        )
    }

    override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, v: AgentProfile) {
        encoder.encodeSerializableValue(
            AgentProfileWire.serializer(),
            AgentProfileWire(
                id = v.id,
                name = v.name,
                avatarEmoji = v.avatarEmoji,
                avatarColor = v.avatarColor,
                identityPrompt = v.identityPrompt,
                soulPrompt = v.soulPrompt,
                agentsPrompt = v.agentsPrompt,
                toolsPrompt = v.toolsPrompt,
                isBuiltIn = v.isBuiltIn,
                workspaceCount = v.workspaceCount,
                modelSummary = v.modelSummary,
                tags = v.tags,
                updatedAt = v.updatedAt,
            ),
        )
    }
}

@Serializable
data class AutomationSchedule(
    val kind: String,
    val cronExpr: String? = null,
    val intervalMs: Int? = null,
    val runAt: String? = null,
    val timezone: String? = null,
) {
    val displaySummary
        get() =
            when (kind) {
                "cron" -> cronExpr ?: "Cron 计划"
                "interval" -> intervalMs?.let { "每 ${maxOf(1, it / 60000)} 分钟" } ?: "定时间隔"
                "once" -> runAt ?: "单次执行"
                else -> "手动触发"
            }
}

@Serializable(with = AutomationItemSerializer::class)
data class AutomationItem(
    val id: String,
    val name: String,
    val prompt: String? = null,
    val status: String = "active",
    val schedule: AutomationSchedule? = null,
    val silentWhenIdle: Boolean = false,
    val nextRunAt: String? = null,
    val lastRunAt: String? = null,
    val lastRunStatus: String? = null,
    val workspaceJid: String? = null,
    val revision: Int? = 1,
) {
    val isActive
        get() = status in setOf("active", "enabled", "running")
}

@Serializable
internal data class AutomationItemWire(
    val id: String,
    val name: String,
    val prompt: String? = null,
    val status: String = "active",
    val schedule: AutomationSchedule? = null,
    val silentWhenIdle: Boolean = false,
    val nextRunAt: String? = null,
    val lastRunAt: String? = null,
    val lastRunStatus: String? = null,
    val workspaceJid: String? = null,
    val revision: Int? = null,
)

object AutomationItemSerializer : KSerializer<AutomationItem> {
    override val descriptor = AutomationItemWire.serializer().descriptor

    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): AutomationItem {
        val input = decoder as JsonDecoder
        val v =
            input.json.decodeFromJsonElement(
                AutomationItemWire.serializer(),
                normalizeModel("AutomationItem", input.decodeJsonElement()),
            )
        return AutomationItem(
            id = v.id,
            name = v.name,
            prompt = v.prompt,
            status = v.status,
            schedule = v.schedule,
            silentWhenIdle = v.silentWhenIdle,
            nextRunAt = v.nextRunAt,
            lastRunAt = v.lastRunAt,
            lastRunStatus = v.lastRunStatus,
            workspaceJid = v.workspaceJid,
            revision = v.revision,
        )
    }

    override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, v: AutomationItem) {
        encoder.encodeSerializableValue(
            AutomationItemWire.serializer(),
            AutomationItemWire(
                id = v.id,
                name = v.name,
                prompt = v.prompt,
                status = v.status,
                schedule = v.schedule,
                silentWhenIdle = v.silentWhenIdle,
                nextRunAt = v.nextRunAt,
                lastRunAt = v.lastRunAt,
                lastRunStatus = v.lastRunStatus,
                workspaceJid = v.workspaceJid,
                revision = v.revision,
            ),
        )
    }
}

@Serializable(with = AutomationRunRecordSerializer::class)
data class AutomationRunRecord(
    val id: String,
    val status: String,
    val startedAt: String? = null,
    val finishedAt: String? = null,
    val summary: String? = null,
    val silenced: Boolean = false,
    @SerialName("error") val failure: String? = null,
    val sessionJid: String? = null,
    val readAt: String? = null,
) {
    val isFailure get() = status in setOf("failed", "error") || !failure.isNullOrEmpty()
}

@Serializable
internal data class AutomationRunRecordWire(
    val id: String,
    val status: String = "completed",
    val startedAt: String? = null,
    val finishedAt: String? = null,
    val summary: String? = null,
    val silenced: Boolean = false,
    @SerialName("error") val failure: String? = null,
    val sessionJid: String? = null,
    val readAt: String? = null,
)

object AutomationRunRecordSerializer : KSerializer<AutomationRunRecord> {
    override val descriptor = AutomationRunRecordWire.serializer().descriptor

    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): AutomationRunRecord {
        val input = decoder as JsonDecoder
        val v =
            input.json.decodeFromJsonElement(
                AutomationRunRecordWire.serializer(),
                normalizeModel("AutomationRunRecord", input.decodeJsonElement()),
            )
        return AutomationRunRecord(
            id = v.id,
            status = v.status,
            startedAt = v.startedAt,
            finishedAt = v.finishedAt,
            summary = v.summary,
            silenced = v.silenced,
            failure = v.failure, sessionJid = v.sessionJid, readAt = v.readAt,
        )
    }

    override fun serialize(
        encoder: kotlinx.serialization.encoding.Encoder,
        v: AutomationRunRecord,
    ) {
        encoder.encodeSerializableValue(
            AutomationRunRecordWire.serializer(),
            AutomationRunRecordWire(
                id = v.id,
                status = v.status,
                startedAt = v.startedAt,
                finishedAt = v.finishedAt,
                summary = v.summary,
                silenced = v.silenced,
                failure = v.failure, sessionJid = v.sessionJid, readAt = v.readAt,
            ),
        )
    }
}

@Serializable
data class WorkItem(
    val id: String,
    val title: String,
    val status: String,
    val workspaceName: String? = null,
    val summary: String? = null,
    val updatedAt: String? = null,
    val workspaceJid: String? = null,
    val agentId: String? = null,
    val stage: String? = null,
    val attention: String? = null,
) {
    val needsApproval get() = stage == "approval" || status == "waiting_human"
    val isEnded get() = status == "ended" || status == "completed"
}

@Serializable
data class MemoryVersionPage(val versions: List<WorkspaceMemoryItem> = emptyList(), val nextCursor: String? = null)

@Serializable(with = WorkspaceMemoryItemSerializer::class)
data class WorkspaceMemoryItem(
    val id: String,
    val kind: MemoryKind,
    val title: String,
    val content: String,
    val revision: Int = 1,
    val confidence: Double? = null,
    val importance: Double? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    val status: String? = "active",
) {}

@Serializable
internal data class WorkspaceMemoryItemWire(
    val id: String,
    val kind: MemoryKind,
    val title: String,
    val content: String = "",
    val revision: Int = 1,
    val confidence: Double? = null,
    val importance: Double? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    val status: String? = null,
)

object WorkspaceMemoryItemSerializer : KSerializer<WorkspaceMemoryItem> {
    override val descriptor = WorkspaceMemoryItemWire.serializer().descriptor

    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): WorkspaceMemoryItem {
        val input = decoder as JsonDecoder
        val v =
            input.json.decodeFromJsonElement(
                WorkspaceMemoryItemWire.serializer(),
                normalizeModel("WorkspaceMemoryItem", input.decodeJsonElement()),
            )
        return WorkspaceMemoryItem(
            id = v.id,
            kind = v.kind,
            title = v.title,
            content = v.content,
            revision = v.revision,
            confidence = v.confidence,
            importance = v.importance,
            updatedAt = v.updatedAt,
            status = v.status,
        )
    }

    override fun serialize(
        encoder: kotlinx.serialization.encoding.Encoder,
        v: WorkspaceMemoryItem,
    ) {
        encoder.encodeSerializableValue(
            WorkspaceMemoryItemWire.serializer(),
            WorkspaceMemoryItemWire(
                id = v.id,
                kind = v.kind,
                title = v.title,
                content = v.content,
                revision = v.revision,
                confidence = v.confidence,
                importance = v.importance,
                updatedAt = v.updatedAt,
                status = v.status,
            ),
        )
    }
}

@Serializable
data class SkillItem(
    val id: String,
    val name: String,
    val description: String? = null,
    val source: String? = null,
    val enabled: Boolean = true,
) {}

@Serializable
data class McpServerItem(
    val id: String,
    val name: String,
    val transport: String? = "stdio",
    val status: String? = "connected",
    val enabled: Boolean = true,
    val toolCount: Int? = null,
    val readOnly: Boolean = false,
) {}

@Serializable
data class PluginItem(
    val id: String,
    val name: String,
    val marketplace: String? = null,
    val description: String? = null,
    val enabled: Boolean = true,
) {}

@Serializable
data class ChannelAccountItem(
    val id: String,
    val provider: String,
    val name: String,
    val status: String = "connected",
    val enabled: Boolean = true,
    val pairedCount: Int? = null,
) {}

@Serializable
data class UsageModelStat(
    val model: String,
    val inputTokens: Int,
    val outputTokens: Int,
    val costUSD: Double? = null,
) {
    val id
        get() = model

    val totalTokens
        get() = inputTokens + outputTokens
}

@Serializable
data class UsageSummary(
    val totalTokens: Int,
    val totalRequests: Int,
    val cacheHitRate: Double? = null,
    val estimatedCostUSD: Double? = null,
    val byModel: List<UsageModelStat> = emptyList(),
) {}

@Serializable
data class BillingBalance(
    val planName: String,
    val balanceDisplay: String,
    val quotaUsedRatio: Double,
    val autoRenew: Boolean = true,
) {}

@Serializable
data class MonitorSystemStatus(
    val healthy: Boolean,
    val version: String,
    val activeSessions: Int,
    val activeContainers: Int,
    val uptimeDisplay: String,
) {}

@Serializable
data class ModelOptionItem(
    val modelConfigId: String? = null,
    val model: String,
    val displayName: String,
    val provider: String? = null,
    val connectionKind: ModelConnectionKind = ModelConnectionKind.official,
    val contextWindow: Int? = null,
    val efforts: List<String> = emptyList(),
    val defaultEffort: String? = null,
    val effortsSource: String? = null,
    val usable: Boolean = true,
    val needsReauth: Boolean = false,
) {
    val id
        get() = "${modelConfigId ?: provider ?: "default"}:$model"

    val isRelayPassthrough
        get() = model.trim().isEmpty()

    val formattedContextWindow: String?
        get() =
            contextWindow
                ?.takeIf { it > 0 }
                ?.let {
                    when {
                        it >= 1000000 ->
                            if (it % 1000000 == 0) "${it / 1000000}M"
                            else String.format(java.util.Locale.ROOT, "%.1fM", it / 1000000.0)
                        it >= 1000 -> "${it / 1000}k"
                        else -> "$it"
                    }
                }
}

@Serializable
data class ModelConnectionOption(
    val id: String,
    val name: String,
    val kind: ModelConnectionKind,
    val defaultModel: String? = null,
    val usable: Boolean = true,
    val needsReauth: Boolean = false,
    val models: List<ModelOptionItem> = emptyList(),
) {}

@Serializable
data class SessionModelSelectionState(
    val selectedModelConfigId: String? = null,
    val selectedModel: String? = null,
    val selectedEffort: String? = null,
    val defaultSource: ModelDefaultSource = ModelDefaultSource.none,
    val defaultModelConfigId: String? = null,
    val defaultModel: String? = null,
    val defaultEffort: String? = null,
    val defaultConnectionMissing: Boolean = false,
    val connections: List<ModelConnectionOption> = emptyList(),
    val options: List<ModelOptionItem>,
) {
    val effectiveModelConfigId
        get() = selectedModelConfigId ?: defaultModelConfigId

    val effectiveModel
        get() = if (selectedModelConfigId != null) selectedModel else selectedModel ?: defaultModel

    val effectiveEffort
        get() = selectedEffort ?: defaultEffort ?: activeOption?.defaultEffort

    val isCustomSelection
        get() = selectedModelConfigId != null

    val activeConnection
        get() = effectiveModelConfigId?.let { id -> connections.firstOrNull { it.id == id } }

    val activeOption: ModelOptionItem?
        get() {
            effectiveModelConfigId?.let { id ->
                val target = effectiveModel.orEmpty()
                options
                    .firstOrNull { it.modelConfigId == id && it.model == target }
                    ?.let {
                        return it
                    }
                if (target.isEmpty())
                    options
                        .firstOrNull { it.modelConfigId == id && it.isRelayPassthrough }
                        ?.let {
                            return it
                        }
                options
                    .firstOrNull { it.modelConfigId == id }
                    ?.let {
                        return it
                    }
            }
            return effectiveModel
                ?.takeIf { it.isNotEmpty() }
                ?.let { m -> options.firstOrNull { it.model == m } }
        }

    val availableEfforts
        get() = activeOption?.efforts ?: emptyList()

    val triggerLabel: String
        get() {
            if (isCustomSelection) {
                activeOption?.let {
                    return if (it.isRelayPassthrough)
                        activeConnection?.name ?: it.provider ?: "中转站默认"
                    else it.displayName
                }
                return selectedModel?.takeIf { it.isNotEmpty() }
                    ?: activeConnection?.name
                    ?: "自定义模型"
            }
            if (defaultConnectionMissing) return "默认连接失效"
            activeOption?.let {
                return if (it.isRelayPassthrough)
                    activeConnection?.name ?: defaultSource.displayLabel
                else it.displayName
            }
            return defaultModel?.takeIf { it.isNotEmpty() }
                ?: activeConnection?.name
                ?: defaultSource.displayLabel
        }

    val defaultDescription: String
        get() {
            if (defaultConnectionMissing) return "默认连接已失效，请重新选择"
            if (defaultSource == ModelDefaultSource.workspaceEnv) return "使用工作区环境变量配置"
            if (defaultSource == ModelDefaultSource.none) return "当前未配置默认模型"
            val conn = connections.firstOrNull { it.id == defaultModelConfigId }?.name
            val label =
                defaultModel
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { m ->
                        options
                            .firstOrNull {
                                it.modelConfigId == defaultModelConfigId && it.model == m
                            }
                            ?.displayName ?: m
                    } ?: conn?.let { "由中转站决定" }
            return if (conn != null && label != null) "$conn · $label"
            else label ?: conn ?: defaultSource.displayLabel
        }

    fun isSelected(option: ModelOptionItem) =
        isCustomSelection &&
            selectedModelConfigId == option.modelConfigId &&
            selectedModel.orEmpty() == option.model
}
