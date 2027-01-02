package io.happyclaw.android

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import io.happyclaw.design.LocalCarMode
import io.happyclaw.design.LocalHappyClawTokens
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import io.happyclaw.domain.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.happyclaw.kit.*
import kotlinx.coroutines.*

@Composable
internal fun WorkflowContent(tab: io.happyclaw.domain.AppTab, state: AppState, model: AppViewModel, select: (String, String) -> Unit) {
    val workflows = model.workflows
    Column(Modifier.fillMaxSize().padding(horizontal = if (tab == io.happyclaw.domain.AppTab.chat) 0.dp else 16.dp)) {
        if (tab != io.happyclaw.domain.AppTab.chat) Text(
            stringResource(tab.label()),
            Modifier.centeredListWidth(tab == io.happyclaw.domain.AppTab.automations).padding(vertical = 16.dp),
            style = MaterialTheme.typography.titleLarge,
        )
        if (state.offline) Text(stringResource(R.string.offline_retry))
        state.workflow.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val empty = when (tab) {
            io.happyclaw.domain.AppTab.workspaces -> state.data.workspaces.isEmpty()
            io.happyclaw.domain.AppTab.agents -> state.data.agents.isEmpty()
            io.happyclaw.domain.AppTab.automations -> state.data.automations.isEmpty() && state.workflow.workItems.isEmpty()
            else -> false
        }
        if (empty && tab in state.loadingTabs) LoadingSkeleton()
        when (tab) {
            io.happyclaw.domain.AppTab.chat -> AdaptiveChat(state, workflows, select)
            io.happyclaw.domain.AppTab.workspaces -> WorkspacesScreen(state, workflows, select)
            io.happyclaw.domain.AppTab.agents -> if (ServerCapability.agentProfiles in state.workflow.unsupported) Text(stringResource(R.string.server_unsupported)) else AgentsScreen(state)
            io.happyclaw.domain.AppTab.automations -> AutomationsScreen(state, workflows)
            else -> Unit
        }
    }
}

