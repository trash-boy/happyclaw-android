package io.happyclaw.android

import android.view.ViewTreeObserver
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import io.happyclaw.domain.CarBriefingItem

internal const val BRIEFING_ROUTE = "commuteBriefing"

/** Losing focus while the inbox is loading permanently consumes this visit's auto-play. */
internal class BriefingAutoPlay(private var pending: Boolean = true) {
    fun cancel() { pending = false }
    fun onWindowFocusChanged(focused: Boolean) { if (!focused) cancel() }

    fun consume(lifecycleResumed: Boolean, windowFocused: Boolean, recordingActive: Boolean): Boolean {
        val allowed = pending && lifecycleResumed && windowFocused && !recordingActive
        cancel()
        return allowed
    }

    companion object {
        val saver = Saver<BriefingAutoPlay, Boolean>(save = { it.pending }, restore = { BriefingAutoPlay(it) })
    }
}

@Composable
internal fun CarBriefingScreen(store: PlatformStore, identity: Long, back: () -> Unit) = key(store, identity) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val autoPlay = rememberSaveable(saver = BriefingAutoPlay.saver) { BriefingAutoPlay() }
    var queue by remember { mutableStateOf<List<CarBriefingItem>?>(null) }
    LaunchedEffect(Unit) { queue = store.commuteBriefing() }
    val player = remember(queue, lifecycle) {
        queue?.takeIf { it.isNotEmpty() }?.let { items ->
            CarBriefingPlayer(items, scope, store.audio) {
                AndroidReplySpeechEngine(context)
            }
        }
    }
    val currentPlayer by rememberUpdatedState(player)
    DisposableEffect(view, lifecycle) {
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            autoPlay.onWindowFocusChanged(focused)
            if (!focused) currentPlayer?.onWindowFocusLost()
        }
        // On first attach the window may still be waiting for its first focus grant.
        // Observe actual losses here and sample the current focus when the queue is ready.
        view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) autoPlay.cancel() }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            view.viewTreeObserver.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(listener)
        }
    }
    DisposableEffect(lifecycle, player) {
        player?.let { lifecycle.addObserver(it) }
        onDispose { player?.let { lifecycle.removeObserver(it); it.dispose() } }
    }
    LaunchedEffect(player, view) {
        if (player != null) lifecycle.withResumed {
            if (autoPlay.consume(lifecycle.currentState == Lifecycle.State.RESUMED,
                    view.hasWindowFocus(), store.audio.recordingActive)) player.startAutomatically()
        }
    }
    val exit = { autoPlay.cancel(); player?.dispose(); back() }
    BackHandler(onBack = exit)
    val playback = player?.state?.collectAsState()?.value ?: BriefingPlayback()
    CarBriefingContent(queue, playback, exit, { autoPlay.cancel(); player?.toggle() }, { player?.previous() },
        { player?.next() }, { player?.cycleRate() })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CarBriefingContent(
    queue: List<CarBriefingItem>?, state: BriefingPlayback,
    back: () -> Unit, toggle: () -> Unit, previous: () -> Unit, next: () -> Unit, speed: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 720.dp
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(back, Modifier.heightIn(min = 56.dp)) {
                    Text(stringResource(R.string.back), style = MaterialTheme.typography.titleLarge)
                }
                Text(stringResource(R.string.briefing_title), style = MaterialTheme.typography.headlineSmall)
            }
            val current = queue?.getOrNull(state.index)
            if (current == null) {
                Text(stringResource(if (queue == null) R.string.briefing_loading else R.string.briefing_empty),
                    style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                return@Column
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
            @Composable fun RowScope.control(label: String, click: () -> Unit, enabled: Boolean = true, primary: Boolean = false) {
                Button(click, Modifier.weight(1f).heightIn(min = 80.dp), enabled = enabled,
                    colors = if (primary) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
                    contentPadding = PaddingValues(4.dp)) {
                    Text(label, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                }
            }
            val spacing = Arrangement.spacedBy(12.dp)
            FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = if (wide) 4 else 2,
                horizontalArrangement = spacing, verticalArrangement = spacing) {
                control(stringResource(playLabel), toggle, primary = true)
                control(stringResource(R.string.briefing_rate, state.rate.toString()), speed)
                control(stringResource(R.string.briefing_previous), previous, state.index > 0)
                control(stringResource(R.string.briefing_next), next, state.index < queue.lastIndex)
            }
            state.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleMedium) }
        }
    }
}
