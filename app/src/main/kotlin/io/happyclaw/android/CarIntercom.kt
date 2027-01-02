package io.happyclaw.android

import io.happyclaw.domain.AppTab
import io.happyclaw.domain.MessageKind
import io.happyclaw.domain.messageKind
import io.happyclaw.kit.ChatMessage
import io.happyclaw.kit.MessageCreateResponse
import io.happyclaw.kit.SpeechSentenceSplitter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal fun ChatMessage.isDrivingReply() = messageKind() == MessageKind.Assistant &&
    sourceKind in listOf(null, "legacy", "sdk_final") && !turnId.orEmpty().startsWith("automation-run-") &&
    automationRunId == null && automation == null && content.isNotBlank()

internal sealed interface IntercomState {
    data object Idle : IntercomState
    data class Preview(val words: String, val remainingMs: Int) : IntercomState
    data object Sending : IntercomState
    data object Waiting : IntercomState
}

/** Main-thread, foreground only. A transcript is private to one gesture, never the editor's payload. */
internal class CarIntercom(
    private val store: WorkflowStore,
    private val scope: CoroutineScope,
    private val audio: CarAudioCoordinator?,
) {
    private val status = MutableStateFlow<IntercomState>(IntercomState.Idle)
    val state = status.asStateFlow()
    private var timer: Job? = null
    private var current: Turn? = null

    private inner class Turn(val target: String) {
        val generation = store.generation
        val selection = store.voiceState.workflow.selectionRevision
        var sends = store.sendRevision
        var audioRevision = audio?.revision
        var receipt: MessageCreateResponse? = null
        var previousIds = emptySet<String>()

        fun valid(): Boolean {
            val state = store.voiceState
            val key = store.dictationTarget(target, generation, state.composerKey()) ?: return false
            // Only this send may promote a workspace draft into its first real session.
            val promoted = key != target && status.value !is IntercomState.Preview
            return current === this && store.sendRevision == sends && state.selectedTab == AppTab.chat &&
                state.workflow.selectionRevision == selection + (if (promoted) 1 else 0)
        }
    }

    fun interrupt() {
        cancel()
        audio?.interrupt()
    }

    fun cancel() {
        current = null
        timer?.cancel()
        timer = null
        status.value = IntercomState.Idle
    }

    /** Bind before permission / recognizer UI. A subsequent microphone tap invalidates this callback. */
    fun input(target: String): (String) -> Boolean {
        cancel()
        val turn = Turn(target)
        current = turn
        return { words -> preview(turn, words.trim()) }
    }

    private fun preview(turn: Turn, words: String): Boolean {
        if (words.isEmpty() || !scope.isActive || !turn.valid() || status.value != IntercomState.Idle) return false
        turn.audioRevision = audio?.revision
        status.value = IntercomState.Preview(words, 2500)
        timer = scope.launch {
            try {
                for (remaining in 2000 downTo 0 step 500) {
                    delay(500)
                    if (!turn.valid() || store.isOffline || audio?.revision != turn.audioRevision) return@launch
                    if (remaining > 0) status.value = IntercomState.Preview(words, remaining)
                }
                val chat = store.voiceState.activeChat()
                if (chat.sending) return@launch
                turn.previousIds = chat.messages.mapTo(mutableSetOf()) { it.id }
                status.value = IntercomState.Sending
                turn.sends++
                // Cancellation after dispatch only disarms speech. The store still owns delivery.
                val job = store.sendVoice(turn.target, words) { turn.receipt = it } ?: return@launch
                job.join()
                val receipt = turn.receipt ?: return@launch
                if (!turn.valid() || receipt.cleared == true || receipt.deduplicated == true ||
                    (receipt.runId.isNullOrBlank() && receipt.messageId.isNullOrBlank())) return@launch
                status.value = IntercomState.Waiting
            } finally {
                if (current === turn) {
                    timer = null
                    if (status.value != IntercomState.Waiting) cancel()
                }
            }
        }
        return true
    }

    /** Called after chat or intercom state changes, including a socket final arriving before HTTP. */
    fun update(visibleTarget: String?, speech: ReplySpeechController) {
        val turn = current ?: return
        if (status.value == IntercomState.Idle) return
        if (!turn.valid() || audio?.revision != turn.audioRevision || store.isOffline) return cancel()
        if (status.value != IntercomState.Waiting || store.voiceState.composerKey() != visibleTarget) return
        val chat = store.voiceState.activeChat()
        if (chat.error != null) return cancel()
        val receipt = turn.receipt ?: return
        val prompt = chat.messages.firstOrNull { it.id == receipt.messageId }
        if (prompt?.deliveryStatus in listOf("cancelled", "subsumed")) return cancel()
        if (chat.streaming || chat.sending) return
        // A queued receipt points at the *previous* running query until release. Persisted
        // sdk_final rows use the input message ID, synthetic AgentReply rows use the run ID.
        val queued = receipt.disposition in listOf("queued", "steered")
        val run = (if (queued) prompt?.deliveryRunId?.takeIf { prompt.deliveryStatus == "released" }
            else receipt.runId)?.takeIf { it.isNotBlank() }
        val reply = chat.messages.lastOrNull { it.id !in turn.previousIds && it.isDrivingReply() } ?: return
        if (!reply.turnId.isNullOrBlank()) {
            if (reply.turnId != receipt.messageId && reply.turnId != run) return
        } else {
            // Legacy endpoints may omit turn IDs. Require an adjacent acknowledged human message.
            val index = chat.messages.indexOfLast { it.id == reply.id }
            if (prompt == null || prompt.messageKind() != MessageKind.Human || chat.messages.getOrNull(index - 1) != prompt) return
        }
        cancel()
        val summary = SpeechSentenceSplitter.split(reply.content).take(3).joinToString(" ")
        if (summary.isNotBlank()) speech.play(reply.id, summary)
    }
}
