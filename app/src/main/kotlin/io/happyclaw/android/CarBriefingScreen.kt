package io.happyclaw.android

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
import io.happyclaw.domain.CarBriefingItem

internal const val BRIEFING_ROUTE = "commuteBriefing"

@Composable
internal fun CarBriefingScreen(store: PlatformStore, identity: Long, back: () -> Unit) = key(store, identity) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var autoPlay by rememberSaveable { mutableStateOf(true) }
    var queue by remember { mutableStateOf<List<CarBriefingItem>?>(null) }
    LaunchedEffect(Unit) { queue = store.commuteBriefing() }
    val audio = LocalCarAudio.current
    val entryRevision = remember(audio) { audio?.revision }
    val player = remember(queue, lifecycle, audio) {
        if (audio == null) return@remember null
        queue?.takeIf { it.isNotEmpty() }?.let { items ->
            CarBriefingPlayer(items, scope, audio.channel(CarAudioCoordinator.Session.CommuteBriefing)) {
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
                if (audio?.revision == entryRevision) player.toggle()
            }
        }
    }
    val exit = { autoPlay = false; player?.dispose(); back() }
    BackHandler(onBack = exit)
    val playback = player?.state?.collectAsState()?.value ?: BriefingPlayback()
    CarBriefingContent(queue, playback, exit, { player?.toggle() }, { player?.previous() },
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
                TextButton(back, Modifier.testTag("briefing.back").heightIn(min = 56.dp)) {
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
                    Text(stringResource(R.string.briefing_progress, state.index + 1, queue.size), Modifier.testTag("briefing.progress"),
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
                control("briefing.play", stringResource(playLabel), toggle, primary = true)
                control("briefing.rate", stringResource(R.string.briefing_rate, state.rate.toString()), speed)
                control("briefing.previous", stringResource(R.string.briefing_previous), previous, state.index > 0)
                control("briefing.next", stringResource(R.string.briefing_next), next, state.index < queue.lastIndex)
            }
            state.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleMedium) }
            Text(current.speech, Modifier.fillMaxWidth().testTag("briefing.body"), style = MaterialTheme.typography.bodyLarge)
        }
    }
}
