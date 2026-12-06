package io.happyclaw.android

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import io.happyclaw.kit.*
import kotlinx.coroutines.*

@Composable
internal fun WorkflowContent(tab: io.happyclaw.domain.AppTab, state: AppState, model: AppViewModel, select: (String, String) -> Unit) {
    val workflows = model.workflows
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Text(stringResource(tab.label()), style = MaterialTheme.typography.headlineLarge)
        if (state.isDemo) Text(stringResource(R.string.demo_mode), color = MaterialTheme.colorScheme.primary)
        if (state.offline) Text(stringResource(R.string.offline_retry))
        state.workflow.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (state.workflow.busy.isNotEmpty() || state.loadingTabs.isNotEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
        when (tab) {
            io.happyclaw.domain.AppTab.chat -> ChatScreen(state, workflows, select)
            io.happyclaw.domain.AppTab.workspaces -> WorkspacesScreen(state, workflows, select)
            io.happyclaw.domain.AppTab.agents -> if (ServerCapability.agentProfiles in state.workflow.unsupported) Text(stringResource(R.string.server_unsupported)) else AgentsScreen(state)
            io.happyclaw.domain.AppTab.automations -> AutomationsScreen(state, workflows)
            else -> Unit
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ColumnScope.ChatScreen(state: AppState, store: WorkflowStore, select: (String, String) -> Unit) {
    val chat = state.activeChat()
    val key = state.composerKey()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var inspector by remember { mutableStateOf(false) }
    var models by remember { mutableStateOf(false) }
    var pickError by remember { mutableStateOf(false) }
    // Capture target before asynchronous picker/codec work, so attachments never leak into another session.
    var imageTarget by remember { mutableStateOf<Triple<String?, WorkflowStore, Long>?>(null) }
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) { uris ->
        val target = imageTarget
        if (target != null) scope.launch {
            uris.forEach { uri ->
                try {
                    val image = withContext(Dispatchers.IO) { context.contentResolver.openInputStream(uri)?.use { ChatImageCodec.encode(it.readBytes()) } }
                    if (image == null) pickError = true
                    else if (target.second.generation == target.third) target.second.addImage(image, target.first)
                } catch (e: CancellationException) { throw e } catch (_: Exception) { pickError = true }
            }
        }
    }
    var sessions by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = { sessions = true }) { Text(state.data.sessionsByWorkspace[state.data.selectedWorkspaceJid]?.find { it.id == state.data.selectedSessionId }?.name ?: stringResource(R.string.choose_session)) }
        TextButton(onClick = { inspector = true }) { Text(stringResource(R.string.inspector)) }
    }
    if (sessions) ModalBottomSheet(onDismissRequest = { sessions = false }) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 500.dp)) {
            state.data.workspaces.forEach { ws ->
                item { Text(ws.name, Modifier.padding(12.dp), style = MaterialTheme.typography.titleMedium) }
                items(state.data.sessionsByWorkspace[ws.jid].orEmpty(), key = { "${ws.jid}:${it.id}" }) { sid ->
                    TextButton(onClick = { select(ws.jid, sid.id); sessions = false }) { Text(sid.name.ifBlank { stringResource(R.string.new_session) }) }
                }
            }
        }
    }
    if (inspector) ModalBottomSheet(onDismissRequest = { inspector = false }) {
        Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.inspector), style = MaterialTheme.typography.titleLarge)
            Text(key.orEmpty())
            if (chat.context != null && ServerCapability.contextUsage !in state.workflow.unsupported) Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CircularProgressIndicator(progress = { ((chat.context?.percentage ?: 0.0) / 100).toFloat().coerceIn(0f, 1f) }, modifier = Modifier.size(44.dp))
                Text(stringResource(R.string.context_usage, chat.context?.usedTokens ?: 0, chat.context?.contextWindow ?: 0, chat.context?.percentage ?: 0.0))
            }
            Text(state.data.workspaces.find { it.jid == state.data.selectedWorkspaceJid }?.let { "${it.agentProfileName.orEmpty()} · ${it.executionMode.orEmpty()} · ${it.folder}" }.orEmpty())
            if (chat.model != null && ServerCapability.modelSelection !in state.workflow.unsupported && ServerCapability.modelOptions !in state.workflow.unsupported) {
                TextButton(onClick = { inspector = false; models = true }) { Text(localizedModelLabel(chat.model.triggerLabel)) }
            } else if (ServerCapability.modelSelection in state.workflow.unsupported || ServerCapability.modelOptions in state.workflow.unsupported) Text(stringResource(R.string.server_unsupported))
        }
    }
    if (models && ServerCapability.modelSelection !in state.workflow.unsupported && ServerCapability.modelOptions !in state.workflow.unsupported) ModelPicker(chat, state.data.favoriteModelKeys, state.workflow.busy.any { it.startsWith("model:") }, store, { models = false })
    val listState = rememberLazyListState()
    val nearBottom by remember { derivedStateOf { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index?.let { it >= listState.layoutInfo.totalItemsCount - 3 } ?: true } }
    LaunchedEffect(key) { if (chat.messages.isNotEmpty()) listState.scrollToItem((chat.messages.size - 1).coerceAtLeast(0)) }
    LaunchedEffect(chat.messages.size, chat.partial) { if (nearBottom && listState.layoutInfo.totalItemsCount > 0) listState.animateScrollToItem(listState.layoutInfo.totalItemsCount - 1) }
    LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
        if (chat.hasMore) item { TextButton(onClick = { store.loadSession(older = true) }, enabled = !chat.loading) { Text(stringResource(R.string.load_older)) } }
        if (chat.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        items(chat.messages.filterNot { it.isHiddenFollowUpInTimeline }, key = { it.id }) { message -> MessageCard(message, state, store) }
        if (chat.streaming || chat.partial.isNotEmpty()) item {
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(localizedPhase(chat.phase), style = MaterialTheme.typography.labelMedium)
                    Steps(chat.steps) { store.send(it) }
                    SelectionContainer { ChatMarkdown(chat.partial) }
                }
            }
        }
        chat.error?.let { error -> item { Text(error, color = MaterialTheme.colorScheme.error) } }
    }
    if (chat.followUps.isNotEmpty() && ServerCapability.followUps !in state.workflow.unsupported) {
        LazyColumn(Modifier.heightIn(max = 140.dp)) {
            items(chat.followUps, key = { it.id }) { item -> FollowUpRow(item, store, item.id.let { "follow:$it" in state.workflow.busy }) }
        }
    }
    // Insets belong to the entire composer so its action row is measured above the IME.
    Column(Modifier.fillMaxWidth().imePadding()) {
        if (pickError) Text(stringResource(R.string.image_failed), color = MaterialTheme.colorScheme.error)
        Autocomplete(chat.draft, state) { store.draft(it) }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            chat.images.forEach { image -> TextButton(onClick = { store.removeImage(image.id) }) { Text(stringResource(R.string.remove_image)) } }
        }
        OutlinedTextField(chat.draft, store::draft, Modifier.fillMaxWidth().heightIn(max = 160.dp), label = { Text(stringResource(R.string.composer_hint)) }, maxLines = 5)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { imageTarget = Triple(key, store, store.generation); photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }, enabled = key != null && chat.images.size < 10) { Text(stringResource(R.string.attach_image)) }
            if (chat.streaming) {
                if (ServerCapability.followUps !in state.workflow.unsupported) TextButton(onClick = { store.mode(if (chat.mode == FollowUpMode.queue) FollowUpMode.steer else FollowUpMode.queue) }) { Text(stringResource(if (chat.mode == FollowUpMode.queue) R.string.queue else R.string.steer)) }
                TextButton(onClick = { store.stop() }) { Text(stringResource(R.string.stop)) }
            }
            Button(onClick = { store.send() }, enabled = (!chat.sending || state.isDemo && chat.streaming) && !state.offline && (chat.draft.isNotBlank() || chat.images.isNotEmpty())) { Text(stringResource(R.string.send)) }
        }
    }
    state.workflow.original?.let { bytes ->
        Dialog(onDismissRequest = store::dismissOriginal) {
            Surface { Column(Modifier.padding(12.dp)) {
                val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, bytes) {
                    value = withContext(Dispatchers.Default) { ChatImageCodec.preview(bytes) }
                }
                bitmap?.let { Image(it, stringResource(R.string.original_image), Modifier.fillMaxWidth().heightIn(max = 600.dp)) }
                TextButton(onClick = store::dismissOriginal) { Text(stringResource(R.string.dismiss)) }
            } }
        }
    }
}

