package io.happyclaw.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.happyclaw.design.CockpitTokens
import io.happyclaw.design.LocalCockpitColors
import io.happyclaw.design.LocalCockpitTypography
import io.happyclaw.domain.AppTab
import io.happyclaw.kit.CockpitSnapshot
import io.happyclaw.kit.CockpitSnapshotStatus
import io.happyclaw.kit.ServerCapability
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch

internal val LocalParkingMemoStore = staticCompositionLocalOf<CockpitParkingMemoStore?> { null }

@Composable
internal fun rememberCockpitParkingMemoStore(): CockpitParkingMemoStore {
    val injected = LocalParkingMemoStore.current
    val context = LocalContext.current.applicationContext
    return remember(injected, context) {
        injected ?: CockpitParkingMemoStore(File(context.filesDir, "cockpit-parking-v1"))
    }
}

@Composable
internal fun CockpitContextDeck(
    state: AppState,
    modifier: Modifier = Modifier,
    parkingMemo: ParkingSpotMemo?,
    onOpenParkingEditor: () -> Unit,
    onReadParkingMemo: (String) -> Unit,
    onClearParkingMemo: () -> Unit,
    dismiss: () -> Unit = {},
) {
    val actions = LocalCockpitActions.current
    val colors = LocalCockpitColors.current
    val cockpitType = LocalCockpitTypography.current
    val context = LocalContext.current.applicationContext
    val serverOrigin = if (state.isDemo) "demo" else state.serverURL
    val accountId = state.currentUser?.id.orEmpty()

    // A restored shell may be composed before /me verifies the cached account.
    if (state.canLoadDeck && actions != null) {
        // Membership changes need a page read. Renames, reordering and read failures do not.
        val sessionKeys = remember(state.data.sessionsByWorkspace, state.workspaceSync) {
            if (state.workspaceSync == WorkspaceSync.ready) state.data.sessionsByWorkspace.sessionKeys() else emptySet()
        }
        LaunchedEffect(state.identity, state.isDemo, sessionKeys) { actions.loadDeck(state.identity, state.isDemo) }
    }
    val workspaceFailed = !state.isDemo && state.workspaceSync == WorkspaceSync.failed
    val pendingSummary = when {
        state.offline -> R.string.offline_retry
        workspaceFailed -> R.string.request_failed
        state.briefingSourcesReady -> null
        state.platform.errors.keys.any { it == DECK_SOURCES || it == "inbox" ||
            it == ServerCapability.workItems.name || it.startsWith("runs:") } -> R.string.request_failed
        else -> R.string.loading_state
    }

    var savedRate by remember(serverOrigin, accountId) { mutableFloatStateOf(1f) }
    LaunchedEffect(serverOrigin, accountId) {
        if (accountId.isNotBlank()) {
            savedRate = DataStoreBriefingProgressRepository(context).read(serverOrigin, accountId).normalizedRate()
        }
    }

    val briefingItems = if (workspaceFailed) emptyList() else remember(
        state.data.automations,
        state.platform.runs,
        state.workflow.workItems,
        state.workflow.chats,
        state.workflow.traces,
        state.data.sessionsByWorkspace,
        state.isDemo,
    ) {
        state.briefingItems(now = Instant.now())
    }
    val inboxList = if (workspaceFailed) emptyList() else remember(
        state.data.automations,
        state.platform.runs,
        state.workflow.workItems,
        state.workflow.chats,
        state.workflow.traces,
        state.data.sessionsByWorkspace,
    ) {
        state.inboxItems().filter { it.kind != InboxKind.running }
    }

    val workspace = state.data.workspaces.firstOrNull { it.jid == state.data.selectedWorkspaceJid }
    val sessions = workspace?.jid?.let { state.data.sessionsByWorkspace[it] }.orEmpty()
    val session = sessions.firstOrNull { it.id == state.data.selectedSessionId }
    val snapshot = state.platform.cockpitSnapshot?.takeIf {
        it.isRenderableTelemetry && (state.isDemo || state.connection == ConnectionState.connected)
    }

    Column(
        modifier
            .testTag("chat.deck")
            .background(colors.surface)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Card 1: Commute Briefing Quick Card
        DeckCard(Modifier.testTag("chat.deck.briefingCard")) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f, fill = false),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Rounded.Radio, contentDescription = null, tint = colors.accent)
                    Text(stringResource(R.string.briefing_title), style = cockpitType.cardTitle)
                }
                if (briefingItems.isNotEmpty() || pendingSummary == null) {
                    Text(
                        stringResource(R.string.car_deck_briefing_meta, briefingItems.size, savedRate.toString()),
                        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        color = colors.accent,
                    )
                }
            }
            Text(
                briefingItems.firstOrNull()?.title ?: stringResource(pendingSummary ?: R.string.car_deck_briefing_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (actions != null) {
                Button(
                    onClick = { dismiss(); actions.open(BRIEFING_ROUTE) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("chat.deck.briefing"),
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.car_deck_briefing_action))
                }
            }
        }

        // Card 2: Read-Only Vehicle Telemetry Snapshot OR Workspace Posture Card
        DeckCard(Modifier.testTag("chat.deck.telemetryCard")) {
            if (snapshot != null) {
                VehicleSnapshotCardBody(snapshot)
            } else {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(Icons.Rounded.Hub, contentDescription = null, tint = colors.accent)
                        Text(stringResource(R.string.car_deck_workspace_title), style = cockpitType.cardTitle)
                    }
                    DeckStatusBadge(
                        text = stringResource(if (state.wsConnected || state.isDemo) R.string.car_deck_ws_online else R.string.car_deck_ws_reconnecting),
                        healthy = state.wsConnected || state.isDemo,
                    )
                }
                Text(
                    session?.name ?: stringResource(R.string.choose_session),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                workspace?.let {
                    Text(it.name, style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
                }
                val modelLabel = state.activeChat().model?.activeOption?.displayName
                if (!modelLabel.isNullOrBlank()) {
                    Text(modelLabel, style = MaterialTheme.typography.labelMedium, color = colors.textMuted)
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    MetricTile(
                        label = stringResource(R.string.car_deck_sessions_metric),
                        value = sessions.size.toString(),
                        modifier = Modifier.weight(1f),
                    )
                    MetricTile(
                        label = stringResource(R.string.car_deck_automations_metric),
                        value = state.data.automations.size.toString(),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // Card 3: Zero-GPS Encrypted Local Parking Spot Memo Card
        DeckCard(Modifier.testTag("chat.deck.parkingCard")) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Rounded.LocalParking, contentDescription = null, tint = colors.accent)
                    Text(stringResource(R.string.car_parking_title), style = cockpitType.cardTitle)
                }
                Text(
                    stringResource(R.string.car_parking_local_badge),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.textMuted,
                )
            }
            if (parkingMemo != null) {
                Text(
                    parkingMemo.note,
                    Modifier.testTag("chat.deck.parking.note"),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = colors.textPrimary,
                )
                Text(
                    stringResource(R.string.car_parking_saved_at, formatParkingTime(parkingMemo.updatedAtEpochMs)),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.textSecondary,
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = { onReadParkingMemo(parkingMemo.note) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("chat.deck.parking.read"),
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.VolumeUp, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.reply_read), maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onOpenParkingEditor,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("chat.deck.parking.edit"),
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text(stringResource(R.string.car_parking_update), maxLines = 1)
                    }
                    TextButton(
                        onClick = onClearParkingMemo,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("chat.deck.parking.clear"),
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text(stringResource(R.string.platform_clear), color = colors.danger, maxLines = 1)
                    }
                }
            } else {
                Text(
                    stringResource(R.string.car_parking_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textSecondary,
                )
                FilledTonalButton(
                    onClick = onOpenParkingEditor,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("chat.deck.parking.record"),
                ) {
                    Icon(Icons.Rounded.EditLocationAlt, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.car_parking_record_action))
                }
            }
        }

        // Card 4: Read-Only Pending Inbox Reminder Card (NEVER blind approve/stop)
        DeckCard(Modifier.testTag("chat.deck.inboxCard")) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f, fill = false),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Rounded.Inbox, contentDescription = null, tint = if (inboxList.isNotEmpty()) colors.warning else colors.textSecondary)
                    Text(stringResource(R.string.platform_inbox), style = cockpitType.cardTitle)
                }
                if (inboxList.isNotEmpty() || pendingSummary == null) {
                    Text(
                        stringResource(R.string.platform_count, inboxList.size),
                        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        color = if (inboxList.isNotEmpty()) colors.warning else colors.textMuted,
                    )
                }
            }
            Text(
                if (inboxList.isEmpty()) stringResource(pendingSummary ?: R.string.car_deck_inbox_empty)
                else inboxList.first().title ?: inboxList.first().subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (actions != null && inboxList.isNotEmpty()) {
                OutlinedButton(
                    onClick = { dismiss(); actions.open("inbox") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("chat.deck.inbox"),
                ) {
                    Text(stringResource(R.string.car_deck_inbox_view_detail))
                }
            }
        }
    }
}

