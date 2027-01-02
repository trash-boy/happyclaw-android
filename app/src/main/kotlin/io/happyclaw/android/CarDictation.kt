package io.happyclaw.android

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.RecognizerIntent
import android.view.ViewTreeObserver
import android.widget.Toast
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.happyclaw.design.LocalHappyClawTokens
import io.happyclaw.kit.AUDIO_TRANSCRIBE_TIMEOUT_SECONDS
import io.happyclaw.kit.HappyClawApiError
import io.happyclaw.kit.rethrowIfCancellation
import java.io.File
import java.io.IOException
import java.net.ProtocolException
import javax.net.ssl.SSLException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class CarDictationEngine {
    DemoFallback,
    SystemSpeech,
    ServerRecording,
}

internal fun resolveCarDictationEngine(
    hasSystemSpeechRecognizer: Boolean,
    preferBuiltInRecording: Boolean,
    isDemo: Boolean = false,
): CarDictationEngine =
    when {
        isDemo -> CarDictationEngine.DemoFallback
        !hasSystemSpeechRecognizer || preferBuiltInRecording -> CarDictationEngine.ServerRecording
        else -> CarDictationEngine.SystemSpeech
    }

internal object CarDictationPreferences {
    private const val PREFS_NAME = "happyclaw_car_dictation"
    private const val KEY_PREFER_BUILTIN = "prefer_builtin_recording"
    private const val KEY_INTERCOM = "auto_send_and_speak_voice"

    fun autoSendAndSpeakVoice(context: Context): Boolean = BuildConfig.JITUO &&
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_INTERCOM, false)

    fun setAutoSendAndSpeakVoice(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_INTERCOM, enabled).apply()
    }

    fun preferBuiltInRecording(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PREFER_BUILTIN, BuildConfig.JITUO)

    fun setPreferBuiltInRecording(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PREFER_BUILTIN, enabled)
            .apply()
    }
}

internal enum class CarDictationPhase {
    Idle,
    Checking,
    Disclosure,
    AwaitingFocus,
    Starting,
    Recording,
    Stopping,
    Transcribing,
}

internal data class CarDictationUiState(
    val phase: CarDictationPhase = CarDictationPhase.Idle,
    val elapsedSeconds: Int = 0,
    val maxSeconds: Int = CAR_DICTATION_MAX_SECONDS,
    val server: String = "",
    val saveLocally: Boolean = false,
    val intercom: Boolean = false,
)

internal fun formatDictationDuration(elapsedSeconds: Int, maxSeconds: Int): String {
    fun mmss(seconds: Int): String {
        val clamped = seconds.coerceAtLeast(0)
        return "%02d:%02d".format(Locale.US, clamped / 60, clamped % 60)
    }
    return "${mmss(elapsedSeconds)} / ${mmss(maxSeconds)}"
}

/**
 * Coordinates in-app recording, 60-second safety cap, temporary WAV cleanup, and `/api/audio/transcribe`
 * upload when system speech recognition is unavailable or bypassed in car mode.
 */
