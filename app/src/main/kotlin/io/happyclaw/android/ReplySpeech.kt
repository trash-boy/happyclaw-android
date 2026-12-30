package io.happyclaw.android

import android.content.Context
import android.media.AudioAttributes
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
    suspend fun speak(text: String): Boolean
    fun stop()
    fun shutdown()
}

internal fun applyReplySpeechAudioAttributes(
    ready: Boolean,
    audioAttributes: AudioAttributes?,
    apply: (AudioAttributes) -> Unit,
): Boolean {
    if (ready && audioAttributes != null) apply(audioAttributes)
    return ready
}

private class AndroidReplySpeechEngine(
    context: Context,
    private val audioAttributes: AudioAttributes? = null,
) : ReplySpeechEngine {
    private val ready = CompletableDeferred<Boolean>()
    private val tts = TextToSpeech(context) { ready.complete(it == TextToSpeech.SUCCESS) }
    private var sequence = 0L
    override val maxLength get() = TextToSpeech.getMaxSpeechInputLength()
    override suspend fun awaitReady(): Boolean =
        applyReplySpeechAudioAttributes(ready.await(), audioAttributes) {
            check(tts.setAudioAttributes(it) == TextToSpeech.SUCCESS)
        }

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

/** Main-thread confined. Only the current tap may advance to another chunk or change the highlight. */
internal class ReplySpeechController(
    private val scope: CoroutineScope,
    private val createEngine: () -> ReplySpeechEngine,
    private val audioFocus: CarAudioFocusManager? = null,
    private val unavailable: (Int) -> Unit,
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
        val stopping = activeId.value == id
        if (playback != null) stopPlayback()
        if (stopping) return
        mutableActiveId.value = id
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val voice = engine ?: createEngine().also { engine = it }
                check(withTimeoutOrNull(10_000) { voice.awaitReady() } == true)
                val limit = if (audioFocus == null) voice.maxLength else minOf(voice.maxLength, 180)
                check(limit >= 2)
                ensureActive()
                if (audioFocus?.request { stopPlayback() } == false) {
                    ensureActive() // A synchronous focus loss may have already cancelled this playback.
                    unavailable(R.string.car_focus_unavailable)
                    return@launch
                }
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
                    val chunk = text.substring(start, end)
                    // A broken car TTS service may never deliver onDone. Bound focus even in that case.
                    if (audioFocus == null) check(voice.speak(chunk))
                    else check(withTimeoutOrNull(15_000L + chunk.length * 500L) { voice.speak(chunk) } == true)
                    start = end
                }
            } catch (error: Exception) {
                // Cancellation from the parent scope or the engine also needs to stop native TTS.
                // A superseded job must never stop the replacement engine.
                if (playback === coroutineContext.job) stopEngine(release = true)
                error.rethrowIfCancellation()
                ensureActive()
                unavailable(R.string.reply_speech_unavailable)
            } finally {
                if (playback === coroutineContext.job) {
                    playback = null
                    mutableActiveId.value = null
                    audioFocus?.abandon()
                }
            }
        }
        playback = job
        job.start()
    }

    fun stop() {
        if (playback != null) stopPlayback()
    }

    private fun stopPlayback(release: Boolean = false) {
        val old = playback
        playback = null
        mutableActiveId.value = null
        old?.cancel()
        try { stopEngine(release) } finally { audioFocus?.abandon() }
    }

    private fun stopEngine(release: Boolean) {
        val voice = engine ?: return
        var stopped = false
        try {
            stopped = carPlatformResult { voice.stop() }.isSuccess
        } finally {
            if (release || !stopped) {
                engine = null
                carPlatformResult { voice.shutdown() }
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
        val focus = if (BuildConfig.JITUO) CarAudioFocusManager.android(context) else null
        val attrs = if (BuildConfig.JITUO) CarAudioFocusManager.speechAudioAttributes() else null
        ReplySpeechController(scope, { AndroidReplySpeechEngine(context.applicationContext, attrs) }, focus) {
            Toast.makeText(context, it, Toast.LENGTH_LONG).show()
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