@Composable
private fun MessageCard(message: ChatMessage, state: AppState, store: WorkflowStore) {
    var details by remember(message.id) { mutableStateOf(false) }
    val traceKey = "${message.chatJid}:${message.turnId}"
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = if (message.isFromMe) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(message.senderName, style = MaterialTheme.typography.labelLarge)
            SelectionContainer { ChatMarkdown(message.content) }
            message.attachments.orEmpty().forEachIndexed { index, attachment ->
                val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, attachment.id) {
                    value = withContext(Dispatchers.Default) { attachment.decodedData?.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }
                }
                bitmap?.let { Image(it, attachment.name ?: stringResource(R.string.original_image), Modifier.heightIn(max = 240.dp).fillMaxWidth().clickable { store.original(message, index) }) }
            }
            if (!message.steps.isNullOrEmpty() || message.hasTrace == true || message.turnId != null) {
                TextButton(onClick = { details = !details; if (details && message.turnId != null) store.trace(message) }) { Text(stringResource(R.string.trace)) }
                if (details) {
                    val steps = state.workflow.traces[traceKey]?.resolvedSteps ?: message.steps.orEmpty()
                    Steps(steps) { store.send(it) }
                    if (ServerCapability.turnTraces in state.workflow.unsupported) Text(stringResource(R.string.server_unsupported))
                    if (traceKey in state.workflow.loadingTraces) LinearProgressIndicator()
                    if (traceKey in state.workflow.traceErrors && ServerCapability.turnTraces !in state.workflow.unsupported) TextButton(onClick = { store.trace(message, true) }) { Text(stringResource(R.string.trace_retry)) }
                }
            }
            message.workflowRuns.orEmpty().forEach { run -> Text("${run.workflowName.orEmpty()} · ${run.summary} · ${run.status}") }
        }
    }
}

