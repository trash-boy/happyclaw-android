package io.happyclaw.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.Alignment
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import io.happyclaw.design.HappyClawSwitch
import io.happyclaw.design.LocalCarMode
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.happyclaw.domain.*
import io.happyclaw.kit.*

@Composable
internal fun PlatformHub(state: AppState, store: PlatformStore, open: (String) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(state.data.selectedWorkspaceJid) { store.overview(); store.inbox() }
    PlatformHubContent(state, query, { query = it }, { store.overview(true); store.inbox(true) }, open)
}

internal data class PlatformHubLayout(
    val categories: List<Pair<FeatureCategory, List<WebFeatureDescriptor>>>,
    val developerEntries: List<WebFeatureDescriptor>,
)

internal fun platformHubLayout(
    state: AppState,
    query: String,
    jituo: Boolean = BuildConfig.JITUO,
): PlatformHubLayout {
    val developerEntries = mutableListOf<WebFeatureDescriptor>()
    val categories = FeatureCategory.entries
        .filter { it != FeatureCategory.coreWorkflow }
        .map { category ->
            val visible = FeatureRegistry.features(category).filter { descriptor ->
                descriptor.platformDestination != PlatformDestination.voiceInput &&
                    (descriptor.platformDestination != PlatformDestination.credentials ||
                        (state.isDemo || ServerCapability.credentials in state.platform.loaded) &&
                        state.currentUser?.role != "guest" &&
                        ServerCapability.credentials !in state.workflow.unsupported) &&
                    (query.isBlank() ||
                        descriptor.title.contains(query, true) ||
                        descriptor.subtitle.contains(query, true) ||
                        descriptor.webRoute.contains(query, true))
            }
            if (jituo) {
                val (dev, main) = visible.partition { it.platformDestination == PlatformDestination.webParityRegistry }
                developerEntries += dev
                category to main
            } else {
                category to visible
            }
        }
    return PlatformHubLayout(categories = categories, developerEntries = developerEntries)
}