internal class CarDictationSessionController(
    private val store: WorkflowStore,
    private val recorder: CarAudioRecorder,
    private val scope: CoroutineScope,
    private val currentTarget: () -> String?,
    private val localeLanguage: () -> String?,
    private val onFallbackToKeyboard: () -> Unit,
    private val onNotifyMessage: (Int) -> Unit,
    private val onNotifyDetail: (String) -> Unit,
    private val maxDurationSeconds: Int = CAR_DICTATION_MAX_SECONDS,
    private val minPcmBytes: Int = CAR_DICTATION_MIN_PCM_BYTES,
    private val ioDispatcher: CoroutineDispatcher = dictationAudioDispatcher,
    private val audioDispatcher: CoroutineDispatcher = ioDispatcher,
    private val audio: CarAudioCoordinator? = null,
    private val intercom: CarIntercom? = null,
) {
    private var linkedInput: ((String) -> Boolean)? = null
    private val systemFocus = audio?.channel(CarAudioCoordinator.Session.VoiceDictation)
    private var systemLaunch: Job? = null
    private val _uiState = MutableStateFlow(CarDictationUiState(maxSeconds = maxDurationSeconds))
    val uiState: StateFlow<CarDictationUiState> = _uiState.asStateFlow()

    private class Capture(val target: String, val generation: Long, val requestPermission: ((Boolean) -> Unit)?) {
        var audioRevision: Long? = null
        var focus: BriefingAudioFocus? = null
        var session: AudioRecordingSession? = null
        var preparation: Job? = null
        val reachedLimit = AtomicBoolean(false)
        // Recorder callbacks may run off the UI thread before their coroutines get a turn.
        val failure = AtomicReference<Throwable?>(null)
        var hadFocus = false
        var uploading = false
    }

    private var current: Capture? = null
    private var timerJob: Job? = null
    private var transcribeJob: Job? = null

    fun onVoiceInputTriggered(
        hasSystemSpeechRecognizer: Boolean,
        preferBuiltInRecording: Boolean,
        launchSystemSpeech: (target: String, generation: Long) -> Unit,
        requestBuiltInRecording: (target: String, generation: Long) -> Unit,
        autoSendAndSpeakVoice: Boolean = false,
    ) {
        val activeTarget = currentTarget() ?: return
        if (_uiState.value.phase != CarDictationPhase.Idle || systemLaunch?.isActive == true) return
        // Silence playback on touch, before capability checks, disclosure or permission UI.
        intercom?.interrupt()
        linkedInput = if (autoSendAndSpeakVoice && !store.isDemo) intercom?.input(activeTarget) else null
        val generation = store.generation
        when (resolveCarDictationEngine(hasSystemSpeechRecognizer, preferBuiltInRecording, isDemo = store.isDemo)) {
            CarDictationEngine.DemoFallback -> {
                onFallbackToKeyboard()
                onNotifyMessage(R.string.car_voice_demo_unsupported)
            }
            CarDictationEngine.SystemSpeech -> {
                if (systemLaunch?.isActive == true || !scope.isActive) return
                if (systemFocus == null) return launchSystemSpeech(activeTarget, generation)
                // Only the handoff belongs to this activity. The external recognizer owns its
                // microphone after launch, and onPause must release our focus without losing its result.
                systemLaunch = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    val handoff = currentCoroutineContext()[Job]!!
                    if (!systemFocus.request { handoff.cancel() }) {
                        onNotifyMessage(R.string.car_voice_interrupted)
                        return@launch
                    }
                    val revision = audio?.revision
                    var launched = false
                    try {
                        systemFocus.awaitSilence()
                        ensureActive()
                        if (store.dictationTarget(activeTarget, generation, currentTarget()) == null) return@launch
                        launchSystemSpeech(activeTarget, generation)
                        launched = true
                    } finally {
                        if (!launched && audio?.revision == revision) systemFocus.abandon()
                    }
                }
            }
            CarDictationEngine.ServerRecording -> requestBuiltInRecording(activeTarget, generation)
        }
    }

    fun finishSystemSpeech() {
        systemLaunch?.cancel()
        systemLaunch = null
        systemFocus?.abandon()
    }

    fun onSystemSpeechResult(
        target: String?, generation: Long?, code: Int, words: String?, offerBuiltIn: (Int) -> Unit,
    ) {
        finishSystemSpeech()
        when {
            target == null || generation == null || store.dictationTarget(target, generation, currentTarget()) == null ->
                onNotifyMessage(R.string.car_voice_changed)
            code == Activity.RESULT_CANCELED -> offerBuiltIn(R.string.car_voice_system_cancelled)
            code != Activity.RESULT_OK -> offerBuiltIn(R.string.car_voice_system_failed)
            words.isNullOrBlank() -> offerBuiltIn(R.string.car_voice_system_empty)
            !deliver(target, generation, words) -> onNotifyMessage(R.string.car_voice_changed)
        }
    }

    private fun deliver(target: String, generation: Long, words: String): Boolean {
        if (store.dictationTarget(target, generation, currentTarget()) == null) return false
        return linkedInput?.invoke(words) ?: store.appendDictation(target, generation, words, currentTarget())
    }

    fun preflightBuiltInRecording(): Boolean =
        _uiState.value.phase == CarDictationPhase.Idle && canRecord()

    private fun canRecord(): Boolean {
        if (currentTarget() == null) return false
        if (store.isDemo) {
            onFallbackToKeyboard()
            onNotifyMessage(R.string.car_voice_demo_unsupported)
            return false
        }
        if (store.isOffline && store.pendingDictations == null) {
            onFallbackToKeyboard()
            onNotifyMessage(R.string.car_voice_offline)
            return false
        }
        if (store.isAudioTranscribeUnsupported) {
            onFallbackToKeyboard()
            onNotifyMessage(R.string.car_voice_server_unsupported)
            return false
        }
        return true
    }

    fun onPermissionDenied() {
        cancel()
        onFallbackToKeyboard()
        onNotifyMessage(R.string.car_voice_permission_denied)
    }

    private fun valid(capture: Capture): Boolean {
        if (current !== capture) return false
        if (store.dictationTarget(capture.target, capture.generation, currentTarget()) == null) {
            cancel()
            onNotifyMessage(R.string.car_voice_changed)
            return false
        }
        if (!canRecord()) {
            cancel()
            return false
        }
        return true
    }

    fun requestRecording(
        target: String, startedAtGeneration: Long, localOnly: Boolean = false,
        requestPermission: ((saveLocally: Boolean) -> Unit)? = null,
    ) {
        if (_uiState.value.phase != CarDictationPhase.Idle) return
        val capture = Capture(target, startedAtGeneration, requestPermission)
        capture.audioRevision = audio?.revision
        current = capture
        if (!valid(capture)) return
        _uiState.value = CarDictationUiState(CarDictationPhase.Checking, 0, maxDurationSeconds, intercom = linkedInput != null)
        capture.preparation = scope.launch {
            try {
                // A permission round-trip must not turn a disclosed local save into an upload.
                val capability = if (localOnly) TranscriptionCapability.Unknown else store.checkTranscriptionCapability()
                ensureActive()
                if (!valid(capture)) return@launch
                val unavailable = localOnly || capability == TranscriptionCapability.TemporarilyUnavailable
                // Android may still report a validated network on entering a tunnel.
                _uiState.value = _uiState.value.copy(saveLocally = unavailable || store.isOffline)
                when {
                    capability == TranscriptionCapability.Unsupported -> {
                        cancel()
                        onFallbackToKeyboard()
                        onNotifyMessage(R.string.car_voice_server_unsupported)
                    }
                    unavailable && store.pendingDictations == null -> {
                        cancel()
                        onFallbackToKeyboard()
                        onNotifyMessage(R.string.car_voice_temporary)
                    }
                    !store.dictationUploadConfirmed -> _uiState.value = _uiState.value.copy(
                        phase = CarDictationPhase.Disclosure, server = store.dictationServer,
                    )
                    else -> awaitPermissionOrFocus(capture)
                }
            } finally {
                if (current === capture && _uiState.value.phase == CarDictationPhase.Checking) cancel()
            }
        }
    }

    fun confirmUpload() {
        val capture = current ?: return
        if (_uiState.value.phase != CarDictationPhase.Disclosure || !valid(capture)) return
        store.dictationUploadConfirmed = true
        awaitPermissionOrFocus(capture)
    }

    private fun awaitPermissionOrFocus(capture: Capture) {
        capture.requestPermission?.let { request ->
            val saveLocally = _uiState.value.saveLocally
            cancel()
            request(saveLocally)
            return
        }
        _uiState.value = _uiState.value.copy(phase = CarDictationPhase.AwaitingFocus, server = "")
        // Never start a stale request when returning from navigation or a permission overlay.
        timerJob = scope.launch {
            delay(1_500L)
            if (current === capture && _uiState.value.phase == CarDictationPhase.AwaitingFocus) interruptRecording()
        }
    }

    fun onDialogFocusChanged(focused: Boolean) {
        val capture = current ?: return
        if (!focused) {
            if (capture.hadFocus) interruptRecording()
            return
        }
        capture.hadFocus = true
        if (_uiState.value.phase != CarDictationPhase.AwaitingFocus || !valid(capture)) return
        timerJob?.cancel()
        _uiState.value = _uiState.value.copy(phase = CarDictationPhase.Starting)
        capture.preparation = scope.launch {
            // Retain ownership across withContext's cancellable return to the UI dispatcher.
            var pending: AudioRecordingSession? = null
            try {
                if (!valid(capture)) return@launch
                capture.focus = audio?.channel(CarAudioCoordinator.Session.VoiceDictation)
                if (capture.audioRevision != audio?.revision || capture.focus?.request {
                        if (current === capture) interruptRecording()
                    } == false) {
                    interruptRecording()
                    return@launch
                }
                capture.focus?.awaitSilence()
                ensureActive()
                if (!valid(capture)) return@launch
                withContext(audioDispatcher) {
                    val token = currentCoroutineContext()
                    fun checkActive() {
                        token.ensureActive()
                        if (capture.generation != store.generation) throw CancellationException("Dictation account changed")
                    }
                    checkActive()
                    pending = recorder.start(
                        maxDurationSeconds = maxDurationSeconds,
                        checkActive = ::checkActive,
                        onMaxDurationReached = {
                            capture.reachedLimit.set(true)
                            scope.launch { if (current === capture) stopAndTranscribe() }
                        },
                        onRecordingFailed = { error ->
                            capture.failure.compareAndSet(null, error)
                            scope.launch { if (current === capture) interruptRecording(error) }
                        },
                        onQuietPcm = {
                            scope.launch {
                                if (current === capture && !capture.uploading) onNotifyMessage(R.string.car_voice_silent_hint)
                            }
                        },
                    )
                }
                ensureActive()
                if (!valid(capture)) return@launch
                capture.session = pending
                pending = null
                capture.failure.get()?.let { interruptRecording(it); return@launch }
                beginRecording(capture)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                if (current === capture) {
                    onFallbackToKeyboard()
                    onNotifyMessage(R.string.car_voice_record_failed)
                }
            } finally {
                if (current === capture && _uiState.value.phase == CarDictationPhase.Starting) cancel()
                pending?.let { withContext(NonCancellable + audioDispatcher) { it.cancelAndDelete() } }
            }
        }
    }

    private fun beginRecording(capture: Capture) {
        _uiState.value = _uiState.value.copy(phase = CarDictationPhase.Recording)
        if (capture.reachedLimit.get()) return stopAndTranscribe()
        timerJob = scope.launch {
            for (sec in 1..maxDurationSeconds) {
                delay(1_000L)
                if (current !== capture || _uiState.value.phase != CarDictationPhase.Recording) break
                _uiState.value = _uiState.value.copy(elapsedSeconds = sec)
                if (sec >= maxDurationSeconds) {
                    timerJob = null
                    stopAndTranscribe()
                    break
                }
            }
        }
    }

    fun stopAndTranscribe() {
        if (_uiState.value.phase != CarDictationPhase.Recording) return
        val capture = current ?: return
        val session = capture.session ?: return
        capture.failure.get()?.let { interruptRecording(it); return }
        val originalTarget = capture.target
        val generation = capture.generation
        timerJob?.cancel()
        timerJob = null
        _uiState.value = _uiState.value.copy(phase = CarDictationPhase.Stopping)

        transcribeJob = scope.launch {
            var tempFile: File? = null
            try {
                val recorded = withContext(audioDispatcher) { session.stopAndFinalize() }
                capture.session = null
                capture.focus?.abandon()
                tempFile = recorded?.file
                if (current !== capture) return@launch
                capture.failure.get()?.let { interruptRecording(it); return@launch }
                if (recorded == null || recorded.pcmBytes < minPcmBytes) {
                    onNotifyMessage(R.string.car_voice_empty)
                    return@launch
                }
                val queue = store.pendingDictations
                if ((_uiState.value.saveLocally || store.isOffline) && queue != null) {
                    if (store.savePendingDictation(recorded.file, originalTarget, generation)) {
                        onNotifyMessage(R.string.car_voice_saved)
                    } else onNotifyMessage(R.string.car_voice_transcribe_failed)
                    return@launch
                }
                _uiState.value = _uiState.value.copy(phase = CarDictationPhase.Transcribing)
                val audioBytes = withContext(ioDispatcher) {
                    val bytes = recorded.file.readBytes()
                    // A failed upload may still need the original WAV for offline retry.
                    if (queue == null) deleteTempAudioFileQuietly(recorded.file)
                    bytes
                }
                if (queue == null) tempFile = null

                if (current !== capture) return@launch
                if (store.dictationTarget(originalTarget, generation, currentTarget()) == null) {
                    onNotifyMessage(R.string.car_voice_changed)
                    return@launch
                }

                // Both automatic limits and manual stop remain interruptible through WAV I/O.
                // Once the microphone is closed and upload has begun, normal transcription can finish.
                capture.failure.get()?.let { interruptRecording(it); return@launch }
                capture.uploading = true
                val response = store.transcribeDictationAudio(
                    audioBytes = audioBytes,
                    fileName = recorded.fileName,
                    mimeType = recorded.mimeType,
                    language = localeLanguage(),
                    expectedGeneration = generation,
                )
                if (current !== capture) return@launch
                val transcript = response.text.trim()
                when {
                    transcript.isEmpty() -> onNotifyMessage(R.string.car_voice_empty)
                    !deliver(originalTarget, generation, transcript) ->
                        onNotifyMessage(R.string.car_voice_changed)
                }
            } catch (e: CancellationException) {
                if (currentCoroutineContext().isActive && current === capture) onNotifyMessage(R.string.car_voice_changed)
                throw e
            } catch (_: HappyClawApiError.UnsupportedEndpoint) {
                if (current === capture) {
                    onFallbackToKeyboard()
                    onNotifyMessage(R.string.car_voice_server_unsupported)
                }
            } catch (_: HappyClawApiError.Unauthorized) {
                if (current === capture) {
                    onNotifyMessage(R.string.login_expired)
                }
            } catch (e: HappyClawApiError.ServerError) {
                if (current === capture) {
                    val detail = e.message?.takeIf(String::isNotBlank)
                    if (detail != null) onNotifyDetail(detail)
                    else onNotifyMessage(R.string.car_voice_transcribe_failed)
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                if (current === capture) {
                    val failedUpload = capture.uploading && e is IOException && e !is SSLException && e !is ProtocolException
                    when {
                        capture.session != null -> interruptRecording(e)
                        failedUpload && currentCoroutineContext().isActive && tempFile != null &&
                            store.savePendingDictation(tempFile, originalTarget, generation) ->
                            onNotifyMessage(R.string.car_voice_saved)
                        else -> onNotifyMessage(R.string.car_voice_transcribe_failed)
                    }
                }
            } finally {
                if (current === capture) {
                    transcribeJob = null
                    cancel()
                }
                tempFile?.let { file ->
                    withContext(NonCancellable + audioDispatcher) { deleteTempAudioFileQuietly(file) }
                }
            }
        }
    }

    fun onHostLifecycleEvent(event: Lifecycle.Event) {
        if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
            finishSystemSpeech()
            if (intercom?.state?.value != IntercomState.Idle) intercom?.cancel()
            if (linkedInput != null && current?.uploading == true) cancel() else interruptRecording()
        }
    }

    private fun interruptRecording(error: Throwable? = null) {
        val capture = current ?: return
        if (capture.uploading) return
        val phase = _uiState.value.phase
        cancel()
        // Losing the window during preflight or disclosure only dismisses the request.
        if (phase == CarDictationPhase.Checking || phase == CarDictationPhase.Disclosure) return
        if (error == null || error is RecordingSilencedException) {
            // Don't request keyboard focus back from navigation, a call or the car assistant.
            onNotifyMessage(R.string.car_voice_interrupted)
        } else {
            onFallbackToKeyboard()
            onNotifyMessage(R.string.car_voice_record_interrupted)
        }
    }

    fun cancel() {
        val capture = current
        current = null
        timerJob?.cancel()
        timerJob = null
        finishSystemSpeech()
        capture?.preparation?.let { job ->
            job.cancel()
            if (capture.focus != null) audio?.retiringRecorder(job)
        }
        capture?.session?.let { session ->
            // Disposal also cancels the composition scope. Device cleanup must survive it.
            val cleanup = CoroutineScope(audioDispatcher).launch { session.cancelAndDelete() }
            audio?.retiringRecorder(cleanup)
        }
        capture?.focus?.abandon()
        transcribeJob?.cancel()
        transcribeJob = null
        _uiState.value = CarDictationUiState(CarDictationPhase.Idle, 0, maxDurationSeconds)
    }
}

