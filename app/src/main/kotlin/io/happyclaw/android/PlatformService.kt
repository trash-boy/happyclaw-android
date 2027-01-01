package io.happyclaw.android

import io.happyclaw.kit.*

/** Shared by the app service and deterministic platform-domain fakes. */
interface PlatformService {
    suspend fun runs(id: String): List<AutomationRunRecord> = emptyList()
    suspend fun cancelRun(id: String, runId: String) { error("Unsupported") }
    suspend fun readRuns(id: String, runIds: List<String>) { error("Unsupported") }
    suspend fun memories(ws: String, query: String?): List<WorkspaceMemoryItem> = emptyList()
    suspend fun memory(ws: String, id: String): WorkspaceMemoryItem = error("Unsupported")
    suspend fun versions(ws: String, id: String, cursor: String?): MemoryVersionPage = error("Unsupported")
    suspend fun createMemory(ws: String, kind: MemoryKind, title: String, content: String): WorkspaceMemoryItem = error("Unsupported")
    suspend fun saveMemory(ws: String, item: WorkspaceMemoryItem, title: String, content: String): WorkspaceMemoryItem = error("Unsupported")
    suspend fun forgetMemory(ws: String, item: WorkspaceMemoryItem) { error("Unsupported") }
    suspend fun workItem(id: String): WorkItem = error("Unsupported")
    suspend fun workItemAction(id: String, approve: Boolean): WorkItem = error("Unsupported")
    suspend fun mcpServers(): List<McpServerItem> = emptyList()
    suspend fun plugins(): List<PluginItem> = emptyList()
    suspend fun channels(): List<ChannelAccountItem> = emptyList()
    suspend fun usage(): UsageSummary = error("Unsupported")
    suspend fun billing(): BillingBalance = error("Unsupported")
    suspend fun monitor(): MonitorSystemStatus = error("Unsupported")
    suspend fun cockpitSnapshot(): CockpitSnapshot = CockpitSnapshot(CockpitSnapshotStatus.Unsupported)
    suspend fun toggleSkill(id: String, enabled: Boolean) { error("Unsupported") }
    suspend fun toggleMcp(id: String, enabled: Boolean) { error("Unsupported") }
    suspend fun togglePlugin(id: String, enabled: Boolean) { error("Unsupported") }
}

class ApiPlatformService(private val api: HappyClawApiClient) : PlatformService {
    override suspend fun runs(id: String) = api.fetchAutomationRuns(id)
    override suspend fun cancelRun(id: String, runId: String) = api.cancelAutomationRun(id, runId)
    override suspend fun readRuns(id: String, runIds: List<String>) = api.markAutomationRunsRead(id, runIds)
    override suspend fun memories(ws: String, query: String?) = api.fetchMemoryItems(ws, query)
    override suspend fun memory(ws: String, id: String) = api.fetchMemoryItem(ws, id)
    override suspend fun versions(ws: String, id: String, cursor: String?) = api.fetchMemoryVersions(ws, id, cursor)
    override suspend fun createMemory(ws: String, kind: MemoryKind, title: String, content: String) = api.createMemoryItem(ws, kind, title, content)
    override suspend fun saveMemory(ws: String, item: WorkspaceMemoryItem, title: String, content: String) = api.updateMemoryItem(ws, item.id, item.revision, title, content)
    override suspend fun forgetMemory(ws: String, item: WorkspaceMemoryItem) = api.forgetMemoryItem(ws, item.id, item.revision, "User deleted from Android app")
    override suspend fun workItem(id: String) = api.fetchWorkItem(id)
    override suspend fun workItemAction(id: String, approve: Boolean) = api.actOnWorkItem(id, approve)
    override suspend fun mcpServers() = api.fetchMcpServers()
    override suspend fun plugins() = api.fetchPlugins()
    override suspend fun channels() = api.fetchChannelAccounts()
    override suspend fun usage() = api.fetchUsageSummary()
    override suspend fun billing() = api.fetchBillingBalance()
    override suspend fun monitor() = api.fetchMonitorStatus()
    override suspend fun cockpitSnapshot() = api.fetchCockpitSnapshot()
    override suspend fun toggleSkill(id: String, enabled: Boolean) = api.toggleSkill(id, enabled)
    override suspend fun toggleMcp(id: String, enabled: Boolean) = api.toggleMcpServer(id, enabled)
    override suspend fun togglePlugin(id: String, enabled: Boolean) = api.togglePlugin(id, enabled)
}