@Composable
private fun Steps(steps: List<StreamingStep>, answer: (String) -> Unit) {
    steps.forEach { step ->
        var expanded by remember(step.id) { mutableStateOf(step.questions?.isNotEmpty() == true) }
        TextButton(onClick = { expanded = !expanded }) { Text("${step.title ?: step.toolName ?: stringResource(when (step.kind) { StepKind.thinking -> R.string.step_thinking; StepKind.tool -> R.string.step_tool; StepKind.task -> R.string.step_task; StepKind.text -> R.string.step_progress })} · ${stringResource(when (step.status) { StepStatus.running -> R.string.status_running; StepStatus.done -> R.string.status_completed; StepStatus.error -> R.string.status_failed })}") }
        if (expanded) {
            SelectionContainer { Text(listOfNotNull(step.text, step.summary, step.resultPreview).joinToString("\n")) }

        }
    }
    val questions = steps.flatMap { it.questions.orEmpty() }
    if (questions.isNotEmpty()) ApprovalQuestions(questions, answer)

}

@Composable
private fun ApprovalQuestions(questions: List<StepQuestion>, answer: (String) -> Unit) {
    var picks by rememberSaveable(questions) { mutableStateOf(mapOf<Int, Set<Int>>()) }
    var custom by rememberSaveable(questions) { mutableStateOf(mapOf<Int, String>()) }
    questions.forEachIndexed { index, question ->
        Text(question.question, style = MaterialTheme.typography.titleSmall)
        question.options.forEachIndexed { optionIndex, option ->
            Row(Modifier.fillMaxWidth().clickable {
                val current = picks[index].orEmpty()
                picks = picks + (index to if (question.multiSelect) if (optionIndex in current) current - optionIndex else current + optionIndex else setOf(optionIndex))
                if (!question.multiSelect) custom = custom + (index to "")
            }) {
                Checkbox(optionIndex in picks[index].orEmpty(), onCheckedChange = null)
                Column {
                    Text(option)
                    question.descriptions.getOrNull(optionIndex)?.takeIf { it.isNotEmpty() }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
        OutlinedTextField(custom[index].orEmpty(), {
            custom = custom + (index to it)
            if (!question.multiSelect && it.isNotBlank()) picks = picks + (index to emptySet())
        }, label = { Text(stringResource(R.string.custom_answer)) })
    }
    TextButton(onClick = { answer(formatApprovalAnswers(questions, picks, custom)) }, enabled = questions.indices.all { picks[it].orEmpty().isNotEmpty() || custom[it].orEmpty().isNotBlank() }) { Text(stringResource(R.string.submit_answer)) }
}

@Composable
private fun FollowUpRow(item: QueuedFollowUp, store: WorkflowStore, busy: Boolean) {
    var menu by remember { mutableStateOf(false) }
    var edit by rememberSaveable { mutableStateOf(false) }
    var text by rememberSaveable(item.id, item.content) { mutableStateOf(item.content) }
    Row(Modifier.fillMaxWidth()) {
        Text(item.content, Modifier.weight(1f), maxLines = 2)
        Box {
            TextButton(onClick = { menu = true }, enabled = !busy) { Text(stringResource(R.string.queue_actions)) }
            DropdownMenu(menu, { menu = false }) {
                listOf(FollowUpQueueAction.steer to R.string.steer, FollowUpQueueAction.interruptAndRun to R.string.interrupt_run, FollowUpQueueAction.moveUp to R.string.move_up, FollowUpQueueAction.moveDown to R.string.move_down, FollowUpQueueAction.edit to R.string.edit, FollowUpQueueAction.cancel to R.string.cancel).forEach { (action, label) ->
                    DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = { menu = false; if (action == FollowUpQueueAction.edit) edit = true else store.followUp(item.id, action) })
                }
            }
        }
    }
    if (edit) AlertDialog(onDismissRequest = { edit = false }, title = { Text(stringResource(R.string.edit)) }, text = { OutlinedTextField(text, { text = it }) }, confirmButton = { TextButton(onClick = { store.followUp(item.id, FollowUpQueueAction.edit, text); edit = false }, enabled = text.isNotBlank()) { Text(stringResource(R.string.save)) } })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelPicker(chat: ChatSessionState, favorites: List<String>, busy: Boolean, store: WorkflowStore, dismiss: () -> Unit) {
    var search by rememberSaveable { mutableStateOf("") }
    var connection by remember { mutableStateOf<String?>(null) }
    ModalBottomSheet(onDismissRequest = dismiss) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 550.dp), contentPadding = PaddingValues(16.dp)) {
            item { Text(stringResource(R.string.model_picker), style = MaterialTheme.typography.titleLarge) }
            item { TextButton(onClick = { store.setModel(null, null, null) }, enabled = !busy) { Text(stringResource(R.string.reset_model)) } }
            val model = chat.model
            item { OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.search_models)) }) }
            item {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    FilterChip(connection == null, { connection = null }, label = { Text(stringResource(R.string.all_connections)) })
                    model?.connections.orEmpty().forEach { c -> FilterChip(connection == c.id, { connection = c.id }, label = { Text(c.name) }) }
                }
            }
            if (model?.defaultConnectionMissing == true) item { Text(stringResource(R.string.default_connection_missing)) }
            items(model?.options.orEmpty().filter { (connection == null || it.modelConfigId == connection) && (it.displayName.contains(search, true) || it.model.contains(search, true) || it.provider.orEmpty().contains(search, true)) }.sortedBy { favorites.indexOf(favoriteModelKey(it)).takeIf { i -> i >= 0 } ?: Int.MAX_VALUE }, key = { it.id }) { option ->
                Column {
                    TextButton(onClick = { store.setModel(option.modelConfigId, option.model.takeIf { it.isNotEmpty() }, option.defaultEffort) }, enabled = !busy && option.usable && !option.needsReauth) {
                        Text("${option.provider.orEmpty()} · ${localizedModelLabel(option.displayName)} ${option.formattedContextWindow.orEmpty()}${if (model?.activeOption?.id == option.id) " ✓" else ""}")
                    }
                    TextButton(onClick = { store.toggleFavorite(option) }) { Text(stringResource(if (favoriteModelKey(option) in favorites) R.string.unfavorite_model else R.string.favorite_model)) }
                    if (option.needsReauth || !option.usable) Text(stringResource(R.string.model_unavailable))
                    if (model?.activeOption?.id == option.id) Row(Modifier.horizontalScroll(rememberScrollState())) {
                        option.efforts.forEach { effort -> TextButton(onClick = { store.setModel(option.modelConfigId, option.model.takeIf { it.isNotEmpty() }, effort) }, enabled = !busy) { Text(if (model.effectiveEffort == effort) "$effort ✓" else effort) } }
                    }
                }
            }
        }
    }
}

