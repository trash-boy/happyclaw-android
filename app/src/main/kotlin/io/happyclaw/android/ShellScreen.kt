package io.happyclaw.android

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavDestination.Companion.hierarchy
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
    AppTab.chat -> Icons.Default.Home
    AppTab.workspaces -> Icons.AutoMirrored.Filled.List
    AppTab.agents -> Icons.Default.Person
    AppTab.automations -> Icons.Default.DateRange
    AppTab.platform -> Icons.Default.Settings
}

@Composable
internal fun MainShell(model: AppViewModel, state: AppState, appearance: AppearancePreferences, scan: () -> Unit) {
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val tab = AppTab.entries.firstOrNull { tab -> entry?.destination?.hierarchy?.any { it.route == tab.name } == true } ?: AppTab.chat
    LaunchedEffect(tab) { model.selectTab(tab) }
    fun navigate(tab: AppTab) {
        nav.navigate(tab.name) {
            popUpTo(nav.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        Row(Modifier.fillMaxSize()) {
            if (wide) NavigationRail {
                AppTab.entries.forEach { item ->
                    NavigationRailItem(selected = item == tab, onClick = { navigate(item) },
                        icon = { Icon(item.icon(), contentDescription = null) }, label = { Text(stringResource(item.label())) })
                }
            }
            Scaffold(Modifier.weight(1f), bottomBar = {
                if (!wide) NavigationBar {
                    AppTab.entries.forEach { item ->
                        NavigationBarItem(selected = item == tab, onClick = { navigate(item) },
                            icon = { Icon(item.icon(), contentDescription = null) }, label = { Text(stringResource(item.label())) })
                    }
                }
            }) { padding ->
                NavHost(nav, startDestination = AppTab.chat.name, modifier = Modifier.padding(padding)) {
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
                                    PlatformPage(PlatformDestination.entries.firstOrNull { it.name == route }, route == "inbox", state, model.platforms, { nav.popBackStack() }) { ws, sid ->
                                        model.selectSession(ws, sid); navigate(AppTab.chat)
                                    }
                                }
                                composable("appearance") { AppearanceScreen(appearance, model::updateAppearance, { nav.popBackStack() }) }
                                composable("settings") { AccountScreen(state, model::signOut, scan, { nav.popBackStack() }) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TabContent(tab: AppTab, state: AppState, model: AppViewModel, open: (String) -> Unit, selectSession: (String, String) -> Unit) {
    if (tab == AppTab.platform) {
        PlatformHub(state, model.platforms, open)
    } else Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) { WorkflowContent(tab, state, model, selectSession) }
        if (!state.isDemo) TextButton(onClick = model::refresh) { Text(stringResource(R.string.retry)) }
    }
}
