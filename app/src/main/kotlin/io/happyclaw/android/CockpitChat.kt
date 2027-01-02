package io.happyclaw.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.automirrored.rounded.MenuOpen
import androidx.compose.material.icons.automirrored.rounded.ViewSidebar
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.happyclaw.design.CockpitTokens
import io.happyclaw.design.LocalCockpitColors
import io.happyclaw.design.LocalHappyClawTokens
import io.happyclaw.domain.AppTab
import io.happyclaw.domain.CockpitHandedness
import io.happyclaw.domain.PlatformDestination
import io.happyclaw.kit.ContextUsage
import kotlinx.coroutines.launch

internal val LocalCockpitWindowWidth = compositionLocalOf<Dp?> { null }
internal data class CockpitActions(
    val open: (String) -> Unit,
    val refresh: () -> Unit,
    val loadDeck: (Long, Boolean) -> Unit = { _, _ -> },
)
internal val LocalCockpitActions = compositionLocalOf<CockpitActions?> { null }
internal data class CockpitPanes(
    val plan: CockpitLayoutPlan, val drivingPad: Boolean, val toggleDrivingPad: () -> Unit, val toggleDeck: () -> Unit,
)
internal val LocalCockpitPanes = compositionLocalOf<CockpitPanes?> { null }

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun CockpitChat(
    state: AppState,
    sidebar: @Composable (onFocus: (Boolean) -> Unit) -> Unit,
    conversation: @Composable ColumnScope.(compact: Boolean) -> Unit,
) {
    val colors = LocalCockpitColors.current
    CompositionLocalProvider(
        LocalHappyClawTokens provides colors,
        LocalContentColor provides colors.textPrimary,
        LocalCarLiteRender provides true,
    ) {
        MaterialTheme(colorScheme = colors.colorScheme()) {
            BoxWithConstraints(Modifier.fillMaxSize().background(colors.canvas)) {
                val ime = WindowInsets.isImeVisible
                val window = LocalCockpitWindowWidth.current ?: maxWidth
                var sessionsExpanded by rememberSaveable { mutableStateOf(true) }
                var deckExpanded by rememberSaveable { mutableStateOf(true) }
                var wasWide by remember { mutableStateOf(false) }
                var focused by remember { mutableStateOf(false) }
                var temporarySessions by remember(ime, maxHeight < 420.dp) { mutableStateOf<Boolean?>(null) }
                val temporary = ime || maxHeight < 420.dp
                val prefs = CockpitLayoutPrefs(temporarySessions ?: sessionsExpanded, deckExpanded)
                val windowPlan = CockpitLayoutPolicy.resolve(window, maxHeight, ime, prefs, wasWide,
                    sessionSearchFocused = focused || temporarySessions == true)
                SideEffect { wasWide = windowPlan.supportsThreePanes }
                val plan = CockpitLayoutPolicy.fitToPane(windowPlan, maxWidth)
                val toggleList = if (window >= 840.dp) SplitSidebarState(plan.sessionsInSheet) {
                    if (temporary) temporarySessions = plan.sessionsInSheet else sessionsExpanded = plan.sessionsInSheet
                } else null
                val dockable = plan.supportsThreePanes && plan.height == CockpitHeight.Full
                var drivingPad by remember(state.identity) { mutableStateOf(false) }
                val focus = androidx.compose.ui.platform.LocalFocusManager.current
                val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
                val deck = if (drivingPad) 0.dp else plan.deckWidth
                val reading = if (drivingPad) maxWidth else plan.mainWidth
                var drawer by remember(dockable) { mutableStateOf(false) }
                val panes = CockpitPanes(plan, drivingPad, toggleDrivingPad = {
                    focus.clearFocus()
                    keyboard?.hide()
                    drivingPad = !drivingPad
                }) {
                    if (dockable) deckExpanded = !deckExpanded else drawer = true
                }
                val parkingStore = rememberCockpitParkingMemoStore()
                val readParkingMemo = rememberParkingMemoSpeech()
                val scope = rememberCoroutineScope()
                val serverOrigin = if (state.isDemo) "demo" else state.serverURL
                val accountId = state.currentUser?.id.ifNullOrBlank { if (state.isDemo) "demo" else "" }
                var parkingMemo by remember(serverOrigin, accountId) { mutableStateOf<ParkingSpotMemo?>(null) }
                var parkingEditorOpen by remember(serverOrigin, accountId) { mutableStateOf(false) }
                LaunchedEffect(serverOrigin, accountId) {
                    parkingMemo = if (accountId.isNotBlank()) parkingStore.read(serverOrigin, accountId) else null
                }
                if (parkingEditorOpen) {
                    ParkingMemoDialog(
                        initialNote = parkingMemo?.note.orEmpty(),
                        onConfirmSave = { confirmed ->
                            parkingEditorOpen = false
                            if (accountId.isNotBlank()) {
                                scope.launch {
                                    parkingMemo = runCatching {
                                        parkingStore.save(serverOrigin, accountId, confirmed)
                                    }.getOrNull()
                                }
                            }
                        },
                        onDismiss = { parkingEditorOpen = false },
                    )
                }
                val reverseSlots = window >= 600.dp &&
                    (LocalCockpitHandedness.current == CockpitHandedness.PassengerRight ||
                        LocalChatAppearance.current.resolveHandedness(carMode = true, windowWidthDp = window.value) == CockpitHandedness.PassengerRight)
                CockpitThreeSlotRow(
                    reverseSlots = reverseSlots,
                    modifier = Modifier.fillMaxSize(),
                    leading = if (drivingPad || plan.sessionsInSheet) null else ({
                        Box(Modifier.width(plan.sessionsWidth).fillMaxHeight().background(colors.surface).testTag("chat.sidebar")) {
                            sidebar { focused = it }
                            VerticalDivider(Modifier.align(if (reverseSlots) Alignment.CenterStart else Alignment.CenterEnd))
                        }
                    }),
                    center = {
                        // The siblings may come and go, but the editor, speech controller and
                        // LazyListState all live under this one unconditional call site.
                        CompositionLocalProvider(
                            LocalSplitSidebar provides toggleList,
                            LocalCockpitPanes provides panes,
                            LocalCockpitHandedness provides if (reverseSlots) CockpitHandedness.PassengerRight else CockpitHandedness.DriverLeft,
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                                Column(Modifier.width(reading).fillMaxHeight()) {
                                    conversation(plan.height.collapseQueue || ime)
                                }
                            }
                        }
                    },
                    trailing = if (deck <= 0.dp) null else ({
                        Box(Modifier.width(deck).fillMaxHeight()) {
                            CockpitContextDeck(
                                state = state,
                                modifier = Modifier.fillMaxSize(),
                                parkingMemo = parkingMemo,
                                onOpenParkingEditor = { parkingEditorOpen = true },
                                onReadParkingMemo = readParkingMemo,
                                onClearParkingMemo = {
                                    scope.launch {
                                        parkingStore.clear(serverOrigin, accountId)
                                        parkingMemo = null
                                    }
                                },
                            )
                            VerticalDivider(
                                Modifier.align(if (reverseSlots) Alignment.CenterEnd else Alignment.CenterStart),
                                color = colors.border,
                            )
                        }
                    }),
                )
                if (drawer) InsetBottomSheet(onDismissRequest = { drawer = false }) {
                    CockpitContextDeck(
                        state = state,
                        modifier = Modifier.fillMaxWidth(),
                        parkingMemo = parkingMemo,
                        onOpenParkingEditor = { drawer = false; parkingEditorOpen = true },
                        onReadParkingMemo = readParkingMemo,
                        onClearParkingMemo = {
                            scope.launch {
                                parkingStore.clear(serverOrigin, accountId)
                                parkingMemo = null
                            }
                        },
                    ) { drawer = false }
                }
            }
        }
    }
}

