package io.happyclaw.android

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.*
import androidx.navigation.navigation
import io.happyclaw.design.LocalCarMode
import io.happyclaw.design.LocalCockpitColors
import io.happyclaw.domain.*
import kotlinx.coroutines.delay

internal fun AppTab.label() = when (this) {
    AppTab.chat -> R.string.chat
    AppTab.workspaces -> R.string.workspaces
    AppTab.agents -> R.string.agents
    AppTab.automations -> R.string.automations
    AppTab.platform -> R.string.platform
}
private fun AppTab.icon(): ImageVector = when (this) {
    AppTab.chat -> Icons.Rounded.ChatBubbleOutline
    AppTab.workspaces -> Icons.Rounded.FolderOpen
    AppTab.agents -> Icons.Rounded.SmartToy
    AppTab.automations -> Icons.Rounded.Schedule
    AppTab.platform -> Icons.Rounded.Apps
}

private fun NavDestination.ownerTab() = hierarchy.firstNotNullOfOrNull { destination ->
    AppTab.entries.firstOrNull { it.name == destination.route }
}

private fun NavDestination.isPlatform() = ownerTab() == AppTab.platform

private val sharedPages = setOf(PlatformDestination.appearance.name, PlatformDestination.settings.name)

internal fun NavController.shellTabChange(destination: NavDestination?, selected: AppTab): AppTab? {
    if (destination == null) return null
    // Shared pages inherit their caller, even if the shell started on a different tab.
    val owner = if (destination.route in sharedPages) previousBackStackEntry?.destination else destination
    return owner?.ownerTab()?.takeIf { it != selected }
}

internal fun NavController.openShellPage(page: String) {
    if (page in sharedPages) navigate(page) { launchSingleTop = true }
    else navigate("platform/detail/$page")
}

