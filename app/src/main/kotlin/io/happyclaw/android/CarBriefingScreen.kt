package io.happyclaw.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import io.happyclaw.design.CockpitTokens
import io.happyclaw.design.LocalCarMode
import io.happyclaw.design.LocalCockpitColors
import io.happyclaw.design.LocalCockpitTypography
import io.happyclaw.domain.CarBriefingItem
import io.happyclaw.kit.rethrowIfCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal const val BRIEFING_ROUTE = "commuteBriefing"

@Composable
internal fun CarBriefingScreen(
    store: PlatformStore,
    identity: Long,
    serverOrigin: String = "",
    accountId: String = "",
    progressRepository: BriefingProgressRepository? = null,
    back: () -> Unit,
) = key(store, identity) {
    val session = rememberBriefingSession(store, serverOrigin, accountId, progressRepository)
    val player = session.player
    val exit = { session.cancelAutoPlay(); player?.dispose(); back() }
    BackHandler(onBack = exit)
    CarBriefingContent(
        queue = session.queue,
        state = session.playback,
        back = exit,
        toggle = { player?.toggle() },
        previous = { player?.previous() },
        next = { player?.next() },
        speed = { player?.cycleRate() },
        selectItem = { player?.selectItem(it) },
    )
}

internal val LocalBriefingStore = compositionLocalOf<PlatformStore?> { null }
internal data class BriefingSession(
    val queue: List<CarBriefingItem>?, val player: CarBriefingPlayer?, val playback: BriefingPlayback,
    val cancelAutoPlay: () -> Unit,
)

