package io.happyclaw.android

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavDestination
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.*
import androidx.navigation.navigation
import io.happyclaw.design.LocalCarMode
import io.happyclaw.design.LocalHappyClawTokens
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

private fun NavDestination.isPlatform() = hierarchy.any { it.route == AppTab.platform.name }

internal fun AppState.refreshing(tab: AppTab) =
    (if (tab == AppTab.chat) AppTab.workspaces else tab) in refreshingTabs

@Composable
private fun ColumnScope.RailTabs(tab: AppTab, navigate: (AppTab) -> Unit) {
    AppTab.entries.forEach { item ->
        NavigationRailItem(selected = item == tab, onClick = { navigate(item) },
            icon = { Icon(item.icon(), contentDescription = null) }, label = { Text(stringResource(item.label())) })
    }
}

@Composable
internal fun CarRailActions(
    appearance: AppearancePreferences,
    update: (AppearancePreferences) -> Unit,
    open: (String) -> Unit,
    refreshEnabled: Boolean,
    refresh: () -> Unit,
) {
    val dark = LocalHappyClawTokens.current.isDark
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        HorizontalDivider(Modifier.width(48.dp).padding(vertical = 6.dp))
        RailShortcut(if (dark) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
            if (dark) R.string.car_day else R.string.car_night) {
            update(appearance.copy(appearanceMode = if (dark) HappyClawAppearanceMode.light else HappyClawAppearanceMode.dark))
        }
        RailShortcut(Icons.Rounded.Palette, R.string.car_appearance) { open("appearance") }
        RailShortcut(Icons.Rounded.Settings, R.string.car_settings) { open("settings") }
        RailShortcut(Icons.Rounded.Refresh, R.string.platform_refresh, refreshEnabled, refresh)
    }
}