@Composable
private fun Autocomplete(text: String, state: AppState, apply: (String) -> Unit) {
    val trigger = composerTrigger(text) ?: return
    val options = if (trigger.slash) (listOf("/clear" to "/clear", "/fresh" to "/fresh ") + state.workflow.skills.filter { it.enabled }.map { "/${it.name}" to "/${it.name} " }).filter { it.first.contains(trigger.query, true) }
    else state.workflow.files[state.data.selectedWorkspaceJid].orEmpty().filter { !it.isDirectory && (it.name.contains(trigger.query, true) || it.path.contains(trigger.query, true)) }.map { it.name to "@\"${it.path}\" " }
    if (options.isNotEmpty()) LazyColumn(Modifier.heightIn(max = 130.dp).fillMaxWidth()) {
        items(options.distinctBy { it.second }.take(8), key = { it.second }) { (label, replacement) -> TextButton(onClick = { apply(text.take(trigger.start) + replacement) }) { Text(label) } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkspacesScreen(state: AppState, store: WorkflowStore, select: (String, String) -> Unit) {
    var search by rememberSaveable { mutableStateOf("") }
    var creating by rememberSaveable { mutableStateOf<String?>(null) }
    var name by rememberSaveable { mutableStateOf("") }
    var files by remember { mutableStateOf<Pair<String, String>?>(null) }
    OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.search_workspaces)) })
    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
        state.data.workspaces.filter { it.name.contains(search, true) || state.data.sessionsByWorkspace[it.jid].orEmpty().any { s -> s.name.contains(search, true) } }.forEach { ws ->
            item(key = ws.jid) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(ws.name, style = MaterialTheme.typography.titleLarge)
                        Text("${ws.agentProfileName.orEmpty()} · ${ws.executionMode.orEmpty()} · ${ws.folder}")
                        Row {
                            TextButton(onClick = { store.pin(ws) }) { Text(stringResource(if (ws.isPinned) R.string.unpin else R.string.pin)) }
                            TextButton(onClick = { creating = ws.jid; name = "" }, enabled = ws.readOnly != true) { Text(stringResource(R.string.new_session)) }
                            state.data.sessionsByWorkspace[ws.jid]?.firstOrNull()?.let { sid -> TextButton(onClick = { files = ws.jid to sid.id; store.files(ws.jid, sid.id) }) { Text(stringResource(R.string.files)) } }
                        }
                    }
                }
            }
            items(state.data.sessionsByWorkspace[ws.jid].orEmpty().filter { ws.name.contains(search, true) || it.name.contains(search, true) }, key = { "${ws.jid}:${it.id}" }) { sid ->
                val preview = remember(sid.lastMessagePreview) { plainTextPreview(sid.lastMessagePreview.orEmpty()) }
                ListItem(
                    modifier = Modifier.fillMaxWidth().clickable { select(ws.jid, sid.id) },
                    headlineContent = { Text(sid.name.ifBlank { stringResource(R.string.new_session) }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    supportingContent = { if (preview.isNotBlank()) Text(preview, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingContent = { TextButton(onClick = { store.pin(ws.jid, sid) }) { Text(stringResource(if (sid.isPinned) R.string.unpin else R.string.pin)) } },
                )
            }
        }
    }
    creating?.let { ws -> AlertDialog(onDismissRequest = { creating = null }, title = { Text(stringResource(R.string.new_session)) }, text = { OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.name)) }) }, confirmButton = { TextButton(onClick = { store.createSession(ws, name); creating = null }) { Text(stringResource(R.string.create)) } }, dismissButton = { TextButton(onClick = { creating = null }) { Text(stringResource(R.string.cancel)) } }) }
    files?.let { (ws, sid) -> ModalBottomSheet(onDismissRequest = { files = null }) { FilesBrowser(ws, sid, state, store) } }
}

