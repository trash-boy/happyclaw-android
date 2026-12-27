package io.happyclaw.android

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.RecognizerIntent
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
    Recording,
    Transcribing,
}

internal data class CarDictationUiState(
    val phase: CarDictationPhase = CarDictationPhase.Idle,
    val elapsedSeconds: Int = 0,
    val maxSeconds: Int = CAR_DICTATION_MAX_SECONDS,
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
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _uiState = MutableStateFlow(CarDictationUiState(maxSeconds = maxDurationSeconds))
    val uiState: StateFlow<CarDictationUiState> = _uiState.asStateFlow()

    private var localToken = 0L
    private var activeSession: AudioRecordingSession? = null
    private var finalizingSession: AudioRecordingSession? = null
    private var activeTarget: String? = null
    private var activeGeneration: Long? = null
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

    fun preflightBuiltInRecording(): Boolean {
        if (_uiState.value.phase != CarDictationPhase.Idle) return false
        if (currentTarget() == null) return false
        if (store.isDemo) {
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
        onNotifyMessage(R.string.car_voice_permission_denied)
    }

    fun startRecording(target: String, startedAtGeneration: Long) {
        if (_uiState.value.phase != CarDictationPhase.Idle) return
        if (store.generation != startedAtGeneration || currentTarget() != target) {
            onNotifyMessage(R.string.car_voice_changed)
            return
        }
        if (!preflightBuiltInRecording()) return

        val token = ++localToken
        activeTarget = target
        activeGeneration = startedAtGeneration
        val session = try {
            recorder.start(
                maxDurationSeconds = maxDurationSeconds,
                onMaxDurationReached = {
                    scope.launch {
                        if (localToken == token && _uiState.value.phase == CarDictationPhase.Recording) {
                            stopAndTranscribe()
                        }
                    }
                },
                onRecordingFailed = {
                    scope.launch {
                        handleRecordingFailed(token)
                    }
                },
            )
        } catch (_: Exception) {
            activeTarget = null
            activeGeneration = null
            _uiState.value = CarDictationUiState(CarDictationPhase.Idle, 0, maxDurationSeconds)
            onFallbackToKeyboard()
            onNotifyMessage(R.string.car_voice_record_failed)
            return
        }

        activeSession = session
        _uiState.value = CarDictationUiState(CarDictationPhase.Recording, 0, maxDurationSeconds)
        timerJob?.cancel()
        timerJob = scope.launch {
            for (sec in 1..maxDurationSeconds) {
                delay(1_000L)
                if (localToken != token || _uiState.value.phase != CarDictationPhase.Recording) break
                _uiState.value = CarDictationUiState(CarDictationPhase.Recording, sec, maxDurationSeconds)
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
        val token = localToken
        val session = activeSession
        val originalTarget = activeTarget
        val generation = activeGeneration
        activeSession = null
        finalizingSession = session
        timerJob?.cancel()
        timerJob = null
        _uiState.value = _uiState.value.copy(phase = CarDictationPhase.Transcribing)

        transcribeJob?.cancel()
        transcribeJob = scope.launch {
            var tempFile: File? = null
            try {
                val recorded = session?.stopAndFinalize()
                if (finalizingSession === session) finalizingSession = null
                tempFile = recorded?.file
                if (recorded == null || recorded.pcmBytes < minPcmBytes) {
                    if (localToken == token) {
                        onNotifyMessage(R.string.car_voice_empty)
                    }
                    return@launch
                }
                val audioBytes = withContext(ioDispatcher) { recorded.file.readBytes() }
                deleteTempAudioFileQuietly(tempFile)
                tempFile = null

                if (localToken != token) return@launch
                if (generation == null || originalTarget == null ||
                    store.generation != generation || currentTarget() != originalTarget
                ) {
                    onNotifyMessage(R.string.car_voice_changed)
                    return@launch
                }

                val response = store.transcribeDictationAudio(
                    audioBytes = audioBytes,
                    fileName = recorded.fileName,
                    mimeType = recorded.mimeType,
                    language = localeLanguage(),
                    expectedGeneration = generation,
                )
                if (localToken != token) return@launch
                val transcript = response.text.trim()
                when {
                    transcript.isEmpty() -> onNotifyMessage(R.string.car_voice_empty)
                    originalTarget != currentTarget() ||
                        !store.appendDictation(originalTarget, generation, transcript) ->
                        onNotifyMessage(R.string.car_voice_changed)
                }
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                if (localToken == token) {
                    onNotifyMessage(R.string.car_voice_changed)
                }
            } catch (_: HappyClawApiError.UnsupportedEndpoint) {
                if (localToken == token) {
                    onFallbackToKeyboard()
                    onNotifyMessage(R.string.car_voice_server_unsupported)
                }
            } catch (_: HappyClawApiError.Unauthorized) {
                if (localToken == token) {
                    onNotifyMessage(R.string.login_expired)
                }
            } catch (e: HappyClawApiError.ServerError) {
                if (localToken == token) {
                    val detail = e.message?.takeIf(String::isNotBlank)
                    if (detail != null) onNotifyDetail(detail)
                    else onNotifyMessage(R.string.car_voice_transcribe_failed)
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                if (localToken == token) {
                    onNotifyMessage(R.string.car_voice_transcribe_failed)
                }
            } finally {
                if (finalizingSession === session) finalizingSession = null
                deleteTempAudioFileQuietly(tempFile)
                if (localToken == token) {
                    activeTarget = null
                    activeGeneration = null
                    transcribeJob = null
                    _uiState.value = CarDictationUiState(CarDictationPhase.Idle, 0, maxDurationSeconds)
                }
            }
        }
    }

    private fun handleRecordingFailed(token: Long) {
        if (localToken != token || _uiState.value.phase != CarDictationPhase.Recording) return
        localToken++
        timerJob?.cancel()
        timerJob = null
        val session = activeSession
        activeSession = null
        session?.cancelAndDelete()
        activeTarget = null
        activeGeneration = null
        _uiState.value = CarDictationUiState(CarDictationPhase.Idle, 0, maxDurationSeconds)
        onFallbackToKeyboard()
        onNotifyMessage(R.string.car_voice_record_interrupted)
    }

    fun cancel() {
        localToken++
        timerJob?.cancel()
        timerJob = null
        val session = activeSession
        activeSession = null
        session?.cancelAndDelete()
        val pendingFinalize = finalizingSession
        finalizingSession = null
        pendingFinalize?.cancelAndDelete()
        transcribeJob?.cancel()
        transcribeJob = null
        activeTarget = null
        activeGeneration = null
        _uiState.value = CarDictationUiState(CarDictationPhase.Idle, 0, maxDurationSeconds)
    }
}

/**
 * Uses the host's foreground speech UI when available, and falls back to in-app recording +
 * server `/api/audio/transcribe` when no system recognizer exists (e.g. non-GMS car head units)
 * or when the user prefers built-in recording in car mode.
 */
@Composable
internal fun rememberCarDictation(store: WorkflowStore, target: String?, keyboard: () -> Unit): () -> Unit {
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

    val controller = remember(store, context, scope) {
        CarDictationSessionController(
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

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, controller) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && controller.uiState.value.phase == CarDictationPhase.Recording) {
                controller.cancel()
            }
        }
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
            controller.startRecording(originalTarget, generation)
        }
    }

    fun startBuiltInRecording(activeTarget: String, generation: Long) {
        if (!controller.preflightBuiltInRecording()) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            controller.startRecording(activeTarget, generation)
        } else {
            pendingPermissionGeneration = generation
            pendingPermissionTarget = activeTarget
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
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
            generation == null || originalTarget == null || originalTarget != currentTarget ||
                !store.appendDictation(originalTarget, generation, words) ->
                notify(R.string.car_voice_changed)
        }
    }

    if (uiState.phase != CarDictationPhase.Idle) {
        CarDictationDialog(
            state = uiState,
            onStopAndTranscribe = controller::stopAndTranscribe,
            onCancel = controller::cancel,
        )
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
private fun CarDictationDialog(
    state: CarDictationUiState,
    onStopAndTranscribe: () -> Unit,
    onCancel: () -> Unit,
) {
    val tokens = LocalHappyClawTokens.current
    InsetDialog(onDismissRequest = onCancel) {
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
                            text = stringResource(R.string.car_voice_recording_hint),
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
                                Text(stringResource(R.string.car_voice_stop_and_transcribe), style = MaterialTheme.typography.titleMedium)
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
                            text = stringResource(R.string.car_voice_transcribing_hint),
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

                    CarDictationPhase.Idle -> Unit
                }
            }
        }
    }
}
