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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.happyclaw.design.LocalHappyClawTokens
import io.happyclaw.kit.HappyClawApiError
import io.happyclaw.kit.rethrowIfCancellation
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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

    fun preferBuiltInRecording(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PREFER_BUILTIN, false)

    fun setPreferBuiltInRecording(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PREFER_BUILTIN, enabled)
            .apply()
    }
}

internal enum class CarDictationPhase {
    Idle,
    AwaitingFocus,
    Recording,
    Transcribing,
    Confirming,
}

internal data class CarDictationUiState(
    val phase: CarDictationPhase = CarDictationPhase.Idle,
    val elapsedSeconds: Int = 0,
    val maxSeconds: Int = CAR_DICTATION_MAX_SECONDS,
    val voiceNote: Boolean = false,
    val transcript: String = "",
    val remainingSeconds: Int = 0,
    val demo: Boolean = false,
)

private const val VOICE_NOTE_UNDO_SECONDS = 5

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
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val saveNote: ((String) -> Unit)? = null,
    private val offlineSpeech: CarOnDeviceSpeech? = null,
) {
    private val _uiState = MutableStateFlow(CarDictationUiState(maxSeconds = maxDurationSeconds))
    val uiState: StateFlow<CarDictationUiState> = _uiState.asStateFlow()

    private class Capture(val target: String, val generation: Long) {
        var session: AudioRecordingSession? = null
        var speech: CarOnDeviceSpeech? = null
        var tempFile: File? = null

        fun discardAudio() {
            deleteTempAudioFileQuietly(tempFile)
            tempFile = null
        }

        // Recorder callbacks may run off the UI thread before their coroutines get a turn.
        val failure = AtomicReference<Throwable?>(null)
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
    ) {
        val activeTarget = currentTarget() ?: return
        if (_uiState.value.phase != CarDictationPhase.Idle) return
        val generation = store.generation
        when (resolveCarDictationEngine(hasSystemSpeechRecognizer, preferBuiltInRecording, isDemo = store.isDemo)) {
            CarDictationEngine.DemoFallback -> {
                onFallbackToKeyboard()
                onNotifyMessage(R.string.car_voice_demo_unsupported)
            }
            CarDictationEngine.SystemSpeech -> launchSystemSpeech(activeTarget, generation)
            CarDictationEngine.ServerRecording -> requestBuiltInRecording(activeTarget, generation)
        }
    }

    fun preflightBuiltInRecording(): Boolean =
        _uiState.value.phase == CarDictationPhase.Idle && canRecord()

    private fun canRecord(): Boolean {
        if (currentTarget() == null) return false
        if (store.isDemo) {
            if (saveNote != null && offlineSpeech != null) return true
            onFallbackToKeyboard()
            onNotifyMessage(R.string.car_voice_demo_unsupported)
            return false
        }
        if (store.isOffline) {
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
        onNotifyMessage(if (saveNote == null) R.string.car_voice_permission_denied else R.string.car_note_permission)
    }

    fun requestRecording(target: String, startedAtGeneration: Long) {
        if (_uiState.value.phase != CarDictationPhase.Idle) return
        if (store.dictationTarget(target, startedAtGeneration, currentTarget()) == null) {
            onNotifyMessage(R.string.car_voice_changed)
            return
        }
        if (!preflightBuiltInRecording()) return
        val capture = Capture(target, startedAtGeneration)
        current = capture
        _uiState.value = CarDictationUiState(CarDictationPhase.AwaitingFocus, 0, maxDurationSeconds, voiceNote = saveNote != null)
        // Never start a stale request when returning from navigation or a permission overlay.
        timerJob = scope.launch {
            delay(1_500L)
            if (current === capture && _uiState.value.phase == CarDictationPhase.AwaitingFocus) interruptRecording()
        }
    }

    fun onDialogFocusChanged(focused: Boolean) {
        val capture = current ?: return
        if (_uiState.value.phase != CarDictationPhase.AwaitingFocus) {
            if (!focused) interruptRecording()
            return
        }
        if (!focused) return // Initial attach while focus moves from the activity to its own dialog.
        timerJob?.cancel()
        if (store.dictationTarget(capture.target, capture.generation, currentTarget()) == null) {
            cancel()
            onNotifyMessage(R.string.car_voice_changed)
            return
        }
        if (!canRecord()) {
            cancel()
            return
        }
        if (store.isDemo) {
            val speech = checkNotNull(offlineSpeech)
            capture.speech = speech
            startRecordingTimer(capture)
            try {
                speech.start { words ->
                    if (current === capture && capture.speech === speech) {
                        timerJob?.cancel()
                        timerJob = null
                        capture.speech = null
                        speech.cancel()
                        if (words.isNullOrBlank()) {
                            cancel()
                            onNotifyMessage(R.string.car_voice_empty)
                        } else confirmNote(capture, words.trim())
                    }
                }
            } catch (e: Exception) {
                interruptRecording(e)
            }
            return
        }
        val session = try {
            recorder.start(
                maxDurationSeconds = maxDurationSeconds,
                onMaxDurationReached = {
                    scope.launch { if (current === capture) stopAndTranscribe() }
                },
                onRecordingFailed = { error ->
                    capture.failure.compareAndSet(null, error)
                    scope.launch { if (current === capture) interruptRecording(error) }
                },
            )
        } catch (_: Exception) {
            cancel()
            onFallbackToKeyboard()
            onNotifyMessage(R.string.car_voice_record_failed)
            return
        }
        if (current !== capture) {
            session.cancelAndDelete()
            return
        }
        capture.session = session
        capture.failure.get()?.let { interruptRecording(it); return }
        startRecordingTimer(capture)
    }

    private fun startRecordingTimer(capture: Capture) {
        _uiState.value = _uiState.value.copy(phase = CarDictationPhase.Recording)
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
        capture.failure.get()?.let { interruptRecording(it); return }
        timerJob?.cancel()
        timerJob = null
        _uiState.value = _uiState.value.copy(phase = CarDictationPhase.Transcribing)
        capture.speech?.let { speech ->
            timerJob = scope.launch {
                delay(10_000)
                if (current === capture && capture.speech === speech) interruptRecording()
            }
            try { speech.finish() } catch (e: Exception) { interruptRecording(e) }
            return
        }
        val session = capture.session ?: return
        val originalTarget = capture.target
        val generation = capture.generation

        transcribeJob?.cancel()
        transcribeJob = scope.launch {
            try {
                val recorded = session.stopAndFinalize()
                capture.session = null
                capture.tempFile = recorded?.file
                if (current !== capture) return@launch
                capture.failure.get()?.let { interruptRecording(it); return@launch }
                if (recorded == null || recorded.pcmBytes < minPcmBytes) {
                    onNotifyMessage(R.string.car_voice_empty)
                    return@launch
                }
                val audioBytes = withContext(ioDispatcher) { recorded.file.readBytes() }
                capture.discardAudio()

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
                    saveNote != null -> confirmNote(capture, transcript)
                    !store.appendDictation(originalTarget, generation, transcript, currentTarget()) ->
                        onNotifyMessage(R.string.car_voice_changed)
                }
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                if (current === capture) {
                    onNotifyMessage(R.string.car_voice_changed)
                }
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
                    if (capture.session != null) interruptRecording(e)
                    else onNotifyMessage(R.string.car_voice_transcribe_failed)
                }
            } finally {
                capture.discardAudio()
                if (current === capture) {
                    transcribeJob = null
                    if (_uiState.value.phase != CarDictationPhase.Confirming) {
                        current = null
                        _uiState.value = CarDictationUiState(maxSeconds = maxDurationSeconds)
                    }
                }
            }
        }
    }

    // Offline Demo uses a clearly labelled fixture, without opening the microphone or network.
    fun previewDemoNote(sample: String) {
        val target = currentTarget() ?: return
        if (saveNote == null || !store.isDemo || current != null || sample.isBlank()) return
        val capture = Capture(target, store.generation)
        current = capture
        confirmNote(capture, sample.trim())
    }

    private fun confirmNote(capture: Capture, text: String) {
        if (store.dictationTarget(capture.target, capture.generation, currentTarget()) == null) {
            cancel()
            onNotifyMessage(R.string.car_voice_changed)
            return
        }
        _uiState.value = CarDictationUiState(CarDictationPhase.Confirming, voiceNote = true,
            transcript = text, remainingSeconds = VOICE_NOTE_UNDO_SECONDS, demo = store.isDemo)
    }

    // Start the undo window only once the confirmation is visible, including on slow head units.
    fun onConfirmationShown() {
        val capture = current ?: return
        if (_uiState.value.phase != CarDictationPhase.Confirming || timerJob?.isActive == true) return
        timerJob = scope.launch {
            for (remaining in VOICE_NOTE_UNDO_SECONDS - 1 downTo 0) {
                delay(1_000)
                if (current !== capture) return@launch
                if (remaining == 0) saveNow() else _uiState.value = _uiState.value.copy(remainingSeconds = remaining)
            }
        }
    }

    fun saveNow() {
        val capture = current ?: return
        val preview = _uiState.value
        if (preview.phase != CarDictationPhase.Confirming) return
        // Consume first so a tap racing the last tick cannot dispatch a second creation.
        cancel()
        if (store.dictationTarget(capture.target, capture.generation, currentTarget()) == null || preview.demo != store.isDemo) {
            onNotifyMessage(R.string.car_voice_changed)
            return
        }
        saveNote?.invoke(preview.transcript)
    }

    fun onHostLifecycleEvent(event: Lifecycle.Event) {
        if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) interruptRecording()
    }

    private fun interruptRecording(error: Throwable? = null) {
        val capture = current ?: return
        if (capture.uploading && (saveNote == null || error != null)) return
        if (saveNote != null) {
            cancel()
            onNotifyMessage(R.string.car_note_interrupted)
            return
        }
        cancel()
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
        transcribeJob?.cancel()
        transcribeJob = null
        try {
            runCatching { capture?.speech?.cancel() }
            runCatching { capture?.session?.cancelAndDelete() }
            runCatching { capture?.discardAudio() }
        } finally {
            _uiState.value = CarDictationUiState(CarDictationPhase.Idle, 0, maxDurationSeconds)
        }
    }
}

