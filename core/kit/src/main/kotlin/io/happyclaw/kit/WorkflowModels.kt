package io.happyclaw.kit

import kotlinx.serialization.*
import kotlinx.serialization.json.*

@Serializable
data class WorkflowPhaseSnapshot(val index: Int, val title: String, val detail: String? = null) {
    val id
        get() = index
}

@Serializable
data class WorkflowAgentSnapshot(
    val index: Int,
    val label: String,
    val phaseIndex: Int? = null,
    val phaseTitle: String? = null,
    val agentId: String? = null,
    val model: String? = null,
    val state: String = "running",
    val lastToolName: String? = null,
    val lastToolSummary: String? = null,
    val resultPreview: String? = null,
    val tokens: Int? = null,
    val toolCalls: Int? = null,
    val durationMs: Int? = null,
) {
    val id
        get() = agentId ?: "$index-$label"
}

@Serializable
data class WorkflowRunSnapshot(
    val taskId: String,
    val runId: String? = null,
    val workflowName: String? = null,
    val summary: String,
    val status: String = "running",
    val durationMs: Int? = null,
    val agentCount: Int? = null,
    val totalTokens: Int? = null,
    val totalToolCalls: Int? = null,
    val phases: List<WorkflowPhaseSnapshot> = emptyList(),
    val agents: List<WorkflowAgentSnapshot> = emptyList(),
) {
    val id
        get() = taskId
}