@Composable
private fun FilesBrowser(ws: String, sid: String, state: AppState, store: WorkflowStore) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf(false) }
    val generation = remember { store.generation }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) scope.launch {
        try {
            val result = withContext(Dispatchers.IO) {
                val name = context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: uri.lastPathSegment ?: "file"
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("read")
                Triple(name, bytes, context.contentResolver.getType(uri) ?: "application/octet-stream")
            }
            if (generation == store.generation) store.upload(ws, sid, result.first, result.second, result.third)
        } catch (e: CancellationException) { throw e } catch (_: Exception) { failed = true }
    } }
    Column(Modifier.padding(16.dp)) {
        Text(stringResource(R.string.files), style = MaterialTheme.typography.titleLarge)
        val path = state.workflow.filePaths[ws].orEmpty()
        Text(path.ifEmpty { "/" })
        Row {
            TextButton(onClick = { store.files(ws, sid, path.substringBeforeLast('/', "")) }, enabled = path.isNotEmpty()) { Text(stringResource(R.string.parent_folder)) }
            TextButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = "upload:$ws" !in state.workflow.busy) { Text(stringResource(R.string.upload)) }
        }
        if (failed) Text(stringResource(R.string.file_failed), color = MaterialTheme.colorScheme.error)
        LazyColumn(Modifier.heightIn(max = 450.dp)) {
            items(state.workflow.files[ws].orEmpty(), key = { it.path }) { file ->
                TextButton(onClick = { if (file.isDirectory) store.files(ws, sid, file.path) }) {
                    Text("${if (file.isDirectory) "▸ " else ""}${file.name} ${file.size?.toString().orEmpty()}")
                }
            }
        }
    }
}

