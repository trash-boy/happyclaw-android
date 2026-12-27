package io.happyclaw.android

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import io.happyclaw.design.LocalHappyClawTokens
import io.happyclaw.kit.*
import io.happyclaw.domain.*

@Composable
internal fun BrandMark(modifier: Modifier = Modifier.size(40.dp)) {
    Image(painterResource(R.drawable.happyclaw_logo), stringResource(R.string.app_name), modifier.clip(RoundedCornerShape(12.dp)))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ActionIcon(icon: ImageVector, label: String, enabled: Boolean = true, selected: Boolean = false, onClick: () -> Unit) {
    TooltipBox(positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(), tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState()) {
        IconButton(onClick, enabled = enabled) {
            Icon(icon, label, Modifier.size(20.dp), tint = if (selected) MaterialTheme.colorScheme.primary else LocalContentColor.current)
        }
    }
}

@Composable
internal fun PinAction(pinned: Boolean, onClick: () -> Unit) {
    val haptic = LocalHapticFeedback.current
    ActionIcon(if (pinned) Icons.Rounded.PushPin else Icons.Outlined.PushPin,
        stringResource(if (pinned) R.string.unpin else R.string.pin), selected = pinned) {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress); onClick()
    }
}

@Composable
internal fun PaperCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier, shape = RoundedCornerShape(12.dp), color = LocalHappyClawTokens.current.elevated,
        border = BorderStroke(1.dp, LocalHappyClawTokens.current.border.copy(alpha = .6f))) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
internal fun MetaChip(text: String, icon: ImageVector? = null) {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainer, contentColor = MaterialTheme.colorScheme.onSurfaceVariant) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            icon?.let { Icon(it, null, Modifier.size(14.dp)) }
            Text(text, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun StatusDot(running: Boolean, failed: Boolean = false) {
    val reduceMotion = LocalReduceMotion.current
    val alpha = if (running && !reduceMotion) {
        val transition = rememberInfiniteTransition(label = "activity")
        transition.animateFloat(.35f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "pulse").value
    } else 1f
    Box(Modifier.size(8.dp).alpha(alpha).background(
        if (failed) LocalHappyClawTokens.current.danger else if (running) LocalHappyClawTokens.current.accent else LocalHappyClawTokens.current.success, CircleShape))
}

@Composable
internal fun EmptyState(icon: ImageVector, text: String, actionLabel: String, action: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FilledTonalButton(action) { Text(actionLabel) }
    }
}

@Composable
internal fun LoadingSkeleton() {
    val reduceMotion = LocalReduceMotion.current
    val alpha = if (reduceMotion) .45f else {
        val transition = rememberInfiniteTransition(label = "loading")
        transition.animateFloat(.25f, .65f, infiniteRepeatable(tween(1000), RepeatMode.Reverse), label = "shimmer").value
    }
    val loadingLabel = stringResource(R.string.loading_state)
    Column(Modifier.fillMaxWidth().padding(16.dp).semantics { contentDescription = loadingLabel }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        repeat(3) { index ->
            Box(Modifier.fillMaxWidth(if (index == 1) .65f else 1f).height(if (index == 0) 24.dp else 16.dp)
                .background(Brush.horizontalGradient(listOf(MaterialTheme.colorScheme.outline.copy(alpha = alpha), MaterialTheme.colorScheme.surfaceContainerLow)), RoundedCornerShape(8.dp)))
        }
    }
}

@Composable
internal fun ShimmerBadge() {
    val reduceMotion = LocalReduceMotion.current
    val alpha = if (reduceMotion) .45f else {
        val transition = rememberInfiniteTransition(label = "badge")
        transition.animateFloat(.25f, .65f, infiniteRepeatable(tween(1000), RepeatMode.Reverse), label = "badge shimmer").value
    }
    val label = stringResource(R.string.loading_state)
    Box(Modifier.size(width = 28.dp, height = 16.dp).clip(CircleShape)
        .background(MaterialTheme.colorScheme.outline.copy(alpha = alpha)).semantics { contentDescription = label })
}

