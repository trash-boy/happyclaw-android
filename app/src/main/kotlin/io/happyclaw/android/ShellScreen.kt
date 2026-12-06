package io.happyclaw.android

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavDestination
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.*
import androidx.navigation.navigation
import io.happyclaw.domain.*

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

@Composable
internal fun MainShell(model: AppViewModel, state: AppState, appearance: AppearancePreferences, scan: () -> Unit) {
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
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        val imeOpen = WindowInsets.ime.getBottom(LocalDensity.current) > 0
        val safeInsets = appSystemInsets
        Row(Modifier.fillMaxSize()) {
            if (wide) NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                windowInsets = safeInsets.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start), header = {
                BrandMark(Modifier.padding(top = 12.dp, bottom = 24.dp).size(40.dp))
            }) {
                AppTab.entries.forEach { item ->
                    NavigationRailItem(selected = item == tab, onClick = { navigate(item) },
                        icon = { Icon(item.icon(), contentDescription = null) }, label = { Text(stringResource(item.label())) })
                }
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
                                TabContent(item, state, model, { route -> nav.navigate(when (route) { "appearance", "settings" -> route; else -> "platform/detail/$route" }) }) { ws, sid ->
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
                                composable("settings") { LaunchedEffect(Unit) { model.platforms.version() }; AccountScreen(state, model::signOut, scan, { nav.popBackStack() }) }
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
private fun TabContent(tab: AppTab, state: AppState, model: AppViewModel, open: (String) -> Unit, selectSession: (String, String) -> Unit) {
    Column(Modifier.fillMaxSize()) {
        PullToRefreshBox(
            isRefreshing = (if (tab == AppTab.chat) AppTab.workspaces else tab) in state.refreshingTabs,
            onRefresh = model::refresh,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            if (tab == AppTab.platform) PlatformHub(state, model.platforms, open)
            else WorkflowContent(tab, state, model, selectSession)
        }
        if (state.showConnectionRecovery) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(if (state.wsConnected) R.string.request_failed else R.string.reconnecting))
                ActionIcon(Icons.Rounded.Refresh, stringResource(R.string.retry), onClick = model::reconnect)
            }
        }
    }
}