@Composable
private fun AgentsScreen(state: AppState) {
    var search by rememberSaveable { mutableStateOf("") }
    var selected by remember { mutableStateOf<AgentProfile?>(null) }
    val profile = selected
    if (profile != null) {
        TextButton(onClick = { selected = null }) { Text(stringResource(R.string.back)) }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text("${profile.avatarEmoji.orEmpty()} ${profile.name}", style = MaterialTheme.typography.titleLarge); Text("${profile.modelSummary.orEmpty()} · ${profile.workspaceCount}"); Text(profile.tags.joinToString(" · ")) }
            listOf(R.string.identity_prompt to profile.identityPrompt, R.string.soul_prompt to profile.soulPrompt, R.string.agents_prompt to profile.agentsPrompt, R.string.tools_prompt to profile.toolsPrompt).forEach { (title, content) ->
                item { Text(stringResource(title), style = MaterialTheme.typography.titleMedium); SelectionContainer { ChatMarkdown(content?.takeIf { it.isNotEmpty() } ?: stringResource(R.string.inherited_prompt)) } }
            }
        }
    } else {
        OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.search_agents)) })
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
            val profiles = state.data.agents.filter { it.name.contains(search, true) || it.identityPrompt.orEmpty().contains(search, true) || it.modelSummary.orEmpty().contains(search, true) }
            if (profiles.isEmpty()) item { Text(stringResource(R.string.no_agents)) }
            items(profiles, key = { it.id }) { p -> OutlinedCard(onClick = { selected = p }, Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
                Text("${p.avatarEmoji.orEmpty()} ${p.name}", style = MaterialTheme.typography.titleMedium)
                if (p.isBuiltIn) Text(stringResource(R.string.builtin_agent))
                Text(p.identityPrompt.orEmpty(), maxLines = 2); Text("${p.modelSummary.orEmpty()} · ${p.workspaceCount}")
            } } }
        }
    }
}