@Composable
internal fun PlatformHubContent(
    state: AppState,
    query: String,
    search: (String) -> Unit,
    refresh: () -> Unit,
    open: (String) -> Unit,
    jituo: Boolean = LocalCarMode.current,
) {
    val diagnosticsTitle = stringResource(R.string.platform_diagnostics)
    val layout = remember(state.isDemo, state.currentUser?.role, state.platform.loaded, state.workflow.unsupported, query, jituo) {
        platformHubLayout(state, query, jituo)
    }
    var developerExpanded by rememberSaveable { mutableStateOf(false) }
    var developerCollapsedInSearch by remember(query) { mutableStateOf(false) }
    val showDeveloperEntries = if (query.isNotBlank()) !developerCollapsedInSearch else developerExpanded
    BoxWithConstraints(Modifier.fillMaxSize()) {
    LazyVerticalGrid(columns = GridCells.Fixed(platformHubColumns(maxWidth.value)), modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.platform_hub), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                if (jituo) {
                    FilledTonalButton(onClick = { open(BRIEFING_ROUTE) }, modifier = Modifier.heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp)) {
                        Icon(Icons.Rounded.PlayArrow, null)
                        Text(stringResource(R.string.briefing_title), style = MaterialTheme.typography.titleMedium)
                    }
                }
                ActionIcon(Icons.Rounded.Refresh, stringResource(R.string.platform_refresh), onClick = refresh)
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) { SearchField(query, search, stringResource(R.string.platform_search)) }
        item(span = { GridItemSpan(maxLineSpan) }) {
            val count = state.inboxItems().count { it.kind != InboxKind.running }
            val subtitle = if (state.platform.inboxLimited) stringResource(R.string.platform_inbox_recent_scope)
                else state.currentUser?.displayName ?: stringResource(R.string.app_name)
            val badge = if (state.platform.inboxLimited) stringResource(R.string.platform_inbox_recent_count, count)
                else count.toString()
            HubTile(Icons.Rounded.Inbox, stringResource(R.string.platform_inbox), subtitle, badge) { open("inbox") }
        }
        layout.categories.forEach { (category, entries) ->
            if (entries.isNotEmpty()) item(key = "category:${category.name}", span = { GridItemSpan(maxLineSpan) }) {
                Text(stringResource(when (category) {
                    FeatureCategory.knowledgeAndTasks -> R.string.platform_category_knowledge
                    FeatureCategory.capabilities -> R.string.platform_category_capabilities
                    FeatureCategory.observability -> R.string.platform_category_observability
                    else -> R.string.platform_category_personalization
                }), Modifier.padding(top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(entries, key = { it.id }) { descriptor ->
                val destination = descriptor.platformDestination!!
                HubTile(destination.icon(), stringResource(descriptor.titleResource()), stringResource(descriptor.subtitleResource()), platformBadge(destination, state), loading = state.badgeAvailability(destination) == BadgeAvailability.loading) { open(destination.name) }
            }
            if (category == FeatureCategory.observability && (query.isBlank() || diagnosticsTitle.contains(query, true))) item(key = "diagnostics") {
                HubTile(Icons.Rounded.BugReport, diagnosticsTitle, stringResource(R.string.diagnostics_subtitle), "") { open(PlatformDestination.monitor.name) }
            }
        }
        if (layout.developerEntries.isNotEmpty()) {
            item(key = "developer:header", span = { GridItemSpan(maxLineSpan) }) {
                Surface(
                    onClick = {
                        if (query.isNotBlank()) developerCollapsedInSearch = !developerCollapsedInSearch
                        else developerExpanded = !developerExpanded
                    },
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(Icons.Rounded.Code, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            stringResource(R.string.platform_developer_section),
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Icon(
                            if (showDeveloperEntries) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = stringResource(if (showDeveloperEntries) R.string.message_collapse else R.string.message_expand),
                            modifier = Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (showDeveloperEntries) {
                items(layout.developerEntries, key = { it.id }) { descriptor ->
                    val destination = descriptor.platformDestination!!
                    HubTile(destination.icon(), stringResource(descriptor.titleResource()), stringResource(descriptor.subtitleResource()), platformBadge(destination, state), loading = state.badgeAvailability(destination) == BadgeAvailability.loading) { open(destination.name) }
                }
            }
        }
        items(state.platform.errors.keys.sorted(), key = { "error:$it" }, span = { GridItemSpan(maxLineSpan) }) { key -> Text(state.platform.errors.getValue(key).text(), color = MaterialTheme.colorScheme.error) }
    }
    }
}

@Composable
private fun HubTile(icon: ImageVector, title: String, subtitle: String, badge: String, loading: Boolean = false, open: () -> Unit) {
    Card(onClick = open, colors = CardDefaults.cardColors(containerColor = io.happyclaw.design.LocalHappyClawTokens.current.elevated)) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.primaryContainer) { Icon(icon, null, Modifier.padding(10.dp).size(22.dp), tint = MaterialTheme.colorScheme.primary) }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
            if (loading) ShimmerBadge()
            else if (badge.isNotBlank()) Badge(containerColor = MaterialTheme.colorScheme.surfaceContainer, contentColor = MaterialTheme.colorScheme.onSurfaceVariant) { Text(badge) }
            Icon(Icons.Rounded.ChevronRight, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun PlatformDestination.icon(): ImageVector = when (this) {
    PlatformDestination.credentials -> Icons.Rounded.Key
    PlatformDestination.memory -> Icons.Rounded.Psychology
    PlatformDestination.workItems -> Icons.Rounded.TaskAlt
    PlatformDestination.skills -> Icons.Rounded.AutoAwesome
    PlatformDestination.mcpServers -> Icons.Rounded.Hub
    PlatformDestination.plugins -> Icons.Rounded.Extension
    PlatformDestination.channels -> Icons.Rounded.Forum
    PlatformDestination.usage -> Icons.Rounded.BarChart
    PlatformDestination.monitor -> Icons.Rounded.MonitorHeart
    PlatformDestination.webParityRegistry -> Icons.Rounded.AccountTree
    PlatformDestination.appearance -> Icons.Rounded.Palette
    PlatformDestination.settings -> Icons.Rounded.Settings
    else -> Icons.Rounded.BugReport
}

@Composable
private fun platformBadge(destination: PlatformDestination, state: AppState): String {
    if (state.badgeAvailability(destination) != BadgeAvailability.ready) return ""
    return when (destination) {
        PlatformDestination.credentials -> if (state.platform.credentialWarningCount > 0) stringResource(R.string.vault_warning_count, state.platform.credentialWarningCount) else state.platform.credentialCount.toString()
        PlatformDestination.memory -> if (state.platform.memoryWorkspace == state.data.selectedWorkspaceJid) state.platform.memories.size.toString() else ""
        PlatformDestination.workItems -> state.workflow.workItems.size.toString()
        PlatformDestination.skills -> stringResource(R.string.platform_ratio, state.workflow.skills.count { it.enabled }, state.workflow.skills.size)
        PlatformDestination.mcpServers -> state.platform.mcp.count { it.enabled }.toString()
        PlatformDestination.plugins -> state.platform.plugins.size.toString()
        PlatformDestination.channels -> state.platform.channels.count { it.enabled }.toString()
        PlatformDestination.webParityRegistry -> stringResource(R.string.platform_count, FeatureRegistry.allFeatures.size)
        else -> ""
    }
}

/** Only searchable pages need the post-inset height. Keep other pages in the normal composition pass. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlatformPageLayout(searchable: Boolean, limitWidth: Boolean, content: @Composable ColumnScope.(Boolean) -> Unit) {
    val modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp).centeredListWidth(limitWidth)
    val spacing = Arrangement.spacedBy(8.dp)
    if (searchable) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // The full memory header needs roughly 330dp plus room for the first result.
            val compact = useCompactIme(WindowInsets.isImeVisible, compactHeight = maxHeight < 480.dp)
            Column(modifier.padding(vertical = if (compact) 4.dp else 16.dp), verticalArrangement = spacing) { content(compact) }
        }
    } else {
        Column(modifier.padding(vertical = 16.dp), verticalArrangement = spacing) { content(false) }
    }
}

@Composable
internal fun PlatformPage(destination: PlatformDestination?, inbox: Boolean, state: AppState, store: PlatformStore, back: () -> Unit, selectSession: (String, String) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var detail by rememberSaveable { mutableStateOf<String?>(null) }
    var automationDetail by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var selectedKind by rememberSaveable { mutableStateOf<String?>(null) }
    var forget by rememberSaveable { mutableStateOf<String?>(null) }
    val ws = state.data.selectedWorkspaceJid
    LaunchedEffect(destination, ws) { destination?.let { store.load(it) }; if (inbox) store.inbox() }
    var detailWorkspace by rememberSaveable { mutableStateOf(ws) }
    LaunchedEffect(ws) { if (detailWorkspace != ws) { detail = null; adding = false; forget = null; detailWorkspace = ws } }
    if (automationDetail != null) {
        AutomationRunsPage(automationDetail!!, state, store, { automationDetail = null }, selectSession)
        BackHandler { automationDetail = null }
        return
    }
    val goBack = { if (detail != null) detail = null else back() }
    BackHandler(detail != null) { detail = null }
    if (detail != null && destination == PlatformDestination.memory) {
        val item = state.platform.memories.firstOrNull { it.id == detail } ?: WorkspaceMemoryItem(detail!!, MemoryKind.fact, "", "")
        MemoryDetail(item, ws, state, store, goBack)
        return
    }
    if (detail != null) {
        val item = state.platform.workDetails[detail] ?: state.workflow.workItems.firstOrNull { it.id == detail } ?: WorkItem(detail!!, stringResource(R.string.platform_work_detail), "open")
        WorkDetail(item, state, store, goBack, selectSession)
        return
    }
    val cap = destination?.capability()
    val limitWidth = inbox || when (destination) {
        PlatformDestination.skills, PlatformDestination.mcpServers, PlatformDestination.channels -> true
        else -> false
    }
    val searchable = cap !in state.workflow.unsupported && when (destination) {
        PlatformDestination.usage, PlatformDestination.monitor, PlatformDestination.webParityRegistry -> false
        else -> true
    }
    PlatformPageLayout(searchable, limitWidth) { compactIme ->
        if (!compactIme) {
            Row { ActionIcon(Icons.Rounded.ArrowBack, stringResource(R.string.back), onClick = back); Spacer(Modifier.weight(1f)); ActionIcon(Icons.Rounded.Refresh, stringResource(R.string.platform_refresh)) { if (inbox) store.inbox(true) else destination?.let { store.load(it, true) } } }
            Text(stringResource(if (inbox) R.string.platform_inbox else FeatureRegistry.descriptor(destination!!)!!.titleResource()), style = MaterialTheme.typography.titleLarge)
            DomainMessages(state, cap?.name ?: "workItems", "inbox")
            if (cap in state.workflow.unsupported) {
                Text(stringResource(R.string.server_unsupported))
                if (destination != PlatformDestination.monitor && destination != PlatformDestination.usage) return@PlatformPageLayout
            }
        }
        val empty = when (destination) {
            PlatformDestination.memory -> state.platform.memories.isEmpty()
            PlatformDestination.workItems -> state.workflow.workItems.isEmpty()
            PlatformDestination.skills -> state.workflow.skills.isEmpty()
            PlatformDestination.mcpServers -> state.platform.mcp.isEmpty()
            PlatformDestination.plugins -> state.platform.plugins.isEmpty()
            PlatformDestination.channels -> state.platform.channels.isEmpty()
            PlatformDestination.monitor -> state.platform.monitor == null
            else -> false
        }
        val loading = empty && cap?.name in state.platform.busy
        if (loading && !compactIme) LoadingSkeleton()
        when (destination) {
            PlatformDestination.usage -> UsagePage(state) { store.load(PlatformDestination.usage, true) }
            PlatformDestination.monitor -> MonitorPage(state)
            PlatformDestination.webParityRegistry -> ParityPage()
            else -> {
                val memory = destination == PlatformDestination.memory
                val results = rememberLazyListState()
                // Keep the field at one composition site so changing the header never interrupts input.
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (compactIme) ActionIcon(Icons.Rounded.ArrowBack, stringResource(R.string.back), onClick = back)
                    OutlinedTextField(
                        query, { query = it; results.requestScrollToItem(0) },
                        label = { Text(stringResource(if (memory) R.string.memory_search else R.string.platform_search_items), maxLines = 1) },
                        modifier = Modifier.weight(1f), singleLine = true,
                    )
                    if (compactIme && memory && ws != null) {
                        ActionIcon(Icons.Rounded.Search, stringResource(R.string.platform_search_go)) { store.memories(query) }
                    }
                }
                if (memory && ws == null) { Text(stringResource(R.string.memory_no_workspace)); return@PlatformPageLayout }
                val actionsUnsupported = memory && ServerCapability.memoryActions in state.workflow.unsupported
                if (memory && !compactIme) {
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        TextButton(onClick = { store.memories(query) }) { Text(stringResource(R.string.platform_search_go)) }
                        TextButton(onClick = { adding = true }) { Text(stringResource(R.string.memory_add)) }
                    }
                    ChoicePicker(stringResource(R.string.memory_kind), selectedKind, listOf(null) + MemoryKind.entries.map { it.name }, { name -> stringResource(name?.let { MemoryKind.valueOf(it).label() } ?: R.string.memory_all) }) { selectedKind = it }
                    DomainMessages(state, "memory", "memoryAction")
                    if (actionsUnsupported) Text(stringResource(R.string.server_unsupported))
                }
                LazyColumn(state = results, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (compactIme) {
                        // Messages and loading indicators must scroll too, even for a long server error.
                        val keys = listOfNotNull(cap?.name ?: "workItems", "inbox", if (memory) "memoryAction" else null)
                        if (keys.any { it in state.platform.errors }) item { DomainMessages(state, *keys.toTypedArray()) }
                        if (actionsUnsupported) item { Text(stringResource(R.string.server_unsupported)) }
                        if (loading) item { LoadingSkeleton() }
                    }
                    when (destination) {
                        PlatformDestination.memory -> {
                            val values = state.platform.memories.filter { (selectedKind == null || it.kind.name == selectedKind) && (it.title.contains(query, true) || it.content.contains(query, true)) }
                            if (values.isEmpty()) item { EmptyState(destination?.icon() ?: Icons.Rounded.Inbox, stringResource(R.string.platform_empty), stringResource(R.string.platform_refresh), { destination?.let { store.load(it, true) } }) }
                            items(values, key = { it.id }) { item -> PaperCard(Modifier.fillMaxWidth(), onClick = { detail = item.id }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(stringResource(item.kind.label()), style = MaterialTheme.typography.labelMedium); Text(item.title, style = MaterialTheme.typography.titleMedium); Text(item.content, maxLines = 4)
                                TextButton(onClick = { forget = item.id }) { Text(stringResource(R.string.memory_forget)) }
                            } }
                        }
                        PlatformDestination.skills -> {
                            val values = state.workflow.skills.filter { it.name.contains(query, true) || it.description.orEmpty().contains(query, true) }
                            if (values.isEmpty()) item { EmptyState(destination?.icon() ?: Icons.Rounded.Inbox, stringResource(R.string.platform_empty), stringResource(R.string.platform_refresh), { destination?.let { store.load(it, true) } }) }
                            if (ServerCapability.skillToggle in state.workflow.unsupported) item { Text(stringResource(R.string.server_unsupported)) }
                            items(values, key = { it.id }) { item -> ToggleCard(item.name, listOfNotNull(item.source, item.description).joinToString("\n"), item.enabled, "skill:${item.id}" !in state.platform.busy && ServerCapability.skillToggle !in state.workflow.unsupported, { store.toggle(item) }); DomainMessages(state, "skill:${item.id}") }
                        }
                        PlatformDestination.mcpServers -> {
                            val values = state.platform.mcp.filter { it.name.contains(query, true) }
                            if (values.isEmpty()) item { EmptyState(destination?.icon() ?: Icons.Rounded.Inbox, stringResource(R.string.platform_empty), stringResource(R.string.platform_refresh), { destination?.let { store.load(it, true) } }) }
                            if (ServerCapability.mcpToggle in state.workflow.unsupported) item { Text(stringResource(R.string.server_unsupported)) }
                            items(values, key = { it.id }) { item -> ToggleCard(item.name, listOfNotNull(item.transport, item.status, item.toolCount?.let { stringResource(R.string.platform_tools, it) }).joinToString(" · "), item.enabled, !item.readOnly && "mcp:${item.id}" !in state.platform.busy && ServerCapability.mcpToggle !in state.workflow.unsupported, { store.toggle(item) }); DomainMessages(state, "mcp:${item.id}") }
                        }
                        PlatformDestination.plugins -> {
                            val values = state.platform.plugins.filter { it.name.contains(query, true) || it.description.orEmpty().contains(query, true) }
                            if (values.isEmpty()) item { EmptyState(destination?.icon() ?: Icons.Rounded.Inbox, stringResource(R.string.platform_empty), stringResource(R.string.platform_refresh), { destination?.let { store.load(it, true) } }) }
                            items(values, key = { it.id }) { item -> ToggleCard(item.name, listOfNotNull(item.marketplace, item.description).joinToString("\n"), item.enabled, "plugin:${item.id}" !in state.platform.busy && ServerCapability.pluginToggle !in state.workflow.unsupported, { store.toggle(item) }); DomainMessages(state, "plugin:${item.id}") }
                            if (ServerCapability.pluginToggle in state.workflow.unsupported) item { Text(stringResource(R.string.server_unsupported)) }
                        }
                        PlatformDestination.channels -> {
                            val values = state.platform.channels.filter { it.name.contains(query, true) || it.provider.contains(query, true) }
                            if (values.isEmpty()) item { EmptyState(destination?.icon() ?: Icons.Rounded.Inbox, stringResource(R.string.platform_empty), stringResource(R.string.platform_refresh), { destination?.let { store.load(it, true) } }) }
                            items(values, key = { it.id }) { channel ->
                                val connection = channel.connectionStatus()
                                val status = if (channel.enabled) connection else PlatformStatus.Disabled
                                val subtitle = listOfNotNull(
                                    channel.provider,
                                    when {
                                        connection == PlatformStatus.Disabled -> null
                                        channel.enabled -> stringResource(R.string.platform_enabled)
                                        // A missing wire status defaults to connected, even for disabled accounts.
                                        connection == PlatformStatus.Connected -> null
                                        else -> stringResource(connection.label)
                                    },
                                    channel.pairedCount?.let { stringResource(R.string.platform_channel_paired, it) },
                                ).joinToString(" · ")
                                PlatformStatusCard(channel.name, subtitle, status)
                            }
                        }
                        else -> {
                            if (inbox) {
                                val pending = state.inboxItems().filter { it.title.orEmpty().contains(query, true) || it.subtitle.contains(query, true) }
                                if (state.platform.inboxLimited && (pending.isNotEmpty() || query.isNotBlank())) {
                                    item(key = "inbox:limited") {
                                        Text(
                                            stringResource(R.string.platform_inbox_recent_scope),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                if (pending.isEmpty()) item {
                                    Text(stringResource(if (state.platform.inboxLimited && query.isBlank()) R.string.platform_inbox_recent_empty else R.string.platform_empty))
                                }
                                items(pending, key = { it.id }) { pendingItem ->
                                    val title = pendingItem.title?.takeIf { it.isNotBlank() }
                                    PlatformStatusCard(
                                        title ?: pendingItem.subtitle.ifBlank { stringResource(R.string.platform_pending_running) },
                                        if (title == null) "" else pendingItem.subtitle,
                                        pendingItem.kind.badgeStatus(),
                                    ) {
                                        when (pendingItem.target) {
                                            InboxTarget.session -> SessionAddress.split(pendingItem.key).let { (ws, sid) -> if (sid != null) selectSession(ws, sid) }
                                            InboxTarget.workItem -> { state.workflow.workItems.firstOrNull { it.id == pendingItem.key }?.let { store.workItem(it) }; detail = pendingItem.key }
                                            InboxTarget.automation -> automationDetail = pendingItem.key
                                        }
                                    }
                                }
                            } else {
                            val values = state.workflow.workItems.filter { (!inbox || !it.isEnded) && (it.title.contains(query, true) || it.summary.orEmpty().contains(query, true) || it.workspaceName.orEmpty().contains(query, true)) }
                            if (values.isEmpty()) item { EmptyState(destination?.icon() ?: Icons.Rounded.Inbox, stringResource(R.string.platform_empty), stringResource(R.string.platform_refresh), { destination?.let { store.load(it, true) } }) }
                            items(values, key = { it.id }) { item -> PaperCard(Modifier.fillMaxWidth(), onClick = { store.workItem(item); detail = item.id }, verticalArrangement = Arrangement.spacedBy(4.dp)) { Text(item.title, style = MaterialTheme.typography.titleMedium); Text(workStage(item)); Text(item.attention ?: item.summary.orEmpty()); Text(item.workspaceName.orEmpty()) } }
                            }
                        }
                    }
                }
            }
        }
    }
    if (adding && ws != null) MemoryEditor(null, ws, state, store) { adding = false }
    forget?.let { id -> ConfirmAction(R.string.memory_forget_confirm, R.string.memory_forget_message, { forget = null }) {
        state.platform.memories.firstOrNull { it.id == id }?.let { item -> ws?.let { store.forget(item, it) } }; forget = null
    } }
}

@Composable
private fun PlatformStatusCard(title: String, subtitle: String, status: PlatformStatus, onClick: (() -> Unit)? = null) {
    val tokens = io.happyclaw.design.LocalHappyClawTokens.current
    val (icon, color) = when (status) {
        PlatformStatus.Question -> Icons.Rounded.HelpOutline to tokens.warning
        PlatformStatus.Approval -> Icons.Rounded.AssignmentTurnedIn to tokens.warning
        PlatformStatus.Failure, PlatformStatus.Error -> Icons.Rounded.ErrorOutline to tokens.danger
        PlatformStatus.Running -> Icons.Rounded.PlayCircle to tokens.accent
        PlatformStatus.Connected -> Icons.Rounded.CheckCircle to tokens.success
        PlatformStatus.Connecting, PlatformStatus.Reconnecting -> Icons.Rounded.Sync to tokens.accent
        PlatformStatus.Disconnected -> Icons.Rounded.CloudOff to tokens.warning
        PlatformStatus.Idle -> Icons.Rounded.Schedule to tokens.textSecondary
        PlatformStatus.Disabled -> Icons.Rounded.PauseCircle to tokens.textSecondary
        PlatformStatus.Unknown -> Icons.Rounded.HelpOutline to tokens.textSecondary
    }
    PaperCard(Modifier.fillMaxWidth(), onClick = onClick, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Surface(shape = MaterialTheme.shapes.large, color = color.copy(alpha = .12f), contentColor = color) {
                Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text(stringResource(status.label), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = tokens.textSecondary)
    }
}

@Composable
private fun DomainMessages(state: AppState, vararg keys: String) { keys.distinct().forEach { key -> state.platform.errors[key]?.let { Text(it.text(), color = MaterialTheme.colorScheme.error) } } }
@Composable
private fun InfoCard(title: String, text: String) { PaperCard(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) { Text(title, style = MaterialTheme.typography.titleMedium); Text(text) } }
@Composable
private fun ToggleCard(title: String, text: String, checked: Boolean, enabled: Boolean, toggle: () -> Unit) {
    PaperCard(Modifier.fillMaxWidth()) { Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) { Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) { Text(title, style = MaterialTheme.typography.titleMedium); Text(text, style = MaterialTheme.typography.bodySmall) }; HappyClawSwitch(checked, { toggle() }, enabled = enabled) } }
}
@Composable
private fun ConfirmAction(title: Int, message: Int, dismiss: () -> Unit, confirm: () -> Unit) {
    AppAlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(title)) }, text = { Text(stringResource(message)) }, confirmButton = { TextButton(onClick = confirm) { Text(stringResource(R.string.confirm)) } }, dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } })
}
internal fun MemoryKind.label() = when (this) { MemoryKind.fact -> R.string.memory_fact; MemoryKind.decision -> R.string.memory_decision; MemoryKind.lesson -> R.string.memory_lesson; MemoryKind.openLoop -> R.string.memory_open_loop }
@Composable
private fun workStage(item: WorkItem) = stringResource(when (item.stage ?: item.status) { "approval", "waiting_human" -> R.string.platform_stage_approval; "answer" -> R.string.platform_stage_answer; "blocked" -> R.string.platform_stage_blocked; "failed" -> R.string.platform_stage_failed; "working", "running" -> R.string.platform_stage_working; "idle" -> R.string.platform_stage_idle; "ended", "completed" -> R.string.platform_stage_ended; else -> R.string.platform_stage_idle })

@Composable
private fun MemoryEditor(item: WorkspaceMemoryItem?, ws: String, state: AppState, store: PlatformStore, dismiss: () -> Unit) {
    var title by rememberSaveable(item?.id) { mutableStateOf(item?.title.orEmpty()) }
    var content by rememberSaveable(item?.id) { mutableStateOf(item?.content.orEmpty()) }
    var kind by rememberSaveable(item?.id) { mutableStateOf(item?.kind?.name ?: MemoryKind.fact.name) }
    val expectedRevision by rememberSaveable(item?.id) { mutableIntStateOf(item?.revision ?: 0) }
    var completion by rememberSaveable { mutableStateOf<Long?>(null) }
    val busy = "memoryAction" in state.platform.busy
    LaunchedEffect(state.platform.completed["memoryAction"]) {
        if (completion?.let { (state.platform.completed["memoryAction"] ?: 0) > it } == true) dismiss()
    }
    InsetDialog(onDismissRequest = { if (!busy) dismiss() }) {
        Surface(shape = MaterialTheme.shapes.large) { Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(if (item == null) R.string.memory_add else R.string.memory_edit), style = MaterialTheme.typography.titleLarge)
            DomainMessages(state, "memoryAction")
            if (ServerCapability.memoryActions in state.workflow.unsupported) Text(stringResource(R.string.server_unsupported))
            if (item == null) ChoicePicker(stringResource(R.string.memory_kind), kind, MemoryKind.entries.map { it.name }, { stringResource(MemoryKind.valueOf(it).label()) }) { kind = it }
            OutlinedTextField(title, { title = it }, label = { Text(stringResource(R.string.memory_title)) }, enabled = !busy)
            OutlinedTextField(content, { content = it }, label = { Text(stringResource(R.string.memory_content)) }, minLines = 5, maxLines = 10, enabled = !busy)
            Row {
                TextButton(onClick = dismiss, enabled = !busy) { Text(stringResource(R.string.cancel)) }
                TextButton(onClick = { completion = state.platform.completed["memoryAction"] ?: 0; store.saveMemory(ws, item?.copy(revision = expectedRevision), MemoryKind.valueOf(kind), title, content) }, enabled = !busy && ServerCapability.memoryActions !in state.workflow.unsupported && title.isNotBlank() && content.isNotBlank()) { Text(stringResource(R.string.platform_save)) }
            }
        } }
    }
}

@Composable
private fun MemoryDetail(original: WorkspaceMemoryItem, ws: String?, state: AppState, store: PlatformStore, back: () -> Unit) {
    val item = state.platform.memories.firstOrNull { it.id == original.id } ?: original
    var editing by rememberSaveable(item.id) { mutableStateOf(false) }
    LaunchedEffect(item.id, ws) { ws?.let { store.memoryDetails(item, it); store.versions(item, it) } }
    val page = state.platform.versions[item.id]
    LazyColumn(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { TextButton(onClick = back) { Text(stringResource(R.string.back)) }; Text(stringResource(R.string.memory_detail), style = MaterialTheme.typography.titleLarge) }
        item { DomainMessages(state, "memoryDetail:${item.id}", "versions:${item.id}", "memoryAction") }
        if (ServerCapability.memoryDetails in state.workflow.unsupported) item { Text(stringResource(R.string.server_unsupported)) }
        item { Text(stringResource(R.string.memory_revision, item.revision, item.title), style = MaterialTheme.typography.titleMedium); SelectionContainer { Text(item.content) } }
        item { TextButton(onClick = { editing = true }, enabled = item.id in state.platform.readyMemories && "memoryAction" !in state.platform.busy) { Text(stringResource(R.string.memory_edit)) } }
        item { TextButton(onClick = { ws?.let { store.memoryDetails(item, it); store.versions(item, it) } }) { Text(stringResource(R.string.memory_reload)) } }
        item { Text(stringResource(R.string.memory_versions), style = MaterialTheme.typography.titleLarge) }
        if (ServerCapability.memoryVersions in state.workflow.unsupported) item { Text(stringResource(R.string.server_unsupported)) }
        items(page?.versions.orEmpty(), key = { it.revision }) { version -> InfoCard(stringResource(R.string.memory_revision, version.revision, version.title), version.content) }
        if (page?.versions.isNullOrEmpty()) item { Text(stringResource(R.string.platform_no_versions)) }
        if (page?.nextCursor != null) item { TextButton(onClick = { ws?.let { store.versions(item, it, page.nextCursor) } }, enabled = "versions:${item.id}" !in state.platform.busy) { Text(stringResource(R.string.memory_older)) } }
    }
    if (editing && ws != null) MemoryEditor(item, ws, state, store) { editing = false; store.versions(item, ws) }
}

@Composable
private fun WorkDetail(original: WorkItem, state: AppState, store: PlatformStore, back: () -> Unit, selectSession: (String, String) -> Unit) {
    val item = state.platform.workDetails[original.id] ?: state.workflow.workItems.firstOrNull { it.id == original.id } ?: original
    var action by rememberSaveable(item.id) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(item.id) { store.workItem(item) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = back) { Text(stringResource(R.string.back)) }
        Text(item.title, style = MaterialTheme.typography.titleLarge)
        DomainMessages(state, "workItem:${item.id}")
        if (ServerCapability.workItemDetails in state.workflow.unsupported) Text(stringResource(R.string.server_unsupported))
        Text(workStage(item)); item.workspaceName?.let { Text(it) }
        item.attention?.let { InfoCard(stringResource(R.string.platform_work_question), it) }
        InfoCard(stringResource(R.string.platform_work_summary), item.summary ?: stringResource(R.string.platform_work_no_summary))
        if (item.workspaceJid != null && item.agentId != null) TextButton(onClick = { selectSession(checkNotNull(item.workspaceJid), checkNotNull(item.agentId)) }) { Text(stringResource(R.string.platform_work_open)) }
        if (ServerCapability.workItemActions in state.workflow.unsupported) Text(stringResource(R.string.server_unsupported))
        else if (!item.isEnded) {
            if (item.needsApproval) Button(onClick = { action = true }, enabled = "workItem:${item.id}" !in state.platform.busy) { Text(stringResource(R.string.platform_work_approve)) }
            OutlinedButton(onClick = { action = false }, enabled = "workItem:${item.id}" !in state.platform.busy) { Text(stringResource(R.string.platform_work_stop)) }
        }
    }
    action?.let { approve -> ConfirmAction(if (approve) R.string.platform_work_approve_confirm else R.string.platform_work_stop_confirm, if (approve) R.string.platform_work_approve_message else R.string.platform_work_stop_message, { action = null }) { store.workItem(item, approve); action = null } }
}

internal fun platformMetricColumns(availableWidthDp: Float) = if (availableWidthDp >= 720f) 2 else 1

@Composable
private fun MetricGrid(content: LazyGridScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(platformMetricColumns(maxWidth.value)),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

@Composable
private fun MetricCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    PaperCard(Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        content()
    }
}

@Composable
private fun MetricRow(label: Int, value: String) {
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(label), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value.ifBlank { stringResource(R.string.not_set) }, Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.End)
    }
}

// Billing and usage load independently. Keep any available card visible during a refresh.
internal val PlatformState.loadingUsage: Boolean
    get() = usage == null && (ServerCapability.usage.name in busy || (billing == null && ServerCapability.billing.name in busy))

@Composable
private fun UsagePage(state: AppState, refresh: () -> Unit) {
    val platform = state.platform
    val usage = platform.usage
    MetricGrid {
        if ("billing" in platform.errors || ServerCapability.billing in state.workflow.unsupported) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    DomainMessages(state, "billing")
                    if (ServerCapability.billing in state.workflow.unsupported) Text(stringResource(R.string.server_unsupported))
                }
            }
        }
        platform.billing?.let { billing ->
            item {
                MetricCard(stringResource(R.string.platform_billing)) {
                    MetricRow(R.string.platform_plan, billing.planName.ifBlank { stringResource(R.string.platform_no_plan) })
                    MetricRow(R.string.platform_balance, billing.balanceDisplay)
                    MetricRow(R.string.platform_billing_method, stringResource(if (billing.autoRenew) R.string.platform_auto_renew else R.string.platform_no_plan))
                    val ratio = billing.quotaUsedRatio
                    if (ratio.isFinite()) {
                        MetricRow(R.string.platform_quota, stringResource(R.string.platform_percentage, (ratio * 100).toInt()))
                        LinearProgressIndicator(progress = { ratio.toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
        item(span = { GridItemSpan(if (platform.billing == null) maxLineSpan else 1) }) {
            when {
                platform.loadingUsage -> LoadingSkeleton()
                usage == null -> EmptyState(
                    Icons.Rounded.BarChart, stringResource(R.string.platform_usage_empty),
                    stringResource(R.string.platform_refresh), refresh,
                )
                else -> MetricCard(stringResource(R.string.platform_usage_overview)) {
                    MetricRow(R.string.platform_token_total, usage.totalTokens.toString())
                    MetricRow(R.string.platform_requests, stringResource(R.string.platform_request_count, usage.totalRequests))
                    usage.cacheHitRate?.takeIf { it.isFinite() }?.let {
                        MetricRow(R.string.platform_cache, stringResource(R.string.platform_percentage, (it * 100).toInt()))
                    }
                    usage.estimatedCostUSD?.takeIf { it.isFinite() }?.let {
                        MetricRow(R.string.platform_cost, stringResource(R.string.platform_usd, it))
                    }
                }
            }
        }
        val models = usage?.byModel.orEmpty()
        if (models.isNotEmpty()) {
            val maxTokens = models.maxOf { it.totalTokens }.coerceAtLeast(1)
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(stringResource(R.string.platform_model_usage), style = MaterialTheme.typography.titleLarge)
            }
            items(models, key = { it.id }) { model ->
                MetricCard(model.model) {
                    LinearProgressIndicator(
                        progress = { (model.totalTokens.toFloat() / maxTokens).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(stringResource(R.string.platform_model_tokens, model.inputTokens, model.outputTokens), style = MaterialTheme.typography.bodyMedium)
                    model.costUSD?.takeIf { it.isFinite() }?.let {
                        MetricRow(R.string.platform_cost, stringResource(R.string.platform_usd, it))
                    }
                }
            }
        }
    }
}

internal fun HCDiagnosticEvent.logMetadata(): String = listOfNotNull(
    timestamp.toString(),
    statusCode?.toString(),
    durationMs?.let { "$it ms" },
).joinToString(" · ")

@Composable
private fun MonitorPage(state: AppState) {
    var demoCleared by rememberSaveable { mutableStateOf(false) }
    val demoTitle = stringResource(R.string.platform_demo_log)
    val visualTime = LocalVisualTime.current
    val demoTimestamp = remember { java.time.Instant.ofEpochMilli(visualTime) }
    var events by remember { mutableStateOf(HCDiagnosticsLog.shared.snapshot(60)) }
    var clear by rememberSaveable { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    LaunchedEffect(state.platform.monitor, state.platform.busy, state.wsConnected, demoCleared) { events = if (state.isDemo) if (demoCleared) emptyList() else listOf(HCDiagnosticEvent(timestamp = demoTimestamp, category = HCDiagnosticEvent.Category.network, level = HCDiagnosticEvent.Level.info, title = demoTitle)) else HCDiagnosticsLog.shared.snapshot(60) }
    MetricGrid {
        state.platform.monitor?.let { monitor ->
            item {
                MetricCard(stringResource(if (monitor.healthy) R.string.platform_healthy else R.string.platform_unhealthy)) {
                    MetricRow(R.string.version, monitor.version)
                    MetricRow(R.string.platform_uptime, monitor.uptimeDisplay)
                    MetricRow(R.string.platform_active_sessions, monitor.activeSessions.toString())
                    MetricRow(R.string.platform_containers, monitor.activeContainers.toString())
                }
            }
        }
        item(span = { GridItemSpan(if (state.platform.monitor == null) maxLineSpan else 1) }) {
            MetricCard(stringResource(R.string.platform_connection_diagnostics)) {
                MetricRow(R.string.server_url, state.serverURL)
                state.platform.serverVersion?.display?.takeIf { it.isNotBlank() }?.let { MetricRow(R.string.server_version, it) }
                MetricRow(R.string.connection_mode, stringResource(if (state.isDemo) R.string.demo_mode else R.string.real_server))
                MetricRow(R.string.websocket, stringResource(if (state.wsConnected) R.string.connected else R.string.reconnecting))
                MetricRow(R.string.platform_network, stringResource(if (state.offline) R.string.offline_retry else R.string.connected))
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column {
                Text(stringResource(R.string.platform_diagnostics), style = MaterialTheme.typography.titleLarge)
                Row {
                    TextButton(onClick = {
                        val report = if (state.isDemo) events.joinToString("\n") { it.title } else HCDiagnosticsLog.shared.formattedReport()
                        clipboard.setText(AnnotatedString(report))
                    }, enabled = events.isNotEmpty()) { Text(stringResource(R.string.platform_copy)) }
                    TextButton(onClick = { clear = true }, enabled = events.isNotEmpty()) { Text(stringResource(R.string.platform_clear)) }
                }
                if (events.isEmpty()) Text(stringResource(R.string.platform_diagnostics_empty))
            }
        }
        items(events, key = { it.id.toString() }, span = { GridItemSpan(maxLineSpan) }) { event ->
            val detail = event.detail?.takeIf { it.isNotBlank() }
            InfoCard(event.title, listOfNotNull(detail, event.logMetadata()).joinToString("\n"))
        }
    }
    if (clear) ConfirmAction(R.string.platform_log_clear, R.string.platform_log_clear_message, { clear = false }) { if (state.isDemo) demoCleared = true else HCDiagnosticsLog.shared.clear(); events = emptyList(); clear = false }
}

@Composable
private fun ParityPage() { LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    items(FeatureRegistry.allFeatures, key = { it.id }) { feature -> InfoCard(stringResource(feature.titleResource()), listOf(
        stringResource(R.string.platform_parity_route, feature.webRoute), stringResource(R.string.platform_parity_api, feature.apiPrefix), stringResource(R.string.platform_parity_source, feature.webPageFile),
        stringResource(R.string.platform_parity_android, if (feature.platformDestination == PlatformDestination.voiceInput) stringResource(R.string.platform_voice_skipped) else stringResource(feature.titleResource())),
    ).joinToString("\n")) }
} }

@Composable
private fun AutomationRunsPage(id: String, state: AppState, store: PlatformStore, back: () -> Unit, selectSession: (String, String) -> Unit) {
    var cancel by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(id) { store.runs(id) }
    LazyColumn(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { TextButton(onClick = back) { Text(stringResource(R.string.back)) }; Text(state.data.automations.firstOrNull { it.id == id }?.name ?: stringResource(R.string.platform_runs), style = MaterialTheme.typography.titleLarge) }
        item { DomainMessages(state, "runs:$id", "runAction:$id") }
        if (ServerCapability.automationRuns in state.workflow.unsupported || ServerCapability.automationRunActions in state.workflow.unsupported) item { Text(stringResource(R.string.server_unsupported)) }
        item { TextButton(onClick = { store.runs(id) }) { Text(stringResource(R.string.platform_refresh)) }; TextButton(onClick = { store.markRunsRead(id) }, enabled = "runAction:$id" !in state.platform.busy && ServerCapability.automationRunActions !in state.workflow.unsupported) { Text(stringResource(R.string.platform_runs_read)) } }
        val runs = state.platform.runs[id].orEmpty()
        if (runs.isEmpty()) item { Text(stringResource(R.string.platform_no_run)) }
        items(runs, key = { it.id }) { run -> PaperCard(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(platformRunStatus(run.status), style = MaterialTheme.typography.titleMedium); Text(run.failure ?: run.summary.orEmpty()); Text(run.startedAt.orEmpty())
            run.sessionJid?.let { key -> TextButton(onClick = { val (ws, sid) = SessionAddress.split(key); if (sid != null) selectSession(ws, sid) }) { Text(stringResource(R.string.platform_run_session)) } }
            if (run.status == "running") TextButton(onClick = { cancel = run.id }, enabled = "runAction:$id" !in state.platform.busy && ServerCapability.automationRunActions !in state.workflow.unsupported) { Text(stringResource(R.string.platform_run_cancel)) }
        } }
    }
    cancel?.let { runId -> ConfirmAction(R.string.platform_run_cancel_title, R.string.platform_run_cancel_message, { cancel = null }) { state.platform.runs[id]?.firstOrNull { it.id == runId }?.let { store.cancelRun(id, it) }; cancel = null } }
}

@Composable
private fun platformRunStatus(status: String): String = when (status) {
    "running" -> stringResource(R.string.status_running)
    "success", "succeeded", "completed" -> stringResource(R.string.status_completed)
    "failed", "error" -> stringResource(R.string.status_failed)
    "cancelled", "canceled" -> stringResource(R.string.status_cancelled)
    else -> status
}
