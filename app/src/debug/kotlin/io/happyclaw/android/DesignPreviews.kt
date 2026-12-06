package io.happyclaw.android

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.*
import io.happyclaw.kit.*

@Preview(name = "Phone · Light", widthDp = 390, heightDp = 900, locale = "zh", showBackground = true)
@Preview(name = "Phone · Dark", widthDp = 390, heightDp = 900, locale = "zh", uiMode = 0x20, showBackground = true)
@Preview(name = "Tablet · Light", widthDp = 1100, heightDp = 800, locale = "zh", showBackground = true)
@Preview(name = "Tablet · Dark", widthDp = 1100, heightDp = 800, locale = "zh", uiMode = 0x20, showBackground = true)
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
internal annotation class DesignPreviews

enum class PreviewScreen { Login, Chat, Sessions, Workspaces, Automations, Platform }

/** Uses the production screen composables with offline ported fixtures, never a network service. */
@Composable
internal fun DesignPreview(screen: PreviewScreen, dark: Boolean? = null) {
    val preferences = AppearancePreferences(appearanceMode = when (dark) {
        true -> HappyClawAppearanceMode.dark
        false -> HappyClawAppearanceMode.light
        null -> HappyClawAppearanceMode.system
    })
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(designPreviewState()) }
    val store = remember { WorkflowStore({ null }, { scope }, { state }, { state = it(state) }, {}) }
    HappyClawTheme(preferences) {
        CompositionLocalProvider(LocalChatAppearance provides preferences, LocalInspectionMode provides true,
            LocalVisualTime provides java.time.Instant.parse("2026-12-05T11:32:00Z").toEpochMilli()) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                when (screen) {
                    PreviewScreen.Login -> LoginContent(AppState(), {}, {}, { _, _, _ -> }, {}, {}, {})
                    PreviewScreen.Chat -> AdaptiveChat(state, store) { _, _ -> }
                    PreviewScreen.Sessions -> Column(Modifier.padding(16.dp)) { WorkspacesScreen(state, store, { _, _ -> }, compact = true) }
                    PreviewScreen.Workspaces -> Column(Modifier.padding(16.dp)) {
                        Text(androidx.compose.ui.res.stringResource(R.string.workspaces), Modifier.padding(bottom = 16.dp), style = MaterialTheme.typography.titleLarge)
                        WorkspacesScreen(state, store, { _, _ -> })
                    }
                    PreviewScreen.Automations -> Column(Modifier.padding(16.dp)) {
                        Text(androidx.compose.ui.res.stringResource(R.string.automations), Modifier.padding(bottom = 16.dp), style = MaterialTheme.typography.titleLarge)
                        AutomationsScreen(state, store)
                    }
                    PreviewScreen.Platform -> PlatformHubContent(state, "", {}, {}, {})
                }
            }
        }
    }
}

internal fun designPreviewState(): AppState {
    val fixture = HappyClawFixtures
    val ws = fixture.workspaces.first().jid
    val sid = fixture.sessions.first().id
    val steps = listOf(
        StreamingStep("preview-think", StepKind.thinking, at = 0.0, status = StepStatus.done, title = "梳理模块依赖", summary = "四层结构清晰，核心逻辑保持独立。", durationMs = 1200),
        StreamingStep("preview-tool", StepKind.tool, at = 0.0, status = StepStatus.running, toolName = "workspace_feature_audit", summary = "正在核对功能映射与构建结果…"),
    )
    val chat = ChatSessionState(
        messages = listOf(fixture.initialMessages[0].copy(content = "帮我检查模块划分。")),
        partial = "模块边界已对齐，下面是依赖方向：\n\n```kotlin\nimplementation(project(\":core:domain\"))\n```\n\n正在检查各屏幕的视觉与可访问性…",
        streaming = true, phase = "tool", steps = steps, context = ContextUsage(48200, 200000, 24.1), model = fixture.demoModelSelectionState)
    return AppState(isDemo = true, connection = ConnectionState.connected, currentUser = fixture.demoUser,
        data = StateSnapshot(fixture.workspaces, fixture.workspaces.associate { it.jid to fixture.sessions }, fixture.agentProfiles,
            fixture.automations, ws, sid),
        workflow = WorkflowState(chats = mapOf(SessionAddress.runtimeJid(ws, sid) to chat), skills = fixture.skills, workItems = fixture.workItems),
        platform = PlatformState(memories = fixture.memories, memoryWorkspace = ws, mcp = fixture.mcpServers, plugins = fixture.plugins,
            channels = fixture.channels, loaded = ServerCapability.entries.toSet()))
}

@DesignPreviews @Composable internal fun LoginPreview() = DesignPreview(PreviewScreen.Login)
@DesignPreviews @Composable internal fun ChatPreview() = DesignPreview(PreviewScreen.Chat)
@DesignPreviews @Composable internal fun SessionListPreview() = DesignPreview(PreviewScreen.Sessions)
@DesignPreviews @Composable internal fun WorkspaceListPreview() = DesignPreview(PreviewScreen.Workspaces)
@DesignPreviews @Composable internal fun AutomationsPreview() = DesignPreview(PreviewScreen.Automations)
@DesignPreviews @Composable internal fun PlatformHubPreview() = DesignPreview(PreviewScreen.Platform)