@Composable
private fun AutomationsScreen(state: AppState, store: WorkflowStore) {
    var search by rememberSaveable { mutableStateOf("") }
    var workItems by rememberSaveable { mutableStateOf(false) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    val editing = state.data.automations.firstOrNull { it.id == editingId }
    var create by rememberSaveable { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<AutomationItem?>(null) }
    Row {
        FilterChip(!workItems, { workItems = false }, label = { Text(stringResource(R.string.scheduled)) })
        FilterChip(workItems, { workItems = true }, label = { Text(stringResource(R.string.work_items)) })
        if (ServerCapability.automations !in state.workflow.unsupported) TextButton(onClick = { create = true }, enabled = state.data.workspaces.isNotEmpty()) { Text(stringResource(R.string.create)) }
    }
    OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.search)) })
    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
        if ((workItems && ServerCapability.workItems in state.workflow.unsupported) || (!workItems && ServerCapability.automations in state.workflow.unsupported)) {
            item { Text(stringResource(R.string.server_unsupported)) }
        } else if (workItems) {
            items(state.workflow.workItems.filter { it.title.contains(search, true) || it.summary.orEmpty().contains(search, true) || it.workspaceName.orEmpty().contains(search, true) }, key = { it.id }) { item -> Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) { Text(item.title, style = MaterialTheme.typography.titleMedium); Text(if (item.status == "waiting_human") stringResource(R.string.waiting_human) else workflowStatus(item.status)); Text(item.summary.orEmpty()); Text("${item.workspaceName.orEmpty()} · ${item.updatedAt.orEmpty()}") } } }
        } else {
            items(state.data.automations.filter { it.name.contains(search, true) || it.prompt.orEmpty().contains(search, true) }, key = { it.id }) { item -> Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
                Row { Text(item.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium); Switch(item.isActive, { store.toggle(item) }, enabled = "automation:${item.id}" !in state.workflow.busy) }
                var expanded by rememberSaveable(item.id, item.prompt) { mutableStateOf(false) }
                var canExpand by remember(item.prompt) { mutableStateOf(false) }
                Text(item.prompt.orEmpty(), maxLines = if (expanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis, onTextLayout = { if (!expanded) canExpand = it.hasVisualOverflow })
                if (expanded || canExpand) TextButton(onClick = { expanded = !expanded }) { Text(stringResource(if (expanded) R.string.collapse_prompt else R.string.expand_prompt)) }
                Text(stringResource(R.string.automation_schedule, scheduleSummary(item.schedule)), style = MaterialTheme.typography.bodySmall)
                item.nextRunAt?.takeIf { it.isNotBlank() }?.let { next ->
                    Text(stringResource(R.string.automation_next_run, localAutomationTime(next)), style = MaterialTheme.typography.bodySmall)
                }
                if (item.silentWhenIdle) Text(stringResource(R.string.silent_mode))
                Row {
                    TextButton(onClick = { store.run(item) }, enabled = "automation:${item.id}" !in state.workflow.busy) { Text(stringResource(R.string.run_now)) }
                    TextButton(onClick = { editingId = item.id }) { Text(stringResource(R.string.edit)) }
                    TextButton(onClick = { deleting = item }) { Text(stringResource(R.string.delete)) }
                }
            } } }
        }
    }
    if (create || editing != null) AutomationEditor(editing, state, store) { create = false; editingId = null }
    deleting?.let { item -> AlertDialog(onDismissRequest = { deleting = null }, title = { Text(stringResource(R.string.delete_automation)) }, text = { Text(item.name) }, confirmButton = { TextButton(onClick = { store.delete(item); deleting = null }) { Text(stringResource(R.string.delete)) } }, dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } }) }
}