/**
 * Uses the host's foreground speech UI when available, and falls back to in-app recording +
 * server `/api/audio/transcribe` when no system recognizer exists (e.g. non-GMS car head units)
 * or when the user prefers built-in recording in car mode.
 */
@Composable
internal fun rememberCarDictation(
    store: WorkflowStore, target: String?, saveNote: ((String) -> Unit)? = null, keyboard: () -> Unit,
): () -> Unit {
    if (LocalActivityResultRegistryOwner.current == null) return keyboard
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    fun notify(message: Int) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    // Save both generation and original composer key across low-memory activity recreation
    // so a session switch while the speech UI or permission prompt is open can never append into the new session.
    var pendingGeneration by rememberSaveable { mutableStateOf<Long?>(null) }
    var pendingTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingPermissionGeneration by rememberSaveable { mutableStateOf<Long?>(null) }
    var pendingPermissionTarget by rememberSaveable { mutableStateOf<String?>(null) }
    val currentTarget by rememberUpdatedState(target)
    val currentKeyboard by rememberUpdatedState(keyboard)
    val currentSave by rememberUpdatedState(saveNote)
    val isNote = saveNote != null

    val offlineSpeech = remember(context, isNote, store.isDemo) {
        if (isNote && store.isDemo) onDeviceSpeech(context) else null
    }
    val controller = remember(store, context, scope, isNote, offlineSpeech) {
        CarDictationSessionController(
            store = store,
            recorder = AndroidWavAudioRecorder(context.cacheDir),
            scope = scope,
            currentTarget = { currentTarget },
            localeLanguage = {
                Locale.getDefault().language.takeIf { it.isNotBlank() && it != "und" }
            },
            onFallbackToKeyboard = { currentKeyboard() },
            saveNote = if (isNote) { text -> currentSave?.invoke(text) } else null,
            offlineSpeech = offlineSpeech,
            onNotifyMessage = { message -> Toast.makeText(context, message, Toast.LENGTH_SHORT).show() },
            onNotifyDetail = { detail -> Toast.makeText(context, detail, Toast.LENGTH_SHORT).show() },
        )
    }
    val uiState by controller.uiState.collectAsState()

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
        pendingPermissionGeneration = null
        pendingPermissionTarget = null
        if (!granted) {
            controller.onPermissionDenied()
        } else if (generation != null && originalTarget != null) {
            controller.requestRecording(originalTarget, generation)
        }
    }

    fun startBuiltInRecording(activeTarget: String, generation: Long) {
        if (!controller.preflightBuiltInRecording()) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            controller.requestRecording(activeTarget, generation)
        } else {
            pendingPermissionGeneration = generation
            pendingPermissionTarget = activeTarget
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    CarDictationDialog(uiState, controller)
    if (isNote) {
        // The in-app recorder provides a consistent finish/cancel action even without GMS.
        return {
            val active = currentTarget
            if (active != null && pendingPermissionGeneration == null && controller.uiState.value.phase == CarDictationPhase.Idle) {
                if (store.isDemo && offlineSpeech == null) controller.previewDemoNote(context.getString(R.string.car_note_demo_sample))
                else startBuiltInRecording(active, store.generation)
            }
        }
    }

    val speechLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val generation = pendingGeneration
        val originalTarget = pendingTarget
        pendingGeneration = null
        pendingTarget = null
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val words = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        when {
            words.isNullOrBlank() -> notify(R.string.car_voice_empty)
            generation == null || originalTarget == null ||
                !store.appendDictation(originalTarget, generation, words, currentTarget) ->
                notify(R.string.car_voice_changed)
        }
    }

    return {
        if (pendingGeneration == null &&
            pendingPermissionGeneration == null &&
            uiState.phase == CarDictationPhase.Idle
        ) {
            val localeTag = Locale.getDefault().toLanguageTag().takeIf { it.isNotBlank() && it != "und" } ?: "zh-CN"
            val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                .putExtra(RecognizerIntent.EXTRA_PROMPT, context.getString(R.string.car_voice_prompt))
            val hasSystemSpeech = request.resolveActivity(context.packageManager) != null
            val preferBuiltIn = CarDictationPreferences.preferBuiltInRecording(context)
            controller.onVoiceInputTriggered(
                hasSystemSpeechRecognizer = hasSystemSpeech,
                preferBuiltInRecording = preferBuiltIn,
                launchSystemSpeech = { activeTarget, generation ->
                    pendingGeneration = generation
                    pendingTarget = activeTarget
                    try {
                        speechLauncher.launch(request)
                    } catch (_: ActivityNotFoundException) {
                        pendingGeneration = null
                        pendingTarget = null
                        startBuiltInRecording(activeTarget, generation)
                    } catch (_: SecurityException) {
                        pendingGeneration = null
                        pendingTarget = null
                        startBuiltInRecording(activeTarget, generation)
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
        var focused by remember(view) { mutableStateOf(view.hasWindowFocus()) }
        DisposableEffect(view, controller) {
            val listener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
                focused = hasFocus
                controller.onDialogFocusChanged(hasFocus)
            }
            view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
            if (focused) controller.onDialogFocusChanged(true)
            onDispose {
                view.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
            }
        }
        if (state.phase == CarDictationPhase.Confirming) {
            if (focused) LaunchedEffect(controller) { controller.onConfirmationShown() }
            Surface(Modifier.widthIn(max = 520.dp), shape = RoundedCornerShape(24.dp), color = LocalHappyClawTokens.current.elevated) {
                VoiceNoteConfirmation(state.transcript, state.remainingSeconds, state.demo, controller::cancel, controller::saveNow)
            }
        } else CarDictationDialogContent(state, controller::stopAndTranscribe, controller::cancel)
    }
}

@Composable
private fun CarDictationDialogContent(
    state: CarDictationUiState,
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
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when (state.phase) {
                CarDictationPhase.AwaitingFocus, CarDictationPhase.Recording -> {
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
                        text = stringResource(if (state.voiceNote) R.string.car_note_recording_hint else R.string.car_voice_recording_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.textSecondary,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        OutlinedButton(
                            onClick = onCancel,
                            modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                        ) {
                            Text(stringResource(R.string.cancel), style = MaterialTheme.typography.titleMedium)
                        }
                        Button(
                            onClick = onStopAndTranscribe,
                            modifier = Modifier.weight(1.4f).heightIn(min = 56.dp),
                        ) {
                            Text(stringResource(if (state.voiceNote) R.string.car_note_finish else R.string.car_voice_stop_and_transcribe), style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }

                CarDictationPhase.Transcribing -> {
                    CircularProgressIndicator(
                        modifier = Modifier.size(36.dp),
                        color = tokens.accent,
                    )
                    Text(
                        text = stringResource(R.string.car_voice_transcribing),
                        style = MaterialTheme.typography.titleLarge,
                        color = tokens.textPrimary,
                    )
                    Text(
                        text = stringResource(if (state.voiceNote) R.string.car_note_transcribing_hint else R.string.car_voice_transcribing_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.textSecondary,
                    )
                    OutlinedButton(
                        onClick = onCancel,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    ) {
                        Text(stringResource(R.string.cancel), style = MaterialTheme.typography.titleMedium)
                    }
                }

                CarDictationPhase.Idle, CarDictationPhase.Confirming -> Unit
            }
        }
    }
}
