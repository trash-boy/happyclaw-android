package io.happyclaw.kit

import kotlinx.serialization.*
import kotlinx.serialization.json.*

@Serializable
enum class StepKind {
    @SerialName("thinking") thinking,
    @SerialName("tool") tool,
    @SerialName("task") task,
    @SerialName("text") text;

    val rawValue
        get() =
            when (this) {
                thinking -> "thinking"
                tool -> "tool"
                task -> "task"
                text -> "text"
            }
}

@Serializable
enum class StepStatus {
    @SerialName("running") running,
    @SerialName("done") done,
    @SerialName("error") error;

    val rawValue
        get() =
            when (this) {
                running -> "running"
                done -> "done"
                error -> "error"
            }
}

@Serializable
data class StepQuestion(
    val question: String,
    val multiSelect: Boolean = false,
    val options: List<String> = emptyList(),
    val descriptions: List<String> = emptyList(),
) {}

@Serializable
data class StreamingStep(
    val id: String,
    val kind: StepKind,
    val at: Double = System.currentTimeMillis().toDouble(),
    val endedAt: Double? = null,
    val status: StepStatus = StepStatus.running,
    val text: String? = null,
    val title: String? = null,
    val durationMs: Int? = null,
    val toolUseId: String? = null,
    val toolName: String? = null,
    val skillName: String? = null,
    val summary: String? = null,
    val resultPreview: String? = null,
    val taskId: String? = null,
    val commentary: Boolean? = null,
    val progress: Boolean? = null,
    val questions: List<StepQuestion>? = null,
) {}

@Serializable
data class StreamEventPayload(
    val eventType: String,
    val text: String? = null,
    val thinkingDurationMs: Int? = null,
    val toolUseId: String? = null,
    val toolName: String? = null,
    val skillName: String? = null,
    val toolInputSummary: String? = null,
    val toolResultPreview: String? = null,
    val isError: Boolean? = null,
    val taskId: String? = null,
    val taskDescription: String? = null,
    val taskStatus: String? = null,
    val summary: String? = null,
    val statusText: String? = null,
    val progress: Boolean? = null,
    val questions: List<StepQuestion>? = null,
    val parentToolUseId: String? = null,
    val isNested: Boolean? = null,
) {}
