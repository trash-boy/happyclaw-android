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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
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

internal data class LocalDraftEdit(
    val text: String,
    val seq: Long,
)

@Stable
internal class ComposerDraftState(
    initialDraft: String,
    initialSync: DraftSyncState = DraftSyncState(),
) {
    var value by mutableStateOf(TextFieldValue(initialDraft, TextRange(initialDraft.length)))
        private set
    private var latestLocalSeq: Long = initialSync.localSeq
    private var lastObservedExternalVersion: Long = initialSync.externalVersion
    private var lastObservedDraft: String = initialDraft

    fun onValueChange(next: TextFieldValue): LocalDraftEdit? {
        val previousText = value.text
        value = next
        if (next.text != previousText) {
            latestLocalSeq += 1
            return LocalDraftEdit(text = next.text, seq = latestLocalSeq)
        }
        return null
    }

    fun syncExternalDraft(
        externalDraft: String,
        sync: DraftSyncState = DraftSyncState(),
    ): TextFieldValue {
        if (sync.externalVersion > lastObservedExternalVersion) {
            lastObservedExternalVersion = sync.externalVersion
            lastObservedDraft = externalDraft
            if (sync.localSeq > latestLocalSeq) {
                latestLocalSeq = sync.localSeq
            }
            if (sync.lastWriteWasExternal) {
                val reset = TextFieldValue(externalDraft, TextRange(externalDraft.length))
                if (value != reset) {
                    value = reset
                }
                return value
            }
        } else if (sync.externalVersion < lastObservedExternalVersion) {
            return value
        }

        if (sync.localSeq < latestLocalSeq) {
            return value
        }

        if (sync.localSeq > latestLocalSeq) {
            latestLocalSeq = sync.localSeq
            lastObservedDraft = externalDraft
            if (value.text != externalDraft) {
                value = TextFieldValue(externalDraft, TextRange(externalDraft.length))
            }
            return value
        }

        if (externalDraft != lastObservedDraft) {
            lastObservedDraft = externalDraft
            if (value.text != externalDraft) {
                value = TextFieldValue(externalDraft, TextRange(externalDraft.length))
            }
        }
        return value
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FloatingComposer(chat: ChatSessionState, store: WorkflowStore, target: String?, canSend: Boolean, followUpsSupported: Boolean,
    draft: (String, Long) -> Unit, attach: () -> Unit, send: () -> Unit, stop: () -> Unit,
    mode: (FollowUpMode) -> Unit, removeImage: (String) -> Unit, compactHeight: Boolean = false,
    applyCompletion: (() -> Boolean)? = null, draftSync: DraftSyncState = DraftSyncState()) {
    val hasTarget = target != null
    val inputFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val imeOpen = WindowInsets.isImeVisible
    val inputLabel = stringResource(R.string.car_message)
    val tokens = LocalHappyClawTokens.current
    val haptics = LocalHapticFeedback.current
    // Track TextFieldValue so IME composing text (e.g., Chinese Pinyin) is never submitted early on hardware Enter,
    // and only reset it on external draft changes so StateFlow lag never clobbers composition or cursor position.
    val draftState = remember(target) { ComposerDraftState(chat.draft, draftSync) }
    val fieldValue = draftState.syncExternalDraft(chat.draft, draftSync)
    val hasDraft = fieldValue.text.isNotBlank() || chat.images.isNotEmpty()
    val stopping = chat.streaming
    val canSendNow = hasTarget && canSend && hasDraft
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), color = tokens.elevated, tonalElevation = 3.dp, shadowElevation = 6.dp,
        border = BorderStroke(1.dp, tokens.border.copy(alpha = .7f))) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // In narrow Jituo split-screen windows, place secondary controls on a bottom row
            // (inspired by Alma's ComposerBarLayout) so the text field always retains full width.
            val stackedCarActions = BuildConfig.JITUO && maxWidth < 520.dp
            val dictate = if (BuildConfig.JITUO) rememberCarDictation(store, target) { inputFocus.requestFocus(); keyboard?.show() } else null
            val actionLabel = stringResource(if (stopping) R.string.stop else R.string.send)
            val actionEnabled = stopping || canSendNow
            val action = { haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove); if (stopping) stop() else send() }
            val editorModifier = Modifier
                .heightIn(min = if (stackedCarActions) 44.dp else 0.dp, max = if (compactHeight) 80.dp else 168.dp)
                .padding(horizontal = if (stackedCarActions) 8.dp else 0.dp, vertical = 8.dp)
                .focusRequester(inputFocus)
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter)) {
                        val actionKind = resolveHardwareReturnAction(
                            isHardwareKeyboard = event.isFromHardwareKeyboard,
                            isShiftPressed = event.isShiftPressed,
                            isAltPressed = event.isAltPressed,
                            isComposing = draftState.value.composition != null,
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
            Column(Modifier.padding(8.dp).animateContentSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (chat.images.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState())) {
                        chat.images.forEachIndexed { index, image -> InputChip(true, { removeImage(image.id) }, label = { Text("${stringResource(R.string.attach_image)} ${index + 1}") }, trailingIcon = { Icon(Icons.Rounded.Close, stringResource(R.string.remove_image), Modifier.size(16.dp)) }) }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (!stackedCarActions) {
                            ActionIcon(Icons.Rounded.AddPhotoAlternate, stringResource(R.string.attach_image), enabled = hasTarget && chat.images.size < 10, onClick = attach)
                        }
                        BasicTextField(
                            value = fieldValue,
                            onValueChange = { next ->
                                draftState.onValueChange(next)?.let { edit -> draft(edit.text, edit.seq) }
                            },
                            modifier = Modifier.weight(1f).then(editorModifier),
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = tokens.textPrimary),
                            cursorBrush = SolidColor(tokens.accent),
                            maxLines = if (compactHeight) 3 else 6,
                            decorationBox = { inner -> Box { if (fieldValue.text.isEmpty()) Text(if (BuildConfig.JITUO) inputLabel else stringResource(R.string.composer_hint), maxLines = 1, style = MaterialTheme.typography.bodyLarge, color = tokens.textMuted); inner() } },
                        )
                        if (!stackedCarActions) {
                            if (BuildConfig.JITUO && imeOpen) {
                                ActionIcon(Icons.Rounded.KeyboardHide, stringResource(R.string.hide_keyboard)) {
                                    focusManager.clearFocus()
                                    keyboard?.hide()
                                }
                            }
                            if (BuildConfig.JITUO && dictate != null) {
                                TextButton(onClick = dictate, enabled = hasTarget, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.car_voice_input)) }
                            }
                            if (chat.streaming && hasDraft) FilledTonalIconButton(onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove); send()
                            }, enabled = hasTarget && canSend, modifier = Modifier.size(if (BuildConfig.JITUO) 48.dp else 36.dp)) {
                                Icon(Icons.Rounded.ArrowUpward, stringResource(if (chat.mode == FollowUpMode.queue) R.string.queue else R.string.steer), Modifier.size(18.dp))
                            }
                            if (BuildConfig.JITUO) {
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
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        ActionIcon(Icons.Rounded.AddPhotoAlternate, stringResource(R.string.attach_image), enabled = hasTarget && chat.images.size < 10, onClick = attach)
                        if (imeOpen) {
                            ActionIcon(Icons.Rounded.KeyboardHide, stringResource(R.string.hide_keyboard)) {
                                focusManager.clearFocus()
                                keyboard?.hide()
                            }
                        }
                        if (dictate != null) {
                            TextButton(onClick = dictate, enabled = hasTarget, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.car_voice_input)) }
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
                    Surface(shape = CircleShape, color = tokens.surface) {
                        Row(Modifier.padding(2.dp)) {
                            listOf(FollowUpMode.queue to R.string.queue, FollowUpMode.steer to R.string.steer).forEach { (value, label) ->
                                Surface(onClick = { mode(value) }, shape = CircleShape, color = if (chat.mode == value) tokens.elevated else tokens.surface) {
                                    Text(stringResource(label), Modifier.padding(horizontal = if (BuildConfig.JITUO) 14.dp else 8.dp, vertical = if (BuildConfig.JITUO) 10.dp else 8.dp),
                                        style = MaterialTheme.typography.labelSmall, color = if (chat.mode == value) tokens.textPrimary else tokens.textSecondary)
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
