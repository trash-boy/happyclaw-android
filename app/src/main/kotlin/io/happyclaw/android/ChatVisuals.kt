package io.happyclaw.android

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReplyActions(message: ChatMessage, speech: ReplySpeechController) {
    if (message.messageKind() != MessageKind.Assistant || message.content.isBlank()) return
    val activeId by speech.activeId.collectAsState()
    val reading = activeId == message.id
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val car = LocalCarMode.current
    val button = Modifier.heightIn(min = if (car) 64.dp else 48.dp)
    val icon = Modifier.size(if (car) 26.dp else 20.dp)
    val label = if (car) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelLarge
    val padding = PaddingValues(horizontal = if (car) 16.dp else 12.dp, vertical = 8.dp)
    var copied by remember(message.id, message.content) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            kotlinx.coroutines.delay(1800)
            copied = false
        }
    }
    val destinations = if (car) remember(message.content) { CarNavigationExtractor.extract(message.content) } else emptyList()
    var evaTarget by remember(message.id) { mutableStateOf<io.happyclaw.domain.CarDestination?>(null) }
    evaTarget?.let { target ->
        val hasMap = remember(context, target) { context.hasGeoMapReceiver(target) }
        EvaNavigationDialog(
            destination = target,
            hasContainerMap = hasMap,
            onCopyDestination = {
                runCatching { clipboard.setText(AnnotatedString(target.name)) }
                runCatching { Toast.makeText(context, R.string.car_eva_copied_toast, Toast.LENGTH_SHORT).show() }
            },
            onOpenContainerMap = {
                evaTarget = null
                launchCarNavigation(
                    target,
                    launch = { uri ->
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
                        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    },
                    copy = { clipboard.setText(AnnotatedString(it)) },
                    showToast = { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() },
                )
            },
            onDismiss = { evaTarget = null },
        )
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        destinations.forEachIndexed { index, destination ->
            FilledTonalButton(
                onClick = {
                    runCatching { clipboard.setText(AnnotatedString(destination.name)) }
                    evaTarget = destination
                },
                modifier = button.testTag("reply.eva.${message.id}.$index"),
                shape = CircleShape,
                contentPadding = padding,
            ) {
                Icon(Icons.Rounded.RecordVoiceOver, null, icon)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.car_eva_voice_chip, destination.name), style = label,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Button(
                onClick = {
                    launchCarNavigation(
                        destination,
                        launch = { uri ->
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
                            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            context.startActivity(intent)
                        },
                        copy = { clipboard.setText(AnnotatedString(it)) },
                        showToast = { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() },
                        onMapUnavailable = { evaTarget = destination },
                    )
                },
                modifier = button,
                shape = CircleShape,
                contentPadding = padding,
            ) {
                Icon(Icons.Rounded.Navigation, null, icon)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.car_navigate_here, destination.name), style = label,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        FilledTonalButton(
            onClick = { speech.toggle(message.id, message.content) },
            modifier = button.testTag("reply.read.${message.id}").semantics { selected = reading },
            colors = if (reading) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
            contentPadding = padding,
        ) {
            Icon(if (reading) Icons.Rounded.Stop else Icons.AutoMirrored.Rounded.VolumeUp, null, icon)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(if (reading) R.string.reply_stop_reading else R.string.reply_read), style = label)
        }
        TextButton(
            onClick = {
                copied = try {
                    clipboard.setText(AnnotatedString(message.content))
                    true
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (!copied) android.widget.Toast.makeText(context, R.string.reply_copy_failed, android.widget.Toast.LENGTH_SHORT).show()
            },
            modifier = button.testTag("reply.copy.${message.id}"),
            contentPadding = padding,
        ) {
            Icon(if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy, null, icon)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(if (copied) R.string.code_copied else R.string.reply_copy), style = label)
        }
    }
}

private val carCommands = listOf(
    Triple(R.string.car_quick_briefing, R.string.car_quick_briefing_prompt, Icons.Rounded.WbSunny),
    Triple(R.string.car_quick_todos, R.string.car_quick_todos_prompt, Icons.Rounded.Checklist),
    Triple(R.string.car_quick_note, R.string.car_quick_note_prompt, Icons.Rounded.Mic),
    Triple(R.string.car_quick_tasks, R.string.car_quick_tasks_prompt, Icons.Rounded.Schedule),
)