@Composable
internal fun rememberBriefingSession(
    store: PlatformStore, serverOrigin: String, accountId: String,
    progressRepository: BriefingProgressRepository? = null,
    requestedRevision: Long? = LocalCarAudio.current?.revision,
): BriefingSession = key(store, serverOrigin, accountId) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val cloud = LocalCloudSpeech.current
    val progressStore = remember(context, progressRepository) {
        progressRepository ?: DataStoreBriefingProgressRepository(context)
    }
    var autoPlay by rememberSaveable { mutableStateOf(true) }
    var queue by remember { mutableStateOf<List<CarBriefingItem>?>(null) }
    var savedProgress by remember { mutableStateOf<SavedBriefingProgress?>(null) }

    var loadError by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(serverOrigin, accountId) {
        try {
            val loadedProgress = progressStore.read(serverOrigin, accountId)
            val loadedQueue = store.commuteBriefing()
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            savedProgress = loadedProgress
            queue = loadedQueue
        } catch (error: Exception) {
            error.rethrowIfCancellation()
            loadError = R.string.request_failed
            queue = emptyList()
        }
    }

    val audio = LocalCarAudio.current
    val entryRevision = remember(audio) { requestedRevision }
    val player = remember(queue, savedProgress, lifecycle, audio, cloud) {
        if (audio == null || savedProgress == null) return@remember null
        queue?.takeIf { it.isNotEmpty() }?.let { items ->
            lateinit var instance: CarBriefingPlayer
            instance = CarBriefingPlayer(
                items = items,
                scope = scope,
                focus = audio.channel(CarAudioCoordinator.Session.CommuteBriefing),
                initialProgress = savedProgress ?: SavedBriefingProgress(),
                onProgressChanged = { updated ->
                    scope.launch { progressStore.save(serverOrigin, accountId, updated) }
                },
            ) {
                DualTrackSpeechEngine(
                    cloud = cloud,
                    createClipPlayer = { AndroidMediaClipPlayer(context.cacheDir) },
                    createLocalEngine = { AndroidReplySpeechEngine(context, requireChinese = true) },
                    onTrackChanged = { instance.onTrackDetected(it) },
                )
            }
            instance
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
    BriefingSession(queue, player, player?.state?.collectAsState()?.value ?: BriefingPlayback(error = loadError)) {
        autoPlay = false
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CarBriefingContent(
    queue: List<CarBriefingItem>?,
    state: BriefingPlayback,
    back: () -> Unit,
    toggle: () -> Unit,
    previous: () -> Unit,
    next: () -> Unit,
    speed: () -> Unit,
    selectItem: (Int) -> Unit = {},
) {
    val carMode = LocalCarMode.current
    val cockpitColors = LocalCockpitColors.current
    val cockpitType = LocalCockpitTypography.current
    val scheme = if (carMode) cockpitColors.colorScheme() else MaterialTheme.colorScheme

    MaterialTheme(colorScheme = scheme) {
        val canvasColor = if (carMode) cockpitColors.canvas else MaterialTheme.colorScheme.background
        val cardColor = if (carMode) cockpitColors.surface else MaterialTheme.colorScheme.surfaceContainerLow
        val elevatedColor = if (carMode) cockpitColors.elevated else MaterialTheme.colorScheme.surfaceContainer
        val borderColor = if (carMode) cockpitColors.border else MaterialTheme.colorScheme.outlineVariant

        BoxWithConstraints(Modifier.fillMaxSize().background(canvasColor)) {
            val dualPane = maxWidth >= 960.dp
            val wideControls = dualPane || maxWidth >= 720.dp
            val current = queue?.getOrNull(state.index)

            if (current == null) {
                // Keep empty/loading state tag set strictly equal to ["briefing.back"] for compatibility.
                Column(
                    Modifier.fillMaxSize().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(back, Modifier.testTag("briefing.back").heightIn(min = 56.dp)) {
                            Text(stringResource(R.string.back), style = MaterialTheme.typography.titleLarge)
                        }
                        Text(stringResource(R.string.briefing_title), style = MaterialTheme.typography.headlineSmall)
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        stringResource(state.error ?: if (queue == null) R.string.briefing_loading else R.string.briefing_empty),
                        style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.weight(1f))
                }
                return@BoxWithConstraints
            }

            @Composable
            fun TopHeader() {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    TextButton(back, Modifier.testTag("briefing.back").heightIn(min = 56.dp)) {
                        Text(stringResource(R.string.back), style = MaterialTheme.typography.titleLarge)
                    }
                    Icon(Icons.Rounded.Radio, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text(
                        stringResource(R.string.briefing_title),
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (state.silentMode) {
                        Surface(
                            Modifier.testTag("briefing.silent"),
                            shape = RoundedCornerShape(999.dp),
                            color = elevatedColor,
                            border = BorderStroke(1.dp, borderColor),
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(Icons.AutoMirrored.Rounded.VolumeOff, contentDescription = null, modifier = Modifier.size(18.dp))
                                Text(
                                    stringResource(R.string.briefing_silent_mode),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }
                    } else if (state.playing && state.track == SpeechTrack.Cloud) {
                        Surface(
                            Modifier.testTag("briefing.cloud"),
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(Icons.Rounded.GraphicEq, contentDescription = null, modifier = Modifier.size(18.dp))
                                Text(
                                    stringResource(R.string.briefing_cloud_mode),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }
                    }
                }
            }

            @Composable
            fun PlayerColumn(modifier: Modifier = Modifier) {
                val playLabel = when {
                    state.playing -> R.string.briefing_pause
                    state.completed -> R.string.briefing_replay
                    else -> R.string.briefing_play
                }
                Column(modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Surface(
                        Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = cardColor,
                        border = BorderStroke(CockpitTokens.borderWidth, borderColor),
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    stringResource(R.string.briefing_progress, state.index + 1, queue.size),
                                    Modifier.testTag("briefing.progress"),
                                    style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum", fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                val meta = listOfNotNull(
                                    current.categoryLabel.takeIf { it.isNotBlank() },
                                    current.updatedAt?.take(16)?.replace('T', ' '),
                                ).joinToString(" · ")
                                if (meta.isNotEmpty()) {
                                    Text(
                                        meta,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                    )
                                }
                            }
                            Text(
                                current.title,
                                style = MaterialTheme.typography.headlineMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    @Composable
                    fun RowScope.control(
                        tag: String,
                        label: String,
                        click: () -> Unit,
                        enabled: Boolean = true,
                        primary: Boolean = false,
                    ) {
                        Button(
                            onClick = click,
                            modifier = Modifier.testTag(tag).weight(1f).heightIn(min = 80.dp),
                            enabled = enabled,
                            colors = if (primary) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
                            contentPadding = PaddingValues(4.dp),
                        ) {
                            Text(label, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                        }
                    }

                    val spacing = Arrangement.spacedBy(12.dp)
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        maxItemsInEachRow = if (wideControls) 4 else 2,
                        horizontalArrangement = spacing,
                        verticalArrangement = spacing,
                    ) {
                        control("briefing.play", stringResource(playLabel), toggle, primary = true)
                        control("briefing.rate", stringResource(R.string.briefing_rate, state.rate.toString()), speed)
                        control("briefing.previous", stringResource(R.string.briefing_previous), previous, state.index > 0)
                        control("briefing.next", stringResource(R.string.briefing_next), next, state.index < queue.lastIndex)
                    }

                    if (!state.silentMode) {
                        state.error?.let {
                            Text(
                                stringResource(it),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                    }

                    Surface(
                        Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = cardColor,
                        border = BorderStroke(CockpitTokens.borderWidth, borderColor),
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                stringResource(
                                    if (state.silentMode) R.string.briefing_silent_summary_header
                                    else R.string.briefing_summary_header
                                ),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            if (current.bullets.size > 1) {
                                current.bullets.forEach { point ->
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalAlignment = Alignment.Top,
                                    ) {
                                        Text(
                                            "•",
                                            style = cockpitType.briefingPoint,
                                            color = MaterialTheme.colorScheme.primary,
                                            fontWeight = FontWeight.Bold,
                                        )
                                        Text(
                                            point,
                                            Modifier.weight(1f),
                                            style = cockpitType.briefingPoint,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                HorizontalDivider(color = borderColor)
                            }
                            Text(
                                current.speech,
                                Modifier.fillMaxWidth().testTag("briefing.body"),
                                style = cockpitType.readingBody,
                            )
                        }
                    }
                }
            }

            @Composable
            fun QueueColumn(modifier: Modifier = Modifier) {
                Surface(
                    modifier.testTag("briefing.queue"),
                    shape = RoundedCornerShape(16.dp),
                    color = cardColor,
                    border = BorderStroke(CockpitTokens.borderWidth, borderColor),
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                stringResource(R.string.briefing_queue_header),
                                style = cockpitType.cardTitle,
                            )
                            Text(
                                stringResource(R.string.briefing_queue_count, queue.size),
                                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        queue.forEachIndexed { index, item ->
                            val active = index == state.index
                            val statusText = when {
                                active && state.playing -> stringResource(R.string.briefing_item_playing)
                                active -> stringResource(R.string.briefing_item_current)
                                index < state.index -> stringResource(R.string.briefing_item_played)
                                else -> stringResource(R.string.briefing_item_pending)
                            }
                            Surface(
                                onClick = { selectItem(index) },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).testTag("briefing.queue.$index"),
                                shape = RoundedCornerShape(12.dp),
                                color = if (active) elevatedColor else canvasColor.copy(alpha = 0.45f),
                                border = BorderStroke(
                                    width = if (active) 1.5.dp else CockpitTokens.borderWidth,
                                    color = if (active) MaterialTheme.colorScheme.primary else borderColor,
                                ),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Text(
                                        "%02d".format(index + 1),
                                        style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum", fontWeight = FontWeight.Bold),
                                        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            item.title,
                                            style = cockpitType.cardTitle,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (item.categoryLabel.isNotBlank()) {
                                            Text(
                                                item.categoryLabel,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                    Text(
                                        statusText,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (dualPane) {
                Column(
                    Modifier.fillMaxSize().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    TopHeader()
                    Row(
                        Modifier.fillMaxWidth().weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        PlayerColumn(Modifier.weight(0.56f).fillMaxHeight().verticalScroll(rememberScrollState()))
                        QueueColumn(Modifier.weight(0.44f).fillMaxHeight().verticalScroll(rememberScrollState()))
                    }
                }
            } else {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    TopHeader()
                    PlayerColumn(Modifier.fillMaxWidth())
                    QueueColumn(Modifier.fillMaxWidth())
                }
            }
        }
    }
}