@Composable
private fun VehicleSnapshotCardBody(snapshot: CockpitSnapshot) {
    val colors = LocalCockpitColors.current
    val cockpitType = LocalCockpitTypography.current
    val statusLabel = when (snapshot.status) {
        CockpitSnapshotStatus.Fresh -> stringResource(R.string.car_snapshot_fresh)
        CockpitSnapshotStatus.Stale -> stringResource(R.string.car_snapshot_stale)
        CockpitSnapshotStatus.Sleeping -> stringResource(R.string.car_snapshot_sleeping)
        CockpitSnapshotStatus.Partial -> stringResource(R.string.car_snapshot_partial)
        CockpitSnapshotStatus.Unauthorized -> stringResource(R.string.car_snapshot_unauthorized)
        CockpitSnapshotStatus.Error -> stringResource(R.string.car_snapshot_error)
        CockpitSnapshotStatus.Unsupported -> stringResource(R.string.server_unsupported)
    }
    val healthy = snapshot.status in setOf(CockpitSnapshotStatus.Fresh, CockpitSnapshotStatus.Sleeping)
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Rounded.DirectionsCar, contentDescription = null, tint = colors.accent)
            Text(stringResource(R.string.car_snapshot_title), style = cockpitType.cardTitle)
        }
        DeckStatusBadge(text = statusLabel, healthy = healthy)
    }
    snapshot.capturedAt?.takeIf { it.isNotBlank() }?.let { raw ->
        Text(
            stringResource(R.string.car_snapshot_captured_at, raw.take(16).replace('T', ' ')),
            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
            color = colors.textMuted,
        )
    }
    // Strict unknown != 0 rule: missing fields always render "--", never 0.
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        MetricTile(
            label = stringResource(R.string.car_snapshot_soc),
            value = snapshot.socPercent?.let { "$it%" } ?: "--",
            modifier = Modifier.weight(1f).testTag("chat.deck.telemetry.soc"),
        )
        MetricTile(
            label = stringResource(R.string.car_snapshot_range),
            value = snapshot.rangeKm?.let { "$it km" } ?: "--",
            modifier = Modifier.weight(1f).testTag("chat.deck.telemetry.range"),
        )
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        MetricTile(
            label = stringResource(R.string.car_snapshot_trip),
            value = snapshot.tripDistanceKm?.let { "%.1f km".format(it) } ?: "--",
            modifier = Modifier.weight(1f).testTag("chat.deck.telemetry.trip"),
        )
        MetricTile(
            label = stringResource(R.string.car_snapshot_energy),
            value = snapshot.energyKwhPer100Km?.let { "%.1f".format(it) } ?: "--",
            modifier = Modifier.weight(1f).testTag("chat.deck.telemetry.energy"),
        )
    }
    snapshot.message?.takeIf { it.isNotBlank() }?.let { note ->
        Text(note, style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
    }
}