@Composable
internal fun CarQuickCommands(onCommand: (String) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = when {
            maxWidth >= 840.dp -> 4
            maxWidth >= 420.dp -> 2
            else -> 1
        }
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            carCommands.chunked(columns).forEach { commands ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    commands.forEach { (title, prompt, icon) ->
                        val text = stringResource(prompt)
                        Surface(
                            onClick = { onCommand(text) },
                            modifier = Modifier.weight(1f).heightIn(min = 80.dp),
                            shape = RoundedCornerShape(18.dp),
                            color = LocalHappyClawTokens.current.elevated,
                            border = BorderStroke(1.dp, LocalHappyClawTokens.current.border),
                        ) {
                            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Icon(icon, null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.primary)
                                Text(stringResource(title), style = MaterialTheme.typography.titleLarge,
                                    color = LocalHappyClawTokens.current.textPrimary)
                            }
                        }
                    }
                }
            }
        }
    }
}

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

internal class ComposerDraftState(initialDraft: String) {
    private var lastObservedDraft = initialDraft
    var value by mutableStateOf(atEnd(initialDraft))
        private set

    fun edit(next: TextFieldValue, publish: (String) -> Unit) {
        val textChanged = next.text != value.text
        value = next
        if (textChanged) publish(next.text)
    }

    fun observeDraft(draft: String, currentDraft: () -> String? = { null }) {
        val changed = draft != lastObservedDraft
        lastObservedDraft = draft
        if (draft == value.text) return

        // StateFlow can skip a local edit followed by a send clear back to the same draft.
        // The synchronous store distinguishes that clear from a stale frame or partial echo.
        val shouldApply = currentDraft()?.let { it == draft } ?: changed
        if (shouldApply) value = atEnd(draft)
    }

