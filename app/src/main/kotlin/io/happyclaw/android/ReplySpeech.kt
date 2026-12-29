package io.happyclaw.android

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.happyclaw.kit.rethrowIfCancellation
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal interface ReplySpeechEngine {
    val maxLength: Int
    suspend fun awaitReady(): Boolean
    fun setRate(rate: Float): Boolean = rate == 1f
    suspend fun speak(text: String): Boolean
    fun stop()
    fun shutdown()
}

internal class AndroidReplySpeechEngine(context: Context) : ReplySpeechEngine {
    private val ready = CompletableDeferred<Boolean>()
    private val tts = TextToSpeech(context) { ready.complete(it == TextToSpeech.SUCCESS) }
    private var sequence = 0L
    override val maxLength get() = TextToSpeech.getMaxSpeechInputLength()
    override suspend fun awaitReady() = ready.await() && tts.setAudioAttributes(speechAttributes()) == TextToSpeech.SUCCESS
    override fun setRate(rate: Float) = tts.setSpeechRate(rate) == TextToSpeech.SUCCESS

    override suspend fun speak(text: String): Boolean {
        // Binder callbacks can arrive on different threads, even after a new listener is installed.
        val id = (++sequence).toString()
        val finished = CompletableDeferred<Boolean>()
        val listener = object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) {
                if (utteranceId == id) finished.complete(true)
            }
            @Deprecated("Required by UtteranceProgressListener")
            override fun onError(utteranceId: String?) {
                if (utteranceId == id) finished.complete(false)
            }
            override fun onError(utteranceId: String?, errorCode: Int) {
                if (utteranceId == id) finished.complete(false)
            }
            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId == id) finished.complete(false)
            }
        }
        if (tts.setOnUtteranceProgressListener(listener) != TextToSpeech.SUCCESS) return false
        if (tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) return false
        return finished.await()
    }

    override fun stop() { check(tts.stop() == TextToSpeech.SUCCESS) }
    override fun shutdown() { tts.shutdown() }
}

// Budget half a second per character at normal speed plus startup slack. Keep even
// a long Chinese reply in chunks that fit inside the two-minute watchdog.
private const val MAX_SPEECH_CHUNK = 220
internal fun speechTimeoutMillis(length: Int, rate: Float): Long {
    val speed = rate.takeIf { it.isFinite() && it > 0f } ?: 1f
    return (10_000.0 + 500.0 * length.coerceAtLeast(0) / speed).toLong().coerceAtMost(120_000L)
}

/** Main-thread confined. Only the current tap may advance to another chunk or change the highlight. */
internal class ReplySpeechController(
    private val scope: CoroutineScope,
    private val createEngine: () -> ReplySpeechEngine,
    private val audio: CarAudioCoordinator = CarAudioCoordinator(),
    private val interrupted: () -> Unit = {},
    private val focusDenied: (() -> Unit)? = null,
    private val unavailable: () -> Unit,
) : DefaultLifecycleObserver {
    // Only the UI collection participates in Compose snapshots, never the playback jobs.
    private val mutableActiveId = MutableStateFlow<String?>(null)
    val activeId = mutableActiveId.asStateFlow()
    private var engine: ReplySpeechEngine? = null
    private var playback: Job? = null
    private var paused = false
    private var disposed = false

    fun toggle(id: String, text: String) {
        if (disposed || paused || !scope.isActive || text.isBlank()) return
        if (activeId.value == id) stopPlayback() else play(id, text)
    }

    fun stop() = stopPlayback(release = true)

    fun play(
        id: String, text: String, rate: Float? = null,
        onFirstChunk: () -> Unit = {}, onDone: () -> Unit = {},
    ) {
        if (disposed || paused || !scope.isActive || text.isBlank()) return
        val granted = try {
            if (playback != null) stopPlayback(keepFocus = true)
            audio.startPlayback(this, ::interrupt)
        } catch (e: CancellationException) {
            interrupt()
            throw e
        }
        if (!granted) {
            (focusDenied ?: unavailable)()
            return
        }
        mutableActiveId.value = id
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val voice = engine ?: createEngine().also { engine = it }
                check(withTimeoutOrNull(10_000) { voice.awaitReady() } == true)
                ensureActive()
                if (rate != null) check(voice.setRate(rate))
                val limit = minOf(voice.maxLength, MAX_SPEECH_CHUNK)
                check(limit >= 2)
                var start = 0
                while (start < text.length) {
                    ensureActive()
                    var end = start + minOf(limit, text.length - start)
                    if (end < text.length) {
                        // Prefer a sentence break in the latter half. Never cut a UTF-16 pair.
                        val split = (end - 1 downTo start + limit / 2).firstOrNull { text[it] in sentenceEnds }
                        if (split != null) end = split + 1
                        if (text[end - 1].isHighSurrogate()) end--
                    }
                    val timeout = speechTimeoutMillis(end - start, rate ?: 1f)
                    if (start == 0) onFirstChunk()
                    check(withTimeoutOrNull(timeout) { voice.speak(text.substring(start, end)) } == true)
                    start = end
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                ensureActive()
                try { stop() } finally { unavailable() }
                return@launch
            }
            ensureActive()
            playback = null
            mutableActiveId.value = null
            // A briefing may start the next card synchronously under the same focus.
            try { onDone() } finally {
                if (playback == null) audio.release(this@ReplySpeechController)
            }
        }
        playback = job
        // Scope cancellation can happen before the first dispatch, skipping the job body entirely.
        job.invokeOnCompletion {
            if (playback === job) interrupt()
        }
        job.start()
    }

    private fun interrupt() {
        try { stop() } finally { interrupted() }
    }

    private fun stopPlayback(release: Boolean = false, keepFocus: Boolean = false) {
        val old = playback
        playback = null
        mutableActiveId.value = null
        old?.cancel()
        try {
            stopEngine(release)
        } finally {
            if (!keepFocus) audio.release(this)
        }
    }

    private fun stopEngine(release: Boolean) {
        val voice = engine ?: return
        var stopped = false
        try {
            stopped = audioCallOrNull { voice.stop() } != null
        } finally {
            if (release || !stopped) {
                engine = null
                audioCallOrNull { voice.shutdown() }
            }
        }
    }

    override fun onResume(owner: LifecycleOwner) { paused = false }
    override fun onPause(owner: LifecycleOwner) {
        paused = true
        stopPlayback(release = true)
    }
    override fun onStop(owner: LifecycleOwner) = onPause(owner)
    override fun onDestroy(owner: LifecycleOwner) = dispose()
    fun dispose() {
        disposed = true
        stopPlayback(release = true)
    }

    private companion object {
        val sentenceEnds = charArrayOf('。', '！', '？', '\n', '.', '!', '?')
    }
}

@Composable
internal fun rememberReplySpeech(store: WorkflowStore, target: String?): ReplySpeechController {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val controller = remember(context, lifecycle, store, store.generation, target) {
        ReplySpeechController(scope, { AndroidReplySpeechEngine(context.applicationContext) }, store.audio) {
            Toast.makeText(context, R.string.reply_speech_unavailable, Toast.LENGTH_LONG).show()
        }
    }
    DisposableEffect(controller) {
        lifecycle.addObserver(controller)
        onDispose {
            lifecycle.removeObserver(controller)
            controller.dispose()
        }
    }
    return controller
}
