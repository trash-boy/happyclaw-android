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

enum class PreviewScreen { VaultLoginMethods, VaultLoginPhone, VaultLoginSubmitted, VaultLoginCookie, VaultEntryEdit, VaultEntryEditLegacy, VaultLoginError, VaultAudit, VaultAutoRenew, VaultLoginQr, VaultLoginSms, VaultExpiry, VaultSources, VaultList, VaultDetail, Login, Chat, Sessions, Workspaces, Automations, Platform, Agents, Appearance, Account, ChatEmpty, ChatDraft, ShellChat, ShellWorkspaces, ShellAgents, ShellAutomations, ShellPlatform, Memory, WorkItems, Skills, McpServers, Plugins, Channels, Usage, UsagePopulated, Monitor, MonitorPopulated, Registry, Inbox, OrganizedSessions, AutomationChat, MessageSources, LongUserMessage }

/** Uses the production screen composables with offline ported fixtures, never a network service. */
@Composable
internal fun DesignPreview(
    screen: PreviewScreen,
    dark: Boolean? = null,
    previewDraft: String? = null,
    carMode: Boolean = BuildConfig.JITUO,
    cockpitHandedness: CockpitHandedness = CockpitHandedness.DriverLeft,
) {
    val preferences = AppearancePreferences(
        appearanceMode = when (dark) {
            true -> HappyClawAppearanceMode.dark
            false -> HappyClawAppearanceMode.light
            null -> HappyClawAppearanceMode.system
        },
        cockpitHandedness = cockpitHandedness,
    )
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(designPreviewState().let { initial ->
        if (previewDraft == null) initial else initial.copy(workflow = initial.workflow.copy(
            chats = initial.workflow.chats.mapValues { (_, chat) -> chat.copy(draft = previewDraft) }))
    }) }
    val platformStore = remember { PlatformStore({ null }, { scope }, { state }, { state = it(state) }, {}) }
    val store = remember { WorkflowStore({ null }, { scope }, { state }, { state = it(state) }, {}) }
    val viewModelOwner = remember { object : androidx.lifecycle.ViewModelStoreOwner {
        override val viewModelStore = androidx.lifecycle.ViewModelStore()
    } }
    DisposableEffect(viewModelOwner) { onDispose { viewModelOwner.viewModelStore.clear() } }
    HappyClawTheme(preferences, carMode = carMode) {
        CompositionLocalProvider(androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner provides viewModelOwner, LocalChatAppearance provides preferences, LocalInspectionMode provides true,
            LocalVisualTime provides java.time.Instant.parse("2026-12-05T11:32:00Z").toEpochMilli()) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                // Standalone screens get the same safe viewport as a navigation destination.
                // Full shells exercise their own production inset handling.
                val shell = screen in setOf(PreviewScreen.ShellChat, PreviewScreen.ShellWorkspaces,
                    PreviewScreen.ShellAgents, PreviewScreen.ShellAutomations, PreviewScreen.ShellPlatform)
                Box(Modifier.fillMaxSize().then(if (shell) Modifier else Modifier.windowInsetsPadding(appSystemInsets).imePadding())) {
                when (screen) {
                    PreviewScreen.VaultEntryEdit, PreviewScreen.VaultEntryEditLegacy -> {
                        val entry = CredentialEntry("demo-access", "ACCESS_TOKEN", expiry_alert = "auto", expiry_alert_effective = "off")
                        VaultEntryEditor(if (screen == PreviewScreen.VaultEntryEdit) entry else entry.copy(expiry_alert = null, expiry_alert_effective = null), {}, { _, _, _, _, _ -> })
                    }
                    PreviewScreen.VaultLoginMethods -> VaultLoginContent(VaultState(selected = HappyClawFixtures.credentialApps.first(),
                        login = VaultLoginState("demo-vault", methods = listOf(CredentialLoginMethod("sms", "短信验证码"), CredentialLoginMethod("qrcode", "扫码"), CredentialLoginMethod("cookie", "粘贴 Cookie")), selectedMethod = "sms", choosingMethod = true)))
                    PreviewScreen.VaultLoginPhone, PreviewScreen.VaultLoginCookie -> {
                        val cookie = screen == PreviewScreen.VaultLoginCookie
                        VaultLoginContent(VaultState(selected = HappyClawFixtures.credentialApps.first(), login = VaultLoginState("demo-vault", "demo-login")
                            .reduce(CredentialLoginEvent("prompt", 1, id = if (cookie) "cookie" else "phone", kind = if (cookie) "password" else "text", label = if (cookie) "粘贴浏览器里的 Cookie" else "手机号"))))
                    }
                    PreviewScreen.VaultLoginSubmitted -> VaultLoginContent(VaultState(selected = HappyClawFixtures.credentialApps.first(), login = VaultLoginState("demo-vault", "demo-login", submitted = true)))
                    PreviewScreen.VaultLoginError -> VaultLoginContent(VaultState(selected = HappyClawFixtures.credentialApps.first(),
                        login = VaultLoginState("demo-vault", "demo-login").reduce(CredentialLoginEvent("error", 1, message = "扫码已超时", code = "LOGIN_TIMEOUT", hint = "请点击重试，重新扫码登录"))))
                    PreviewScreen.VaultAudit -> VaultContent(VaultState(audit = CredentialAuditPage(listOf(
                        CredentialAuditItem(1, "login_refresh", "ACCESS_TOKEN", "demo", "2026-12-06T11:41:02.097Z")))), audit = true)
                    PreviewScreen.VaultAutoRenew -> VaultContent(VaultState(selected = CredentialApp("demo", "自动续期", "auto-renew", entries = listOf(
                        CredentialEntry("demo-access", "ACCESS_TOKEN", expires_at = "2026-12-01T00:00:00Z", expiry_alert = "auto", expiry_alert_effective = "off"),
                        CredentialEntry("demo-refresh", "REFRESH_TOKEN", expires_at = "2027-12-01T00:00:00Z", expiry_alert = "off", expiry_alert_effective = "off")))))
                    PreviewScreen.VaultLoginQr, PreviewScreen.VaultLoginSms -> {
                        val events = if (screen == PreviewScreen.VaultLoginQr) HappyClawFixtures.loginQrEvents else HappyClawFixtures.loginSmsEvents
                        VaultLoginContent(VaultState(selected = HappyClawFixtures.credentialApps.first(), login = events.fold(VaultLoginState("demo-vault", "demo-login")) { login, event -> login.reduce(event) }))
                    }
                    PreviewScreen.VaultExpiry -> VaultContent(VaultState(apps = HappyClawFixtures.credentialApps, selected = HappyClawFixtures.credentialApps.first().copy(sources = emptyList(), login_helper = null)))
                    PreviewScreen.VaultSources -> Column(Modifier.fillMaxSize().padding(16.dp)) { VaultSources(HappyClawFixtures.credentialApps.first().sources, false, {}) }
                    PreviewScreen.VaultList -> VaultContent(VaultState(apps = HappyClawFixtures.credentialApps))
                    PreviewScreen.VaultDetail -> VaultContent(VaultState(apps = HappyClawFixtures.credentialApps, selected = HappyClawFixtures.credentialApps.first()))
                    PreviewScreen.Memory, PreviewScreen.WorkItems, PreviewScreen.Skills, PreviewScreen.McpServers, PreviewScreen.Plugins, PreviewScreen.Channels,
                    PreviewScreen.Usage, PreviewScreen.UsagePopulated, PreviewScreen.Monitor, PreviewScreen.MonitorPopulated, PreviewScreen.Registry, PreviewScreen.Inbox -> {
                        val destination = when (screen) {
                            PreviewScreen.Memory -> PlatformDestination.memory
                            PreviewScreen.WorkItems -> PlatformDestination.workItems
                            PreviewScreen.Skills -> PlatformDestination.skills
                            PreviewScreen.McpServers -> PlatformDestination.mcpServers
                            PreviewScreen.Plugins -> PlatformDestination.plugins
                            PreviewScreen.Channels -> PlatformDestination.channels
                            PreviewScreen.Usage, PreviewScreen.UsagePopulated -> PlatformDestination.usage
                            PreviewScreen.Monitor, PreviewScreen.MonitorPopulated -> PlatformDestination.monitor
                            PreviewScreen.Registry -> PlatformDestination.webParityRegistry
                            else -> null
                        }
                        val pageState = when (screen) {
                            PreviewScreen.UsagePopulated -> state.copy(platform = state.platform.copy(
                                usage = HappyClawFixtures.usageSummary, billing = HappyClawFixtures.billingBalance))
                            PreviewScreen.MonitorPopulated -> state.copy(wsConnected = true,
                                platform = state.platform.copy(monitor = HappyClawFixtures.monitorStatus))
                            else -> state
                        }
                        PlatformPage(destination, screen == PreviewScreen.Inbox, pageState, platformStore, {}) { _, _ -> }
                    }
                    PreviewScreen.Agents -> Column(Modifier.padding(16.dp)) { AgentsScreen(state) }
                    PreviewScreen.Appearance -> AppearanceScreen(preferences, {}, {})
                    PreviewScreen.Account -> if (carMode) {
                        // Keep car previews independent of device preferences and the QR scanner.
                        AccountContent(state, back = {}, scan = null, openPaste = {}, requestLogout = {},
                            carPreferBuiltIn = false, onPreferBuiltInChange = {})
                    } else AccountScreen(state, {}, {}, {})
                    PreviewScreen.ChatEmpty, PreviewScreen.ChatDraft -> {
                        val chat = ChatSessionState(draft = if (screen == PreviewScreen.ChatDraft) "第一行内容\n第二行内容\n第三行内容\n第四行内容\n第五行内容\n第六行内容" else "")
                        AdaptiveChat(state.copy(workflow = state.workflow.copy(chats = mapOf(state.composerKey()!! to chat))), store) { _, _ -> }
                    }
                    PreviewScreen.ShellChat, PreviewScreen.ShellWorkspaces, PreviewScreen.ShellAgents, PreviewScreen.ShellAutomations, PreviewScreen.ShellPlatform -> {
                        val tab = when (screen) {
                            PreviewScreen.ShellWorkspaces -> AppTab.workspaces
                            PreviewScreen.ShellAgents -> AppTab.agents
                            PreviewScreen.ShellAutomations -> AppTab.automations
                            PreviewScreen.ShellPlatform -> AppTab.platform
                            else -> AppTab.chat
                        }
                        val appStore = remember {
                            AppStore(object : CredentialStore {
                                override suspend fun read(): ServerCredentials? = null
                                override suspend fun save(credentials: ServerCredentials) {}
                                override suspend fun clear() {}
                            }, object : AppearanceRepository {
                                override val preferences = kotlinx.coroutines.flow.flowOf(preferences)
                                override suspend fun save(value: AppearancePreferences) {}
                            }, { _, _ -> error("Offline preview") }, object : StateSnapshotStore {
                                override suspend fun read(credentials: ServerCredentials): StateSnapshot? = null
                                override suspend fun save(credentials: ServerCredentials, value: StateSnapshot) {}
                                override suspend fun clear(credentials: ServerCredentials) {}
                            }, scope = scope, autoRestore = false).apply { enterDemoMode() }
                        }
                        MainShell(remember { AppViewModel(appStore) }, state.copy(selectedTab = tab), preferences, {})
                    }
                    PreviewScreen.Login -> LoginContent(AppState(), {}, {}, { _, _, _ -> }, {}, {}, {})
                    PreviewScreen.Chat -> AdaptiveChat(state, store) { _, _ -> }
                    PreviewScreen.OrganizedSessions -> Column(Modifier.padding(16.dp)) {
                        WorkspacesScreen(state.copy(data = state.data.copy(workspaces = state.data.workspaces.take(1),
                            sessionsByWorkspace = state.data.sessionsByWorkspace.filterKeys { it == state.data.workspaces.first().jid })), store, { _, _ -> }, compact = true)
                    }
                    PreviewScreen.AutomationChat, PreviewScreen.MessageSources, PreviewScreen.LongUserMessage -> {
                        val key = state.composerKey()!!
                        val messages = when (screen) {
                            PreviewScreen.AutomationChat -> HappyClawFixtures.initialMessages.drop(2)
                            PreviewScreen.LongUserMessage -> listOf(HappyClawFixtures.initialMessages[0].copy(content = (1..16).joinToString("\n") { "第 $it 行：请帮助整理会话与项目计划。" }))
                            else -> listOf(
                                ChatMessage("im", key, "feishu:u1", "小林", "发布清单已同步到群里。", "2026-12-05T11:28:00Z", sourceJid = "feishu:group"),
                                ChatMessage("system", key, "system", "系统", "已接收工作项，准备开始执行。", "2026-12-05T11:29:00Z", sourceKind = "work_item_input"),
                                ChatMessage("notice", key, "happyclaw-agent", "HappyClaw", "正在使用备用模型继续回答。", "2026-12-05T11:30:00Z", isFromMe = true, sourceKind = "provider_fallback_notice"),
                                ChatMessage("steer", key, "demo", "我", "优先检查会话分组。", "2026-12-05T11:31:00Z", deliveryMode = "steer", deliveryStatus = "released"))
                        }
                        AdaptiveChat(state.copy(workflow = state.workflow.copy(chats = mapOf(key to ChatSessionState(messages = messages)))), store) { _, _ -> }
                    }
                    PreviewScreen.Sessions -> Column(Modifier.padding(16.dp)) { WorkspacesScreen(state, store, { _, _ -> }, compact = true) }
                    PreviewScreen.Workspaces -> Column(Modifier.padding(16.dp)) {
                        Text(androidx.compose.ui.res.stringResource(R.string.workspaces), Modifier.padding(bottom = 16.dp), style = MaterialTheme.typography.titleLarge)
                        WorkspacesScreen(state, store, { _, _ -> })
                    }
                    PreviewScreen.Automations -> Column(Modifier.padding(16.dp)) {
                        Text(androidx.compose.ui.res.stringResource(R.string.automations), Modifier.centeredListWidth().padding(bottom = 16.dp), style = MaterialTheme.typography.titleLarge)
                        AutomationsScreen(state, store)
                    }
                    PreviewScreen.Platform -> PlatformHubContent(state, "", {}, {}, {})
                }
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
        messages = listOf(fixture.initialMessages[0].copy(content = "帮我检查模块划分。")) + fixture.initialMessages.drop(2),
        partial = "模块边界已对齐，下面是依赖方向：\n\n```kotlin\nimplementation(project(\":core:domain\"))\n```\n\n正在检查各屏幕的视觉与可访问性…",
        streaming = true, phase = "tool", steps = steps, context = ContextUsage(48200, 200000, 24.1), model = fixture.demoModelSelectionState)
    return AppState(isDemo = true, connection = ConnectionState.connected, currentUser = fixture.demoUser,
        data = StateSnapshot(fixture.workspaces, fixture.workspaces.associate { it.jid to fixture.sessions }, fixture.agentProfiles,
            fixture.automations, ws, sid),
        workflow = WorkflowState(chats = mapOf(SessionAddress.runtimeJid(ws, sid) to chat), skills = fixture.skills, workItems = fixture.workItems),
        platform = PlatformState(memories = fixture.memories, memoryWorkspace = ws, mcp = fixture.mcpServers, plugins = fixture.plugins,
            channels = fixture.channels, credentialCount = HappyClawFixtures.credentialApps.size, credentialWarningCount = 2, loaded = ServerCapability.entries.toSet()))
}

@DesignPreviews @Composable internal fun LoginPreview() = DesignPreview(PreviewScreen.Login)
@DesignPreviews @Composable internal fun ChatPreview() = DesignPreview(PreviewScreen.Chat)
@DesignPreviews @Composable internal fun SessionListPreview() = DesignPreview(PreviewScreen.Sessions)
@DesignPreviews @Composable internal fun WorkspaceListPreview() = DesignPreview(PreviewScreen.Workspaces)
@DesignPreviews @Composable internal fun AutomationsPreview() = DesignPreview(PreviewScreen.Automations)
@DesignPreviews @Composable internal fun PlatformHubPreview() = DesignPreview(PreviewScreen.Platform)

@DesignPreviews @Composable internal fun FullPhoneShellPreview() = DesignPreview(PreviewScreen.ShellChat)
@DesignPreviews @Composable internal fun EmptyComposerPreview() = DesignPreview(PreviewScreen.ChatEmpty)
