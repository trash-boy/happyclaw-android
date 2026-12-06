package io.happyclaw.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
                                TabContent(item, state, model, { nav.navigate("appearance") }, { nav.navigate("settings") }) { ws, sid ->
                                    model.selectSession(ws, sid); navigate(AppTab.chat)
                                }
                            }
                            if (item == AppTab.platform) {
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
private fun TabContent(tab: AppTab, state: AppState, model: AppViewModel, appearance: () -> Unit, settings: () -> Unit, selectSession: (String, String) -> Unit) {
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(vertical = 16.dp)) {
        item { Text(stringResource(tab.label()), style = MaterialTheme.typography.headlineLarge) }
        if (state.isDemo) item { Text(stringResource(R.string.demo_mode), color = MaterialTheme.colorScheme.primary) }
        if (tab != AppTab.platform) item { Text(stringResource(R.string.feature_pending)) }
        when (tab) {
            AppTab.platform -> {
                item { Button(onClick = appearance) { Text(stringResource(R.string.appearance)) } }
                item { OutlinedButton(onClick = settings) { Text(stringResource(R.string.settings)) } }
            }
            AppTab.workspaces -> {
                state.data.workspaces.forEach { workspace ->
                    item(key = workspace.jid) { Text(workspace.name, style = MaterialTheme.typography.titleLarge) }
                    items(state.data.sessionsByWorkspace[workspace.jid].orEmpty(), key = { "${workspace.jid}:${it.id}" }) { session ->
                        OutlinedCard(onClick = { selectSession(workspace.jid, session.id) }, Modifier.fillMaxWidth()) {
                            Text(session.name, Modifier.padding(16.dp))
                        }
                    }
                }
                if (state.data.workspaces.isEmpty()) item { Text(stringResource(R.string.empty_list)) }
            }
            AppTab.chat -> {
                item { Text(state.data.workspaces.firstOrNull { it.jid == state.data.selectedWorkspaceJid }?.name ?: stringResource(R.string.empty_list)) }
                if (state.isDemo) items(state.demoMessages, key = { it.id }) { message ->
                    Card(Modifier.fillMaxWidth()) { Text(message.content, Modifier.padding(16.dp)) }
                }
            }
            AppTab.agents -> {
                items(state.data.agents, key = { it.id }) { Text(it.name, style = MaterialTheme.typography.titleMedium) }
                if (state.data.agents.isEmpty()) item { Text(stringResource(R.string.empty_list)) }
            }
            AppTab.automations -> {
                items(state.data.automations, key = { it.id }) { Text(it.name, style = MaterialTheme.typography.titleMedium) }
                if (state.data.automations.isEmpty()) item { Text(stringResource(R.string.empty_list)) }
            }
        }
        if (!state.isDemo && tab != AppTab.platform) item { TextButton(onClick = model::refresh) { Text(stringResource(R.string.retry)) } }
    }
}
