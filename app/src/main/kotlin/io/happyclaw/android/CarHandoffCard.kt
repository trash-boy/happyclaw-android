package io.happyclaw.android

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import io.happyclaw.domain.AppTab
import io.happyclaw.domain.CarSessionHandoff
import io.happyclaw.domain.CarSessionHandoffDetector
import io.happyclaw.domain.ConversationRow
import io.happyclaw.domain.HandoffFocus
import io.happyclaw.kit.ChatMessage
import io.happyclaw.kit.rethrowIfCancellation
import java.time.Instant
import kotlinx.coroutines.CancellationException

internal class CarHandoffUi(val store: CarHandoffStore, val speech: ReplySpeechController) {
    var recording by mutableStateOf(false)
    var focusedEditor by mutableStateOf<Any?>(null)
    val focused get() = focusedEditor != null
    var jumpToLatest by mutableStateOf(false)
}

internal val LocalCarHandoff = staticCompositionLocalOf<CarHandoffUi?> { null }

/** Only editors suppress handoff. Losing an old editor must not clear a newly focused one. */
@Composable
internal fun Modifier.handoffEditor(tag: String): Modifier {
    val ui = LocalCarHandoff.current ?: return this
    val editor = remember(ui) { Any() }
    fun release() {
        if (ui.focusedEditor === editor) ui.focusedEditor = null
    }
    DisposableEffect(editor) { onDispose { release() } }
    return testTag(tag).onFocusChanged {
        if (it.isFocused) ui.focusedEditor = editor else release()
    }.onPreviewKeyEvent {
        // A hardware keyboard can resume editing without reopening the IME or refocusing.
        if (it.type == KeyEventType.KeyDown) ui.focusedEditor = editor
        false
    }
}

@Composable
internal fun ObserveHandoffTimeline(
    ui: CarHandoffUi, key: String, list: LazyListState, rows: List<ConversationRow>,
    messages: List<ChatMessage>, jump: () -> Unit,
) {
    if (ui.jumpToLatest) LaunchedEffect(ui) {
        ui.jumpToLatest = false
        jump()
    }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    // A filter can hide the latest message, and an automation reply shares its prompt's row.
    val latest = remember(messages) { CarSessionHandoffDetector.latestTimelineMessage(messages) } ?: return
    val rowId = remember(rows, latest.id) { rows.lastOrNull { it.contains(latest.id) }?.id } ?: return
    if (lifecycle == Lifecycle.State.RESUMED) LaunchedEffect(ui, key, list, latest, rowId) {
        val at = CarSessionHandoffDetector.parse(latest.timestamp) ?: return@LaunchedEffect
        snapshotFlow { list.layoutInfo.visibleItemsInfo.any { it.key == rowId } }.collect { visible ->
            if (visible) ui.store.viewed(key, at)
        }
    }
}

@Composable
internal fun CarHandoffHost(ui: CarHandoffUi, state: AppState, imeOpen: Boolean, onContinue: (CarSessionHandoff) -> Unit) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    // Compose may retain editor focus after Back or an app switch. Clear only our flag,
    // even while no offer exists, without moving keyboard or rotary navigation focus.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { ui.focusedEditor = null }
    if (imeOpen) DisposableEffect(ui) { onDispose { ui.focusedEditor = null } }
    val offer by ui.store.offer.collectAsState()
    val item = offer ?: return
    val focus = HandoffFocus(typing = imeOpen || ui.focused, recording = ui.recording)
    if (focus.blocked || lifecycle != Lifecycle.State.RESUMED || state.pendingPairing != null || !ui.store.isCurrent(item)) return
    if (state.selectedTab == AppTab.chat && state.activeKey() == item.revision.key && state.activeChat().loading) return
    val now = Instant.ofEpochMilli(LocalVisualTime.current)
    key(item, ui.speech) {
        val speech = ui.speech
        val speechId = "handoff:${item.revision.key}"
        val active by speech.activeId.collectAsState()
        var loading by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<Int?>(null) }
        DisposableEffect(speech) {
            onDispose { if (speech.activeId.value == speechId) speech.stop() }
        }
        LaunchedEffect(loading) {
            if (!loading) return@LaunchedEffect
            try {
                val text = ui.store.reply(item)
                if (text == null) error = R.string.handoff_no_reply
                else if (!ui.recording && !ui.focused && speech.activeId.value == null) speech.play(speechId, text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                error = R.string.handoff_failed
            } finally {
                loading = false
            }
        }
        HandoffEntrance {
            CarHandoffCard(item, now, loading, active == speechId, error,
                onContinue = { onContinue(item) },
                onRead = {
                    val stopping = speech.activeId.value == speechId
                    speech.stop()
                    error = null
                    loading = !stopping
                },
                onIgnore = { ui.store.consume(item) })
        }
    }
}

@Composable
private fun HandoffEntrance(content: @Composable () -> Unit) {
    val visible = remember { MutableTransitionState(false).apply { targetState = true } }
    val enter = if (LocalReduceMotion.current) EnterTransition.None else fadeIn() + expandVertically(expandFrom = Alignment.Top)
    AnimatedVisibility(visible, enter = enter) { content() }
}

@Composable
internal fun CarHandoffCard(
    item: CarSessionHandoff, now: Instant, loading: Boolean, reading: Boolean, error: Int?,
    onContinue: () -> Unit, onRead: () -> Unit, onIgnore: () -> Unit,
) {
    val minutes = item.ageMinutes(now)
    val age = if (minutes == 0L) stringResource(R.string.time_now) else stringResource(R.string.time_minutes, minutes)
    Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).testTag("handoff_card"),
        shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.secondaryContainer) {
        // Keep the actions visible and reserve most of the viewport for the composer and chat.
        BoxWithConstraints {
            val wide = maxWidth >= 840.dp
            val content = Modifier.heightIn(max = maxHeight * 0.42f).padding(horizontal = 12.dp, vertical = 8.dp)
            val details = @Composable {
                Text(stringResource(R.string.handoff_title), style = MaterialTheme.typography.titleLarge)
                Text("${item.title} · ${item.workspaceName} · $age", style = MaterialTheme.typography.titleMedium)
                Text(item.summary, style = MaterialTheme.typography.bodyLarge)
                error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            }
            val actions = @Composable {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    val button = Modifier.heightIn(min = 56.dp)
                    val padding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                    Button(onContinue, button.weight(4f).testTag("handoff_continue"), contentPadding = padding) {
                        Text(stringResource(R.string.handoff_continue))
                    }
                    FilledTonalButton(onRead, button.weight(6f).testTag("handoff_read"), enabled = !loading, contentPadding = padding) {
                        Text(stringResource(when {
                            loading -> R.string.handoff_loading
                            reading -> R.string.reply_stop_reading
                            else -> R.string.handoff_read
                        }))
                    }
                    TextButton(onIgnore, button.weight(2.5f).testTag("handoff_ignore"), contentPadding = padding) {
                        Text(stringResource(R.string.handoff_ignore))
                    }
                }
            }
            if (wide) {
                Row(content, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) { details() }
                    Box(Modifier.weight(1f)) { actions() }
                }
            } else {
                Column(content, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) { details() }
                    actions()
                }
            }
        }
    }
}
