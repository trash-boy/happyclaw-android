package io.happyclaw.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.happyclaw.domain.*
import io.happyclaw.kit.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun localMessageTime(value: String): String = runCatching {
    DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault()).format(Instant.parse(value))
}.getOrDefault("")

@Composable
internal fun conversationFilterLabel(filter: ConversationFilter): String = stringResource(when (filter) {
    ConversationFilter.All -> R.string.conversation_all
    ConversationFilter.Conversation -> R.string.conversation_only
    ConversationFilter.Automation -> R.string.automation_only
})

@Composable
internal fun messageSourceLabel(message: ChatMessage): String = when (message.messageKind()) {
    MessageKind.Channel -> stringResource(R.string.channel_message, message.channelProvider().orEmpty(), message.senderName)
    MessageKind.FollowUp -> stringResource(if (message.deliveryMode == "steer") R.string.message_steer else if (message.deliveryStatus == "awaiting_companion") R.string.message_companion else R.string.message_followup)
    MessageKind.Notice -> stringResource(R.string.message_notice)
    MessageKind.Automation -> stringResource(R.string.automation_only)
    else -> stringResource(R.string.message_system)
}

@Composable
internal fun CollapsibleUserText(message: ChatMessage, onExpand: () -> Unit = {}) {
    var expanded by rememberSaveable(message.id) { mutableStateOf(false) }
    var overflow by remember(message.content) { mutableStateOf(false) }
    val collapsedHeight = with(LocalDensity.current) { (MaterialTheme.typography.bodyLarge.lineHeight * 8).toPx().toInt() }
    // Measure full Markdown once and clip its viewport. Links, code fences and selection keep
    // their existing presentation when expanded, including messages containing rich blocks.
    SubcomposeLayout(Modifier.fillMaxWidth().clipToBounds()) { constraints ->
        val content = subcompose("user-content") { SelectionContainer { ChatMarkdown(message.content) } }
            .single().measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
        overflow = content.height > collapsedHeight
        val height = if (expanded) content.height else minOf(content.height, collapsedHeight)
        layout(content.width, height) { content.placeRelative(0, 0) }
    }
    if (overflow || expanded) TextButton(onClick = { if (!expanded) onExpand(); expanded = !expanded }, contentPadding = PaddingValues(0.dp)) {
        Text(stringResource(if (expanded) R.string.message_collapse else R.string.message_expand))
    }
}

@Composable
internal fun AutomationTurnCard(row: ConversationRow, state: AppState, store: WorkflowStore, streamingId: String? = null, onExpand: () -> Unit = {}) {
    val message = row.message
    val hasPrompt = message.messageKind() == MessageKind.Automation && !message.isFromMe && message.sourceKind != "scheduled_task_result"
    var expanded by rememberSaveable(message.id) { mutableStateOf(false) }
    PaperCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().clickable(enabled = hasPrompt, onClickLabel = stringResource(if (expanded) R.string.collapse_prompt else R.string.expand_prompt)) { if (!expanded) onExpand(); expanded = !expanded }, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Rounded.Bolt, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.secondary)
                Text(stringResource(R.string.automation_event, message.automation?.name?.takeIf { it.isNotBlank() } ?: if (hasPrompt) message.senderName else stringResource(R.string.automation_result),
                    localMessageTime(message.displayTimestamp)), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (hasPrompt) Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    stringResource(if (expanded) R.string.collapse_prompt else R.string.expand_prompt), Modifier.size(18.dp))
            }
            if (hasPrompt) {
                Text(message.content, maxLines = if (expanded) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (row.replies.isNotEmpty()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            row.replies.forEach { reply ->
                if (reply.id == streamingId) AutomationStreamingReply(reply, state, store) else MessageCard(reply, state, store)
            }
        } else if (message.isFromMe || message.messageKind() == MessageKind.Assistant || message.sourceKind == "scheduled_task_result") {
            if (message.id == streamingId) AutomationStreamingReply(message, state, store) else MessageCard(message, state, store)
        }
    }
}

@Composable
internal fun recencyLabel(bucket: RecencyBucket): String = stringResource(when (bucket) {
    RecencyBucket.Pinned -> R.string.recency_pinned
    RecencyBucket.Today -> R.string.recency_today
    RecencyBucket.Yesterday -> R.string.recency_yesterday
    RecencyBucket.LastSevenDays -> R.string.recency_week
    RecencyBucket.Earlier -> R.string.recency_earlier
})

@Composable
private fun AutomationStreamingReply(message: ChatMessage, state: AppState, store: WorkflowStore) {
    AssistantSurface(message.senderName, stringResource(R.string.time_now)) {
        StepsDisclosure(message.steps.orEmpty(), initiallyExpanded = true) { store.send(it) }
        MarkdownMediaContext(message.chatJid, state, store) { SelectionContainer { ChatMarkdown(message.content) } }
    }
}