@Composable
private fun AutomationEditor(item: AutomationItem?, state: AppState, store: WorkflowStore, dismiss: () -> Unit) {
    var name by rememberSaveable { mutableStateOf(item?.name.orEmpty()) }
    var prompt by rememberSaveable { mutableStateOf(item?.prompt.orEmpty()) }
    var kind by rememberSaveable { mutableStateOf(item?.schedule?.kind ?: "cron") }
    var value by rememberSaveable { mutableStateOf(item?.schedule?.let { it.cronExpr ?: it.intervalMs?.div(60000)?.toString() ?: it.runAt }.orEmpty()) }
    var timezone by rememberSaveable { mutableStateOf(item?.schedule?.timezone ?: java.util.TimeZone.getDefault().id) }
    var ws by rememberSaveable { mutableStateOf(item?.workspaceJid ?: state.data.selectedWorkspaceJid ?: state.data.workspaces.firstOrNull()?.jid.orEmpty()) }
    var silent by rememberSaveable { mutableStateOf(item?.silentWhenIdle ?: false) }
    var submitted by rememberSaveable { mutableStateOf(false) }
    val busy = "automation:save" in state.workflow.busy
    LaunchedEffect(busy, submitted) { if (submitted && !busy && state.workflow.error == null) dismiss() }
    val validValue = when (kind) { "interval" -> value.toLongOrNull()?.let { it in 1..Int.MAX_VALUE / 60000 } == true; "once" -> runCatching { java.time.Instant.parse(value) }.isSuccess; else -> value.trim().split(Regex("\\s+")).size in 5..6 }
    Dialog(onDismissRequest = { if (!busy) dismiss() }) {
        Surface(shape = MaterialTheme.shapes.large) { Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(if (item == null) R.string.create_automation else R.string.edit), style = MaterialTheme.typography.titleLarge)
            OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.name)) })
            OutlinedTextField(prompt, { prompt = it }, label = { Text(stringResource(R.string.prompt)) }, maxLines = 4)
            if (item == null) state.data.workspaces.forEach { workspace -> FilterChip(ws == workspace.jid, { ws = workspace.jid }, label = { Text(workspace.name) }) }
            Row { listOf("cron", "interval", "once").forEach { option -> FilterChip(kind == option, { kind = option; value = "" }, label = { Text(stringResource(when (option) { "cron" -> R.string.schedule_cron; "interval" -> R.string.schedule_interval_default; else -> R.string.schedule_once })) }) } }
            OutlinedTextField(value, { value = it }, label = { Text(stringResource(when (kind) { "interval" -> R.string.interval_minutes; "once" -> R.string.run_at; else -> R.string.cron_expression })) })
            if (kind == "cron") OutlinedTextField(timezone, { timezone = it }, label = { Text(stringResource(R.string.timezone)) })
            Row { Checkbox(silent, { silent = it }); Text(stringResource(R.string.silent_mode)) }
            state.workflow.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Row {
                TextButton(onClick = dismiss, enabled = !busy) { Text(stringResource(R.string.cancel)) }
                Button(onClick = {
                    val schedule = AutomationSchedule(kind, cronExpr = value.takeIf { kind == "cron" }, intervalMs = value.toLongOrNull()?.times(60000)?.toInt()?.takeIf { kind == "interval" }, runAt = value.takeIf { kind == "once" }, timezone = timezone.takeIf { kind == "cron" })
                    store.save((item ?: AutomationItem("", name)).copy(name = name.trim(), prompt = prompt, schedule = schedule, workspaceJid = ws, silentWhenIdle = silent), item == null); submitted = true
                }, enabled = !busy && name.isNotBlank() && prompt.isNotBlank() && validValue && ws.isNotBlank()) { Text(stringResource(R.string.save)) }
            }
        } }
    }
}

@Composable
private fun workflowStatus(status: String): String = when (status) {
    "running" -> stringResource(R.string.status_running)
    "completed" -> stringResource(R.string.status_completed)
    "failed" -> stringResource(R.string.status_failed)
    "open", "pending" -> stringResource(R.string.status_pending)
    else -> status
}

@Composable
private fun localizedPhase(value: String): String = when {
    value.startsWith("使用技能 ") -> stringResource(R.string.phase_skill, value.removePrefix("使用技能 "))
    value.startsWith("调用 ") -> stringResource(R.string.phase_call, value.removePrefix("调用 "))
    else -> stringResource(phaseLabelResource(value))
}
@Composable
private fun scheduleSummary(schedule: AutomationSchedule?): String = when (schedule?.kind) {
    "cron" -> schedule.cronExpr?.let { stringResource(R.string.schedule_cron_expression, it) } ?: stringResource(R.string.schedule_cron)
    "interval" -> schedule.intervalMs?.let { stringResource(R.string.schedule_interval, maxOf(1, it / 60000)) } ?: stringResource(R.string.schedule_interval_default)
    "once" -> schedule.runAt?.let { localAutomationTime(it) } ?: stringResource(R.string.schedule_once)
    else -> stringResource(R.string.schedule_manual)
}

@Composable
private fun localAutomationTime(value: String): String = formatAutomationTime(value, stringResource(R.string.automation_time_pattern))
    ?: stringResource(R.string.automation_time_unknown)

@Composable
private fun localizedModelLabel(value: String): String = when (value) {
    "中转站默认" -> stringResource(R.string.model_relay_default)
    "自定义模型" -> stringResource(R.string.model_custom)
    "默认连接失效" -> stringResource(R.string.model_default_missing)
    "智能体默认" -> stringResource(R.string.model_agent_default)
    "跟随主智能体" -> stringResource(R.string.model_owner_default)
    "跟随主 HappyClaw" -> stringResource(R.string.model_system_default)
    "工作区环境变量" -> stringResource(R.string.model_workspace_env)
    "未选择模型" -> stringResource(R.string.model_none)
    "由中转站决定" -> stringResource(R.string.model_provider_default)
    "默认连接" -> stringResource(R.string.model_default_connection)
    else -> value
}
