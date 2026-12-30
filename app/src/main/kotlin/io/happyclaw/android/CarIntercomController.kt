package io.happyclaw.android

import io.happyclaw.domain.MessageKind
import io.happyclaw.domain.messageKind
import io.happyclaw.kit.ChatMessage
import io.happyclaw.kit.rethrowIfCancellation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

internal data class IntercomCaptions(val question: String = "", val reply: String = "")

internal fun ChatSessionState.intercomCaptions(): IntercomCaptions {
    val question = messages.indexOfLast { it.messageKind() == MessageKind.Human }
    val answer = messages.indexOfLast { it.messageKind() == MessageKind.Assistant }
    return IntercomCaptions(
        messages.getOrNull(question)?.content.orEmpty(),
        partial.ifBlank { if (answer > question) messages[answer].content else "" },
    )
}

internal enum class IntercomMediaCommand { Play, Pause, Toggle }

internal interface IntercomWindow : AutoCloseable {
    fun setPlaying(playing: Boolean)
}

/** Main-thread state for a single open dialog. The ordinary dictation path never submits text. */
internal class CarIntercomController(
    private val store: WorkflowStore,
    private val target: String,
    private val scope: CoroutineScope,
    private val speech: ReplySpeechController,
    recorder: CarAudioRecorder,
    focus: CarAudioFocusManager,
    private val hasPermission: () -> Boolean,
    private val askPermission: () -> Unit,
    private val notify: (Int) -> Unit,
    private val activateWindow: ((IntercomMediaCommand) -> Unit) -> IntercomWindow,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val generation = store.generation
    private var window: IntercomWindow? = null
    private var activation = 0L
    private var replies: AutoCloseable? = null
    private var windowState: Job? = null
    private var pendingReply: ChatMessage? = null
    private var pendingPermission = false
    private var closed = false
    private val submitted = MutableStateFlow<String?>(null)
    val question = submitted.asStateFlow()
    private fun currentTarget() = store.dictationTarget(target, generation, target)

    private val dictation = CarDictationSessionController(
        store, recorder, scope, ::currentTarget, { Locale.getDefault().language.takeUnless { it.isBlank() || it == "und" } },
        onFallbackToKeyboard = {},
        onNotifyMessage = { message ->
            notify(when (message) {
                R.string.car_voice_permission_denied -> R.string.intercom_permission_denied
                R.string.car_voice_record_interrupted -> R.string.car_voice_interrupted
                else -> message
            })
        },
        onNotifyDetail = { notify(R.string.car_voice_transcribe_failed) },
        ioDispatcher = ioDispatcher,
        audioFocus = focus,
        onCaptureFinished = { cancelled ->
            // A preempted microphone must not immediately reclaim focus for speech.
            if (cancelled) pendingReply = null else speakWhenIdle()
        },
        onTranscript = { original, started, words, visible ->
            val valid = window != null && store.dictationTarget(original, started, visible) != null
            if (valid) {
                if (store.send(override = words) != null) {
                    pendingReply = null
                    submitted.value = words
                } else notify(R.string.request_failed)
            }
            valid
        },
    )
    val recording = dictation.uiState
    val speaking = speech.activeId

    fun setActive(active: Boolean) {
        if (closed || active == (window != null)) return
        if (!active) {
            val previous = window
            window = null
            replies?.close()
            replies = null
            windowState?.cancel()
            windowState = null
            pendingReply = null
            submitted.value = null
            try {
                dictation.cancel()
            } finally {
                try { speech.stop() } finally { previous?.close() }
            }
            return
        }
        if (!scope.isActive || currentTarget() == null) return
        val version = ++activation
        window = activateWindow { command ->
            if (activation == version) mediaCommand(command)
        }
        replies = store.observeLiveReplies { message ->
            if (activation != version || window == null || message.chatJid != currentTarget() ||
                message.turnId?.startsWith("automation-run-") == true || message.automationRunId != null
            ) return@observeLiveReplies
            submitted.value = null
            pendingReply = message
            speakWhenIdle()
        }
        windowState = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                combine(recording, speaking) { capture, speechId ->
                    capture.phase == CarDictationPhase.Recording || speechId != null
                }.distinctUntilChanged().collect { if (activation == version) window?.setPlaying(it) }
            } finally {
                if (activation == version && !scope.isActive) close()
            }
        }
        dictation.onDialogFocusChanged(true)
    }

    private fun speakWhenIdle() {
        val reply = pendingReply ?: return
        if (pendingPermission || recording.value.phase != CarDictationPhase.Idle) return
        pendingReply = null
        if (window != null && reply.chatJid == currentTarget()) speech.toggle(reply.id, reply.content)
    }

    fun mediaKey(code: Int, action: Int, repeat: Int): Boolean =
        window != null && dispatchIntercomMediaKey(code, action, repeat, ::mediaCommand)

    fun mediaCommand(command: IntercomMediaCommand) {
        if (closed || window == null) return
        when (command) {
            IntercomMediaCommand.Toggle -> toggle()
            IntercomMediaCommand.Play -> if (recording.value.phase == CarDictationPhase.Idle && speaking.value == null) toggle()
            IntercomMediaCommand.Pause -> {
                // A transport pause can be sent by the system. Never turn it into a talk or send action.
                pendingPermission = false
                pendingReply = null
                dictation.cancel()
                speech.stop()
            }
        }
    }

    fun toggle() {
        if (closed || window == null || pendingPermission || currentTarget() == null) return
        when (recording.value.phase) {
            CarDictationPhase.Recording -> dictation.stopAndTranscribe()
            CarDictationPhase.Transcribing, CarDictationPhase.AwaitingFocus -> return
            CarDictationPhase.Idle -> {
                speech.stop()
                if (!dictation.preflightBuiltInRecording()) return
                if (hasPermission()) startRecording() else {
                    pendingPermission = true
                    try {
                        askPermission()
                    } catch (error: RuntimeException) {
                        pendingPermission = false
                        error.rethrowIfCancellation()
                        dictation.onPermissionDenied()
                        speakWhenIdle()
                    }
                }
            }
        }
    }

    fun interrupt() {
        if (speaking.value != null) toggle()
    }

    fun permissionResult(granted: Boolean) {
        if (closed || !pendingPermission) return
        pendingPermission = false
        if (granted) startRecording() else dictation.onPermissionDenied()
        speakWhenIdle()
    }

    private fun startRecording() {
        val key = currentTarget() ?: return
        dictation.requestRecording(key, generation)
        // The permission result can precede window focus. The recorder's short attach timeout still applies.
        if (window != null) dictation.onDialogFocusChanged(true)
    }

    fun close() {
        if (closed) return
        pendingPermission = false
        try {
            if (window != null) setActive(false) else dictation.cancel()
        } finally {
            closed = true
            speech.dispose()
        }
    }
}