    private fun atEnd(text: String) = TextFieldValue(text, TextRange(text.length))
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
    val editor = remember(store, target, store.generation) { ComposerDraftState(chat.draft) }
    SideEffect { editor.observeDraft(chat.draft) { store.currentDraft(target) } }
    val hasDraft = editor.value.text.isNotBlank() || chat.images.isNotEmpty()
    val stopping = chat.streaming
    val canSendNow = hasTarget && canSend && hasDraft
    val style = FloatingSurface.Composer.style(tokens, LocalCarLiteRender.current)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = tokens.elevated,
        tonalElevation = 0.dp,
        shadowElevation = style.shadowElevation,
        border = style.border,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // In narrow Jituo split-screen windows, place secondary controls on a bottom row
            // (inspired by Alma's ComposerBarLayout) so the text field always retains full width.
            val cockpit = LocalCockpitPanes.current?.plan
            val minimal = cockpit?.height?.hideBanners == true
            // A lateral cutout can consume the last few dp of the 520dp split budget.
            val inlineMinimum = when {
                minimal -> 400.dp
                cockpit?.compactSessionRows == true -> 480.dp
                else -> 520.dp
            }
            val stackedCarActions = carMode && (maxWidth < inlineMinimum ||
                (!minimal && LocalShellWidth.current == ShellWidth.Compact))
            val dictate = if (carMode) rememberCarDictation(store, target) { inputFocus.requestFocus(); keyboard?.show() } else null
            val actionLabel = stringResource(if (stopping) R.string.stop else R.string.send)
            val actionEnabled = stopping || canSendNow
            val action = { haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove); if (stopping) stop() else send() }
            // The composer is measured before the weighted timeline. Leave space for messages
            // even when a multiline draft sits above a second row of controls.
            val shortEditor = compactHeight && maxHeight < 200.dp && (stackedCarActions || (stopping && followUpsSupported))
            val editorModifier = Modifier.testTag("composer.input")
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
                            isComposing = editor.value.composition != null,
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
            Column(Modifier.padding(horizontal = 8.dp, vertical = if (shortEditor) 2.dp else 8.dp).animateSizeIfEnabled(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (chat.images.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState())) {
                        chat.images.forEachIndexed { index, image ->
                            InputChip(true, { removeImage(image.id) }, modifier = Modifier.testTag("composer.removeImage.$index"),
                                label = { Text("${stringResource(R.string.attach_image)} ${index + 1}") },
                                trailingIcon = { Icon(Icons.Rounded.Close, stringResource(R.string.remove_image), Modifier.size(16.dp)) })
                        }
                    }
                    val reverseComposerSlots = carMode && !stackedCarActions &&
                        LocalCockpitHandedness.current == io.happyclaw.domain.CockpitHandedness.PassengerRight
                    val hasLeadingComposerSlot = (!carMode) || (!stackedCarActions && dictate != null)
                    CockpitThreeSlotRow(
                        reverseSlots = reverseComposerSlots,
                        modifier = Modifier.fillMaxWidth(),
                        spacing = 4.dp,
                        leading = if (!hasLeadingComposerSlot) null else ({
                            if (!carMode) {
                                ActionIcon(Icons.Rounded.AddPhotoAlternate, stringResource(R.string.attach_image), enabled = hasTarget && chat.images.size < AttachmentLimits.IMAGE_COUNT, onClick = attach)
                            } else if (!stackedCarActions && dictate != null) {
                                Button(onClick = dictate, enabled = hasTarget,
                                    modifier = Modifier.testTag("composer.voice").heightIn(min = 56.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp)) {
                                    Text(stringResource(R.string.car_voice_input), maxLines = 1)
                                }
                            }
                        }),
                        center = {
                            BasicTextField(
                                value = editor.value,
                                onValueChange = { next -> editor.edit(next, draft) },
                                modifier = Modifier.fillMaxWidth().then(editorModifier),
                                textStyle = MaterialTheme.typography.bodyLarge.copy(color = tokens.textPrimary),
                                cursorBrush = SolidColor(tokens.accent),
                                maxLines = if (compactHeight) 3 else 6,
                                decorationBox = { inner -> Box { if (editor.value.text.isEmpty()) Text(if (carMode) inputLabel else stringResource(R.string.composer_hint), maxLines = 1, style = MaterialTheme.typography.bodyLarge, color = tokens.textMuted); inner() } },
                            )
                        },
                        trailing = if (stackedCarActions) null else ({
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (carMode) ActionIcon(Icons.Rounded.AddPhotoAlternate, stringResource(R.string.attach_image),
                                    enabled = hasTarget && chat.images.size < AttachmentLimits.IMAGE_COUNT,
                                    modifier = Modifier.testTag("composer.attach"), onClick = attach)
                                if (carMode && imeOpen) {
                                    ActionIcon(Icons.Rounded.KeyboardHide, stringResource(R.string.hide_keyboard), modifier = Modifier.testTag("composer.hideKeyboard").size(48.dp)) {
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
                                    Button(onClick = action, enabled = actionEnabled, modifier = Modifier.testTag("composer.action").heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 16.dp)) { Text(actionLabel) }
                                } else {
                                    FilledIconButton(onClick = action, enabled = actionEnabled, modifier = Modifier.testTag("composer.action").size(44.dp), shape = CircleShape) {
                                        Icon(if (stopping) Icons.Rounded.Stop else Icons.Rounded.ArrowUpward, actionLabel)
                                    }
                                }
                            }
                        }),
                    )
                }
                if (stackedCarActions) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (dictate != null) {
                            Button(
                                onClick = dictate,
                                enabled = hasTarget,
                                modifier = Modifier.testTag("composer.voice").weight(1f).heightIn(min = 56.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp),
                            ) { Text(stringResource(R.string.car_voice_input), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        }
                        ActionIcon(Icons.Rounded.AddPhotoAlternate, stringResource(R.string.attach_image),
                            enabled = hasTarget && chat.images.size < AttachmentLimits.IMAGE_COUNT,
                            modifier = Modifier.testTag("composer.attach"), onClick = attach)
                        if (imeOpen) {
                            ActionIcon(Icons.Rounded.KeyboardHide, stringResource(R.string.hide_keyboard), modifier = Modifier.testTag("composer.hideKeyboard").size(48.dp)) {
                                focusManager.clearFocus()
                                keyboard?.hide()
                            }
                        }
                        if (chat.streaming && hasDraft) FilledTonalIconButton(onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove); send()
                        }, enabled = hasTarget && canSend, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Rounded.ArrowUpward, stringResource(if (chat.mode == FollowUpMode.queue) R.string.queue else R.string.steer), Modifier.size(18.dp))
                        }
                        Button(onClick = action, enabled = actionEnabled, modifier = Modifier.testTag("composer.action").heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 16.dp)) { Text(actionLabel) }
                    }
                }
                if (chat.streaming && followUpsSupported && !(minimal && stackedCarActions)) {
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
                                                vertical = if (minimal) 4.dp else if (carMode) 10.dp else 6.dp,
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