@Composable
private fun RailShortcut(icon: ImageVector, label: Int, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(onClick, Modifier.width(80.dp).heightIn(min = 52.dp), enabled = enabled,
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
        contentPadding = PaddingValues(horizontal = 4.dp)) {
        Icon(icon, null, Modifier.size(22.dp))
        Spacer(Modifier.width(4.dp))
        Text(stringResource(label), maxLines = 1)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MainShell(model: AppViewModel, state: AppState, appearance: AppearancePreferences, scan: () -> Unit, canScanQr: Boolean = true) {
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val initialTab = remember { state.selectedTab }
    val tab = AppTab.entries.firstOrNull { tab -> entry?.destination?.hierarchy?.any { it.route == tab.name } == true } ?: initialTab
    LaunchedEffect(tab) { if (state.selectedTab != tab) model.selectTab(tab) }
    fun navigate(tab: AppTab) {
        nav.navigate(tab.name) {
            popUpTo(nav.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }
    fun open(route: String) {
        nav.navigate(when (route) { "appearance", "settings" -> route; else -> "platform/detail/$route" })
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        val carRail = wide && LocalCarMode.current
        val imeOpen = WindowInsets.isImeVisible
        val safeInsets = appSystemInsets
        Row(Modifier.fillMaxSize()) {
            if (wide) {
                NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    windowInsets = safeInsets.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start),
                    header = if (carRail) null else {
                        { BrandMark(Modifier.padding(top = 12.dp, bottom = 24.dp).size(40.dp)) }
                    },
                ) {
                    if (carRail) {
                        // Keep the footer at the safe bottom, with one scroll range for short windows and IME.
                        Column(Modifier.fillMaxHeight().imePadding().verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceBetween) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (!imeOpen) BrandMark(Modifier.padding(vertical = 12.dp).size(40.dp))
                                RailTabs(tab, ::navigate)
                            }
                            CarRailActions(appearance, model::updateAppearance,
                                open = { route -> if (nav.currentDestination?.route != route) open(route) },
                                refreshEnabled = !state.isDemo && !state.refreshing(tab), refresh = model::refresh)
                        }
                    } else RailTabs(tab, ::navigate)
                }
                VerticalDivider()
            }
            Scaffold(Modifier.weight(1f),
                // One safe viewport for every destination: headers, lists, composers and FABs.
                // The rail owns start-side insets in expanded windows.
                contentWindowInsets = if (wide) safeInsets.only(WindowInsetsSides.Vertical + WindowInsetsSides.End) else safeInsets,
                bottomBar = {
                if (!wide && !imeOpen) NavigationBar(windowInsets = safeInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)) {
                    AppTab.entries.forEach { item ->
                        NavigationBarItem(selected = item == tab, onClick = { navigate(item) },
                            icon = { Icon(item.icon(), contentDescription = null) }, label = { Text(stringResource(item.label())) })
                    }
                }
            }) { padding ->
                NavHost(nav, startDestination = initialTab.name,
                    // Consume Scaffold padding before IME padding, so navigation space is not
                    // added twice. Resizing this viewport also keeps tablet sidebars above IME.
                    modifier = Modifier.padding(padding).consumeWindowInsets(padding).imePadding(),
                    // Tab switches are immediate, including when leaving a platform detail page.
                    enterTransition = { if (initialState.destination.isPlatform() && targetState.destination.isPlatform()) fadeIn(tween(120)) else EnterTransition.None },
                    exitTransition = { if (initialState.destination.isPlatform() && targetState.destination.isPlatform()) fadeOut(tween(120)) else ExitTransition.None },
                    popEnterTransition = { if (initialState.destination.isPlatform() && targetState.destination.isPlatform()) fadeIn(tween(120)) else EnterTransition.None },
                    popExitTransition = { if (initialState.destination.isPlatform() && targetState.destination.isPlatform()) fadeOut(tween(120)) else ExitTransition.None },
                ) {
                    AppTab.entries.forEach { item ->
                        navigation(startDestination = "${item.name}/home", route = item.name) {
                            composable("${item.name}/home") {
                                TabContent(item, state, model, showCarToolbar = LocalCarMode.current && !wide && !imeOpen, open = ::open) { ws, sid ->
                                    model.selectSession(ws, sid); navigate(AppTab.chat)
                                }
                            }
                            if (item == AppTab.platform) {
                                composable("platform/detail/{destination}") { target ->
                                    val route = target.arguments?.getString("destination")
                                    if (route == PlatformDestination.credentials.name) VaultScreen(model, state.identity) { nav.popBackStack() }
                                    else PlatformPage(PlatformDestination.entries.firstOrNull { it.name == route }, route == "inbox", state, model.platforms, { nav.popBackStack() }) { ws, sid ->
                                        model.selectSession(ws, sid); navigate(AppTab.chat)
                                    }
                                }
                                composable("appearance") { AppearanceScreen(appearance, model::updateAppearance, { nav.popBackStack() }) }
                                composable("settings") { LaunchedEffect(Unit) { model.platforms.version() }; AccountScreen(state, model::signOut, scan, { nav.popBackStack() }, canScanQr, model::incomingURL) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun TabContent(tab: AppTab, state: AppState, model: AppViewModel, showCarToolbar: Boolean, open: (String) -> Unit, selectSession: (String, String) -> Unit) {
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
    Column(Modifier.fillMaxSize()) {
        if (showCarToolbar && tab == AppTab.chat) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(stringResource(R.string.car_app_name), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(
                    onClick = model::refresh,
                    enabled = !state.isDemo && !state.refreshing(tab),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.platform_refresh)) }
                TextButton(onClick = { open("appearance") }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.car_appearance))
                }
                TextButton(onClick = { open("settings") }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.car_settings))
                }
            }
        }
        PullToRefreshBox(
            isRefreshing = state.refreshing(tab),
            onRefresh = model::refresh,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            if (tab == AppTab.platform) PlatformHub(state, model.platforms, open)
            else WorkflowContent(tab, state, model, selectSession)
        }
        AnimatedVisibility(visible = recoveryVisible && state.showConnectionRecovery) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
                Surface(
                    onClick = model::reconnect,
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