private inline fun String?.ifNullOrBlank(fallback: () -> String): String =
    if (this.isNullOrBlank()) fallback() else this

@Composable
internal fun CockpitTopBar(
    state: AppState, title: String, subtitle: String, context: ContextUsage?, ime: Boolean,
    selectSession: () -> Unit, inspect: () -> Unit,
) {
    val actions = LocalCockpitActions.current
    val sidebar = LocalSplitSidebar.current
    val panes = LocalCockpitPanes.current
    val height = panes?.plan?.height ?: CockpitHeight.Full
    val colors = LocalCockpitColors.current
    val large = LocalDensity.current.fontScale > 1.35f
    val refreshEnabled = !state.isDemo && AppTab.workspaces !in state.refreshingTabs
    var menu by remember { mutableStateOf(false) }
    val deckLabel = stringResource(if (panes?.plan?.deckInDrawer == false) R.string.car_deck_hide else R.string.car_deck_show)
    BoxWithConstraints(Modifier.fillMaxWidth().height(height.topBarHeight).background(colors.surface).testTag("chat.topBar")) {
        val full = maxWidth >= 756.dp
        val split = maxWidth >= 520.dp
        val shortcuts = actions != null && !ime && (maxWidth >= 320.dp && !large || maxWidth >= 520.dp)
        val reverseSlots = LocalCockpitHandedness.current == CockpitHandedness.PassengerRight
        CockpitThreeSlotRow(
            reverseSlots = reverseSlots,
            modifier = Modifier.fillMaxSize(),
            leading = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (panes != null) {
                        val label = stringResource(if (panes.drivingPad) R.string.car_full_chat else R.string.car_driving_pad)
                        val icon = if (panes.drivingPad) Icons.AutoMirrored.Rounded.Chat else Icons.Rounded.DirectionsCar
                        val tag = Modifier.testTag("chat.drivingPad.toggle")
                        if ((full || panes.drivingPad) && !large) {
                            TextButton(panes.toggleDrivingPad, tag.heightIn(min = 48.dp)) {
                                Icon(icon, null)
                                Text(label, Modifier.padding(start = 6.dp), maxLines = 1)
                            }
                        } else ActionIcon(icon, label, modifier = tag, onClick = panes.toggleDrivingPad)
                    }
                    if (sidebar != null && panes?.drivingPad != true) {
                        ActionIcon(if (sidebar.hidden) Icons.AutoMirrored.Rounded.MenuOpen else Icons.Rounded.Menu,
                            stringResource(if (sidebar.hidden) R.string.sidebar_show else R.string.sidebar_hide),
                            modifier = Modifier.testTag("chat.sidebar.toggle"), onClick = sidebar.toggle)
                    }
                }
            },
            center = {
                Surface(onClick = selectSession, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("chat.session"),
                    border = BorderStroke(CockpitTokens.borderWidth, colors.border), color = colors.elevated,
                    shape = MaterialTheme.shapes.medium) {
                    Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (large || height.hideBanners) {
                            if (!ime) Text(stringResource(R.string.car_app_name), Modifier.padding(end = 8.dp),
                                style = MaterialTheme.typography.labelMedium, color = colors.textSecondary, maxLines = 1)
                            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (ime && state.activeChat().streaming) Text(subtitle, style = MaterialTheme.typography.labelSmall,
                                color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        } else Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                            if (!ime) Text(stringResource(R.string.car_app_name), style = MaterialTheme.typography.labelMedium,
                                color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (ime && subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.labelSmall,
                                color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Icon(Icons.Rounded.ExpandMore, null, Modifier.size(18.dp))
                    }
                }
            },
            trailing = if (panes?.drivingPad == true) null else ({
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (actions != null) {
                        val briefing = stringResource(R.string.car_chat_briefing)
                        Button({ actions.open(BRIEFING_ROUTE) }, Modifier.padding(horizontal = 4.dp).heightIn(min = 48.dp)
                            .widthIn(min = 48.dp).testTag("chat.briefing"), contentPadding = PaddingValues(horizontal = 8.dp),
                            shape = MaterialTheme.shapes.medium) {
                            Icon(Icons.Rounded.Radio, if (full && !large) null else briefing)
                            if (full && !large) Text(briefing, Modifier.padding(start = 6.dp), maxLines = 1)
                        }
                        if (full) ActionIcon(Icons.Rounded.Refresh, stringResource(R.string.platform_refresh), refreshEnabled,
                            modifier = Modifier.testTag("chat.refresh"), onClick = actions.refresh)
                        if (split && panes != null) ActionIcon(Icons.AutoMirrored.Rounded.ViewSidebar, deckLabel,
                            modifier = Modifier.testTag("chat.deck.toggle"), onClick = panes.toggleDeck)
                        if (shortcuts) {
                            TextButton({ actions.open(PlatformDestination.appearance.name) }, Modifier.testTag("chat.appearance"),
                                contentPadding = PaddingValues(horizontal = 4.dp)) { Text(stringResource(R.string.car_appearance), maxLines = 1) }
                            TextButton({ actions.open(PlatformDestination.settings.name) }, Modifier.testTag("chat.settings"),
                                contentPadding = PaddingValues(horizontal = 4.dp)) { Text(stringResource(R.string.car_settings), maxLines = 1) }
                        }
                    }
                    if (full && !large && context != null) ContextRing(context, inspect)
                    if (actions == null || full && shortcuts) {
                        ActionIcon(Icons.Rounded.Tune, stringResource(R.string.inspector), modifier = Modifier.testTag("chat.inspector"), onClick = inspect)
                    } else Box {
                        ActionIcon(Icons.Rounded.MoreHoriz, stringResource(R.string.car_chat_more), modifier = Modifier.testTag("chat.more")) { menu = true }
                        DropdownMenu(menu, { menu = false }) {
                            if (!full) DropdownMenuItem({ Text(stringResource(R.string.platform_refresh)) },
                                { menu = false; actions.refresh() }, Modifier.testTag("chat.refresh"), enabled = refreshEnabled)
                            if (!split && panes != null) DropdownMenuItem({ Text(deckLabel) },
                                { menu = false; panes.toggleDeck() }, Modifier.testTag("chat.deck.toggle"))
                            if (!shortcuts) {
                                DropdownMenuItem({ Text(stringResource(R.string.car_appearance)) },
                                    { menu = false; actions.open(PlatformDestination.appearance.name) }, Modifier.testTag("chat.appearance"))
                                DropdownMenuItem({ Text(stringResource(R.string.car_settings)) },
                                    { menu = false; actions.open(PlatformDestination.settings.name) }, Modifier.testTag("chat.settings"))
                            }
                            DropdownMenuItem({ Text(stringResource(R.string.inspector)) },
                                { menu = false; inspect() }, Modifier.testTag("chat.inspector"))
                        }
                    }
                }
            }),
        )
        HorizontalDivider(Modifier.align(Alignment.BottomCenter), color = colors.border)
    }
}
