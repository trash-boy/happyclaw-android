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
    val transition = rememberInfiniteTransition(label = "activity")
    val pulse by transition.animateFloat(.35f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "pulse")
    Box(Modifier.size(8.dp).alpha(if (running) pulse else 1f).background(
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
    val transition = rememberInfiniteTransition(label = "loading")
    val alpha by transition.animateFloat(.25f, .65f, infiniteRepeatable(tween(1000), RepeatMode.Reverse), label = "shimmer")
    val loadingLabel = stringResource(R.string.loading_state)
    Column(Modifier.fillMaxWidth().padding(16.dp).semantics { contentDescription = loadingLabel }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        repeat(3) { index ->
            Box(Modifier.fillMaxWidth(if (index == 1) .65f else 1f).height(if (index == 0) 24.dp else 16.dp)
                .background(Brush.horizontalGradient(listOf(MaterialTheme.colorScheme.outline.copy(alpha = alpha), MaterialTheme.colorScheme.surfaceContainerLow)), RoundedCornerShape(8.dp)))
        }
    }
}

@Composable
internal fun SearchField(value: String, onChange: (String) -> Unit, label: String) {
    OutlinedTextField(value, onChange, Modifier.fillMaxWidth(), placeholder = { Text(label) },
        leadingIcon = { Icon(Icons.Rounded.Search, null) }, singleLine = true, shape = RoundedCornerShape(12.dp))
}

@Composable
internal fun SessionRow(ws: WorkspaceGroup, session: SessionInfo, selected: Boolean, select: () -> Unit, pin: () -> Unit) {
    Surface(onClick = select, color = if (selected) LocalHappyClawTokens.current.accentSoft else androidx.compose.ui.graphics.Color.Transparent,
        shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().semantics { this.selected = selected }) {
        Row(Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (session.isRunning) StatusDot(true) else Icon(Icons.Rounded.ChatBubbleOutline, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(session.name.ifBlank { stringResource(R.string.new_session) }, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(plainTextPreview(session.lastMessagePreview.orEmpty()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(relativeTime(session.lastActiveAt), style = MaterialTheme.typography.labelSmall, color = LocalHappyClawTokens.current.textMuted, modifier = Modifier.padding(end = 12.dp))
                PinAction(session.isPinned, pin)
            }
        }
    }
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
    val now = LocalVisualTime.current
    val minutes = runCatching { java.time.Duration.between(java.time.Instant.parse(value), java.time.Instant.ofEpochMilli(now)).toMinutes().coerceAtLeast(0) }.getOrNull() ?: return ""
    return when {
        minutes < 1 -> stringResource(R.string.time_now)
        minutes < 60 -> stringResource(R.string.time_minutes, minutes)
        minutes < 1440 -> stringResource(R.string.time_hours, minutes / 60)
        else -> stringResource(R.string.time_days, minutes / 1440)
    }
}
// A fixed clock is supplied by previews/snapshots; live UI refreshes relative labels once a minute.
internal val LocalVisualTime = staticCompositionLocalOf { System.currentTimeMillis() }
