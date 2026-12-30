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
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavDestination
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.*
import androidx.navigation.navigation
import io.happyclaw.design.LocalCarMode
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MainShell(model: AppViewModel, state: AppState, appearance: AppearancePreferences, scan: () -> Unit,
    canScanQr: Boolean = true, checkUpdates: (() -> Unit)? = null, openRest: () -> Unit = {}) {
    val nav = rememberNavController()
    val animatePlatform = !LocalReduceMotion.current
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
        val shellWidth = ShellWidth.from(maxWidth)
        val wide = shellWidth.showRail
        val imeOpen = WindowInsets.isImeVisible
        val safeInsets = appSystemInsets
        Row(Modifier.fillMaxSize()) {
            if (wide) {
                NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    windowInsets = safeInsets.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start), header = {
                    BrandMark(Modifier.padding(top = 12.dp, bottom = 24.dp).size(40.dp))
                }) {
                    AppTab.entries.forEach { item ->
                        NavigationRailItem(selected = item == tab, onClick = { navigate(item) },
                            modifier = Modifier.testTag("nav.tab.${item.name}"),
                            icon = { Icon(item.icon(), contentDescription = null) }, label = { Text(stringResource(item.label())) })
                    }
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
                    AppTab.entries.forEach { item ->
                        navigation(startDestination = "${item.name}/home", route = item.name) {
                            composable("${item.name}/home") {
                                CompositionLocalProvider(LocalShellWidth provides shellWidth) {
                                    TabContent(item, state, model, imeOpen, { route ->
                                        when (route) {
                                            REST_ROUTE -> if (BuildConfig.JITUO) openRest()
                                            "appearance", "settings" -> nav.navigate("${item.name}/$route")
                                            else -> nav.navigate("platform/detail/$route")
                                        }
                                    }) { ws, sid ->
                                        model.selectSession(ws, sid); navigate(AppTab.chat)
                                    }
                                }
                            }
                            if (item == AppTab.platform) {
                                composable("platform/detail/{destination}") { target ->
                                    val route = target.arguments?.getString("destination")
                                    if (BuildConfig.JITUO && route == BRIEFING_ROUTE) {
                                        CarBriefingScreen(model.platforms, state.identity) { nav.popBackStack() }
                                    } else if (route == PlatformDestination.credentials.name) VaultScreen(model, state.identity) { nav.popBackStack() }
                                    else PlatformPage(PlatformDestination.entries.firstOrNull { it.name == route }, route == "inbox", state, model.platforms, { nav.popBackStack() }) { ws, sid ->
                                        model.selectSession(ws, sid); navigate(AppTab.chat)
                                    }
                                }
                            }
                            // Preserve the invoking tab's selection and saved back stack for shortcuts.
                            if (item == AppTab.chat || item == AppTab.platform) {
                                composable("${item.name}/appearance") { AppearanceScreen(appearance, model::updateAppearance, { nav.popBackStack() }) }
                                composable("${item.name}/settings") {
                                    LaunchedEffect(Unit) { model.platforms.version() }
                                    AccountScreen(state, model::signOut, scan, { nav.popBackStack() }, canScanQr, model::incomingURL, checkUpdates)
                                }
                            }
                        }
                    }
                }
            }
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
        if (carMode && tab == AppTab.chat && !imeOpen) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(stringResource(R.string.car_app_name), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(
                    onClick = model::refresh,
                    enabled = !state.isDemo && AppTab.workspaces !in state.refreshingTabs,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.platform_refresh)) }
                TextButton(onClick = { open("appearance") }, modifier = Modifier.testTag("chat.appearance").heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.car_appearance))
                }
                TextButton(onClick = { open("settings") }, modifier = Modifier.testTag("chat.settings").heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.car_settings))
                }
            }
        }
        PullToRefreshBox(
            isRefreshing = (if (tab == AppTab.chat) AppTab.workspaces else tab) in state.refreshingTabs,
            onRefresh = model::refresh,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            if (tab == AppTab.platform) PlatformHub(state, model.platforms, open, imeOpen)
            else WorkflowContent(tab, state, model, selectSession)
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