@Composable
internal fun AdaptiveChat(state: AppState, store: WorkflowStore, select: (String, String) -> Unit) {
    // Dialog windows don't focus the sidebar. Keep their composition above both the
    // collapsible pane and the lazy rows that can scroll out when the IME resizes it.
    SessionEditorHost(state, store) { editSession ->
        AdaptiveChatContent(state, store, select, editSession)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AdaptiveChatContent(
    state: AppState,
    store: WorkflowStore,
    select: (String, String) -> Unit,
    editSession: (String, SessionInfo?) -> Unit,
) {
    val sidebarContent = rememberSaveableStateHolder()
    if (LocalCarMode.current) {
        CockpitChat(state, sidebar = { focus ->
            Column(Modifier.padding(12.dp).onFocusChanged { focus(it.hasFocus) }.focusGroup()) {
                sidebarContent.SaveableStateProvider("sessions") {
                    WorkspaceList(state, store, select, compact = true, editSession = editSession)
                }
            }
        }) { compact ->
            if (LocalInspectionMode.current) ChatConversation(state, store, select, compactHeight = compact)
            else ChatScreen(state, store, select, compactHeight = compact)
        }
        return
    }
    var sidebarPutAway by rememberSaveable { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val shellWidth = LocalShellWidth.current ?: ShellWidth.from(maxWidth)
        val sidebarWidth = shellWidth.sidebarWidth(maxWidth)
        val twoPane = sidebarWidth != null
        val compactHeight = maxHeight < 360.dp
        val compactIme = useCompactIme(WindowInsets.isImeVisible, compactHeight)
        val collapsibleSidebar = twoPane && maxWidth < 960.dp
        // Don't remove the focused session search field when it opens the keyboard.
        var sidebarFocused by remember(twoPane) { mutableStateOf(false) }
        var imePutAway by remember(compactIme, collapsibleSidebar) { mutableStateOf<Boolean?>(null) }
        val putAway = if (compactIme) imePutAway ?: (sidebarPutAway || !sidebarFocused) else sidebarPutAway
        val sidebarHidden = collapsibleSidebar && splitListHidden(putAway, hasConversation = state.composerKey() != null)
        val sidebarState = remember(collapsibleSidebar, sidebarHidden, compactIme) {
            if (collapsibleSidebar) SplitSidebarState(sidebarHidden) {
                if (compactIme) imePutAway = !sidebarHidden else sidebarPutAway = !sidebarHidden
            } else null
        }
        Row(Modifier.fillMaxSize()) {
            if (sidebarWidth != null && !sidebarHidden) {
                Surface(Modifier.width(sidebarWidth).fillMaxHeight(), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.padding(12.dp).onFocusChanged { sidebarFocused = it.hasFocus }.focusGroup()) {
                        if (sidebarState != null) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.chat), Modifier.weight(1f).padding(horizontal = 8.dp), style = MaterialTheme.typography.titleLarge)
                                ActionIcon(Icons.Rounded.ChevronLeft, stringResource(R.string.sidebar_hide), onClick = sidebarState.toggle)
                            }
                        } else {
                            Text(stringResource(R.string.chat), Modifier.padding(12.dp), style = MaterialTheme.typography.titleLarge)
                        }
                        sidebarContent.SaveableStateProvider("sessions") {
                            WorkspaceList(state, store, select, compact = true, editSession = editSession)
                        }
                    }
                }
                VerticalDivider()
            }
            CompositionLocalProvider(LocalSplitSidebar provides sidebarState) {
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                    // The timeline and composer share the same centered reading column, even with the list hidden.
                    Column(
                        Modifier.padding(horizontal = ShellWidth.conversationGutter)
                            .widthIn(max = shellWidth.conversationMaxWidth).fillMaxSize(),
                    ) {
                        if (LocalInspectionMode.current) ChatConversation(state, store, select, compactHeight = compactHeight)
                        else ChatScreen(state, store, select, compactHeight = compactHeight)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ColumnScope.ChatScreen(state: AppState, store: WorkflowStore, select: (String, String) -> Unit, compactHeight: Boolean = false) {
    val key = state.composerKey()
    val context = LocalContext.current
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    var pickError by remember(key, store, store.generation) { mutableStateOf<Int?>(null) }
    // Capture target before asynchronous picker/codec work, so attachments never leak into another session.
    val imageTarget = remember { mutableStateOf<Triple<String, WorkflowStore, Long>?>(null) }
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(AttachmentLimits.IMAGE_COUNT)) { uris ->
        val target = imageTarget.consumePickerTarget() ?: return@rememberLauncherForActivityResult
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val warning = target.second.importImages(target.first, target.third, uris) { uri, remaining ->
                withContext(Dispatchers.IO) {
                    val file = resolver.readPickedFile(uri, AttachmentLimits.IMAGE_BYTES)
                    ensureActive()
                    ChatImageCodec.encode(file.bytes, remaining)
                }
            }
            if (target.first == key && target.second === store && target.third == store.generation) pickError = warning
        }
    }
    ChatConversation(state, store, select, pickError, compactHeight = compactHeight, clearPickError = { pickError = null }) {
        if (key == null) return@ChatConversation
        pickError = null
        imageTarget.launchPickerSafely(Triple(key, store, store.generation), onUnavailable = {
            Toast.makeText(context, R.string.image_picker_unavailable, Toast.LENGTH_SHORT).show()
        }) {
            photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ColumnScope.ChatConversation(
    state: AppState,
    store: WorkflowStore,
    select: (String, String) -> Unit,
    pickError: Int? = null,
    compactHeight: Boolean = false,
    clearPickError: () -> Unit = {},
    attach: () -> Unit = {},
) {
    val chat = state.activeChat()
    val key = state.composerKey()
    var inspector by remember { mutableStateOf(false) }
    var models by remember { mutableStateOf(false) }
    var sessions by remember { mutableStateOf(false) }
    val ws = state.data.workspaces.find { it.jid == state.data.selectedWorkspaceJid }
    val session = state.data.sessionsByWorkspace[ws?.jid]?.find { it.id == state.data.selectedSessionId }
    val splitSidebar = LocalSplitSidebar.current
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val imeOpen = WindowInsets.isImeVisible
    val cockpitHeight = LocalCockpitPanes.current?.plan?.height
    val compactIme = useCompactIme(imeOpen, compactHeight) || cockpitHeight?.collapseQueue == true
    val hideBanners = cockpitHeight?.hideBanners == true
    var conversationFilter by rememberSaveable(key) { mutableStateOf(ConversationFilter.All) }
    val speech = rememberReplySpeech(store, key)
    val generation = store.generation
    val composer = remember(store, key, generation, state.workflow.selectionRevision) { store.composer(key) }
    val showCommands = LocalCarMode.current && key != null && chat.canUseQuickCommands()
    val automationStream = (chat.streaming || chat.partial.isNotEmpty()) && chat.runId != null &&
        (chat.runId.startsWith("automation-run-") || chat.messages.any { chat.runId in it.automationTurnKeys() })
    val visualTime = LocalVisualTime.current
    val streamMessage = remember(automationStream, key, chat.partial, chat.runId, chat.steps, chat.messages.lastOrNull()?.timestamp, visualTime) {
        if (automationStream) ChatMessage("ui:automation-stream:$key", key.orEmpty(), "happyclaw-agent", "HappyClaw",
            chat.partial, chat.messages.lastOrNull()?.timestamp ?: java.time.Instant.ofEpochMilli(visualTime).toString(),
            isFromMe = true, turnId = chat.runId, steps = chat.steps) else null
    }
    val hasAutomations = remember(session, chat.messages, chat.runId) {
        session?.containsAutomations(chat.messages) == true || conversationRows(chat.messages).any { it.automation } || chat.runId?.startsWith("automation-run-") == true
    }
    val timelineRows = remember(chat.messages, streamMessage, conversationFilter) {
        conversationRows(chat.messages + listOfNotNull(streamMessage), conversationFilter)
    }
    val showStandaloneStream = !automationStream && (chat.streaming || chat.partial.isNotEmpty()) && conversationFilter != ConversationFilter.Automation
    if (cockpitHeight != null) {
        CockpitTopBar(
            state, session?.name ?: stringResource(R.string.choose_session),
            if (compactIme && chat.streaming) localizedPhase(chat.phase) else ws?.name.orEmpty(),
            chat.context?.takeUnless { ServerCapability.contextUsage in state.workflow.unsupported }, imeOpen,
            selectSession = { sessions = true }, inspect = { inspector = true },
        )
    } else Surface(Modifier.fillMaxWidth().padding(top = if (compactIme) 0.dp else 8.dp), shape = RoundedCornerShape(16.dp), color = LocalHappyClawTokens.current.elevated, tonalElevation = 2.dp) {
        Row(Modifier.padding(start = if (splitSidebar?.hidden == true) 4.dp else 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (splitSidebar?.hidden == true) {
                ActionIcon(Icons.Rounded.MenuOpen, stringResource(R.string.sidebar_show), onClick = splitSidebar.toggle)
            }
            Column(Modifier.weight(1f).clickable { sessions = true }.padding(vertical = if (compactIme) 4.dp else 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(session?.name ?: stringResource(R.string.choose_session), Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Icon(Icons.Rounded.ExpandMore, null, Modifier.size(18.dp))
                }
                if (compactIme && chat.streaming) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StatusDot(true)
                        Text(localizedPhase(chat.phase), style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                } else {
                    Text(listOfNotNull(ws?.name, chat.model?.activeOption?.displayName ?: ws?.agentProfileName).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (ServerCapability.contextUsage !in state.workflow.unsupported) chat.context?.let { ContextRing(it) { inspector = true } }
            ActionIcon(Icons.Rounded.Tune, stringResource(R.string.inspector)) { inspector = true }
        }
    }
    val drivingPad = LocalCockpitPanes.current?.drivingPad == true
    val inputFocus = remember { FocusRequester() }
    val listState = key(key) { rememberLazyListState() }
    val dictate = if (LocalCarMode.current) {
        val scope = rememberCoroutineScope()
        val audio = LocalCarAudio.current
        val intercom = remember(store, generation, audio) { CarIntercom(store, scope, audio) }
        DisposableEffect(intercom) { onDispose { intercom.cancel() } }
        val phase by intercom.state.collectAsState()
        val reading by speech.activeId.collectAsState()
        val microphone = rememberCarDictation(store, key, intercom, drivingPad) {
            if (!drivingPad) { inputFocus.requestFocus(); keyboard?.show() }
        }
        SideEffect { intercom.update(key, speech) }
        (phase as? IntercomState.Preview)?.let { IntercomCancelBar(it, intercom::cancel) }
        if (drivingPad) {
            DrivingPad(state, phase, microphone, intercom)
        } else if (reading != null) {
            DrivingStopButton(intercom::interrupt)
        }
        microphone
    } else null
    if (!drivingPad && LocalCarMode.current && !state.isDemo && !hideBanners) {
        PendingDictationBar(
            store, key, generation,
            connected = !state.offline && state.currentUser != null,
            supported = ServerCapability.audioTranscribe !in state.workflow.unsupported,
        )
    }
    if (!drivingPad && hasAutomations && !compactIme) {
        Column(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ConversationFilter.entries.forEach { filter ->
                    FilterChip(
                        selected = conversationFilter == filter,
                        onClick = { conversationFilter = filter },
                        label = { Text(conversationFilterLabel(filter)) },
                    )
                }
            }
            HorizontalDivider(color = LocalHappyClawTokens.current.border.copy(alpha = 0.6f))
        }
    }
    if (sessions) InsetBottomSheet(onDismissRequest = { sessions = false }) {
        Column(Modifier.fillMaxWidth().heightIn(max = 560.dp).padding(16.dp)) {
            WorkspacesScreen(state, store, { wsJid, sid -> select(wsJid, sid); sessions = false }, compact = true)
        }
    }
    if (inspector) InsetBottomSheet(onDismissRequest = { inspector = false }) {
        Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            InspectorHeader { inspector = false }
            if (chat.context != null && ServerCapability.contextUsage !in state.workflow.unsupported) PaperCard(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ContextRing(chat.context) {}
                    Text(stringResource(R.string.context_usage, chat.context.usedTokens ?: 0, chat.context.contextWindow ?: 0, chat.context.percentage ?: 0.0), style = MaterialTheme.typography.bodyMedium)
                }
            }
            PaperCard(Modifier.fillMaxWidth()) {
                Text(ws?.name.orEmpty(), style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetaChip(ws?.executionMode ?: "host", Icons.Rounded.Dns)
                    ws?.agentProfileName?.let { MetaChip(it, Icons.Rounded.SmartToy) }
                }
                Text(ws?.folder.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (chat.model != null && ServerCapability.modelSelection !in state.workflow.unsupported) {
                    FilledTonalButton(onClick = { inspector = false; models = true }) {
                        Icon(Icons.Rounded.Tune, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(localizedModelLabel(chat.model.triggerLabel))
                    }
                } else if (ServerCapability.modelSelection in state.workflow.unsupported) Text(stringResource(R.string.server_unsupported))
            }
        }
    }
    if (models && ServerCapability.modelSelection !in state.workflow.unsupported) ModelPicker(chat, state.data.favoriteModelKeys, state.workflow.busy.any { it.startsWith("model:") }, store, { models = false })
    if (drivingPad) return
    var follow by remember(key) { mutableStateOf(ChatScrollPolicy.resolveFollow(ChatScrollPolicy.FollowLatch(), ChatScrollPolicy.Event.Reset)) }
    var olderAnchor by remember(key) { mutableStateOf<Pair<String, Int>?>(null) }
    var initialScroll by remember(key) { mutableStateOf(true) }
    val dragged by listState.interactionSource.collectIsDraggedAsState()
    // Dismiss the soft keyboard when dragging the message list (crucial on landscape car displays).
    LaunchedEffect(dragged) {
        if (dragged && imeOpen) {
            focusManager.clearFocus()
            keyboard?.hide()
        }
    }
    val density = LocalDensity.current.density
    val distance by remember(listState, density) { derivedStateOf {
        val info = listState.layoutInfo
        val last = info.visibleItemsInfo.lastOrNull()
        when {
            last == null -> 0f
            last.index < info.totalItemsCount - 2 -> Float.MAX_VALUE
            else -> ((last.offset + last.size - info.viewportEndOffset) / density +
                if (last.index == info.totalItemsCount - 2) 11f else 0f).coerceAtLeast(0f)
        }
    } }
    val scrollScope = rememberCoroutineScope()
    val streaming = rememberUpdatedState(chat.streaming)
    LaunchedEffect(key) {
        snapshotFlow { distance to dragged }.collect { (gap, interacting) ->
            if (interacting) initialScroll = false
            if (interacting || !follow.isFollowing) follow = ChatScrollPolicy.resolveFollow(follow,
                if (interacting) ChatScrollPolicy.Event.UserScrollBegin
                else ChatScrollPolicy.Event.GeometryChanged(gap, streaming.value, false))
        }
    }
    LaunchedEffect(key, chat.messages, chat.loading) {
        val anchor = olderAnchor
        if (anchor != null && !chat.loading) {
            val index = timelineRows.indexOfFirst { it.contains(anchor.first) }
            if (index >= 0) listState.scrollToItem(index + if (chat.hasMore) 1 else 0, -anchor.second)
            olderAnchor = null
        }
    }
    val showEmpty = !chat.loading && chat.messages.isEmpty() && !chat.streaming && chat.partial.isEmpty()
    val itemCount = timelineRows.size + 1 + (if (chat.hasMore) 1 else 0) +
        (if ((chat.loading && chat.messages.isEmpty()) || showEmpty) 1 else 0) +
        (if (showStandaloneStream) 1 else 0) + (if (chat.error != null) 1 else 0)
    // Let short landscape windows scroll the command cards freely, starting at the first row.
    if (!showCommands) ChatBottomPositioning(key, listState, chat, itemCount, initialScroll, follow.isFollowing,
        freshPageReady = chat.latestPageLoaded || state.isDemo) { initialScroll = false }
    // Content padding scrolls away. Keep the top inset outside the viewport below the filters.
    val markdownCache = remember(store, generation, key) { ChatMarkdownCache() }
    val timelineInset = 12.dp
    val filterGap = if (hasAutomations && !hideBanners) timelineInset else 0.dp
    Box(Modifier.weight(1f).fillMaxWidth().padding(top = filterGap)) {
        CompositionLocalProvider(LocalChatMarkdownCache provides markdownCache) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().testTag("chat.timeline"),
                state = listState,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(top = timelineInset - filterGap, bottom = timelineInset),
            ) {
                if (chat.hasMore) item(key = "load-older") { TextButton(onClick = {
                    // Anchor the first visible message, including when the pagination button disappears.
                    val ids = chat.messages.map { it.id }.toSet()
                    listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key in ids }?.let { olderAnchor = (it.key as String) to it.offset }
                    follow = ChatScrollPolicy.FollowLatch(false)
                    initialScroll = false
                    store.loadSession(older = true)
                }, enabled = !chat.loading) { Text(stringResource(R.string.load_older)) } }
                if (chat.loading && chat.messages.isEmpty()) item { LoadingSkeleton() }
                if (showEmpty) item {
                    if (showCommands) CarQuickCommands { store.fillQuickCommand(key, generation, it) }
                    else EmptyState(Icons.Rounded.AutoAwesome, stringResource(R.string.chat_empty), stringResource(R.string.choose_session), { sessions = true })
                }
                items(timelineRows, key = { it.id }) { row ->
                    val pauseFollowing = { follow = ChatScrollPolicy.FollowLatch(false); initialScroll = false }
                    if (row.automation) AutomationTurnCard(row, state, store, streamMessage?.id, speech, pauseFollowing)
                    else MessageCard(row.message, state, store, speech, pauseFollowing)
                }
                if (showStandaloneStream) item(key = "streaming") {
                    AssistantSurface(stringResource(R.string.app_name), stringResource(R.string.time_now)) {
                        StepsDisclosure(chat.steps, initiallyExpanded = true) { composer.send(it) }
                        MarkdownMediaContext(state.activeKey(), state, store) { SelectionContainer { ChatMarkdown(chat.partial) } }
                    }
                }

                chat.error?.let { error -> item { Text(error, color = MaterialTheme.colorScheme.error) } }
                item(key = "conversation-bottom") { Spacer(Modifier.height(1.dp)) }
            }
        }
        if (listState.canScrollBackward) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .height(if (hasAutomations) 24.dp else 12.dp)
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                MaterialTheme.colorScheme.background,
                                MaterialTheme.colorScheme.background.copy(alpha = 0f),
                            ),
                        ),
                    ),
            )
        }
        if (!initialScroll && ChatScrollPolicy.showsJumpToBottom(distance, chat.streaming, follow.isFollowing, chat.messages.isNotEmpty() || chat.partial.isNotEmpty())) {
            JumpToBottomButton(
                onClick = {
                    follow = ChatScrollPolicy.resolveFollow(follow, ChatScrollPolicy.Event.Reset)
                    scrollScope.launch { listState.scrollToItem((listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)) }
                },
                modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
            )
        }
    }
    // Insets are owned by the shell NavHost (and preview root), avoiding double IME consumption.
    Column(Modifier.fillMaxWidth().padding(bottom = if (compactIme) 0.dp else 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!compactIme) {
            if (chat.sending && state.data.selectedSessionId == null) RunStatusPill(stringResource(R.string.phase_creating_session))
            else if (chat.streaming) RunStatusPill(localizedPhase(chat.phase))
        }
        if (chat.followUps.isNotEmpty() && ServerCapability.followUps !in state.workflow.unsupported && !hideBanners) {
            val collapse = cockpitHeight?.collapseQueue == true
            var queueExpanded by remember(collapse) { mutableStateOf(!collapse) }
            Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column {
                    Row(Modifier.fillMaxWidth().testTag("chat.queue.toggle").clickable { queueExpanded = !queueExpanded }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.PlaylistPlay, null, Modifier.size(18.dp))
                        Text(stringResource(R.string.queued_count, chat.followUps.size), Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.labelMedium)
                        Icon(if (queueExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                    }
                    if (queueExpanded) LazyColumn(Modifier.heightIn(max = if (collapse) 64.dp else 140.dp)) {
                        items(chat.followUps, key = { it.id }) { item -> FollowUpRow(item, store, "follow:${item.id}" in state.workflow.busy) }
                    }
                }
            }
        }
        pickError?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        val completionMatch = remember(chat.draft, state.workflow.skills, state.workflow.autocompleteFiles, state.workflow.files, state.data.selectedWorkspaceJid, state.data.selectedSessionId) {
            autocompleteMatches(chat.draft, state)
        }
        if (!hideBanners) Autocomplete(completionMatch, chat.draft) { composer.complete(chat.draft, it) }
        FloatingComposer(chat, store, key, !state.offline && (!chat.sending || state.isDemo && chat.streaming),
            ServerCapability.followUps !in state.workflow.unsupported, composer::draft,
            attach,
            { clearPickError(); composer.send() }, { composer.stop() }, composer::mode, { clearPickError(); composer.removeImage(it) },
            compactHeight = compactIme, dictate = dictate, inputFocus = inputFocus,
            applyCompletion = completionMatch?.let { (trigger, options) ->
                options.firstOrNull()?.let { (_, replacement) ->
                    { composer.complete(chat.draft, chat.draft.take(trigger.start) + replacement) }
                }
            })
    }
    state.workflow.original?.takeIf { it.sessionKey == key && it.requestId == state.workflow.originalRequest }?.let { preview ->
        key(preview.requestId) {
            OriginalImagePreviewDialog(bytes = preview.bytes) { store.dismissOriginal(preview.requestId) }
        }
    }
}

