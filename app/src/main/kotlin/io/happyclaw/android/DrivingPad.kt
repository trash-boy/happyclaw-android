package io.happyclaw.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.happyclaw.design.CockpitTokens
import io.happyclaw.design.LocalCockpitColors
import io.happyclaw.design.LocalCockpitTypography
import io.happyclaw.domain.CockpitHandedness
import io.happyclaw.kit.SpeechSentenceSplitter

@Composable
internal fun IntercomCancelBar(preview: IntercomState.Preview, cancel: () -> Unit) {
    val colors = LocalCockpitColors.current
    Surface(onClick = cancel, modifier = Modifier.fillMaxWidth().heightIn(min = CockpitTokens.drivingKeyHeight)
        .testTag("chat.intercom.cancel"), color = colors.elevated, shape = MaterialTheme.shapes.large,
        border = BorderStroke(CockpitTokens.borderWidth, colors.warning)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.Center) {
            Text(stringResource(R.string.car_intercom_cancel, preview.remainingMs / 1000f),
                style = LocalCockpitTypography.current.drivingConclusion, color = colors.textPrimary,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(preview.words, style = LocalCockpitTypography.current.readingBody, color = colors.textPrimary,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private class BriefingRequest(val revision: Long?)

@Composable
internal fun DrivingPad(state: AppState, phase: IntercomState, microphone: () -> Unit, intercom: CarIntercom) {
    val store = LocalBriefingStore.current
    val audio = LocalCarAudio.current
    var request by remember(store, state.identity) { mutableStateOf<BriefingRequest?>(null) }
    val session = request?.let { intent ->
        if (store == null) null else key(intent) {
            rememberBriefingSession(store, if (state.isDemo) "demo" else state.serverURL,
                state.currentUser?.id.orEmpty(), requestedRevision = intent.revision)
        }
    }
    val player = session?.player
    val playback = session?.playback
    val loading = request != null && session?.queue == null
    val canSkip = playback?.playing == true && playback.index < (session.queue?.lastIndex ?: -1)
    val track = session?.queue?.getOrNull(playback?.index ?: 0)
    val radioStatus = when {
        playback?.error != null -> stringResource(playback.error)
        loading -> stringResource(R.string.briefing_loading)
        session?.queue?.isEmpty() == true -> stringResource(R.string.briefing_empty)
        playback?.silentMode == true -> stringResource(R.string.briefing_silent_mode) + "\n" + track?.speech.orEmpty()
        playback?.playing == true -> track?.title
        else -> null
    }
    DrivingPadContent(
        chat = state.activeChat(), hasTarget = state.composerKey() != null, phase = phase,
        radioStatus = radioStatus, playing = playback?.playing == true, canSkip = canSkip,
        microphone = microphone,
        briefing = {
            if (player != null) {
                intercom.cancel()
                player.toggle()
            } else if (!loading && store != null) {
                intercom.interrupt()
                request = BriefingRequest(audio?.revision)
            }
        },
        stopOrNext = {
            if (canSkip && player?.state?.value?.playing == true) player.next()
            else {
                intercom.interrupt()
                if (loading) request = null
            }
        },
    )
}

@Composable
internal fun DrivingPadContent(
    chat: ChatSessionState, hasTarget: Boolean, phase: IntercomState,
    radioStatus: String?, playing: Boolean, canSkip: Boolean,
    microphone: () -> Unit, briefing: () -> Unit, stopOrNext: () -> Unit,
) {
    val colors = LocalCockpitColors.current
    val type = LocalCockpitTypography.current
    val mirrored = LocalCockpitHandedness.current == CockpitHandedness.PassengerRight
    val conclusion = remember(chat.messages) {
        chat.messages.lastOrNull { it.isDrivingReply() }?.let { SpeechSentenceSplitter.split(it.content).firstOrNull() }
    }
    val status = when {
        !hasTarget -> stringResource(R.string.choose_session)
        phase == IntercomState.Sending || chat.sending -> stringResource(R.string.car_intercom_sending)
        chat.error != null -> chat.error
        phase == IntercomState.Waiting || chat.streaming -> stringResource(R.string.car_intercom_waiting)
        chat.loading && conclusion == null -> stringResource(R.string.car_intercom_loading)
        else -> stringResource(R.string.car_driving_latest)
    }
    val keys: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().testTag("chat.drivingPad.keys"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            DrivingKey("talk", Icons.Rounded.Mic, R.string.car_intercom_talk, microphone,
                primary = true, enabled = hasTarget)
            DrivingKey("briefing", if (playing) Icons.Rounded.Pause else Icons.Rounded.Radio,
                if (playing) R.string.car_driving_pause else R.string.car_driving_briefing, briefing)
            if (canSkip) DrivingKey("stop", Icons.Rounded.SkipNext, R.string.briefing_next, stopOrNext)
            else DrivingStopButton(stopOrNext)
        }
    }
    val card: @Composable () -> Unit = {
        Surface(modifier = Modifier.fillMaxWidth().testTag("chat.drivingPad.summary"),
            color = colors.elevated, shape = MaterialTheme.shapes.extraLarge,
            border = BorderStroke(CockpitTokens.borderWidth, colors.border)) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(status, style = type.cardTitle, color = colors.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(conclusion ?: stringResource(R.string.car_intercom_hint), style = type.drivingConclusion,
                    color = colors.textPrimary, maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (radioStatus != null) {
                    HorizontalDivider(color = colors.border)
                    Text(radioStatus, color = colors.textSecondary, style = type.briefingPoint,
                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().testTag("chat.drivingPad")) {
        val wide = maxWidth >= 760.dp
        val width = (maxWidth * .38f).coerceIn(320.dp, 520.dp)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(if (wide) 32.dp else 16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically)) {
            if (wide) {
                CockpitThreeSlotRow(reverseSlots = mirrored, modifier = Modifier.fillMaxWidth(), spacing = 32.dp,
                    leading = { Box(Modifier.width(width)) { keys() } }, center = card)
            } else {
                keys()
                card()
            }
        }
    }
}

@Composable
internal fun DrivingStopButton(stop: () -> Unit) =
    DrivingKey("stop", Icons.Rounded.Stop, R.string.car_driving_stop, stop)

@Composable
private fun DrivingKey(
    tag: String, icon: ImageVector, label: Int, click: () -> Unit, primary: Boolean = false, enabled: Boolean = true,
) {
    val colors = LocalCockpitColors.current
    Surface(onClick = click, enabled = enabled, modifier = Modifier.fillMaxWidth()
        .heightIn(min = CockpitTokens.drivingKeyHeight).testTag("chat.drivingPad.$tag"),
        shape = MaterialTheme.shapes.large,
        color = if (primary && enabled) CockpitTokens.accent else colors.elevated,
        contentColor = when {
            !enabled -> colors.textMuted
            primary -> CockpitTokens.drivingOnAccent
            else -> colors.textPrimary
        }, border = if (primary && enabled) null else BorderStroke(CockpitTokens.borderWidth, colors.border)) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 20.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally)) {
            Icon(icon, null, Modifier.size(36.dp))
            Text(stringResource(label), style = LocalCockpitTypography.current.drivingConclusion)
        }
    }
}