/**
 * Uses the host's foreground speech UI when available, and falls back to in-app recording +
 * server `/api/audio/transcribe` when no system recognizer exists (e.g. non-GMS car head units)
 * or when the user prefers built-in recording in car mode.
 */
@Composable
internal fun rememberCarDictation(
    store: WorkflowStore, target: String?, intercom: CarIntercom, drivingPad: Boolean, keyboard: () -> Unit,
): () -> Unit {
    if (LocalActivityResultRegistryOwner.current == null) return keyboard
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var speechFailure by rememberSaveable { mutableStateOf<Int?>(null) }
    // Never restore an auto-send authorization after activity recreation.
    var linked by remember(intercom) { mutableStateOf(false) }
    // Save both generation and original composer key across low-memory activity recreation
    // so a session switch while the speech UI or permission prompt is open can never append into the new session.
    var pendingGeneration by rememberSaveable { mutableStateOf<Long?>(null) }
    var pendingTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingPermissionGeneration by rememberSaveable { mutableStateOf<Long?>(null) }
    var pendingPermissionTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingPermissionLocalOnly by rememberSaveable { mutableStateOf(false) }
    val currentTarget by rememberUpdatedState(target)
    val currentKeyboard by rememberUpdatedState(keyboard)

    val audio = LocalCarAudio.current
    val controller = remember(store, context, scope, audio, intercom) {
        CarDictationSessionController(
            audio = audio, intercom = intercom,
            store = store,
            recorder = AndroidWavAudioRecorder(context.cacheDir),
            scope = scope,
            currentTarget = { currentTarget },
            localeLanguage = {
                Locale.getDefault().language.takeIf { it.isNotBlank() && it != "und" }
            },
            onFallbackToKeyboard = { currentKeyboard() },
            onNotifyMessage = { message -> Toast.makeText(context, message, Toast.LENGTH_SHORT).show() },
            onNotifyDetail = { detail -> Toast.makeText(context, detail, Toast.LENGTH_SHORT).show() },
        )
    }
    val uiState by controller.uiState.collectAsState()
    val generation = store.generation
    LaunchedEffect(store, generation, target, store.isOffline) {
        if (target != null && !store.isDemo && !store.isOffline &&
            (CarDictationPreferences.preferBuiltInRecording(context) ||
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).resolveActivity(context.packageManager) == null)
        ) store.checkTranscriptionCapability()
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, controller) {
        val observer = LifecycleEventObserver { _, event -> controller.onHostLifecycleEvent(event) }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            controller.cancel()
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val generation = pendingPermissionGeneration
        val originalTarget = pendingPermissionTarget
        val localOnly = pendingPermissionLocalOnly
        pendingPermissionLocalOnly = false
        pendingPermissionGeneration = null
        pendingPermissionTarget = null
        if (!granted) {
            controller.onPermissionDenied()
        } else if (generation != null && originalTarget != null) {
            controller.requestRecording(originalTarget, generation, localOnly = localOnly)
        }
    }

    fun startBuiltInRecording(activeTarget: String, generation: Long) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            controller.requestRecording(activeTarget, generation)
        } else {
            controller.requestRecording(activeTarget, generation) { saveLocally ->
                pendingPermissionLocalOnly = saveLocally
                pendingPermissionGeneration = generation
                pendingPermissionTarget = activeTarget
                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    fun finishSpeech() {
        speechFailure = null
        pendingGeneration = null
        pendingTarget = null
    }

    val speechLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val words = if (result.resultCode != Activity.RESULT_OK) null else try {
            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        } catch (e: RuntimeException) {
            e.rethrowIfCancellation()
            null // Some recognizers return a malformed extras bundle.
        }
        controller.onSystemSpeechResult(pendingTarget, pendingGeneration, result.resultCode, words) { speechFailure = it }
        if (speechFailure == null) finishSpeech()
    }

    speechFailure?.let { message ->
        DictationPrompt(
            title = stringResource(message), detail = stringResource(if (linked) R.string.car_intercom_hint else R.string.car_voice_system_fallback),
            action = R.string.car_voice_use_builtin, tag = "dictation.fallback", onDismiss = ::finishSpeech,
            onConfirm = {
                val original = pendingTarget
                val epoch = pendingGeneration
                finishSpeech()
                if (original != null && epoch != null) startBuiltInRecording(original, epoch)
            },
        )
    }

    CarDictationDialog(uiState, controller)

    return {
        if (pendingGeneration == null &&
            pendingPermissionGeneration == null &&
            uiState.phase == CarDictationPhase.Idle
        ) {
            linked = drivingPad || CarDictationPreferences.autoSendAndSpeakVoice(context)
            val localeTag = Locale.getDefault().toLanguageTag().takeIf { it.isNotBlank() && it != "und" } ?: "zh-CN"
            val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                .putExtra(RecognizerIntent.EXTRA_PROMPT, context.getString(if (linked) R.string.car_intercom_hint else R.string.car_voice_prompt))
            val hasSystemSpeech = request.resolveActivity(context.packageManager) != null
            val preferBuiltIn = CarDictationPreferences.preferBuiltInRecording(context)
            controller.onVoiceInputTriggered(
                autoSendAndSpeakVoice = linked,
                hasSystemSpeechRecognizer = hasSystemSpeech,
                preferBuiltInRecording = preferBuiltIn,
                launchSystemSpeech = { activeTarget, generation ->
                    pendingGeneration = generation
                    pendingTarget = activeTarget
                    try {
                        speechLauncher.launch(request)
                    } catch (_: ActivityNotFoundException) {
                        controller.finishSystemSpeech()
                        speechFailure = R.string.car_voice_system_failed
                    } catch (_: SecurityException) {
                        controller.finishSystemSpeech()
                        speechFailure = R.string.car_voice_system_failed
                    }
                },
                requestBuiltInRecording = { activeTarget, generation ->
                    startBuiltInRecording(activeTarget, generation)
                },
            )
        }
    }
}

