package io.happyclaw.android

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import io.happyclaw.domain.CarBriefingItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive

internal data class BriefingPlayback(
    val index: Int = 0,
    val playing: Boolean = false,
    val rate: Float = 1f,
    val completed: Boolean = false,
    val error: Int? = null,
)

/** Main-thread only. Android TTS resumes at the beginning of the current short card. */
internal class CarBriefingPlayer(
    private val items: List<CarBriefingItem>,
    private val scope: CoroutineScope,
    audio: CarAudioCoordinator,
    createEngine: () -> ReplySpeechEngine,
) : DefaultLifecycleObserver {
    private val playback = MutableStateFlow(BriefingPlayback())
    val state = playback.asStateFlow()
    private val speech = ReplySpeechController(scope, createEngine, audio,
        interrupted = { pause() },
        focusDenied = { pause(R.string.briefing_focus_unavailable) },
        unavailable = { pause(R.string.reply_speech_unavailable) },
    )
    private var disposed = false
    private var background = false
    private var awaitingAutoStart = false

    fun toggle() {
        if (state.value.playing) pause() else start(automatic = false)
    }

    fun startAutomatically() = start(automatic = true)

    private fun start(automatic: Boolean) {
        val current = state.value
        if (current.playing || items.isEmpty() || disposed || background || !scope.isActive) return
        awaitingAutoStart = automatic
        play(if (current.completed) 0 else current.index)
    }

    fun onWindowFocusLost() {
        // Focus can move to navigation during the asynchronous TTS warm-up too.
        if (awaitingAutoStart) pause()
    }

    fun previous() = select(state.value.index - 1)
    fun next() = select(state.value.index + 1)

    private fun select(index: Int) {
        if (disposed || index !in items.indices) return
        awaitingAutoStart = false
        if (state.value.playing) play(index)
        else playback.value = state.value.copy(index = index, completed = false, error = null)
    }

    fun cycleRate() {
        if (disposed || items.isEmpty()) return
        awaitingAutoStart = false
        val current = state.value
        val rate = when (current.rate) { 1f -> 1.25f; 1.25f -> 1.5f; else -> 1f }
        playback.value = current.copy(rate = rate)
        if (current.playing) play(current.index)
    }

    private fun play(index: Int) {
        val rate = state.value.rate
        playback.value = BriefingPlayback(index, playing = true, rate = rate)
        if (items[index].speech.isBlank()) return pause(R.string.reply_speech_unavailable)
        speech.play(index.toString(), items[index].speech, rate, onFirstChunk = { awaitingAutoStart = false }) {
            if (index < items.lastIndex) play(index + 1)
            else pause(completed = true)
        }
    }

    private fun pause(error: Int? = null, completed: Boolean = false) {
        if (!state.value.playing) return
        awaitingAutoStart = false
        playback.value = state.value.copy(playing = false, completed = completed, error = error)
        speech.stop()
    }

    override fun onResume(owner: LifecycleOwner) { background = false }
    override fun onPause(owner: LifecycleOwner) { background = true; pause() }
    override fun onStop(owner: LifecycleOwner) = onPause(owner)
    override fun onDestroy(owner: LifecycleOwner) = dispose()
    fun dispose() {
        disposed = true
        pause()
        speech.dispose()
    }
}
