package io.happyclaw.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

private val intercomCommands = mapOf(
    KeyEvent.KEYCODE_MEDIA_PLAY to IntercomMediaCommand.Play,
    KeyEvent.KEYCODE_MEDIA_PAUSE to IntercomMediaCommand.Pause,
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to IntercomMediaCommand.Toggle,
    KeyEvent.KEYCODE_HEADSETHOOK to IntercomMediaCommand.Toggle,
)

internal fun intercomKeyCommand(code: Int) = intercomCommands.getValue(code)

internal fun intercomMediaKey(code: Int, action: Int, repeat: Int): Boolean =
    action == KeyEvent.ACTION_DOWN && repeat == 0 && code in intercomCommands

// Both delivery paths consume the entire key press, but only the initial down issues a command.
internal fun dispatchIntercomMediaKey(
    code: Int, action: Int, repeat: Int, dispatch: (IntercomMediaCommand) -> Unit,
): Boolean {
    if (intercomMediaKey(code, action, repeat)) {
        dispatch(intercomKeyCommand(code))
        return true
    }
    return code in intercomCommands && (action == KeyEvent.ACTION_UP || action == KeyEvent.ACTION_DOWN)
}

internal fun intercomPlaybackState(playing: Boolean): PlaybackState = PlaybackState.Builder()
    .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PAUSE)
    .setState(
        if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
        PlaybackState.PLAYBACK_POSITION_UNKNOWN,
        if (playing) 1f else 0f,
    ).build()

internal fun intercomMediaSessionCallback(
    isActive: () -> Boolean,
    dispatch: (IntercomMediaCommand) -> Unit,
): MediaSession.Callback = object : MediaSession.Callback() {
    // Generic transportControls.play() (e.g. head-unit auto-resume) must never open the mic.
    override fun onPlay() = Unit
    override fun onPause() { if (isActive()) dispatch(IntercomMediaCommand.Pause) }
    @Suppress("DEPRECATION")
    override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
        val event = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
        return isActive() && dispatchIntercomMediaKey(event.keyCode, event.action, event.repeatCount, dispatch)
    }
}

internal fun activateIntercomWindow(view: View, dispatch: (IntercomMediaCommand) -> Unit): IntercomWindow {
    val window = (view.parent as? DialogWindowProvider)?.window
    window?.addFlags(FLAG_KEEP_SCREEN_ON)
    var active = true
    val session = runCatching { MediaSession(view.context, "CarIntercom") }.getOrNull()
    runCatching {
        session?.apply {
            setCallback(intercomMediaSessionCallback({ active }, dispatch))
            setPlaybackState(intercomPlaybackState(false))
            isActive = true
        }
    }
    return object : IntercomWindow {
        override fun setPlaying(playing: Boolean) {
            if (active) runCatching { session?.setPlaybackState(intercomPlaybackState(playing)) }
        }

        override fun close() {
            active = false
            window?.clearFlags(FLAG_KEEP_SCREEN_ON)
            runCatching { session?.isActive = false }
            runCatching { session?.release() }
        }
    }
}

@Composable
internal fun CarIntercom(store: WorkflowStore, target: String, chat: ChatSessionState, dismiss: () -> Unit) {
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnClickOutside = false,
    )) {
        val context = LocalContext.current
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val view = LocalView.current
        val scope = rememberCoroutineScope()
        val speech = rememberReplySpeech(store, target)
        var permissionResult by remember { mutableStateOf<Boolean?>(null) }
        val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permissionResult = it }
        val controller = remember(store, target, speech, view) {
            CarIntercomController(
                store, target, scope, speech, AndroidWavAudioRecorder(context.cacheDir), CarAudioFocusManager.android(context),
                hasPermission = { context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
                askPermission = { permission.launch(Manifest.permission.RECORD_AUDIO) },
                notify = { Toast.makeText(context, it, Toast.LENGTH_LONG).show() },
                activateWindow = { activateIntercomWindow(view, it) },
            )
        }
        DisposableEffect(controller, lifecycle) {
            fun refresh(focused: Boolean) = controller.setActive(focused && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            val observer = LifecycleEventObserver { _, _ -> refresh(view.hasWindowFocus()) }
            val listener = ViewTreeObserver.OnWindowFocusChangeListener(::refresh)
            lifecycle.addObserver(observer)
            view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
            refresh(view.hasWindowFocus())
            onDispose {
                view.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
                lifecycle.removeObserver(observer)
                controller.close()
            }
        }
        LaunchedEffect(permissionResult) {
            permissionResult?.let { controller.permissionResult(it) }
            permissionResult = null
        }
        val recording by controller.recording.collectAsState()
        val speaking by controller.speaking.collectAsState()
        val question by controller.question.collectAsState()
        val captions = remember(chat.messages, chat.partial, question) {
            question?.let { IntercomCaptions(it, chat.partial) } ?: chat.intercomCaptions()
        }
        // Some head units dispatch steering-wheel events straight to the focused window.
        val keys = remember { FocusRequester() }
        LaunchedEffect(keys) { keys.requestFocus() }
        Box(Modifier.onPreviewKeyEvent {
            val event = it.nativeKeyEvent
            controller.mediaKey(event.keyCode, event.action, event.repeatCount)
        }.focusRequester(keys).focusable()) {
            CarIntercomContent(captions, recording, speaking != null, chat.error, controller::toggle, controller::interrupt) {
                controller.close()
                dismiss()
            }
        }
    }
}

