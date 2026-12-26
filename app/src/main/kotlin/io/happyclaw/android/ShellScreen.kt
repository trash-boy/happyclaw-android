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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavDestination
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.*
import androidx.navigation.navigation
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

/** Car-mode chat top-bar actions merged into the single-row session header to reclaim vertical reading space. */
internal data class CarTopBarActions(
    val refreshEnabled: Boolean,
    val onRefresh: () -> Unit,
    val onOpenAppearance: () -> Unit,
    val onOpenSettings: () -> Unit,
)

internal val LocalCarTopBarActions = staticCompositionLocalOf<CarTopBarActions?> { null }

internal data class CarNavigationRailLayout(
    val showHeader: Boolean,
    val headerTopPaddingDp: Int,
    val headerSizeDp: Int,
    val headerBottomPaddingDp: Int,
    val itemVerticalPaddingDp: Int,
)

internal fun carNavigationRailLayout(
    jituo: Boolean,
    usableHeightDp: Float,
    itemCount: Int = AppTab.entries.size,
): CarNavigationRailLayout {
    if (!jituo) {
        return CarNavigationRailLayout(
            showHeader = true,
            headerTopPaddingDp = 12,
            headerSizeDp = 40,
            headerBottomPaddingDp = 24,
            itemVerticalPaddingDp = 0,
        )
    }
    val items = itemCount.coerceAtLeast(1)
    // Material 3 NavigationRail adds 8dp outer vertical padding, 4dp between items, and 16dp around header.
    // Reserve 60dp per item so comfortable font scaling still keeps every tab >= 48dp touch target without clipping.
    val itemsBaseDp = 8f + items * 60f + (items - 1) * 4f
    val fullHeaderDp = 12f + 40f + 24f + 16f
    if (usableHeightDp >= itemsBaseDp + fullHeaderDp + items * 16f) {
        return CarNavigationRailLayout(
            showHeader = true,
            headerTopPaddingDp = 12,
            headerSizeDp = 40,
            headerBottomPaddingDp = 24,
            itemVerticalPaddingDp = 8,
        )
    }
    val compactHeaderDp = 4f + 28f + 4f + 16f
    val compactHeadroom = usableHeightDp - (itemsBaseDp + compactHeaderDp)
    if (compactHeadroom >= items * 2f) {
        return CarNavigationRailLayout(
            showHeader = true,
            headerTopPaddingDp = 4,
            headerSizeDp = 28,
            headerBottomPaddingDp = 4,
            itemVerticalPaddingDp = (compactHeadroom / (2f * items)).toInt().coerceIn(1, 8),
        )
    }
    val noHeaderPadding = ((usableHeightDp - itemsBaseDp) / (2f * items)).toInt().coerceIn(0, 8)
    return CarNavigationRailLayout(
        showHeader = false,
        headerTopPaddingDp = 0,
        headerSizeDp = 0,
        headerBottomPaddingDp = 0,
        itemVerticalPaddingDp = noHeaderPadding,
    )
}

internal fun navigationRailItemVerticalPaddingDp(jituo: Boolean, usableHeightDp: Float = 720f): Int =
    carNavigationRailLayout(jituo = jituo, usableHeightDp = usableHeightDp).itemVerticalPaddingDp

internal fun carTopBarRefreshEnabled(isDemo: Boolean, refreshingTabs: Set<AppTab>): Boolean =
    !isDemo && AppTab.workspaces !in refreshingTabs

private fun NavDestination.isPlatform() = hierarchy.any { it.route == AppTab.platform.name }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MainShell(model: AppViewModel, state: AppState, appearance: AppearancePreferences, scan: () -> Unit, canScanQr: Boolean = true, jituo: Boolean = BuildConfig.JITUO) {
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
        val imeOpen = WindowInsets.isImeVisible
        val safeInsets = appSystemInsets
        val density = LocalDensity.current
        val railVerticalInsetDp = with(density) {
            (safeInsets.getTop(density) + safeInsets.getBottom(density)).toDp().value
        }
        val railLayout = carNavigationRailLayout(jituo, (maxHeight.value - railVerticalInsetDp).coerceAtLeast(0f))
        val railItemPadding = railLayout.itemVerticalPaddingDp.dp
        Row(Modifier.fillMaxSize()) {
            if (wide) NavigationRail(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                windowInsets = safeInsets.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start),
                header = if (railLayout.showHeader) {
                    {
                        BrandMark(
                            Modifier
                                .padding(top = railLayout.headerTopPaddingDp.dp, bottom = railLayout.headerBottomPaddingDp.dp)
                                .size(railLayout.headerSizeDp.dp),
                        )
                    }
                } else null,
            ) {
                AppTab.entries.forEach { item ->
                    NavigationRailItem(
                        selected = item == tab,
                        onClick = { navigate(item) },
                        icon = { Icon(item.icon(), contentDescription = null) },
                        label = { Text(stringResource(item.label())) },
                        modifier = if (railItemPadding > 0.dp) Modifier.padding(vertical = railItemPadding) else Modifier,
                    )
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
                                TabContent(item, state, model, { route -> nav.navigate(when (route) { "appearance", "settings" -> route; else -> "platform/detail/$route" }) }, jituo = jituo) { ws, sid ->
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
private fun TabContent(tab: AppTab, state: AppState, model: AppViewModel, open: (String) -> Unit, jituo: Boolean = BuildConfig.JITUO, selectSession: (String, String) -> Unit) {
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
    val carActions = if (jituo && tab == AppTab.chat) {
        CarTopBarActions(
            refreshEnabled = carTopBarRefreshEnabled(state.isDemo, state.refreshingTabs),
            onRefresh = model::refresh,
            onOpenAppearance = { open("appearance") },
            onOpenSettings = { open("settings") },
        )
    } else null
    Column(Modifier.fillMaxSize()) {
        PullToRefreshBox(
            isRefreshing = (if (tab == AppTab.chat) AppTab.workspaces else tab) in state.refreshingTabs,
            onRefresh = model::refresh,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            if (tab == AppTab.platform) PlatformHub(state, model.platforms, open)
            else CompositionLocalProvider(LocalCarTopBarActions provides carActions) {
                WorkflowContent(tab, state, model, selectSession, jituo = jituo)
            }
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
                        Modifier.heightIn(min = if (jituo) 48.dp else 40.dp).padding(horizontal = 16.dp, vertical = 8.dp),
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
