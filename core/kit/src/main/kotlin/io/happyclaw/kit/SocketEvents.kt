package io.happyclaw.kit

sealed interface HappyClawSocketEvent {
    data class RunnerState(val chatJid: String, val state: String) : HappyClawSocketEvent
    data class WorkItemUpdated(val item: WorkItem) : HappyClawSocketEvent
    data class AutomationChanged(val id: String, val deleted: Boolean) : HappyClawSocketEvent
    data class AutomationRunUpdated(val id: String, val run: AutomationRunRecord) : HappyClawSocketEvent

    data object Connected : HappyClawSocketEvent

    data class Disconnected(val reason: String?) : HappyClawSocketEvent

    data class Resumed(val replayed: Int, val gap: Boolean) : HappyClawSocketEvent

    data class NewMessage(val chatJid: String, val message: ChatMessage) : HappyClawSocketEvent

    data class MessageDeleted(val chatJid: String, val messageId: String) : HappyClawSocketEvent

    data class MessageTrace(val chatJid: String, val messageId: String, val turnId: String) :
        HappyClawSocketEvent

    data class AgentReply(val chatJid: String, val text: String, val runId: String?) :
        HappyClawSocketEvent

    data class StreamEvent(val chatJid: String, val payload: StreamEventPayload) :
        HappyClawSocketEvent

    data class ActiveRunSnapshot(val runs: List<ActiveRunEntry>, val queuedChatJids: List<String>) :
        HappyClawSocketEvent

    data class StreamSnapshot(
        val chatJid: String,
        val runId: String?,
        val snapshot: StreamSnapshotPayload,
    ) : HappyClawSocketEvent

    data class FollowUpUpdate(
        val chatJid: String,
        val items: List<QueuedFollowUp>,
        val transition: FollowUpTransition?,
    ) : HappyClawSocketEvent

    data class RunStarted(val chatJid: String, val runId: String?) : HappyClawSocketEvent

    data class RunFinished(val chatJid: String, val runId: String?) : HappyClawSocketEvent

    data class AgentError(val chatJid: String, val message: String) : HappyClawSocketEvent
}
