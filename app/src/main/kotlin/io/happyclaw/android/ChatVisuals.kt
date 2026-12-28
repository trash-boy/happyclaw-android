package io.happyclaw.android

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import io.happyclaw.design.HappyClawSwitch
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.*
import io.happyclaw.design.HappyClawColorTokens
import io.happyclaw.design.LocalCarMode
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
        val tokens = LocalHappyClawTokens.current
        Surface(
            Modifier.widthIn(max = maxWidth * .7f),
            shape = RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp),
            color = tokens.userBubble,
            contentColor = tokens.textPrimary,
            border = userBubbleBorder(tokens),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CompositionLocalProvider(LocalAssistantReading provides false) { content() }
                Text(relativeTime(message.timestamp), style = MaterialTheme.typography.labelSmall, color = tokens.textMuted, modifier = Modifier.align(Alignment.End))
            }
        }
    }
}
internal fun userBubbleBorder(tokens: HappyClawColorTokens): BorderStroke =
    BorderStroke(1.dp, tokens.border.copy(alpha = .6f))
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
private fun CarVoiceButton(enabled: Boolean, iconOnly: Boolean, short: Boolean, dictate: () -> Unit) {
    val label = stringResource(R.string.car_voice_input)
    val tokens = LocalHappyClawTokens.current
    // Invert the surface/text pair so even a pale custom accent keeps the microphone legible.
    Button(onClick = dictate, enabled = enabled,
        modifier = Modifier.sizeIn(minWidth = 64.dp, minHeight = if (short) 48.dp else 56.dp),
        colors = ButtonDefaults.buttonColors(containerColor = tokens.textPrimary, contentColor = tokens.elevated),
        contentPadding = PaddingValues(horizontal = if (iconOnly) 12.dp else 16.dp)) {
        Icon(Icons.Rounded.Mic, if (iconOnly) label else null, Modifier.size(28.dp))
        if (!iconOnly) {
            Spacer(Modifier.width(8.dp))
            Text(label, style = MaterialTheme.typography.titleMedium, maxLines = 1)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FloatingComposer(chat: ChatSessionState, store: WorkflowStore, target: String?, canSend: Boolean, followUpsSupported: Boolean,
    draft: (String) -> Unit, attach: () -> Unit, send: () -> Unit, stop: () -> Unit,
    mode: (FollowUpMode) -> Unit, removeImage: (String) -> Unit, compactHeight: Boolean = false,
    applyCompletion: (() -> Boolean)? = null) {
    val hasTarget = target != null
    val inputFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val imeOpen = WindowInsets.isImeVisible
    val carMode = LocalCarMode.current
    val inputLabel = stringResource(R.string.car_message)
    val tokens = LocalHappyClawTokens.current
    val haptics = LocalHapticFeedback.current
    val hasDraft = chat.draft.isNotBlank() || chat.images.isNotEmpty()
    val stopping = chat.streaming
    val canSendNow = hasTarget && canSend && hasDraft
    // Track TextFieldValue so IME composing text (e.g., Chinese Pinyin) is never submitted early on hardware Enter.
    var fieldValue by remember(target) { mutableStateOf(TextFieldValue(chat.draft, TextRange(chat.draft.length))) }
    if (fieldValue.text != chat.draft) {
        fieldValue = TextFieldValue(chat.draft, TextRange(chat.draft.length))
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = tokens.elevated,
        tonalElevation = 0.dp,
        shadowElevation = if (tokens.isDark) 0.dp else 1.dp,
        border = BorderStroke(1.dp, tokens.border.copy(alpha = 0.75f)),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // In narrow Jituo split-screen windows, place secondary controls on a bottom row
            // (inspired by Alma's ComposerBarLayout) so the text field always retains full width.
            // Budget for the two-character send/stop label, attachment, optional keyboard and
            // follow-up actions, including 4dp gaps. Keep a full label whenever it fits.
            val typography = MaterialTheme.typography
            val actionWidth = maxWidth - 16.dp
            val iconCount = 1 + (if (imeOpen) 1 else 0) + (if (stopping && hasDraft) 1 else 0)
            val trailingWidth = 52.dp * iconCount + 8.dp + with(LocalDensity.current) {
                maxOf(64.dp, 32.dp + typography.labelLarge.fontSize.toDp() * 2)
            }
            val voiceWidth = 68.dp + with(LocalDensity.current) { typography.titleMedium.fontSize.toDp() * 4 }
            val stackedCarActions = carMode && (maxWidth < 520.dp || actionWidth < trailingWidth + voiceWidth + 96.dp)
            val dictate = if (carMode) rememberCarDictation(store, target) { inputFocus.requestFocus(); keyboard?.show() } else null
            val actionLabel = stringResource(if (stopping) R.string.stop else R.string.send)
            val actionEnabled = stopping || canSendNow
            val action = { haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove); if (stopping) stop() else send() }
            // The composer is measured before the weighted timeline. Leave space for messages
            // even when a multiline draft sits above a second row of controls.
            val shortEditor = compactHeight && maxHeight < 200.dp && (stackedCarActions || (stopping && followUpsSupported))
            val editorModifier = Modifier
                .heightIn(min = if (stackedCarActions) 44.dp else 0.dp, max = when {
                    shortEditor -> 48.dp
                    compactHeight -> 80.dp
                    else -> 168.dp
                })
                .padding(horizontal = if (stackedCarActions) 8.dp else 0.dp, vertical = 8.dp)
                .focusRequester(inputFocus)
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter)) {
                        val actionKind = resolveHardwareReturnAction(
                            isHardwareKeyboard = event.isFromHardwareKeyboard,
                            isShiftPressed = event.isShiftPressed,
                            isAltPressed = event.isAltPressed,
                            isComposing = fieldValue.composition != null,
                            hasCompletion = applyCompletion != null,
                        )
                        if (actionKind == HardwareReturnAction.Ignore) {
                            false
                        } else if (event.nativeKeyEvent.repeatCount > 0) {
                            // Consume key-repeat Enter without re-triggering completion or duplicate send.
                            true
                        } else when (actionKind) {
                            HardwareReturnAction.ApplyCompletion -> applyCompletion?.invoke() == true
                            HardwareReturnAction.Send -> {
                                if (canSendNow) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    send()
                                }
                                true
                            }
                            HardwareReturnAction.Ignore -> false
                        }
                    } else false
                }
                .semantics { contentDescription = inputLabel }
            Column(Modifier.padding(horizontal = 8.dp, vertical = if (shortEditor) 2.dp else 8.dp).animateContentSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (chat.images.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState())) {
                        chat.images.forEachIndexed { index, image -> InputChip(true, { removeImage(image.id) }, label = { Text("${stringResource(R.string.attach_image)} ${index + 1}") }, trailingIcon = { Icon(Icons.Rounded.Close, stringResource(R.string.remove_image), Modifier.size(16.dp)) }) }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (!stackedCarActions) {
                            if (dictate != null) CarVoiceButton(hasTarget, iconOnly = false, short = shortEditor, dictate = dictate)
                            ActionIcon(Icons.Rounded.AddPhotoAlternate, stringResource(R.string.attach_image), enabled = hasTarget && chat.images.size < AttachmentLimits.IMAGE_COUNT, onClick = attach)
                        }
                        BasicTextField(
                            value = fieldValue,
                            onValueChange = { next ->
                                fieldValue = next
                                if (next.text != chat.draft) draft(next.text)
                            },
                            modifier = Modifier.weight(1f).then(editorModifier),
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = tokens.textPrimary),
                            cursorBrush = SolidColor(tokens.accent),
                            maxLines = if (compactHeight) 3 else 6,
                            decorationBox = { inner -> Box { if (chat.draft.isEmpty()) Text(if (carMode) inputLabel else stringResource(R.string.composer_hint), maxLines = 1, style = MaterialTheme.typography.bodyLarge, color = tokens.textMuted); inner() } },
                        )
                        if (!stackedCarActions) {
                            if (carMode && imeOpen) {
                                ActionIcon(Icons.Rounded.KeyboardHide, stringResource(R.string.hide_keyboard)) {
                                    focusManager.clearFocus()
                                    keyboard?.hide()
                                }
                            }
                            if (chat.streaming && hasDraft) FilledTonalIconButton(onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove); send()
                            }, enabled = hasTarget && canSend, modifier = Modifier.size(if (carMode) 48.dp else 36.dp)) {
                                Icon(Icons.Rounded.ArrowUpward, stringResource(if (chat.mode == FollowUpMode.queue) R.string.queue else R.string.steer), Modifier.size(18.dp))
                            }
                            if (carMode) {
                                Button(onClick = action, enabled = actionEnabled, modifier = Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 16.dp)) { Text(actionLabel) }
                            } else {
                                FilledIconButton(onClick = action, enabled = actionEnabled, modifier = Modifier.size(44.dp), shape = CircleShape) {
                                    Icon(if (stopping) Icons.Rounded.Stop else Icons.Rounded.ArrowUpward, actionLabel)
                                }
                            }
                        }
                    }
                }
                if (stackedCarActions) {
                    val overflow = if (actionWidth < trailingWidth + 64.dp) Modifier.horizontalScroll(rememberScrollState()) else Modifier
                    Row(Modifier.fillMaxWidth().then(overflow), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (dictate != null) CarVoiceButton(hasTarget, iconOnly = actionWidth < trailingWidth + voiceWidth,
                            short = shortEditor, dictate = dictate)
                        ActionIcon(Icons.Rounded.AddPhotoAlternate, stringResource(R.string.attach_image), enabled = hasTarget && chat.images.size < AttachmentLimits.IMAGE_COUNT, onClick = attach)
                        if (imeOpen) {
                            ActionIcon(Icons.Rounded.KeyboardHide, stringResource(R.string.hide_keyboard)) {
                                focusManager.clearFocus()
                                keyboard?.hide()
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        if (chat.streaming && hasDraft) FilledTonalIconButton(onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove); send()
                        }, enabled = hasTarget && canSend, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Rounded.ArrowUpward, stringResource(if (chat.mode == FollowUpMode.queue) R.string.queue else R.string.steer), Modifier.size(18.dp))
                        }
                        Button(onClick = action, enabled = actionEnabled, modifier = Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 16.dp)) { Text(actionLabel) }
                    }
                }
                if (chat.streaming && followUpsSupported) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 4.dp),
                        color = tokens.border.copy(alpha = 0.45f),
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = tokens.surface,
                            border = BorderStroke(1.dp, tokens.border.copy(alpha = 0.55f)),
                        ) {
                            Row(
                                modifier = Modifier.padding(3.dp),
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                listOf(FollowUpMode.queue to R.string.queue, FollowUpMode.steer to R.string.steer).forEach { (value, label) ->
                                    val selected = chat.mode == value
                                    Surface(
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .selectable(
                                                selected = selected,
                                                role = Role.RadioButton,
                                                onClick = { mode(value) },
                                            ),
                                        shape = CircleShape,
                                        color = if (selected) tokens.elevated else Color.Transparent,
                                        border = if (selected) BorderStroke(0.5.dp, tokens.border.copy(alpha = 0.6f)) else null,
                                    ) {
                                        Text(
                                            stringResource(label),
                                            modifier = Modifier.padding(
                                                horizontal = if (carMode) 14.dp else 12.dp,
                                                vertical = if (carMode) 10.dp else 6.dp,
                                            ),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (selected) tokens.textPrimary else tokens.textSecondary,
                                        )
                                    }
                                }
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