@Composable
private fun DictationPrompt(
    title: String, detail: String, action: Int, tag: String,
    onDismiss: () -> Unit, onConfirm: () -> Unit, destructive: Boolean = false,
    window: @Composable (onDismiss: () -> Unit, content: @Composable () -> Unit) -> Unit =
        { dismiss, content -> InsetDialog(dismiss, content) },
) {
    val tokens = LocalHappyClawTokens.current
    window(onDismiss) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = tokens.elevated) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(title, style = MaterialTheme.typography.titleLarge, color = tokens.textPrimary)
                Text(detail, style = MaterialTheme.typography.bodyLarge, color = tokens.textSecondary)
                OutlinedButton(onClick = onDismiss, modifier = Modifier.testTag("$tag.cancel").fillMaxWidth().heightIn(min = 56.dp)) {
                    Text(stringResource(R.string.cancel))
                }
                Button(
                    onClick = onConfirm, modifier = Modifier.testTag("$tag.confirm").fillMaxWidth().heightIn(min = 56.dp),
                    colors = if (destructive) ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError,
                    ) else ButtonDefaults.buttonColors(),
                ) { Text(stringResource(action)) }
            }
        }
    }
}

private class RedirectDictation(val words: String, val accepted: CompletableDeferred<Boolean> = CompletableDeferred())

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PendingDictationBar(
    store: WorkflowStore, target: String?, generation: Long, connected: Boolean, supported: Boolean,
    window: @Composable (onDismiss: () -> Unit, content: @Composable () -> Unit) -> Unit =
        { dismiss, content -> InsetDialog(dismiss, content) },
) {
    val queue = store.pendingDictations ?: return
    val count by queue.count.collectAsState()
    val busy by queue.retrying.collectAsState()
    LaunchedEffect(queue, connected) { queue.prune() }
    if (count == 0) return
    val context = LocalContext.current
    val scope = key(queue, generation, target) { rememberCoroutineScope() }
    var clear by remember(queue, generation, target) { mutableStateOf<PendingDictationQueue.ClearRequest?>(null) }
    var redirect by remember(queue, generation, target) { mutableStateOf<RedirectDictation?>(null) }
    fun notify(message: Int) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    clear?.let { request ->
        DictationPrompt(
            window = window,
            title = stringResource(R.string.car_voice_clear_title, request.count),
            detail = stringResource(R.string.car_voice_clear_warning),
            action = R.string.car_voice_clear_confirm, tag = "pending_dictation.clear", destructive = true,
            onDismiss = { clear = null },
            onConfirm = {
                if (clear === request && !request.confirm()) notify(R.string.car_voice_queue_changed)
                clear = null
            },
        )
    }
    redirect?.let { request ->
        DictationPrompt(
            window = window,
            title = stringResource(R.string.car_voice_origin_missing),
            detail = stringResource(R.string.car_voice_redirect_detail, request.words),
            action = R.string.car_voice_redirect, tag = "pending_dictation.redirect",
            onDismiss = { request.accepted.complete(false) },
            onConfirm = { request.accepted.complete(true) },
        )
    }
    Surface(
        Modifier.fillMaxWidth().padding(top = 4.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.car_voice_pending, count), Modifier.align(Alignment.CenterVertically),
                style = MaterialTheme.typography.titleSmall)
            Button(
                onClick = {
                    if (target != null) scope.launch {
                        val language = Locale.getDefault().language.takeUnless { it.isBlank() || it == "und" }
                        queue.retry(store, target, generation, language,
                            onBlankDiscarded = { notify(R.string.car_voice_blank_discarded) },
                            confirmCurrent = { words ->
                                val request = RedirectDictation(words)
                                redirect = request
                                try { request.accepted.await() } finally { redirect = null }
                            },
                        )?.let(::notify)
                    }
                },
                enabled = connected && target != null && !busy && supported,
                modifier = Modifier.testTag("pending_dictation.retry").heightIn(min = 48.dp),
            ) {
                if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else Text(stringResource(R.string.car_voice_retry))
            }
            TextButton(onClick = { clear = queue.requestClear() }, enabled = !busy,
                modifier = Modifier.testTag("pending_dictation.clear").heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = LocalHappyClawTokens.current.danger)) {
                Text(stringResource(R.string.car_voice_clear))
            }
        }
    }
}