@Composable
internal fun SearchField(value: String, onChange: (String) -> Unit, label: String) {
    val tokens = LocalHappyClawTokens.current
    val fillColor = tokens.textPrimary.copy(alpha = if (tokens.isDark) 0.08f else 0.06f)
    val focusedFillColor = tokens.textPrimary.copy(alpha = if (tokens.isDark) 0.11f else 0.08f)
    val clearLabel = stringResource(R.string.clear_search)
    TextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth(),
        placeholder = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
        trailingIcon = if (value.isNotEmpty()) {
            {
                IconButton(onClick = { onChange("") }) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = clearLabel,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        } else null,
        singleLine = true,
        shape = RoundedCornerShape(12.dp),
        colors = TextFieldDefaults.colors(
            focusedTextColor = tokens.textPrimary,
            unfocusedTextColor = tokens.textPrimary,
            focusedContainerColor = focusedFillColor,
            unfocusedContainerColor = fillColor,
            disabledContainerColor = fillColor,
            cursorColor = tokens.accent,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
            errorIndicatorColor = Color.Transparent,
            focusedLeadingIconColor = tokens.textMuted,
            unfocusedLeadingIconColor = tokens.textMuted,
            focusedTrailingIconColor = tokens.textSecondary,
            unfocusedTrailingIconColor = tokens.textMuted,
            focusedPlaceholderColor = tokens.textMuted,
            unfocusedPlaceholderColor = tokens.textMuted,
        ),
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SessionRow(ws: WorkspaceGroup, session: SessionInfo, selected: Boolean, select: () -> Unit, pin: () -> Unit, rename: (String) -> Unit = {}, messages: List<ChatMessage> = emptyList()) {
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    val haptic = LocalHapticFeedback.current
    val menuLabel = stringResource(R.string.session_actions)
    Box {
        Surface(color = if (selected) LocalHappyClawTokens.current.accentSoft else androidx.compose.ui.graphics.Color.Transparent,
            shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().semantics { this.selected = selected }
                .combinedClickable(onClick = select, onLongClickLabel = menuLabel, onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress); menu = true
                })) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val colors = listOf(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.secondary, MaterialTheme.colorScheme.tertiary)
                val color = colors[Math.floorMod(session.name.hashCode(), colors.size)]
                Surface(Modifier.size(32.dp), shape = CircleShape, color = color.copy(alpha = .12f), contentColor = color) {
                    Box(contentAlignment = Alignment.Center) {
                        when {
                            session.isRunning -> StatusDot(true)
                            session.latestIsAutomation(messages) -> Icon(Icons.Rounded.Bolt, stringResource(R.string.automation_only), Modifier.size(20.dp))
                            else -> Text(sessionMonogram(session.name), style = MaterialTheme.typography.titleSmall)
                        }
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(session.name.ifBlank { stringResource(R.string.new_session) }, modifier = Modifier.weight(1f).alignByBaseline(), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (session.isPinned) Icon(Icons.Rounded.PushPin, stringResource(R.string.pinned), Modifier.size(14.dp).align(Alignment.CenterVertically), tint = LocalHappyClawTokens.current.accent)
                        Text(relativeTime(session.lastActiveAt), modifier = Modifier.alignByBaseline(), style = MaterialTheme.typography.labelSmall, color = LocalHappyClawTokens.current.textMuted)
                    }
                    val latest = session.latestActivityMessage(messages)
                    val preview = plainTextPreview(latest?.content ?: session.lastMessagePreview.orEmpty())
                    val labeledPreview = when (session.previewRole(messages)) {
                        PreviewRole.Automation -> stringResource(R.string.preview_automation, preview)
                        PreviewRole.Human -> stringResource(R.string.preview_human, preview)
                        PreviewRole.Other -> stringResource(R.string.preview_other, preview)
                        PreviewRole.Assistant -> preview
                    }
                    Text(labeledPreview, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem(text = { Text(stringResource(if (session.isPinned) R.string.unpin else R.string.pin)) }, onClick = { menu = false; pin() })
            if (session.canRename && ws.readOnly != true) DropdownMenuItem(text = { Text(stringResource(R.string.rename)) }, onClick = { menu = false; name = session.name; renaming = true })
        }
    }
    if (renaming) AppAlertDialog(onDismissRequest = { renaming = false }, title = { Text(stringResource(R.string.rename_session)) },
        text = { OutlinedTextField(name, { name = it.take(40) }, singleLine = true, label = { Text(stringResource(R.string.name)) }) },
        confirmButton = { TextButton(onClick = { rename(name); renaming = false }, enabled = name.isNotBlank()) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onClick = { renaming = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun ContextRing(context: ContextUsage, open: () -> Unit) {
    val tokens = LocalHappyClawTokens.current
    val value by animateFloatAsState(((context.percentage ?: 0.0) / 100).toFloat().coerceIn(0f, 1f), label = "context")
    val description = stringResource(R.string.context_usage, context.usedTokens ?: 0, context.contextWindow ?: 0, context.percentage ?: 0.0)
    IconButton(open, Modifier.semantics { contentDescription = description }) {
        Box(contentAlignment = Alignment.Center) {
            CircularProgressIndicator(progress = { value }, Modifier.size(30.dp), color = if (value >= .9f) tokens.danger else if (value >= .75f) tokens.warning else tokens.accent, strokeWidth = 2.5.dp, trackColor = tokens.border)
            Text((context.percentage ?: 0.0).toInt().toString(), style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, fontFamily = FontFamily.Monospace))
        }
    }
}

@Composable
internal fun relativeTime(value: String?): String {
    val (resource, count) = relativeTimeLabel(value, LocalVisualTime.current) ?: return ""
    return stringResource(resource, count)
}

@Composable
internal fun absoluteTime(value: String): String =
    formatAbsoluteTime(value, androidx.compose.ui.platform.LocalConfiguration.current.locales[0])
        ?: stringResource(R.string.automation_time_unknown)
// A fixed clock is supplied by previews/snapshots; live UI refreshes relative labels once a minute.
internal val LocalVisualTime = staticCompositionLocalOf { System.currentTimeMillis() }
