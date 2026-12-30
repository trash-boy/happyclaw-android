package io.happyclaw.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND
import android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.happyclaw.design.LocalHappyClawTokens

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
    var active = true
    // Window key handling remains available if the OEM media service cannot create a session.
    val session = carPlatformResult {
        val media = MediaSession(view.context, "CarIntercom")
        var started = false
        try {
            media.setCallback(intercomMediaSessionCallback({ active }, dispatch))
            media.setPlaybackState(intercomPlaybackState(false))
            media.isActive = true
            started = true
            media
        } finally {
            if (!started) media.release()
        }
    }.getOrNull()
    window?.addFlags(FLAG_KEEP_SCREEN_ON)
    return object : IntercomWindow {
        override fun setPlaying(playing: Boolean) {
            if (active) carPlatformResult { session?.setPlaybackState(intercomPlaybackState(playing)) }
        }

        override fun close() {
            if (!active) return
            active = false
            try {
                window?.clearFlags(FLAG_KEEP_SCREEN_ON)
                carPlatformResult { session?.isActive = false }
            } finally {
                carPlatformResult { session?.release() }
            }
        }
    }
}

internal fun configureIntercomDialogWindow(window: Window, view: View, dark: Boolean) {
    // Compose's DialogWindowTheme is floating by default, which shifts the window down by the status bar
    // height on API 35 while measuring content at full screen height (clipping the bottom action bar).
    // Pin the dialog window to full screen edge-to-edge so insets and layout bounds align on all viewports.
    // The first decor access installs the floating theme's WRAP_CONTENT defaults.
    val decor = window.decorView
    window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    window.setGravity(Gravity.FILL)
    window.clearFlags(FLAG_DIM_BEHIND or FLAG_LAYOUT_NO_LIMITS)
    window.addFlags(FLAG_LAYOUT_IN_SCREEN or FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
    window.attributes = window.attributes.apply {
        width = ViewGroup.LayoutParams.MATCH_PARENT
        height = ViewGroup.LayoutParams.MATCH_PARENT
        dimAmount = 0f
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }
    WindowCompat.setDecorFitsSystemWindows(window, false)
    if (Build.VERSION.SDK_INT >= 29) {
        carPlatformResult { window.isNavigationBarContrastEnforced = false }
    }
    carPlatformResult {
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
    carPlatformResult { ViewCompat.requestApplyInsets(decor) }
}

@Composable
internal fun CarIntercom(store: WorkflowStore, target: String, chat: ChatSessionState, dismiss: () -> Unit) {
    // Capture host Activity system-bar/cutout insets before entering the separate Dialog window so
    // bottom gesture-bar clearance is always preserved even if a car OEM dialog omits nav-bar insets.
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val hostSafe = appSystemInsets
    val hostInsets = WindowInsets(
        left = hostSafe.getLeft(density, layoutDirection),
        top = hostSafe.getTop(density),
        right = hostSafe.getRight(density, layoutDirection),
        bottom = hostSafe.getBottom(density),
    )
    val dark = LocalHappyClawTokens.current.isDark
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnClickOutside = false,
    )) {
        val context = LocalContext.current
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val view = LocalView.current
        val dialogWindow = (view.parent as? DialogWindowProvider)?.window
        LaunchedEffect(dialogWindow, view, dark) {
            dialogWindow?.let { configureIntercomDialogWindow(it, view, dark) }
        }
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
        Box(Modifier.fillMaxSize().onPreviewKeyEvent {
            val event = it.nativeKeyEvent
            controller.mediaKey(event.keyCode, event.action, event.repeatCount)
        }.focusRequester(keys).focusable()) {
            CarIntercomContent(
                captions, recording, speaking != null, chat.error, controller::toggle, controller::interrupt,
                extraInsets = hostInsets,
            ) {
                controller.close()
                dismiss()
            }
        }
    }
}

@Composable
internal fun CarIntercomContent(
    captions: IntercomCaptions, recording: CarDictationUiState, speaking: Boolean, error: String?,
    toggle: () -> Unit, interrupt: () -> Unit,
    extraInsets: WindowInsets = WindowInsets(0),
    exit: () -> Unit,
) {
    val listening = recording.phase == CarDictationPhase.Recording
    val idle = recording.phase == CarDictationPhase.Idle
    val safeInsets = WindowInsets.safeDrawing.union(appSystemInsets).union(extraInsets)
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(safeInsets).padding(16.dp)) {
            val compact = maxWidth < 600.dp || maxHeight < 420.dp
            val type = MaterialTheme.typography
            // At the compact theme's 90% scale, displaySmall still provides 32.4sp captions.
            val actionStyle = type.headlineMedium
            val actionLine = with(LocalDensity.current) { actionStyle.lineHeight.toDp() }
            val showTitle = maxHeight >= 200.dp + actionLine * 3
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (showTitle) {
                    Text(stringResource(R.string.intercom_title), style = type.headlineSmall)
                }
                Row(Modifier.weight(1f).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 32.dp)) {
                    Button(onClick = toggle, enabled = idle || listening, shape = CircleShape,
                        modifier = Modifier.testTag("intercom_mic").size(if (compact) 104.dp else 160.dp),
                        contentPadding = PaddingValues(0.dp),
                        colors = if (listening) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError) else ButtonDefaults.buttonColors()) {
                        Icon(if (listening) Icons.Rounded.Stop else Icons.Rounded.Mic,
                            stringResource(if (listening) R.string.intercom_send else R.string.intercom_talk), Modifier.size(64.dp))
                    }
                    val scroll = rememberScrollState()
                    val empty = captions.question.isBlank() && captions.reply.isBlank() && error.isNullOrBlank()
                    LaunchedEffect(scroll.maxValue, captions, recording.phase, error, speaking) {
                        scroll.scrollTo(if (empty) 0 else scroll.maxValue)
                    }
                    Column(Modifier.weight(1f).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        if (captions.question.isNotBlank()) Text(stringResource(R.string.intercom_question, captions.question),
                            Modifier.fillMaxWidth(), style = type.displaySmall, color = MaterialTheme.colorScheme.primary)
                        if (captions.reply.isNotBlank()) Text(stringResource(R.string.intercom_reply, captions.reply),
                            Modifier.fillMaxWidth(), style = if (compact) type.displaySmall else type.displayMedium)
                        if (!error.isNullOrBlank()) Text(error, style = type.displaySmall, color = MaterialTheme.colorScheme.error)
                        val hint = when {
                            listening -> stringResource(R.string.intercom_recording, formatDictationDuration(recording.elapsedSeconds, recording.maxSeconds))
                            !idle -> stringResource(R.string.car_voice_transcribing)
                            speaking -> stringResource(R.string.intercom_speaking)
                            empty -> stringResource(R.string.intercom_hint)
                            else -> null
                        }
                        if (hint != null) Text(hint, style = type.titleLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val action = Modifier.weight(1f).heightIn(min = 64.dp)
                    FilledTonalButton(onClick = interrupt, enabled = speaking,
                        modifier = action.testTag("intercom_interrupt"), contentPadding = PaddingValues(8.dp)) {
                        Text(stringResource(R.string.intercom_interrupt), Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Center, style = actionStyle)
                    }
                    OutlinedButton(onClick = exit, modifier = action.testTag("intercom_exit"), contentPadding = PaddingValues(8.dp)) {
                        Text(stringResource(R.string.intercom_exit), Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Center, style = actionStyle)
                    }
                }
            }
        }
    }
}
