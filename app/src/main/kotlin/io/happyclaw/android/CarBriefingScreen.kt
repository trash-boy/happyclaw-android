package io.happyclaw.android

import android.media.AudioManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val BRIEFING_ROUTE = "commuteBriefing"

@Composable
internal fun CarBriefingScreen(store: PlatformStore, identity: Long, back: () -> Unit) = key(store, identity) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var autoPlay by rememberSaveable { mutableStateOf(true) }
    var attempt by remember { mutableIntStateOf(0) }
    var result by remember(attempt) { mutableStateOf<BriefingResult?>(null) }
    LaunchedEffect(attempt) {
        try {
            result = store.commuteBriefing(force = attempt > 0)
        } finally {
            // A shared refresh can be cancelled independently of this screen.
            currentCoroutineContext().ensureActive()
            if (result == null) result = BriefingResult(emptyList(), error = AppMessage(R.string.briefing_failed))
        }
    }
    val player = remember(result, lifecycle) {
        result?.items?.takeIf { it.isNotEmpty() }?.let { items ->
            CarBriefingPlayer(items, scope, AndroidBriefingAudioFocus(context.getSystemService(AudioManager::class.java)),
                AndroidBriefingMediaSession(context)) {
                AndroidReplySpeechEngine(context)
            }
        }
    }
    DisposableEffect(lifecycle, player) {
        // A backgrounded refresh or restored tab must not start speaking on its own.
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) autoPlay = false }
        lifecycle.addObserver(observer)
        player?.let { lifecycle.addObserver(it) }
        onDispose {
            lifecycle.removeObserver(observer)
            player?.let { lifecycle.removeObserver(it); it.dispose() }
        }
    }
    LaunchedEffect(player) {
        if (player != null) lifecycle.withResumed {
            if (autoPlay) {
                autoPlay = false
                player.toggle()
            }
        }
    }
    val exit = { autoPlay = false; player?.dispose(); back() }
    BackHandler(onBack = exit)
    val playback = player?.state?.collectAsState()?.value ?: BriefingPlayback()
    CarBriefingContent(result, playback, exit, { player?.toggle() }, { player?.previous() },
        { player?.next() }, { player?.cycleRate() }, retry = { attempt++ })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CarBriefingContent(
    result: BriefingResult?, state: BriefingPlayback,
    back: () -> Unit, toggle: () -> Unit, previous: () -> Unit, next: () -> Unit, speed: () -> Unit, retry: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 720.dp
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(back, Modifier.testTag("briefing_back").heightIn(min = 56.dp)) {
                    Text(stringResource(R.string.back), style = MaterialTheme.typography.titleLarge)
                }
                Text(stringResource(R.string.briefing_title), style = MaterialTheme.typography.headlineSmall)
            }
            val queue = result?.items.orEmpty()
            val current = queue.getOrNull(state.index)
            if (current == null) {
                val label = when {
                    result == null -> R.string.briefing_loading
                    result.error != null -> result.error.resource
                    result.partial -> R.string.briefing_recent_empty
                    else -> R.string.briefing_empty
                }
                Text(stringResource(label), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                if (result?.error != null) {
                    Button(retry, Modifier.testTag("briefing_retry").widthIn(max = 400.dp).fillMaxWidth().heightIn(min = 80.dp)) {
                        Text(stringResource(R.string.briefing_retry), style = MaterialTheme.typography.headlineSmall)
                    }
                }
                return@Column
            }
            if (result?.partial == true) {
                Text(stringResource(R.string.briefing_partial), style = MaterialTheme.typography.titleMedium)
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.briefing_progress, state.index + 1, queue.size),
                        style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
                    Text(current.title, style = MaterialTheme.typography.headlineMedium, maxLines = 2,
                        overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                }
            }
            val playLabel = when {
                state.playing -> R.string.briefing_pause
                state.completed -> R.string.briefing_replay
                else -> R.string.briefing_play
            }
            @Composable fun RowScope.control(tag: String, label: String, click: () -> Unit, enabled: Boolean = true, primary: Boolean = false) {
                Button(click, Modifier.testTag(tag).weight(1f).heightIn(min = 80.dp), enabled = enabled,
                    colors = if (primary) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
                    contentPadding = PaddingValues(4.dp)) {
                    Text(label, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                }
            }
            val spacing = Arrangement.spacedBy(12.dp)
            FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = if (wide) 4 else 2,
                horizontalArrangement = spacing, verticalArrangement = spacing) {
                control("briefing_toggle", stringResource(playLabel), toggle, primary = true)
                control("briefing_rate", stringResource(R.string.briefing_rate, state.rate.toString()), speed)
                control("briefing_previous", stringResource(R.string.briefing_previous), previous, state.index > 0)
                control("briefing_next", stringResource(R.string.briefing_next), next, state.index < queue.lastIndex)
            }
            state.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleMedium) }
        }
    }
}