@Composable
internal fun CarDictationDialog(
    state: CarDictationUiState,
    controller: CarDictationSessionController,
    window: @Composable (onDismiss: () -> Unit, content: @Composable () -> Unit) -> Unit =
        { onDismiss, content -> InsetDialog(onDismiss, content) },
) {
    if (state.phase == CarDictationPhase.Idle) return
    window(controller::cancel) {
        // The hosting activity loses focus to this dialog even in full screen. Observe
        // only the dialog's window, including losses that leave the activity RESUMED.
        val view = LocalView.current
        DisposableEffect(view, controller, state.phase == CarDictationPhase.AwaitingFocus) {
            val listener = ViewTreeObserver.OnWindowFocusChangeListener(controller::onDialogFocusChanged)
            view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
            controller.onDialogFocusChanged(view.hasWindowFocus())
            onDispose {
                view.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
            }
        }
        CarDictationDialogContent(state, controller::confirmUpload, controller::stopAndTranscribe, controller::cancel)
    }
}

@Composable
private fun CarDictationDialogContent(
    state: CarDictationUiState,
    onConfirmUpload: () -> Unit,
    onStopAndTranscribe: () -> Unit,
    onCancel: () -> Unit,
) {
    val tokens = LocalHappyClawTokens.current
    Surface(
        modifier = Modifier.fillMaxWidth().widthIn(max = 460.dp),
        shape = RoundedCornerShape(24.dp),
        color = tokens.elevated,
        tonalElevation = 6.dp,
        border = BorderStroke(1.dp, tokens.border.copy(alpha = 0.7f)),
    ) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when (state.phase) {
                CarDictationPhase.Disclosure -> {
                    Text(stringResource(R.string.car_voice_disclosure_title),
                        style = MaterialTheme.typography.titleLarge, color = tokens.textPrimary)
                    Text(stringResource(when {
                        state.saveLocally -> R.string.car_voice_local_disclosure
                        state.intercom -> R.string.car_intercom_disclosure
                        else -> R.string.car_voice_disclosure
                    }, state.maxSeconds, state.server, AUDIO_TRANSCRIBE_TIMEOUT_SECONDS),
                        style = MaterialTheme.typography.bodyLarge, color = tokens.textSecondary)
                    Button(onClick = onConfirmUpload,
                        modifier = Modifier.testTag("dictation.confirm").fillMaxWidth().heightIn(min = 56.dp)) {
                        Text(stringResource(R.string.car_voice_confirm), style = MaterialTheme.typography.titleMedium)
                    }
                }
                CarDictationPhase.Recording -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        StatusDot(running = true, failed = true)
                        Icon(
                            imageVector = Icons.Rounded.Mic,
                            contentDescription = null,
                            tint = tokens.danger,
                            modifier = Modifier.size(28.dp),
                        )
                        Text(
                            text = stringResource(R.string.car_voice_recording),
                            style = MaterialTheme.typography.titleLarge,
                            color = tokens.textPrimary,
                        )
                    }
                    Text(
                        text = formatDictationDuration(state.elapsedSeconds, state.maxSeconds),
                        style = MaterialTheme.typography.headlineMedium,
                        fontFamily = FontFamily.Monospace,
                        color = tokens.textPrimary,
                    )
                    Text(
                        text = stringResource(when {
                            state.saveLocally -> R.string.car_voice_local_hint
                            state.intercom -> R.string.car_intercom_hint
                            else -> R.string.car_voice_recording_hint
                        }),
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.textSecondary,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        OutlinedButton(
                            onClick = onCancel,
                            modifier = Modifier.testTag("dictation.cancel").weight(1f).heightIn(min = 56.dp),
                        ) {
                            Text(stringResource(R.string.cancel), style = MaterialTheme.typography.titleMedium)
                        }
                        Button(
                            onClick = onStopAndTranscribe,
                            modifier = Modifier.testTag("dictation.stop").weight(1.4f).heightIn(min = if (state.intercom) 88.dp else 56.dp),
                        ) {
                            Text(stringResource(if (state.saveLocally) R.string.car_voice_stop_and_save else R.string.car_voice_stop_and_transcribe),
                                style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }

                CarDictationPhase.Idle -> Unit
                else -> {
                    CircularProgressIndicator(modifier = Modifier.size(36.dp), color = tokens.accent)
                    val title = when (state.phase) {
                        CarDictationPhase.Checking -> R.string.car_voice_checking
                        CarDictationPhase.Stopping -> R.string.car_voice_stopping
                        CarDictationPhase.Transcribing -> R.string.car_voice_transcribing
                        else -> R.string.car_voice_preparing
                    }
                    Text(stringResource(title), style = MaterialTheme.typography.titleLarge, color = tokens.textPrimary)
                    if (state.phase == CarDictationPhase.Transcribing) {
                        Text(stringResource(if (state.intercom) R.string.car_intercom_hint else R.string.car_voice_transcribing_hint),
                            style = MaterialTheme.typography.bodyMedium, color = tokens.textSecondary)
                    }
                }
            }
            if (state.phase != CarDictationPhase.Recording) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.testTag("dictation.cancel").fillMaxWidth().heightIn(min = 56.dp),
                ) {
                    Text(stringResource(R.string.cancel), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}
