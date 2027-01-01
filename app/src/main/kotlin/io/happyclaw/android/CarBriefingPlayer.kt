package io.happyclaw.android

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import io.happyclaw.domain.CarBriefingItem
import io.happyclaw.kit.rethrowIfCancellation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive

internal interface BriefingAudioFocus {
    fun request(onLoss: () -> Unit): Boolean
    fun abandon()
    suspend fun awaitSilence() {}
}

internal class AndroidBriefingAudioFocus(
    private val manager: AudioManager,
    private val gain: Int = AudioManager.AUDIOFOCUS_GAIN,
) : BriefingAudioFocus {
    private var held: AudioFocusRequest? = null

    override fun request(onLoss: () -> Unit): Boolean {
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        lateinit var request: AudioFocusRequest
        request = AudioFocusRequest.Builder(gain)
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
    val silentMode: Boolean = false,
    val track: SpeechTrack = SpeechTrack.LocalTts,
)

/** Main-thread only. Resumes from saved stable item ID and falls back cleanly to silent summary mode. */
internal class CarBriefingPlayer(
    private val items: List<CarBriefingItem>,
    private val scope: CoroutineScope,
    private val focus: BriefingAudioFocus,
    initialProgress: SavedBriefingProgress = SavedBriefingProgress(),
    private val onProgressChanged: (SavedBriefingProgress) -> Unit = {},
    createEngine: () -> ReplySpeechEngine,
) : DefaultLifecycleObserver {
    private val initialIndex = initialProgress.lastItemId
        ?.let { target -> items.indexOfFirst { it.id == target }.takeIf { it >= 0 } } ?: 0
    private val playback = MutableStateFlow(
        BriefingPlayback(
            index = if (items.isEmpty()) 0 else initialIndex.coerceIn(0, items.lastIndex),
            rate = if (items.isEmpty()) 1f else initialProgress.normalizedRate(),
        )
    )
    val state = playback.asStateFlow()
    private val speech = ReplySpeechController(
        scope = scope,
        createEngine = createEngine,
        beforeSpeak = focus::awaitSilence,
        onCancelled = { pause() },
        onSilentFallback = { enterSilentMode() },
    ) { pause(R.string.reply_speech_unavailable) }
    private var disposed = false
    private var background = false

    fun onTrackDetected(track: SpeechTrack) {
        if (disposed) return
        playback.value = playback.value.copy(
            track = track,
            silentMode = track == SpeechTrack.SilentSummary || playback.value.silentMode,
        )
    }

    fun restoreProgress(saved: SavedBriefingProgress) {
        if (disposed || items.isEmpty() || state.value.playing) return
        val restoredIndex = saved.lastItemId
            ?.let { id -> items.indexOfFirst { it.id == id }.takeIf { it >= 0 } }
            ?: state.value.index
        playback.value = state.value.copy(
            index = restoredIndex.coerceIn(0, items.lastIndex),
            rate = saved.normalizedRate(),
        )
    }

    fun toggle() {
        val current = state.value
        if (current.playing) return pause()
        if (items.isEmpty() || disposed || background || !scope.isActive) return
        val granted = try { focus.request { pause() } } catch (error: Exception) {
            error.rethrowIfCancellation()
            false
        }
        if (!granted) {
            playback.value = current.copy(error = R.string.briefing_focus_unavailable)
            return
        }
        play(if (current.completed) 0 else current.index)
    }

    fun previous() = selectItem(state.value.index - 1)
    fun next() = selectItem(state.value.index + 1)

    fun selectItem(index: Int) {
        if (disposed || index !in items.indices) return
        if (state.value.playing) {
            play(index)
        } else {
            playback.value = state.value.copy(index = index, completed = false, error = null)
            persistCurrent()
        }
    }

    fun cycleRate() {
        if (disposed || items.isEmpty()) return
        val current = state.value
        val rate = when (current.rate) { 1f -> 1.25f; 1.25f -> 1.5f; else -> 1f }
        playback.value = current.copy(rate = rate)
        persistCurrent()
        if (current.playing) play(current.index)
    }

    private fun play(index: Int) {
        val current = state.value
        playback.value = BriefingPlayback(
            index = index,
            playing = true,
            rate = current.rate,
            silentMode = false,
            track = current.track,
        )
        persistCurrent()
        speech.play(index.toString(), items[index].speech, current.rate) {
            if (index < items.lastIndex) play(index + 1)
            else pause(completed = true)
        }
    }

    private fun enterSilentMode() {
        val current = state.value
        playback.value = current.copy(
            playing = false,
            error = null,
            silentMode = true,
            track = SpeechTrack.SilentSummary,
        )
        try { speech.stop() } finally {
            try { focus.abandon() } catch (error: Exception) { error.rethrowIfCancellation() }
        }
    }

    private fun pause(error: Int? = null, completed: Boolean = false) {
        if (!state.value.playing) return
        playback.value = state.value.copy(playing = false, completed = completed, error = error)
        try { speech.stop() } finally {
            try { focus.abandon() } catch (error: Exception) { error.rethrowIfCancellation() }
        }
    }

    private fun persistCurrent() {
        val current = state.value
        val itemId = items.getOrNull(current.index)?.id ?: return
        onProgressChanged(SavedBriefingProgress(lastItemId = itemId, playbackRate = current.rate))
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
