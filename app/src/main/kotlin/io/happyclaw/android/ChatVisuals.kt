package io.happyclaw.android

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import io.happyclaw.design.HappyClawSwitch
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.*
import io.happyclaw.design.LocalHappyClawTokens
import io.happyclaw.kit.*
import io.happyclaw.domain.*

@Composable
internal fun AssistantSurface(name: String, time: String, content: @Composable ColumnScope.() -> Unit) {
    val tokens = LocalHappyClawTokens.current
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BrandMark(Modifier.size(28.dp))
            Text(name, style = MaterialTheme.typography.labelLarge)
            Text(time, style = MaterialTheme.typography.labelSmall, color = tokens.textMuted)
        }
        Column(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
internal fun MessageSurface(message: ChatMessage, content: @Composable ColumnScope.() -> Unit) {
    // HappyClaw's wire field means "sent by the bot", consistently with Swift/Web.
    if (message.messageKind() == MessageKind.Assistant) AssistantSurface(message.senderName, relativeTime(message.displayTimestamp), content)
    else if (message.messageKind() != MessageKind.Human) {
        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(if (message.messageKind() == MessageKind.Channel) Icons.Rounded.Forum else Icons.Rounded.Info, null, Modifier.size(16.dp))
                Text(messageSourceLabel(message), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(localMessageTime(message.displayTimestamp), style = MaterialTheme.typography.labelSmall, color = LocalHappyClawTokens.current.textMuted)
            }
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant, LocalAssistantReading provides false) { content() }
        }
    }
    else BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.CenterEnd) {
        Surface(Modifier.widthIn(max = maxWidth * .7f), shape = RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp), color = LocalHappyClawTokens.current.accentSoft) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CompositionLocalProvider(LocalAssistantReading provides false) { content() }
                Text(relativeTime(message.timestamp), style = MaterialTheme.typography.labelSmall, color = LocalHappyClawTokens.current.textMuted, modifier = Modifier.align(Alignment.End))
            }
        }
    }
}
internal val LocalAssistantReading = staticCompositionLocalOf { true }

@Composable
internal fun RunStatusPill(phase: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(true)
                Text(phase, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun FloatingComposer(chat: ChatSessionState, hasTarget: Boolean, canSend: Boolean, followUpsSupported: Boolean,
    draft: (String) -> Unit, attach: () -> Unit, send: () -> Unit, stop: () -> Unit,
    mode: (FollowUpMode) -> Unit, removeImage: (String) -> Unit) {
    val tokens = LocalHappyClawTokens.current
    val haptics = LocalHapticFeedback.current
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), color = tokens.elevated, tonalElevation = 3.dp, shadowElevation = 6.dp,
        border = BorderStroke(1.dp, tokens.border.copy(alpha = .7f))) {
        Column(Modifier.padding(8.dp).animateContentSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (chat.images.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState())) {
                chat.images.forEachIndexed { index, image -> InputChip(true, { removeImage(image.id) }, label = { Text("${stringResource(R.string.attach_image)} ${index + 1}") }, trailingIcon = { Icon(Icons.Rounded.Close, stringResource(R.string.remove_image), Modifier.size(16.dp)) }) }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ActionIcon(Icons.Rounded.AddPhotoAlternate, stringResource(R.string.attach_image), enabled = hasTarget && chat.images.size < 10, onClick = attach)
                BasicTextField(chat.draft, draft, Modifier.weight(1f).heightIn(max = 168.dp).padding(vertical = 8.dp),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = tokens.textPrimary), cursorBrush = SolidColor(tokens.accent), maxLines = 6,
                    decorationBox = { inner -> Box { if (chat.draft.isEmpty()) Text(stringResource(R.string.composer_hint), maxLines = 1, style = MaterialTheme.typography.bodyLarge, color = tokens.textMuted); inner() } })
                val hasDraft = chat.draft.isNotBlank() || chat.images.isNotEmpty()
                val stopping = chat.streaming
                if (chat.streaming && hasDraft) FilledTonalIconButton(onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove); send()
                }, enabled = hasTarget && canSend, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.ArrowUpward, stringResource(if (chat.mode == FollowUpMode.queue) R.string.queue else R.string.steer), Modifier.size(18.dp))
                }
                FilledIconButton(onClick = { haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove); if (stopping) stop() else send() },
                    enabled = if (stopping) true else hasTarget && canSend && hasDraft,
                    modifier = Modifier.size(44.dp), shape = CircleShape) {
                    Icon(if (stopping) Icons.Rounded.Stop else Icons.Rounded.ArrowUpward, stringResource(if (stopping) R.string.stop else R.string.send))
                }
            }
            if (chat.streaming && followUpsSupported) {
                Surface(shape = CircleShape, color = tokens.surface) {
                    Row(Modifier.padding(2.dp)) {
                        listOf(FollowUpMode.queue to R.string.queue, FollowUpMode.steer to R.string.steer).forEach { (value, label) ->
                            Surface(onClick = { mode(value) }, shape = CircleShape, color = if (chat.mode == value) tokens.elevated else tokens.surface) {
                                Text(stringResource(label), Modifier.padding(horizontal = 8.dp, vertical = 8.dp), style = MaterialTheme.typography.labelSmall, color = if (chat.mode == value) tokens.textPrimary else tokens.textSecondary)
                            }
                        }
                    }
                }
            }

        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AutomationCard(item: AutomationItem, enabled: Boolean, toggle: () -> Unit, run: () -> Unit, edit: () -> Unit, delete: () -> Unit) {
    PaperCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Rounded.Schedule, null, tint = MaterialTheme.colorScheme.primary)
            Text(item.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            HappyClawSwitch(item.isActive, { toggle() }, enabled = enabled, modifier = Modifier.semanticsSwitch(item.name))
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MetaChip(scheduleSummary(item.schedule), Icons.Rounded.Repeat)
            item.nextRunAt?.takeIf { it.isNotBlank() }?.let { MetaChip(stringResource(R.string.automation_next_run, localAutomationTime(it)), Icons.Rounded.Event) }
            item.lastRunStatus?.let { MetaChip(stringResource(R.string.last_run, workflowStatus(it)), if (it in setOf("failed", "error")) Icons.Rounded.ErrorOutline else Icons.Rounded.CheckCircleOutline) }
        }
        var expanded by remember { mutableStateOf(false) }
        Text(item.prompt.orEmpty(), Modifier.fillMaxWidth().clickable { expanded = !expanded }, maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            ActionIcon(Icons.Rounded.PlayArrow, stringResource(R.string.run_now), enabled, onClick = run)
            ActionIcon(Icons.Rounded.Edit, stringResource(R.string.edit), onClick = edit)
            ActionIcon(Icons.Rounded.DeleteOutline, stringResource(R.string.delete), onClick = delete)
        }
    }
}
private fun Modifier.semanticsSwitch(name: String) = this.then(Modifier.semantics { contentDescription = name })
