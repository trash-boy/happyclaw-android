package io.happyclaw.android

import androidx.compose.animation.animateContentSize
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
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import io.happyclaw.design.CockpitTokens
import io.happyclaw.design.HappyClawColorTokens
import io.happyclaw.design.LocalCarMode
import io.happyclaw.design.LocalHappyClawTokens
import io.happyclaw.kit.*
import io.happyclaw.domain.*

/** Release the parent's minimum width before capping the list, even inside a full-width Surface. */
internal fun Modifier.centeredListWidth(enabled: Boolean = true): Modifier =
    if (enabled) fillMaxWidth().wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = 960.dp).fillMaxWidth()
    else this

@Composable
internal fun BrandMark(modifier: Modifier = Modifier.size(40.dp)) {
    Image(painterResource(R.drawable.happyclaw_logo), stringResource(R.string.app_name), modifier.clip(RoundedCornerShape(12.dp)))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ActionIcon(
    icon: ImageVector, label: String, enabled: Boolean = true, selected: Boolean = false,
    modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    TooltipBox(positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(), tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState()) {
        IconButton(onClick, modifier = modifier, enabled = enabled) {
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

/** Car layout previews can exercise either renderer independently of the build variant. */
internal val LocalCarLiteRender = staticCompositionLocalOf { BuildConfig.JITUO }
internal val LocalSystemReduceMotion = staticCompositionLocalOf { false }
internal val LocalReduceMotion = compositionLocalWithComputedDefaultOf {
    LocalCarLiteRender.currentValue || LocalSystemReduceMotion.currentValue
}

@Composable
internal fun Modifier.animateSizeIfEnabled(): Modifier =
    if (LocalReduceMotion.current) this else animateContentSize()

internal data class FloatingSurfaceStyle(val shadowElevation: Dp, val border: BorderStroke?)

internal enum class FloatingSurface(private val light: Dp, private val dark: Dp, private val borderAlpha: Float?) {
    Banner(4.dp, 4.dp, null),
    Composer(1.dp, 0.dp, .75f),
    JumpToBottom(3.dp, 2.dp, .75f),
    Autocomplete(2.dp, 0.dp, .7f);

    fun style(tokens: HappyClawColorTokens, lite: Boolean): FloatingSurfaceStyle =
        if (lite) FloatingSurfaceStyle(0.dp, BorderStroke(1.dp, tokens.border))
        else FloatingSurfaceStyle(if (tokens.isDark) dark else light, borderAlpha?.let {
            BorderStroke(1.dp, tokens.border.copy(alpha = it))
        })
}

internal enum class PaperCardLevel { Elevated, Surface }

internal data class PaperCardColors(val container: Color, val border: Color)

internal fun paperCardColors(
    tokens: HappyClawColorTokens,
    selected: Boolean = false,
    level: PaperCardLevel = PaperCardLevel.Elevated,
): PaperCardColors = PaperCardColors(
    container = when {
        selected -> tokens.accentSoft
        level == PaperCardLevel.Surface -> tokens.surface
        else -> tokens.elevated
    },
    border = if (selected) tokens.accent.copy(alpha = .7f) else tokens.border.copy(alpha = .6f),
)

@Composable
internal fun PaperCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    selected: Boolean = false,
    level: PaperCardLevel = PaperCardLevel.Elevated,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(8.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = paperCardColors(LocalHappyClawTokens.current, selected = selected, level = level)
    val border = BorderStroke(1.dp, colors.border)
    val body: @Composable () -> Unit = {
        Column(Modifier.padding(contentPadding), verticalArrangement = verticalArrangement, content = content)
    }
    if (onClick != null) {
        Surface(
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
            shape = RoundedCornerShape(12.dp),
            color = colors.container,
            border = border,
            content = body,
        )
    } else {
        Surface(
            modifier = modifier,
            shape = RoundedCornerShape(12.dp),
            color = colors.container,
            border = border,
            content = body,
        )
    }
}

@Composable
internal fun MetaChip(text: String, icon: ImageVector? = null) {
    val carMode = LocalCarMode.current
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainer, contentColor = MaterialTheme.colorScheme.onSurfaceVariant) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            icon?.let { Icon(it, null, Modifier.size(if (carMode) 16.dp else 14.dp)) }
            Text(text, style = if (carMode) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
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
    OutlinedTextField(value, onChange, Modifier.fillMaxWidth(), placeholder = { Text(label) },
        leadingIcon = { Icon(Icons.Rounded.Search, null) }, singleLine = true, shape = RoundedCornerShape(12.dp))
}

@Composable
internal fun SessionRow(
    ws: WorkspaceGroup,
    session: SessionInfo,
    selected: Boolean,
    select: () -> Unit,
    pin: () -> Unit,
    rename: () -> Unit,
    messages: List<ChatMessage> = emptyList(),
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
) {
    SessionRowContent(session, selected, select, messages, containerColor) { expanded, dismiss ->
        DropdownMenu(expanded, dismiss) {
            DropdownMenuItem(text = { Text(stringResource(if (session.isPinned) R.string.unpin else R.string.pin)) }, onClick = { dismiss(); pin() })
            if (session.canRename && ws.readOnly != true) DropdownMenuItem(text = { Text(stringResource(R.string.rename)) }, onClick = { dismiss(); rename() })
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SessionRowContent(
    session: SessionInfo,
    selected: Boolean,
    select: () -> Unit,
    messages: List<ChatMessage>,
    containerColor: Color,
    menu: @Composable (expanded: Boolean, dismiss: () -> Unit) -> Unit,
) {
    val carMode = LocalCarMode.current
    var expanded by remember(session.id) { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    val menuLabel = stringResource(R.string.session_actions)
    val tokens = LocalHappyClawTokens.current
    val isAutomation = session.latestIsAutomation(messages)
    val (avatarText, displayTitle) = sessionAvatarAndTitle(session.name, avatarShowsMonogram = !isAutomation)
    val rowBackground = if (selected) tokens.accentSoft.compositeOver(containerColor) else containerColor
    val preview = plainTextPreview(session.latestActivityMessage(messages)?.content ?: session.lastMessagePreview.orEmpty())
    val labeledPreview = when (session.previewRole(messages)) {
        PreviewRole.Automation -> stringResource(R.string.preview_automation, preview)
        PreviewRole.Human -> stringResource(R.string.preview_human, preview)
        PreviewRole.Other -> stringResource(R.string.preview_other, preview)
        PreviewRole.Assistant -> preview
    }
    Box {
        Surface(color = if (selected) tokens.accentSoft else Color.Transparent,
            border = if (carMode && selected) BorderStroke(CockpitTokens.borderWidth, tokens.accent) else null,
            shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().testTag("session.row.${session.id}").semantics { this.selected = selected }
                .combinedClickable(onClick = select, onLongClickLabel = menuLabel, onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress); expanded = true
                })) {
            if (carMode) Column(Modifier.padding(start = 10.dp, top = 10.dp, end = 4.dp)) {
                // Keep all status, time and menu affordances off the title's baseline.
                Text(session.name.ifBlank { stringResource(R.string.new_session) },
                    Modifier.fillMaxWidth().testTag("session.title.${session.id}"),
                    style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (session.isRunning) Icon(Icons.Rounded.PlayArrow, stringResource(R.string.status_running), Modifier.size(16.dp), tint = tokens.accent)
                    if (isAutomation) Icon(Icons.Rounded.Bolt, stringResource(R.string.automation_only), Modifier.size(16.dp), tint = tokens.accent)
                    if (session.isPinned) Icon(Icons.Rounded.PushPin, stringResource(R.string.pinned), Modifier.size(16.dp), tint = tokens.accent)
                    Text(labeledPreview, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                        color = tokens.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(relativeTime(session.lastActiveAt), Modifier.testTag("session.time.${session.id}"),
                        style = MaterialTheme.typography.labelSmall, color = tokens.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Box {
                        IconButton(onClick = { expanded = true }, modifier = Modifier.size(48.dp).testTag("session.menu.${session.id}")) {
                            Icon(Icons.Rounded.MoreVert, menuLabel, tint = tokens.textSecondary)
                        }
                        menu(expanded) { expanded = false }
                    }
                }
            } else Row(Modifier.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val colors = listOf(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.secondary, MaterialTheme.colorScheme.tertiary)
                val color = colors[Math.floorMod(session.name.hashCode(), colors.size)]
                SessionAvatar(
                    avatarText = avatarText,
                    isAutomation = isAutomation,
                    isRunning = session.isRunning,
                    selected = selected,
                    tint = color,
                    badgeCutoutColor = rowBackground,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(displayTitle.ifBlank { stringResource(R.string.new_session) }, modifier = Modifier.weight(1f).alignByBaseline(), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (session.isPinned) Icon(Icons.Rounded.PushPin, stringResource(R.string.pinned), Modifier.size(if (carMode) 16.dp else 14.dp).align(Alignment.CenterVertically), tint = tokens.accent)
                        Text(relativeTime(session.lastActiveAt), modifier = Modifier.alignByBaseline(), style = MaterialTheme.typography.labelSmall, color = tokens.textMuted)
                    }
                    Text(labeledPreview, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (!carMode) menu(expanded) { expanded = false }
    }
}

@Composable
private fun SessionAvatar(
    avatarText: String,
    isAutomation: Boolean,
    isRunning: Boolean,
    selected: Boolean,
    tint: Color,
    badgeCutoutColor: Color,
) {
    val tokens = LocalHappyClawTokens.current
    val avatarBackground = when {
        isRunning && selected -> tokens.elevated
        isRunning -> tokens.accentSoft
        else -> tint.copy(alpha = .12f)
    }
    val avatarContentColor = if (isRunning) tokens.accent else tint
    val avatarBorder = if (isRunning) BorderStroke(1.5.dp, tokens.accent.copy(alpha = .75f)) else null
    Box(Modifier.size(32.dp)) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            shape = CircleShape,
            color = avatarBackground,
            contentColor = avatarContentColor,
            border = avatarBorder,
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (isAutomation) {
                    Icon(Icons.Rounded.Bolt, stringResource(R.string.automation_only), Modifier.size(20.dp))
                } else {
                    Text(avatarText, style = MaterialTheme.typography.titleSmall)
                }
            }
        }
        if (isRunning) {
            val reduceMotion = LocalReduceMotion.current
            val pulse = if (!reduceMotion) {
                val transition = rememberInfiniteTransition(label = "session-running")
                transition.animateFloat(1f, .45f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "session-running-pulse").value
            } else 1f
            val runningLabel = stringResource(R.string.status_running)
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(11.dp)
                    .background(badgeCutoutColor, CircleShape)
                    .padding(2.dp)
                    .semantics { contentDescription = runningLabel },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.fillMaxSize().alpha(pulse).background(tokens.accent, CircleShape))
            }
        }
    }
}

@Composable
internal fun ContextRing(context: ContextUsage, open: () -> Unit) {
    val carMode = LocalCarMode.current
    val tokens = LocalHappyClawTokens.current
    val target = ((context.percentage ?: 0.0) / 100).toFloat().coerceIn(0f, 1f)
    val value = if (LocalReduceMotion.current) target else animateFloatAsState(target, label = "context").value
    val description = stringResource(R.string.context_usage, context.usedTokens ?: 0, context.contextWindow ?: 0, context.percentage ?: 0.0)
    IconButton(open, Modifier.semantics { contentDescription = description }) {
        Box(contentAlignment = Alignment.Center) {
            CircularProgressIndicator(progress = { value }, Modifier.size(if (carMode) 40.dp else 30.dp),
                color = if (value >= .9f) tokens.danger else if (value >= .75f) tokens.warning else tokens.accent,
                strokeWidth = 2.5.dp, trackColor = tokens.border)
            Text((context.percentage ?: 0.0).toInt().toString(), style = MaterialTheme.typography.labelSmall.copy(
                fontSize = if (carMode) 12.sp else 9.sp, fontFamily = FontFamily.Monospace))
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