@Composable
internal fun CarIntercomContent(
    captions: IntercomCaptions, recording: CarDictationUiState, speaking: Boolean, error: String?,
    toggle: () -> Unit, interrupt: () -> Unit, exit: () -> Unit,
) {
    val listening = recording.phase == CarDictationPhase.Recording
    val idle = recording.phase == CarDictationPhase.Idle
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        BoxWithConstraints(Modifier.safeDrawingPadding().padding(16.dp)) {
            val compact = maxWidth < 600.dp || maxHeight < 420.dp
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.intercom_title), style = MaterialTheme.typography.headlineSmall)
                Row(Modifier.weight(1f).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 32.dp)) {
                    Button(onClick = toggle, enabled = idle || listening, shape = CircleShape,
                        modifier = Modifier.size(if (compact) 104.dp else 160.dp), contentPadding = PaddingValues(0.dp),
                        colors = if (listening) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError) else ButtonDefaults.buttonColors()) {
                        Icon(if (listening) Icons.Rounded.Stop else Icons.Rounded.Mic,
                            stringResource(if (listening) R.string.intercom_send else R.string.intercom_talk), Modifier.size(64.dp))
                    }
                    val scroll = rememberScrollState()
                    LaunchedEffect(scroll.maxValue, captions, recording.phase) { scroll.scrollTo(scroll.maxValue) }
                    Column(Modifier.weight(1f).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        if (captions.question.isNotBlank()) Text(stringResource(R.string.intercom_question, captions.question),
                            Modifier.fillMaxWidth(), fontSize = 32.sp, lineHeight = 44.sp, color = MaterialTheme.colorScheme.primary)
                        if (captions.reply.isNotBlank()) Text(stringResource(R.string.intercom_reply, captions.reply),
                            Modifier.fillMaxWidth(), fontSize = if (compact) 32.sp else 40.sp, lineHeight = if (compact) 44.sp else 54.sp)
                        if (!error.isNullOrBlank()) Text(error, fontSize = 32.sp, lineHeight = 44.sp, color = MaterialTheme.colorScheme.error)
                        val hint = when {
                            listening -> stringResource(R.string.intercom_recording, formatDictationDuration(recording.elapsedSeconds, recording.maxSeconds))
                            !idle -> stringResource(R.string.car_voice_transcribing)
                            speaking -> stringResource(R.string.intercom_speaking)
                            else -> stringResource(R.string.intercom_hint)
                        }
                        Text(hint, fontSize = 22.sp, lineHeight = 32.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val action = Modifier.weight(1f).heightIn(min = 64.dp)
                    FilledTonalButton(onClick = interrupt, enabled = speaking, modifier = action, contentPadding = PaddingValues(8.dp)) {
                        Text(stringResource(R.string.intercom_interrupt), Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                            fontSize = 24.sp, lineHeight = 32.sp)
                    }
                    OutlinedButton(onClick = exit, modifier = action, contentPadding = PaddingValues(8.dp)) {
                        Text(stringResource(R.string.intercom_exit), Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                            fontSize = 24.sp, lineHeight = 32.sp)
                    }
                }
            }
        }
    }
}