internal fun NavController.navigateToTab(tab: AppTab) {
    // Don't save a shared page as part of a tab's stack and reopen it on the next switch.
    if (currentDestination?.route in sharedPages) {
        popBackStack()
        if (currentDestination?.ownerTab() == tab) return
    }
    navigate(tab.name) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

internal fun NavGraphBuilder.shellDestinations(
    home: @Composable (AppTab) -> Unit,
    platformDetail: @Composable (String?) -> Unit,
    appearance: @Composable () -> Unit,
    settings: @Composable () -> Unit,
) {
    AppTab.entries.forEach { item ->
        navigation(startDestination = "${item.name}/home", route = item.name) {
            composable("${item.name}/home") { home(item) }
            if (item == AppTab.platform) {
                composable("platform/detail/{destination}") { platformDetail(it.arguments?.getString("destination")) }
            }
        }
    }
    composable(PlatformDestination.appearance.name) { appearance() }
    composable(PlatformDestination.settings.name) { settings() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MainShell(model: AppViewModel, state: AppState, appearance: AppearancePreferences, scan: () -> Unit,
    canScanQr: Boolean = true, checkUpdates: (() -> Unit)? = null, openRest: () -> Unit = {}) {
    val nav = rememberNavController()
    val animatePlatform = !LocalReduceMotion.current
    val entry by nav.currentBackStackEntryAsState()
    val initialTab = remember { state.selectedTab }
    val tabChange = nav.shellTabChange(entry?.destination, state.selectedTab)
    val tab = tabChange ?: state.selectedTab
    LaunchedEffect(tab) { tabChange?.let(model::selectTab) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val shellWidth = ShellWidth.from(maxWidth)
        val imeOpen = WindowInsets.isImeVisible
        val safeInsets = appSystemInsets
        val carMode = LocalCarMode.current
        val cockpit = if (carMode && tab == AppTab.chat) CockpitLayoutPolicy.resolve(maxWidth, maxHeight, imeOpen) else null
        val wide = cockpit?.let { it.railWidth > 0.dp } ?: shellWidth.showRail
        val windowWidth = maxWidth
        val handedness = appearance.resolveHandedness(carMode, windowWidth.value)
        val reverseOuter = handedness == CockpitHandedness.PassengerRight
        CompositionLocalProvider(LocalCockpitHandedness provides handedness) {
            CockpitThreeSlotRow(
                reverseSlots = reverseOuter,
                modifier = Modifier.fillMaxSize(),
                leading = if (!wide) null else ({
                    Row(Modifier.fillMaxHeight()) {
                        if (reverseOuter && cockpit == null) VerticalDivider()
                        Box(Modifier.fillMaxHeight()) {
                            val railInsetSide = if (reverseOuter) WindowInsetsSides.End else WindowInsetsSides.Start
                            NavigationRail(
                                modifier = if (cockpit == null) Modifier else Modifier
                                    .windowInsetsPadding(safeInsets.only(railInsetSide)).width(cockpit.railWidth),
                                containerColor = if (cockpit == null) MaterialTheme.colorScheme.surfaceContainerLow else LocalCockpitColors.current.surface,
                                windowInsets = safeInsets.only(if (cockpit != null) WindowInsetsSides.Vertical else WindowInsetsSides.Vertical + railInsetSide), header = {
                                    BrandMark(Modifier.padding(top = 12.dp, bottom = 24.dp).size(40.dp))
                                }) {
                                AppTab.entries.forEach { item ->
                                    NavigationRailItem(selected = item == tab, onClick = { nav.navigateToTab(item) },
                                        modifier = Modifier.testTag("nav.tab.${item.name}"),
                                        icon = { Icon(item.icon(), contentDescription = null) }, label = { Text(stringResource(item.label())) })
                                }
                            }
                            if (cockpit != null) {
                                VerticalDivider(
                                    Modifier.align(if (reverseOuter) Alignment.CenterStart else Alignment.CenterEnd),
                                    color = LocalCockpitColors.current.border,
                                )
                            }
                        }
                        if (!reverseOuter && cockpit == null) VerticalDivider()
                    }
                }),
                center = {
                    val contentInsetSide = if (reverseOuter) WindowInsetsSides.Start else WindowInsetsSides.End
                    Scaffold(Modifier.fillMaxSize(),
                        // One safe viewport for every destination: headers, lists, composers and FABs.
                        // The rail owns its outer-edge insets in expanded windows.
                        contentWindowInsets = if (wide) safeInsets.only(WindowInsetsSides.Vertical + contentInsetSide) else safeInsets,
                        bottomBar = {
                        if (cockpit?.showBottomNavigation ?: (!wide && !imeOpen)) NavigationBar(windowInsets = safeInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)) {
                            AppTab.entries.forEach { item ->
                                NavigationBarItem(selected = item == tab, onClick = { nav.navigateToTab(item) },
                                    modifier = Modifier.testTag("nav.tab.${item.name}"),
                                    icon = { Icon(item.icon(), contentDescription = null) }, label = { Text(stringResource(item.label())) })
                            }
                        }
                    }) { padding ->
                        NavHost(nav, startDestination = initialTab.name,
                            // Consume Scaffold padding before IME padding, so navigation space is not
                            // added twice. Resizing this viewport also keeps tablet sidebars above IME.
                            modifier = Modifier.padding(padding).consumeWindowInsets(padding).imePadding(),
                            // Tab switches are immediate, including when leaving a platform detail page.
                            // Pop transitions inherit these same forward transitions.
                            enterTransition = {
                                if (animatePlatform && initialState.destination.isPlatform() && targetState.destination.isPlatform())
                                    fadeIn(tween(120)) else EnterTransition.None
                            },
                            exitTransition = {
                                if (animatePlatform && initialState.destination.isPlatform() && targetState.destination.isPlatform())
                                    fadeOut(tween(120)) else ExitTransition.None
                            },
                        ) {
                            shellDestinations(
                                home = { item ->
                                    CompositionLocalProvider(LocalShellWidth provides shellWidth, LocalCockpitWindowWidth provides windowWidth) {
                                        TabContent(item, state, model, imeOpen, { route ->
                                            when (route) {
                                                REST_ROUTE -> if (BuildConfig.JITUO) openRest()
                                                else -> nav.openShellPage(route)
                                            }
                                        }) { ws, sid ->
                                            model.selectSession(ws, sid)
                                            nav.navigateToTab(AppTab.chat)
                                        }
                                    }
                                },
                                platformDetail = { route ->
                                    if (carMode && route == BRIEFING_ROUTE) {
                                        CarBriefingScreen(
                                            store = model.platforms,
                                            identity = state.identity,
                                            serverOrigin = if (state.isDemo) "demo" else state.serverURL,
                                            accountId = state.currentUser?.id.orEmpty(),
                                        ) { nav.popBackStack() }
                                    } else if (route == PlatformDestination.credentials.name) VaultScreen(model, state.identity) { nav.popBackStack() }
                                    else PlatformPage(PlatformDestination.entries.firstOrNull { it.name == route }, route == "inbox", state, model.platforms, { nav.popBackStack() }) { ws, sid ->
                                        model.selectSession(ws, sid)
                                        nav.navigateToTab(AppTab.chat)
                                    }
                                },
                                appearance = { AppearanceScreen(appearance, model::updateAppearance, { nav.popBackStack() }) },
                                settings = {
                                    LaunchedEffect(Unit) { model.platforms.version() }
                                    AccountScreen(state, model::signOut, scan, { nav.popBackStack() }, canScanQr, model::incomingURL, checkUpdates)
                                },
                            )
                        }
                    }
                },
            )
        }
    }
}

@Composable
internal fun ColumnScope.RecoveryVisibility(visible: Boolean, content: @Composable () -> Unit) {
    if (LocalReduceMotion.current) {
        if (visible) content()
    } else AnimatedVisibility(visible) { content() }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun TabContent(tab: AppTab, state: AppState, model: AppViewModel, imeOpen: Boolean, open: (String) -> Unit, selectSession: (String, String) -> Unit) {
    // Grace period (inspired by Alma's ReconnectingNote) avoids transient startup/tunnel flicker;
    // explicit refresh failures show immediately.
    var recoveryVisible by remember { mutableStateOf(state.refreshFailed && state.showConnectionRecovery) }
    LaunchedEffect(state.showConnectionRecovery, state.refreshFailed) {
        if (!state.showConnectionRecovery) {
            recoveryVisible = false
        } else if (state.refreshFailed) {
            recoveryVisible = true
        } else {
            delay(2500)
            recoveryVisible = true
        }
    }
    val carMode = LocalCarMode.current
    Column(Modifier.fillMaxSize().testTag("nav.page.${tab.name}")) {
        PullToRefreshBox(
            isRefreshing = (if (tab == AppTab.chat) AppTab.workspaces else tab) in state.refreshingTabs,
            onRefresh = model::refresh,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            if (tab == AppTab.platform) PlatformHub(state, model.platforms, open, imeOpen)
            else CompositionLocalProvider(
                LocalBriefingStore provides model.platforms,
                LocalCockpitActions provides CockpitActions(open, model::refresh, model.platforms::loadCockpitDeck)
            ) {
                WorkflowContent(tab, state, model, selectSession)
            }
        }
        RecoveryVisibility(visible = recoveryVisible && state.showConnectionRecovery) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
                Surface(
                    onClick = model::reconnect,
                    modifier = Modifier.testTag("shell.reconnect"),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    tonalElevation = 2.dp,
                ) {
                    Row(
                        Modifier.heightIn(min = if (carMode) 48.dp else 40.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(
                            stringResource(if (state.wsConnected) R.string.request_failed_tap_retry else R.string.reconnecting_tap_retry),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
    }
}