@Composable
private fun DeckCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val colors = LocalCockpitColors.current
    Surface(
        modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = colors.elevated,
        border = BorderStroke(CockpitTokens.borderWidth, colors.border),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}

@Composable
private fun DeckStatusBadge(text: String, healthy: Boolean) {
    val colors = LocalCockpitColors.current
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (healthy) colors.accentSoft else CockpitTokens.warningBackground,
        border = BorderStroke(1.dp, if (healthy) colors.accent else CockpitTokens.warningBorder),
    ) {
        Text(
            text,
            Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            color = if (healthy) colors.accent else colors.warning,
        )
    }
}

@Composable
private fun MetricTile(label: String, value: String, modifier: Modifier = Modifier) {
    val colors = LocalCockpitColors.current
    val cockpitType = LocalCockpitTypography.current
    Surface(
        modifier,
        shape = RoundedCornerShape(10.dp),
        color = colors.canvas,
        border = BorderStroke(1.dp, colors.border),
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = colors.textMuted, maxLines = 1)
            Text(
                value,
                style = cockpitType.instrumentNumber.copy(fontSize = MaterialTheme.typography.titleLarge.fontSize),
                color = colors.textPrimary,
                maxLines = 1,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ParkingMemoDialog(
    initialNote: String,
    onConfirmSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalCockpitColors.current
    val cockpitType = LocalCockpitTypography.current
    var draft by rememberSaveable(initialNote) { mutableStateOf(initialNote) }
    var previewing by rememberSaveable(initialNote) { mutableStateOf(false) }
    val presets = listOf("B1 层 ", "B2 层 ", "B3 层 ", "电梯口旁", "充电车位")

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("parking.dialog"),
        containerColor = colors.elevated,
        titleContentColor = colors.textPrimary,
        textContentColor = colors.textSecondary,
        title = {
            Text(
                stringResource(if (previewing) R.string.car_parking_confirm_title else R.string.car_parking_title),
                style = cockpitType.cardTitle,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!previewing) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it.take(120) },
                        modifier = Modifier.fillMaxWidth().testTag("parking.input"),
                        placeholder = { Text(stringResource(R.string.car_parking_placeholder)) },
                        singleLine = false,
                        maxLines = 3,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        presets.forEachIndexed { idx, preset ->
                            AssistChip(
                                onClick = { draft = (draft + preset).take(120) },
                                label = { Text(preset.trim()) },
                                modifier = Modifier.testTag("parking.preset.$idx"),
                            )
                        }
                    }
                } else {
                    Surface(
                        Modifier.fillMaxWidth().testTag("parking.preview"),
                        shape = RoundedCornerShape(12.dp),
                        color = colors.canvas,
                        border = BorderStroke(1.dp, colors.accent),
                    ) {
                        Text(
                            draft.trim(),
                            Modifier.padding(14.dp),
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                            color = colors.textPrimary,
                        )
                    }
                }
                Text(
                    stringResource(R.string.car_parking_privacy_hint),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.textMuted,
                )
            }
        },
        confirmButton = {
            if (!previewing) {
                Button(
                    onClick = { if (draft.isNotBlank()) previewing = true },
                    enabled = draft.isNotBlank(),
                    modifier = Modifier.heightIn(min = 52.dp).testTag("parking.next"),
                ) {
                    Text(stringResource(R.string.car_parking_preview_action))
                }
            } else {
                Button(
                    onClick = { onConfirmSave(draft.trim()) },
                    enabled = draft.isNotBlank(),
                    modifier = Modifier.heightIn(min = 52.dp).testTag("parking.confirm"),
                ) {
                    Text(stringResource(R.string.car_parking_save_action))
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = { if (previewing) previewing = false else onDismiss() },
                modifier = Modifier.heightIn(min = 52.dp).testTag("parking.cancel"),
            ) {
                Text(stringResource(if (previewing) R.string.back else R.string.cancel))
            }
        },
    )
}

@Composable
internal fun rememberParkingMemoSpeech(): (String) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val audio = LocalCarAudio.current
    val cloud = LocalCloudSpeech.current
    val controller = remember(context, lifecycle, audio, cloud) {
        ReplySpeechController(
            scope = scope,
            createEngine = {
                DualTrackSpeechEngine(
                    cloud = cloud,
                    createClipPlayer = { AndroidMediaClipPlayer(context.applicationContext.cacheDir) },
                    createLocalEngine = { AndroidReplySpeechEngine(context.applicationContext, requireChinese = true) },
                )
            },
            focus = audio?.channel(CarAudioCoordinator.Session.ReplyReading),
        ) {
            android.widget.Toast.makeText(context, R.string.reply_speech_unavailable, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    DisposableEffect(controller) {
        lifecycle.addObserver(controller)
        onDispose {
            lifecycle.removeObserver(controller)
            controller.dispose()
        }
    }
    return { note -> controller.toggle("parking-memo", note) }
}

private val PARKING_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")

private fun formatParkingTime(epochMs: Long): String = runCatching {
    Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(PARKING_TIME_FMT)
}.getOrDefault("")