@Composable
internal fun OriginalImagePreviewDialog(bytes: ByteArray, dismiss: () -> Unit) {
    InsetDialog(onDismissRequest = dismiss) {
        OriginalImagePreviewContent(bytes = bytes, dismiss = dismiss)
    }
}

@Composable
internal fun OriginalImagePreviewContent(bytes: ByteArray, dismiss: () -> Unit) {
    val tokens = LocalHappyClawTokens.current
    val imageState by produceState<Pair<Boolean, androidx.compose.ui.graphics.ImageBitmap?>>(false to null, bytes) {
        value = true to withContext(Dispatchers.Default) { ChatImageCodec.preview(bytes) }
    }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(8.dp),
        shape = RoundedCornerShape(20.dp),
        color = tokens.elevated,
        tonalElevation = 4.dp,
        border = BorderStroke(1.dp, tokens.border.copy(alpha = 0.6f)),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.original_image),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                ActionIcon(Icons.Rounded.Close, stringResource(R.string.dismiss), onClick = dismiss)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 560.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerLow),
                contentAlignment = Alignment.Center,
            ) {
                val (loaded, bitmap) = imageState
                when {
                    bitmap != null -> Image(
                        bitmap,
                        contentDescription = stringResource(R.string.original_image),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp),
                        contentScale = ContentScale.Fit,
                    )
                    !loaded -> CircularProgressIndicator(Modifier.size(28.dp))
                    else -> Text(
                        stringResource(R.string.markdown_image_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun MessageCard(message: ChatMessage, state: AppState, store: WorkflowStore, speech: ReplySpeechController, onExpand: () -> Unit = {}) {
    val generation = store.generation
    val selection = state.workflow.selectionRevision
    val composer = remember(store, message.chatJid, generation, selection) { store.composer(message.chatJid) }
    var details by remember(message.chatJid, message.id) { mutableStateOf(false) }
    val traceKey = "${message.chatJid}:${message.turnId}"
    MarkdownMediaContext(message.chatJid, state, store) {
        MessageSurface(message) {
            if (message.messageKind() == MessageKind.Human) CollapsibleUserText(message, onExpand)
            else SelectionContainer { ChatMarkdown(message.content) }
            message.attachments.orEmpty().forEachIndexed { index, attachment ->
                key(generation, message.chatJid, message.id, attachment.id) {
                    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, attachment.id) {
                        value = withContext(Dispatchers.Default) { attachment.decodedData?.let { ChatImageCodec.preview(it, thumbnail = true) } }
                    }
                    bitmap?.let { Image(it, attachment.name ?: stringResource(R.string.original_image),
                        Modifier.heightIn(max = 240.dp).fillMaxWidth().testTag("message.original.${message.id}.$index")
                            .clickable { store.original(message, index, generation, selection) }) }
                }
            }
            if (message.messageKind() == MessageKind.Assistant && (!message.steps.isNullOrEmpty() || message.hasTrace == true || message.turnId != null)) {
                TraceHeader(message.steps.orEmpty().size, details) { details = !details; if (details && message.turnId != null) store.trace(message) }
                if (details) {
                    val steps = state.workflow.traces[traceKey]?.resolvedSteps ?: message.steps.orEmpty()
                    Steps(steps, { composer.send(it) })
                    if (ServerCapability.turnTraces in state.workflow.unsupported) Text(stringResource(R.string.server_unsupported))
                    if (traceKey in state.workflow.loadingTraces) LinearProgressIndicator()
                    if (traceKey in state.workflow.traceErrors && ServerCapability.turnTraces !in state.workflow.unsupported) TextButton(onClick = { store.trace(message, true) }) { Text(stringResource(R.string.trace_retry)) }
                }
            }
            message.workflowRuns.orEmpty().forEach { run -> Text("${run.workflowName.orEmpty()} · ${run.summary} · ${run.status}") }
            ReplyActions(message, speech)
        }
    }
}

@Composable
internal fun StepsDisclosure(steps: List<StreamingStep>, initiallyExpanded: Boolean = false, answer: (String) -> Unit) {
    if (steps.isEmpty()) return
    var expanded by remember { mutableStateOf(initiallyExpanded) }
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(12.dp).animateSizeIfEnabled()) {
            TraceHeader(steps.size, expanded) { expanded = !expanded }
            if (expanded) { Steps(steps, answer, includeQuestions = false) }
            val questions = steps.flatMap { it.questions.orEmpty() }
            if (questions.isNotEmpty()) PaperCard { ApprovalQuestions(questions, answer) }
        }
    }
}

