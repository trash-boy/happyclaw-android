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
import io.happyclaw.design.LocalCarMode
import io.happyclaw.kit.rethrowIfCancellation
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal interface ReplySpeechEngine {
    val maxLength: Int
    val silentWhenUnavailable: Boolean get() = false
    suspend fun awaitReady(): Boolean
    fun setRate(rate: Float): Boolean = rate == 1f
    suspend fun speak(text: String): Boolean
    fun stop()
    fun shutdown()
}

internal class AndroidReplySpeechEngine(
    context: Context,
    volume: Float? = null,
    private val requireChinese: Boolean = false,
) : ReplySpeechEngine {
    private val params = volume?.let { android.os.Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, it) } }
    private val ready = CompletableDeferred<Boolean>()
    private lateinit var tts: TextToSpeech
    private var sequence = 0L

    init {
        tts = TextToSpeech(context) { status ->
            if (status != TextToSpeech.SUCCESS) {
                ready.complete(false)
            } else if (!requireChinese) {
                ready.complete(true)
            } else {
                val chineseReady = runCatching {
                    val simplified = tts.isLanguageAvailable(Locale.SIMPLIFIED_CHINESE)
                    val chinese = tts.isLanguageAvailable(Locale.CHINESE)
                    val supported = simplified >= TextToSpeech.LANG_AVAILABLE || chinese >= TextToSpeech.LANG_AVAILABLE
                    if (supported) tts.language = Locale.SIMPLIFIED_CHINESE
                    supported
                }.getOrDefault(false)
                ready.complete(chineseReady)
            }
        }
    }

    override val maxLength get() = TextToSpeech.getMaxSpeechInputLength()
    override suspend fun awaitReady() = ready.await()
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
        if (tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, id) != TextToSpeech.SUCCESS) return false
        return finished.await()
    }

    override fun stop() { check(tts.stop() == TextToSpeech.SUCCESS) }
    override fun shutdown() { tts.shutdown() }
}

/** Main-thread confined. Only the current tap may advance to another chunk or change the highlight. */
internal class ReplySpeechController(
    private val scope: CoroutineScope,
    private val createEngine: () -> ReplySpeechEngine,
    private val focus: BriefingAudioFocus? = null,
    private val beforeSpeak: suspend () -> Unit = { focus?.awaitSilence() },
    private val onCancelled: () -> Unit = {},
    private val onSilentFallback: (() -> Unit)? = null,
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

    fun play(id: String, text: String, rate: Float? = null, onDone: () -> Unit = {}) {
        if (disposed || paused || !scope.isActive || text.isBlank()) return
        if (playback != null) stopPlayback()
        if (focus?.request { stop() } == false) return unavailable()
        mutableActiveId.value = id
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var activeVoice: ReplySpeechEngine? = null
            try {
                beforeSpeak()
                ensureActive()
                val voice = engine ?: createEngine().also { engine = it }
                activeVoice = voice
                val isReady = withTimeoutOrNull(10_000) { voice.awaitReady() } == true
                if (!isReady) {
                    if (voice.silentWhenUnavailable && onSilentFallback != null) {
                        throw NoSpeechEngineException()
                    }
                    error("Speech engine not ready")
                }
                ensureActive()
                if (rate != null) check(voice.setRate(rate))
                val limit = voice.maxLength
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
                    check(voice.speak(text.substring(start, end)))
                    start = end
                }
            } catch (cancelled: CancellationException) {
                if (playback === coroutineContext.job) {
                    stopPlayback(release = true)
                    onCancelled()
                }
                throw cancelled
            } catch (missing: NoSpeechEngineException) {
                ensureActive()
                stopEngine(release = true)
                val silentHandler = onSilentFallback
                if (activeVoice?.silentWhenUnavailable == true && silentHandler != null) silentHandler()
                else unavailable()
                return@launch
            } catch (_: Exception) {
                ensureActive()
                stopEngine(release = true)
                unavailable()
                return@launch
            } finally {
                if (playback === coroutineContext.job) {
                    playback = null
                    mutableActiveId.value = null
                    focus?.abandon()
                }
            }
            ensureActive()
            onDone()
        }
        playback = job
        job.invokeOnCompletion { cause ->
            // Parent cancellation may happen before a lazy job enters its try/finally.
            if (cause is CancellationException && playback === job) {
                stopPlayback(release = true)
                onCancelled()
            }
        }
        job.start()
    }

    private fun stopPlayback(release: Boolean = false) {
        val old = playback
        playback = null
        mutableActiveId.value = null
        old?.cancel()
        try { stopEngine(release) } finally { focus?.abandon() }
    }

    private fun stopEngine(release: Boolean) {
        val voice = engine ?: return
        var stopped = false
        try {
            voice.stop()
            stopped = true
        } catch (error: Exception) {
            error.rethrowIfCancellation()
        } finally {
            if (release || !stopped) {
                engine = null
                try { voice.shutdown() } catch (error: Exception) { error.rethrowIfCancellation() }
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
    val audio = LocalCarAudio.current
    val cloud = LocalCloudSpeech.current
    val carMode = LocalCarMode.current
    val controller = remember(context, lifecycle, store, store.generation, target, audio, cloud, carMode) {
        ReplySpeechController(
            scope = scope,
            createEngine = {
                if (cloud != null || carMode) {
                    DualTrackSpeechEngine(
                        cloud = cloud,
                        createClipPlayer = { AndroidMediaClipPlayer(context.applicationContext.cacheDir) },
                        createLocalEngine = { AndroidReplySpeechEngine(context.applicationContext, requireChinese = carMode) },
                    )
                } else {
                    AndroidReplySpeechEngine(context.applicationContext)
                }
            },
            focus = audio?.channel(CarAudioCoordinator.Session.ReplyReading),
        ) {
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
