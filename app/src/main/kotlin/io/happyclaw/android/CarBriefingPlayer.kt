package io.happyclaw.android

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import io.happyclaw.domain.CarBriefingItem
import io.happyclaw.kit.rethrowIfCancellation
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal interface BriefingAudioFocus {
    fun request(onLoss: () -> Unit): Boolean
    fun abandon()
}

internal class AndroidBriefingAudioFocus(private val manager: AudioManager) : BriefingAudioFocus {
    private var held: AudioFocusRequest? = null

    override fun request(onLoss: () -> Unit): Boolean {
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        lateinit var request: AudioFocusRequest
        request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener { change ->
                // Delivered on the main looper. A retired request can't pause a new trip.
                if (held === request && change < 0) onLoss()
            }.build()
        if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        held = request
        return true
    }

    override fun abandon() {
        val request = held ?: return
        held = null
        manager.abandonAudioFocusRequest(request)
    }
}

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
    private val focus: BriefingAudioFocus,
    private val media: BriefingMediaSession? = null,
    createEngine: () -> ReplySpeechEngine,
) : DefaultLifecycleObserver {
    private val playback = MutableStateFlow(BriefingPlayback())
    val state = playback.asStateFlow()
    private val speech = ReplySpeechController(scope, createEngine) { pause(R.string.reply_speech_unavailable) }
    private var disposed = false
    private var background = false

    private var generation = 0L
    private var session: AutoCloseable? = null
    private var lifetime: Job? = null

    fun toggle() = if (state.value.playing) pause() else start()

    private fun start() {
        val current = state.value
        if (current.playing || items.isEmpty() || disposed || background || !scope.isActive) return
        val token = ++generation
        val granted = try {
            focus.request { if (token == generation) pause() }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            false
        }
        if (!granted) {
            playback.value = current.copy(error = R.string.briefing_focus_unavailable)
            return
        }
        lifetime = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() }
            finally { if (token == generation) pause() }
        }
        play(if (current.completed) 0 else current.index)
        if (token != generation) return // TTS may fail synchronously.
        try {
            val opened = media?.activate { command ->
                if (token == generation && !disposed && scope.isActive) dispatch(command)
            }
            if (token == generation) session = opened else opened?.close()
        } catch (cancelled: CancellationException) {
            if (token == generation) pause()
            throw cancelled
        } catch (_: RuntimeException) {
            // Some hosts deny media sessions. Keep the on-screen controls usable.
        }
    }

    private fun dispatch(command: BriefingCommand) {
        when (command) {
            BriefingCommand.Play -> start()
            BriefingCommand.Pause -> pause()
            BriefingCommand.PlayPause -> toggle()
            BriefingCommand.Next -> next()
            BriefingCommand.Previous -> previous()
            BriefingCommand.Stop -> {
                pause()
                playback.value = BriefingPlayback(rate = state.value.rate)
            }
        }
    }

    fun previous() = select(state.value.index - 1)
    fun next() = select(state.value.index + 1)

    private fun select(index: Int) {
        if (disposed || index !in items.indices) return
        if (state.value.playing) play(index)
        else playback.value = state.value.copy(index = index, completed = false, error = null)
    }

    fun cycleRate() {
        if (disposed || items.isEmpty()) return
        val current = state.value
        val rate = when (current.rate) { 1f -> 1.25f; 1.25f -> 1.5f; else -> 1f }
        playback.value = current.copy(rate = rate)
        if (current.playing) play(current.index)
    }

    private fun play(index: Int) {
        val rate = state.value.rate
        playback.value = BriefingPlayback(index, playing = true, rate = rate)
        val text = items[index].speech
        if (text.isBlank()) return pause(R.string.reply_speech_unavailable)
        speech.play(index.toString(), text, rate, onCancelled = { pause() }) {
            if (index < items.lastIndex) play(index + 1)
            else pause(completed = true)
        }
    }

    private fun pause(error: Int? = null, completed: Boolean = false) {
        if (!state.value.playing) return
        generation++
        playback.value = state.value.copy(playing = false, completed = completed, error = error)
        lifetime?.cancel()
        lifetime = null
        val retired = session
        session = null
        try {
            retired.use { speech.stop() }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
        } finally {
            try { focus.abandon() } catch (e: Exception) { e.rethrowIfCancellation() }
        }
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