@Composable
internal fun InspectorHeader(onClose: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.inspector), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        ActionIcon(Icons.Rounded.Close, stringResource(R.string.dismiss),
            modifier = Modifier.testTag("inspector.close"), onClick = onClose)
    }
}

@Composable
internal fun TraceHeader(count: Int, expanded: Boolean, toggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().testTag("chat.traceHeader").clickable(onClick = toggle).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Rounded.AutoAwesome, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
        Text(if (count > 0) stringResource(R.string.steps_count, count) else stringResource(R.string.steps_label), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, Modifier.size(18.dp))
    }
}

@Composable
private fun Steps(steps: List<StreamingStep>, answer: (String) -> Unit, includeQuestions: Boolean = true) {
    steps.forEach { step ->
        var expanded by remember(step.id) { mutableStateOf(false) }
        Column(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(step.status == StepStatus.running, step.status == StepStatus.error)
                Text(step.title ?: step.toolName ?: stringResource(when (step.kind) { StepKind.thinking -> R.string.step_thinking; StepKind.tool -> R.string.step_tool; StepKind.task -> R.string.step_task; StepKind.text -> R.string.step_progress }), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                step.durationMs?.let { Text(stringResource(R.string.step_duration, it / 1000.0), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            val summary = step.summary ?: step.text ?: step.resultPreview
            if (expanded) SelectionContainer {
                Text(listOfNotNull(step.text, step.summary, step.resultPreview).distinct().joinToString("\n"), Modifier.padding(start = 16.dp, top = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (!summary.isNullOrBlank()) Text(summary, Modifier.padding(start = 16.dp, top = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    val questions = steps.flatMap { it.questions.orEmpty() }
    if (includeQuestions && questions.isNotEmpty()) PaperCard { ApprovalQuestions(questions, answer) }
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
        }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.custom_answer)) })
    }
    Button(onClick = { answer(formatApprovalAnswers(questions, picks, custom)) }, enabled = questions.indices.all { picks[it].orEmpty().isNotEmpty() || custom[it].orEmpty().isNotBlank() }) { Text(stringResource(R.string.submit_answer)) }
}

@Composable
private fun FollowUpRow(item: QueuedFollowUp, store: WorkflowStore, busy: Boolean) {
    var menu by remember { mutableStateOf(false) }
    var edit by rememberSaveable { mutableStateOf(false) }
    var text by rememberSaveable(item.id, item.content) { mutableStateOf(item.content) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(item.content, Modifier.weight(1f), maxLines = 2)
        Box {
            ActionIcon(Icons.Rounded.MoreHoriz, stringResource(R.string.queue_actions), enabled = !busy) { menu = true }
            DropdownMenu(menu, { menu = false }) {
                listOf(FollowUpQueueAction.steer to R.string.steer, FollowUpQueueAction.interruptAndRun to R.string.interrupt_run, FollowUpQueueAction.moveUp to R.string.move_up, FollowUpQueueAction.moveDown to R.string.move_down, FollowUpQueueAction.edit to R.string.edit, FollowUpQueueAction.cancel to R.string.cancel).forEach { (action, label) ->
                    DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = { menu = false; if (action == FollowUpQueueAction.edit) edit = true else store.followUp(item.id, action) })
                }
            }
        }
    }
    if (edit) AppAlertDialog(onDismissRequest = { edit = false }, title = { Text(stringResource(R.string.edit)) }, text = { OutlinedTextField(text, { text = it }) }, confirmButton = { TextButton(onClick = { store.followUp(item.id, FollowUpQueueAction.edit, text); edit = false }, enabled = text.isNotBlank()) { Text(stringResource(R.string.save)) } })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelPicker(chat: ChatSessionState, favorites: List<String>, busy: Boolean, store: WorkflowStore, dismiss: () -> Unit) {
    InsetBottomSheet(onDismissRequest = dismiss) {
        ModelPickerContent(
            model = chat.model,
            favorites = favorites,
            busy = busy,
            onSelectModel = { configId, modelName, effort -> store.setModel(configId, modelName, effort) },
            onToggleFavorite = store::toggleFavorite,
            onDismiss = dismiss,
        )
    }
}

@Composable
internal fun ModelPickerContent(
    model: SessionModelSelectionState?,
    favorites: List<String>,
    busy: Boolean,
    onSelectModel: (String?, String?, String?) -> Unit,
    onToggleFavorite: (ModelOptionItem) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var search by rememberSaveable { mutableStateOf("") }
    var connection by rememberSaveable { mutableStateOf<String?>(null) }
    val tokens = LocalHappyClawTokens.current
    val filteredOptions = remember(model?.options, connection, search, favorites) {
        model?.options.orEmpty()
            .filter {
                (connection == null || it.modelConfigId == connection) &&
                    (it.displayName.contains(search, true) ||
                        it.model.contains(search, true) ||
                        it.provider.orEmpty().contains(search, true))
            }
            .sortedBy { favorites.indexOf(favoriteModelKey(it)).takeIf { i -> i >= 0 } ?: Int.MAX_VALUE }
    }
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.model_picker),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                OutlinedButton(
                    onClick = { onSelectModel(null, null, null) },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(stringResource(R.string.reset_model), style = MaterialTheme.typography.labelMedium)
                }
                ActionIcon(Icons.Rounded.Close, stringResource(R.string.dismiss), onClick = onDismiss)
            }
        }
        item(key = "search") {
            SearchField(search, { search = it }, stringResource(R.string.search_models))
        }
        item(key = "connections") {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = connection == null,
                    onClick = { connection = null },
                    label = { Text(stringResource(R.string.all_connections)) },
                )
                model?.connections.orEmpty().forEach { c ->
                    FilterChip(
                        selected = connection == c.id,
                        onClick = { connection = c.id },
                        label = { Text(c.name) },
                    )
                }
            }
        }
        if (model?.defaultConnectionMissing == true) {
            item(key = "default-missing") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                ) {
                    Text(
                        stringResource(R.string.default_connection_missing),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
        }
        if (filteredOptions.isEmpty()) {
            item(key = "empty") {
                Text(
                    stringResource(R.string.empty_list),
                    modifier = Modifier.padding(vertical = 16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        items(filteredOptions, key = { "option:${it.id}" }) { option ->
            val isSelected = model?.activeOption?.id == option.id
            val isFavorite = favoriteModelKey(option) in favorites
            val canSelect = !busy && option.usable && !option.needsReauth
            val subtitle = listOfNotNull(
                option.provider?.takeIf { it.isNotBlank() },
                option.formattedContextWindow?.takeIf { it.isNotBlank() },
            ).joinToString(" · ").ifEmpty {
                option.model.takeIf { it.isNotBlank() && it != option.displayName }.orEmpty()
            }
            val starLabel = stringResource(if (isFavorite) R.string.unfavorite_model else R.string.favorite_model)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = if (isSelected) tokens.accentSoft else tokens.elevated,
                border = BorderStroke(
                    1.dp,
                    if (isSelected) tokens.accent.copy(alpha = 0.6f) else tokens.border.copy(alpha = 0.6f),
                ),
            ) {
                Column(Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .selectable(
                                    selected = isSelected,
                                    enabled = canSelect,
                                    role = Role.RadioButton,
                                    onClick = {
                                        onSelectModel(
                                            option.modelConfigId,
                                            option.model.takeIf { it.isNotEmpty() },
                                            option.defaultEffort,
                                        )
                                    },
                                )
                                .padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 4.dp)
                                .alpha(if (canSelect) 1f else 0.55f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = if (isSelected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    localizedModelLabel(option.displayName),
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (subtitle.isNotEmpty()) {
                                    Text(
                                        subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (option.needsReauth || !option.usable) {
                                    Text(
                                        stringResource(R.string.model_unavailable),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                        IconButton(
                            onClick = { onToggleFavorite(option) },
                            modifier = Modifier.padding(end = 4.dp),
                        ) {
                            Icon(
                                imageVector = if (isFavorite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                                contentDescription = starLabel,
                                tint = if (isFavorite) tokens.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (isSelected && option.efforts.isNotEmpty()) {
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 14.dp),
                            color = tokens.border.copy(alpha = 0.4f),
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            option.efforts.forEach { effort ->
                                val effortSelected = model?.effectiveEffort == effort
                                FilterChip(
                                    selected = effortSelected,
                                    onClick = {
                                        onSelectModel(
                                            option.modelConfigId,
                                            option.model.takeIf { it.isNotEmpty() },
                                            effort,
                                        )
                                    },
                                    enabled = !busy,
                                    label = { Text(effort) },
                                    leadingIcon = if (effortSelected) {
                                        {
                                            Icon(
                                                Icons.Rounded.Check,
                                                contentDescription = null,
                                                modifier = Modifier.size(FilterChipDefaults.IconSize),
                                            )
                                        }
                                    } else null,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun autocompleteMatches(text: String, state: AppState): Pair<ComposerTrigger, List<Pair<String, String>>>? {
    val trigger = composerTrigger(text) ?: return null
    val options = if (trigger.slash) {
        val commands = listOf("/clear" to "/clear", "/fresh" to "/fresh ") +
            state.workflow.skills.filter { it.enabled }.map { "/${it.name}" to "/${it.name} " }
        // Mirror Apple's ComposerAutocompleteOverlay: suppress completion once the exact slash command is typed.
        val exactToken = "/${trigger.query}"
        if (trigger.query.isNotEmpty() && commands.any { it.first.equals(exactToken, ignoreCase = true) }) {
            return null
        }
        commands.filter { it.first.contains(trigger.query, true) }
    } else {
        val sessionFiles = state.activeKey()?.let { state.workflow.autocompleteFiles[it] ?: state.workflow.files[it] }.orEmpty()
        sessionFiles.filter { !it.isDirectory && (it.name.contains(trigger.query, true) || it.path.contains(trigger.query, true)) }
            .map { it.name to "@\"${it.path}\" " }
    }.distinctBy { it.second }.take(8)
    return if (options.isEmpty()) null else trigger to options
}

@Composable
internal fun JumpToBottomButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val tokens = LocalHappyClawTokens.current
    val style = FloatingSurface.JumpToBottom.style(tokens, LocalCarLiteRender.current)
    Surface(
        onClick = onClick,
        modifier = modifier.testTag("chat.jumpToBottom"),
        shape = CircleShape,
        color = tokens.elevated,
        contentColor = tokens.textPrimary,
        shadowElevation = style.shadowElevation,
        border = style.border,
    ) {
        Row(
            modifier = Modifier.padding(start = 10.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = tokens.accent,
            )
            Text(
                text = stringResource(R.string.new_messages),
                style = MaterialTheme.typography.labelMedium,
                color = tokens.textPrimary,
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun Autocomplete(match: Pair<ComposerTrigger, List<Pair<String, String>>>?, text: String, apply: (String) -> Unit) {
    val (trigger, options) = match ?: return
    val tokens = LocalHappyClawTokens.current
    val style = FloatingSurface.Autocomplete.style(tokens, LocalCarLiteRender.current)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = tokens.elevated,
        shadowElevation = style.shadowElevation,
        border = style.border,
    ) {
        LazyColumn(
            modifier = Modifier.heightIn(max = 156.dp).fillMaxWidth(),
            contentPadding = PaddingValues(vertical = 4.dp),
        ) {
            itemsIndexed(options, key = { _, item -> item.second }) { index, (label, replacement) ->
                if (index > 0) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 12.dp),
                        color = tokens.border.copy(alpha = 0.4f),
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("chat.autocomplete.$index")
                        .clickable { apply(text.take(trigger.start) + replacement) }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = if (trigger.slash) Icons.Rounded.AutoAwesome else Icons.Rounded.Description,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = if (trigger.slash) tokens.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = label,
                        modifier = Modifier.weight(1f),
                        style = if (trigger.slash) MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace) else MaterialTheme.typography.bodyMedium,
                        color = tokens.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

internal class SessionNameEditor(
    val renaming: Boolean,
    val name: String,
    val change: (String) -> Unit,
    val confirm: () -> Unit,
    val dismiss: () -> Unit,
)

@Composable
private fun SessionNameDialog(editor: SessionNameEditor) {
    AppAlertDialog(
        onDismissRequest = editor.dismiss,
        title = { Text(stringResource(if (editor.renaming) R.string.rename_session else R.string.new_session)) },
        text = {
            OutlinedTextField(editor.name, editor.change, singleLine = editor.renaming,
                label = { Text(stringResource(R.string.name)) })
        },
        confirmButton = {
            TextButton(onClick = editor.confirm, enabled = !editor.renaming || editor.name.isNotBlank()) {
                Text(stringResource(if (editor.renaming) R.string.save else R.string.create))
            }
        },
        dismissButton = { TextButton(onClick = editor.dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
internal fun SessionEditorHost(
    state: AppState,
    store: WorkflowStore,
    dialog: @Composable (SessionNameEditor) -> Unit = { SessionNameDialog(it) },
    content: @Composable (editSession: (String, SessionInfo?) -> Unit) -> Unit,
) {
    var workspace by rememberSaveable { mutableStateOf<String?>(null) }
    var sessionId by rememberSaveable { mutableStateOf<String?>(null) }
    content { jid, session ->
        workspace = jid
        sessionId = session?.id
    }
    val jid = workspace ?: return
    val id = sessionId
    val session = id?.let { state.data.sessionsByWorkspace[jid]?.firstOrNull { it.id == id } }
    val dismiss = { workspace = null }
    // A removed or newly read-only target must never turn a rename into a create.
    if (state.data.workspaces.none { it.jid == jid && it.readOnly != true } || (id != null && session?.canRename != true)) {
        SideEffect(dismiss)
        return
    }
    var name by rememberSaveable(jid, id) { mutableStateOf(session?.name.orEmpty()) }
    dialog(SessionNameEditor(
        renaming = id != null,
        name = name,
        change = { name = if (id == null) it else it.take(40) },
        confirm = {
            if (session == null) store.createSession(jid, name) else store.renameSession(jid, session, name)
            dismiss()
        },
        dismiss = dismiss,
    ))
}

@Composable
internal fun WorkspacesScreen(state: AppState, store: WorkflowStore, select: (String, String) -> Unit, compact: Boolean = false) {
    SessionEditorHost(state, store) { editSession -> WorkspaceList(state, store, select, compact, editSession) }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun WorkspaceList(
    state: AppState,
    store: WorkflowStore,
    select: (String, String) -> Unit,
    compact: Boolean,
    editSession: (String, SessionInfo?) -> Unit,
) {
    var search by rememberSaveable { mutableStateOf("") }
    var files by remember(store, store.generation, state.workflow.selectionRevision) { mutableStateOf<Pair<String, String>?>(null) }
    var menu by remember { mutableStateOf(false) }
    var filter by rememberSaveable { mutableStateOf(ConversationFilter.All) }
    val visualTime = LocalVisualTime.current
    val zone = java.time.ZoneId.systemDefault()
    val multipleWorkspaces = state.data.workspaces.size > 1
    val total = remember(state.data.sessionsByWorkspace) { state.data.sessionsByWorkspace.values.sumOf { it.size } }
    val workspaceSections = remember(state.data.workspaces, state.data.sessionsByWorkspace, state.workflow.chats, state.workflow.runnerStates, search, filter, visualTime, zone) {
        val now = java.time.Instant.ofEpochMilli(visualTime)
        state.data.workspaces.sortedByDescending { it.isPinned }.mapNotNull { ws ->
            val matching = state.data.sessionsByWorkspace[ws.jid].orEmpty().map { sid ->
                val address = SessionAddress.runtimeJid(ws.jid, sid.id)
                sid.withLatestActivity(state.workflow.chats[address]?.messages.orEmpty()).copy(
                    status = state.workflow.runnerStates[address] ?: if (state.workflow.chats[address]?.streaming == true) "running" else sid.status)
            }.filter { sid ->
                val messages = state.workflow.chats[SessionAddress.runtimeJid(ws.jid, sid.id)]?.messages.orEmpty()
                (ws.name.contains(search, true) || sid.name.contains(search, true)) &&
                    (filter == ConversationFilter.All || sid.latestIsAutomation(messages) == (filter == ConversationFilter.Automation))
            }
            if (matching.isNotEmpty() || search.isBlank() && filter == ConversationFilter.All) {
                Triple(ws, matching.firstOrNull(), groupedSessions(matching, now, zone))
            } else null
        }
    }
    // Sticky headers must match the container they sit on (list pane / bottom sheet vs. full tab).
    val headerColor = if (compact) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.background
    Column(Modifier.fillMaxSize()) {
        // The search and controls occupy their own measured, opaque header above the list.
        Surface(color = headerColor) {
            Column {
                SearchField(search, { search = it }, stringResource(R.string.search_workspaces))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.session_total, total), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (filter != ConversationFilter.All) Text(conversationFilterLabel(filter), style = MaterialTheme.typography.labelSmall)
                    Box {
                        ActionIcon(Icons.Rounded.MoreVert, stringResource(R.string.session_actions)) { menu = true }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.session_total, total)) }, onClick = {}, enabled = false)
                            DropdownMenuItem(text = { Text(stringResource(R.string.sessions_show_all)) }, onClick = { filter = ConversationFilter.All; menu = false })
                            DropdownMenuItem(text = { Text(stringResource(R.string.sessions_automation_only)) }, onClick = { filter = ConversationFilter.Automation; menu = false })
                            DropdownMenuItem(text = { Text(stringResource(R.string.sessions_hide_automation)) }, onClick = { filter = ConversationFilter.Conversation; menu = false })
                        }
                    }
                }
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 12.dp)) {
            if (state.data.workspaces.isEmpty()) item { EmptyState(Icons.Rounded.FolderOpen, stringResource(R.string.sessions_empty), stringResource(R.string.search), { search = "" }) }
            workspaceSections.forEach { (ws, firstSession, groups) ->
                item(key = ws.jid) {
                    Column(Modifier.padding(vertical = 4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(ws.agentProfileAvatarEmoji?.takeUnless { it == "" } ?: "✦", color = MaterialTheme.colorScheme.primary)
                            Text(ws.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (!compact && multipleWorkspaces) PinAction(ws.isPinned) { store.pin(ws) }
                            if (!compact && firstSession != null) state.fileSessionId(ws.jid)?.let { sid ->
                                val sessionKey = SessionAddress.runtimeJid(ws.jid, sid)
                                val openGeneration = store.generation
                                val openSelection = state.workflow.selectionRevision
                                val openPath = state.workflow.filePaths[sessionKey].orEmpty()
                                ActionIcon(Icons.Rounded.FolderOpen, stringResource(R.string.files)) {
                                    files = ws.jid to sid
                                    store.files(ws.jid, sid, openPath, openPath, openGeneration, openSelection)
                                }
                            }
                            ActionIcon(Icons.Rounded.Add, stringResource(R.string.new_session), enabled = ws.readOnly != true) { editSession(ws.jid, null) }
                        }
                    }
                }
                groups.forEach { (bucket, sessions) ->
                    stickyHeader(key = "${ws.jid}:bucket:$bucket") {
                        Surface(Modifier.fillMaxWidth(), color = headerColor) {
                            Text(sessionBucketHeader(recencyLabel(bucket), ws.name, crossWorkspaceMixed = false),
                                Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    items(sessions, key = { "${ws.jid}:${it.id}" }) { sid ->
                        val messages = state.workflow.chats[SessionAddress.runtimeJid(ws.jid, sid.id)]?.messages.orEmpty()
                        SessionRow(ws, sid, ws.jid == state.data.selectedWorkspaceJid && sid.id == state.data.selectedSessionId,
                            { select(ws.jid, sid.id) }, { store.pin(ws.jid, sid) }, { editSession(ws.jid, sid) }, messages,
                            containerColor = headerColor)
                    }
                }
            }
        }
    }
    files?.takeIf { (ws, sid) -> state.fileSessionId(ws) == sid }?.let { (ws, sid) ->
        key(ws, sid, store.generation, state.workflow.selectionRevision) {
            InsetBottomSheet(onDismissRequest = { files = null }) { FilesBrowser(ws, sid, state, store) { files = null } }
        }
    }
}

@Composable
private fun FilesBrowser(ws: String, sid: String, state: AppState, store: WorkflowStore, dismiss: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var fileError by remember(ws, sid) { mutableStateOf<Int?>(null) }
    var reading by remember(ws, sid) { mutableStateOf(false) }
    val generation = store.generation
    val selection = state.workflow.selectionRevision
    val sessionKey = SessionAddress.runtimeJid(ws, sid)
    val path = state.workflow.filePaths[sessionKey].orEmpty()
    // A pending picker belongs to this sheet and store, even if the visible path changes and returns.
    val uploadTarget = remember(store, sessionKey, generation) { mutableStateOf<WorkflowStore.UploadTarget?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val destination = uploadTarget.consumePickerTarget() ?: return@rememberLauncherForActivityResult
        if (uri == null || reading || !destination.current()) return@rememberLauncherForActivityResult
        reading = true
        fileError = null
        scope.launch {
            try {
                val upload = destination.readAndUpload {
                    context.contentResolver.readPickedFile(uri, AttachmentLimits.FILE_BYTES)
                } ?: return@launch
                try {
                    upload.join()
                } finally {
                    if (!isActive) upload.cancel()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: InputTooLarge) {
                if (destination.current()) fileError = R.string.file_too_large
            } catch (_: OutOfMemoryError) {
                if (destination.current()) fileError = R.string.file_memory_low
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                if (destination.current()) fileError = R.string.file_failed
            } finally {
                reading = false
            }
        }
    }
    var preview by remember(ws, sid) { mutableStateOf<MarkdownAsset.Workspace?>(null) }
    val mediaLoader = store.markdownImageLoader(context)
    preview?.let { asset ->
        if (MarkdownAsset.isImage(asset.path)) MarkdownImageViewer(asset, mediaLoader) { preview = null }
        else WorkspaceFilePreview(asset, mediaLoader) { preview = null }
    }
    FilesBrowserContent(
        path = path,
        entries = state.workflow.files[sessionKey].orEmpty(),
        uploading = reading || "upload:$sessionKey" in state.workflow.busy || "files:$sessionKey" in state.workflow.busy,
        failed = fileError != null,
        failureMessage = fileError ?: R.string.file_failed,
        onNavigateParent = { store.files(ws, sid, path.substringBeforeLast('/', ""), path, generation, selection) },
        onUpload = upload@{
            val target = store.uploadTarget(ws, sid, path, generation, selection) ?: return@upload
            uploadTarget.launchPickerSafely(target, onUnavailable = {
                Toast.makeText(context, R.string.file_picker_unavailable, Toast.LENGTH_SHORT).show()
            }) {
                picker.launch(arrayOf("*/*"))
            }
        },
        onOpenEntry = { file ->
            if (file.isDirectory) store.files(ws, sid, file.path, path, generation, selection)
            else preview = MarkdownAsset.Workspace(ws, sid, file.path)
        },
        onDismiss = dismiss,
    )
}

@Composable
internal fun FilesBrowserContent(
    path: String,
    entries: List<WorkspaceFileEntry>,
    uploading: Boolean,
    failed: Boolean,
    onNavigateParent: () -> Unit,
    onUpload: () -> Unit,
    onOpenEntry: (WorkspaceFileEntry) -> Unit,
    onDismiss: () -> Unit = {},
    modifier: Modifier = Modifier,
    failureMessage: Int = R.string.file_failed,
) {
    val tokens = LocalHappyClawTokens.current
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.files),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                ActionIcon(Icons.Rounded.Close, stringResource(R.string.dismiss), onClick = onDismiss)
            }
        }
        item(key = "path") {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        Icons.Rounded.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        path.ifEmpty { "/" },
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        item(key = "actions") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onNavigateParent,
                    modifier = Modifier.testTag("files.parent"),
                    enabled = path.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Rounded.ArrowUpward, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.parent_folder))
                }
                FilledTonalButton(
                    onClick = onUpload,
                    modifier = Modifier.testTag("files.upload"),
                    enabled = !uploading,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Rounded.UploadFile, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.upload))
                }
            }
        }
        if (failed) {
            item(key = "error") {
                Text(
                    stringResource(failureMessage),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        if (entries.isEmpty()) {
            item(key = "empty") {
                Text(
                    stringResource(R.string.empty_list),
                    modifier = Modifier.padding(vertical = 16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        items(entries, key = { "entry:${it.path}" }) { file ->
            val formattedSize = if (file.isDirectory) null else formatFileSize(file.size)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = tokens.elevated,
                border = BorderStroke(1.dp, tokens.border.copy(alpha = 0.6f)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("files.entry.${file.path}")
                        .clickable { onOpenEntry(file) }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Surface(
                        modifier = Modifier.size(34.dp),
                        shape = RoundedCornerShape(8.dp),
                        color = if (file.isDirectory) tokens.accentSoft else MaterialTheme.colorScheme.surfaceContainer,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = when {
                                    file.isDirectory -> Icons.Rounded.Folder
                                    MarkdownAsset.isImage(file.path) -> Icons.Rounded.Image
                                    else -> Icons.Rounded.Description
                                },
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = if (file.isDirectory) tokens.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Text(
                        file.name,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (file.isDirectory) {
                        Icon(
                            Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (formattedSize != null) {
                        Text(
                            formattedSize,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

internal fun agentsTwoPane(widthDp: Float) = widthDp >= 760f

@Composable
internal fun AgentsScreen(state: AppState) {
    var search by rememberSaveable { mutableStateOf("") }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = state.data.agents.firstOrNull { it.id == selectedId }
    val listState = rememberLazyListState()
    BackHandler(enabled = selected != null) { selectedId = null }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = agentsTwoPane(maxWidth.value) && state.data.agents.isNotEmpty()
        val listWidth = (maxWidth * .38f).coerceIn(300.dp, 400.dp)
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            if (wide || selected == null) {
                Column(if (wide) Modifier.width(listWidth) else Modifier.fillMaxWidth()) {
                    SearchField(search, { search = it }, stringResource(R.string.search_agents))
                    LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
                        val profiles = state.data.agents.filter { it.name.contains(search, true) || it.identityPrompt.orEmpty().contains(search, true) || it.modelSummary.orEmpty().contains(search, true) }
                        if (profiles.isEmpty()) item { EmptyState(Icons.Rounded.SmartToy, stringResource(R.string.no_agents), stringResource(R.string.search), { search = "" }) }
                        items(profiles, key = { it.id }) { profile ->
                            val isSelected = profile.id == selectedId
                            PaperCard(
                                Modifier.fillMaxWidth().semantics { this.selected = isSelected },
                                selected = isSelected, onClick = { selectedId = profile.id },
                                contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.Top,
                            ) {
                                Text("${profile.avatarEmoji.orEmpty()} ${profile.name}", style = MaterialTheme.typography.titleMedium)
                                if (profile.isBuiltIn) Text(stringResource(R.string.builtin_agent))
                                Text(profile.identityPrompt.orEmpty(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text("${profile.modelSummary.orEmpty()} · ${profile.workspaceCount}")
                            }
                        }
                    }
                }
            }
            if (wide) VerticalDivider()
            if (selected != null) {
                key(selected.id) { AgentDetail(selected) { selectedId = null } }
            } else if (wide) {
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.select_agent_detail), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun AgentDetail(profile: AgentProfile, back: () -> Unit) {
    Column(Modifier.fillMaxHeight().centeredListWidth()) {
        TextButton(onClick = back) { Text(stringResource(R.string.back)) }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Text("${profile.avatarEmoji.orEmpty()} ${profile.name}", style = MaterialTheme.typography.titleLarge)
                Text("${profile.modelSummary.orEmpty()} · ${profile.workspaceCount}")
                Text(profile.tags.joinToString(" · "))
            }
            listOf(
                R.string.identity_prompt to profile.identityPrompt,
                R.string.soul_prompt to profile.soulPrompt,
                R.string.agents_prompt to profile.agentsPrompt,
                R.string.tools_prompt to profile.toolsPrompt,
            ).forEach { (title, content) ->
                item {
                    Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
                    SelectionContainer { ChatMarkdown(content?.takeIf { it.isNotEmpty() } ?: stringResource(R.string.inherited_prompt)) }
                }
            }
        }
    }
}

@Composable
internal fun AutomationsScreen(state: AppState, store: WorkflowStore) {
    var search by rememberSaveable { mutableStateOf("") }
    var workItems by rememberSaveable { mutableStateOf(false) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    val editing = state.data.automations.firstOrNull { it.id == editingId }
    var create by rememberSaveable { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<AutomationItem?>(null) }
    Column(Modifier.centeredListWidth()) {
        Row {
            FilterChip(!workItems, { workItems = false }, label = { Text(stringResource(R.string.scheduled)) })
            FilterChip(workItems, { workItems = true }, label = { Text(stringResource(R.string.work_items)) })
            if (ServerCapability.automations !in state.workflow.unsupported) ActionIcon(Icons.Rounded.Add, stringResource(R.string.create), enabled = state.data.workspaces.isNotEmpty()) { create = true }
        }
        SearchField(search, { search = it }, stringResource(R.string.search))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
            if ((workItems && ServerCapability.workItems in state.workflow.unsupported) || (!workItems && ServerCapability.automations in state.workflow.unsupported)) {
                item { Text(stringResource(R.string.server_unsupported)) }
            } else if (workItems) {
                items(state.workflow.workItems.filter { it.title.contains(search, true) || it.summary.orEmpty().contains(search, true) || it.workspaceName.orEmpty().contains(search, true) }, key = { it.id }) { item ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            Text(item.title, style = MaterialTheme.typography.titleMedium)
                            Text(if (item.status == "waiting_human") stringResource(R.string.waiting_human) else workflowStatus(item.status))
                            Text(item.summary.orEmpty())
                            Text("${item.workspaceName.orEmpty()} · ${item.updatedAt.orEmpty()}")
                        }
                    }
                }
            } else {
                val values = state.data.automations.filter { it.name.contains(search, true) || it.prompt.orEmpty().contains(search, true) }
                if (values.isEmpty()) item { EmptyState(Icons.Rounded.Schedule, stringResource(R.string.empty_list), stringResource(R.string.create), { create = true }) }
                items(values, key = { it.id }) { item -> AutomationCard(item, "automation:${item.id}" !in state.workflow.busy,
                    { store.toggle(item) }, { store.run(item) }, { editingId = item.id }, { deleting = item }) }
            }
        }
    }
    if (create || editing != null) AutomationEditor(editing, state, store) { create = false; editingId = null }
    deleting?.let { item -> AppAlertDialog(onDismissRequest = { deleting = null }, title = { Text(stringResource(R.string.delete_automation)) }, text = { Text(item.name) }, confirmButton = { TextButton(onClick = { store.delete(item); deleting = null }) { Text(stringResource(R.string.delete)) } }, dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } }) }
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
    InsetDialog(onDismissRequest = { if (!busy) dismiss() }) {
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
internal fun workflowStatus(status: String): String = when (status) {
    "running" -> stringResource(R.string.status_running)
    "completed", "succeeded", "success" -> stringResource(R.string.status_completed)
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
internal fun scheduleSummary(schedule: AutomationSchedule?): String = when (schedule?.kind) {
    "cron" -> humanSchedule(schedule.cronExpr)?.let { (time, weekday) -> stringResource(if (weekday) R.string.weekday_schedule else R.string.daily_schedule, time) } ?: stringResource(R.string.schedule_cron)
    "interval" -> schedule.intervalMs?.let { stringResource(R.string.schedule_interval, maxOf(1, it / 60000)) } ?: stringResource(R.string.schedule_interval_default)
    "once" -> schedule.runAt?.let { localAutomationTime(it) } ?: stringResource(R.string.schedule_once)
    else -> stringResource(R.string.schedule_manual)
}

@Composable
internal fun localAutomationTime(value: String): String = formatAutomationTime(value, stringResource(R.string.automation_time_pattern))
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
