package io.happyclaw.android

import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.kit.*
import java.io.Closeable
import kotlinx.coroutines.flow.Flow

/** Narrow boundary keeps the state machine testable without Android or a live server. */
interface AppService : Closeable, WorkflowService, PlatformService, VaultService {
    suspend fun login(username: String, password: String): LoginOutcome
    suspend fun verifyTwoFactor(challenge: String, code: String): LoginOutcome.Authenticated
    suspend fun pair(code: String): LoginOutcome.Authenticated
    suspend fun synthesizeSpeech(text: String, voice: String, isDemo: Boolean, model: String?): ByteArray =
        throw HappyClawApiError.UnsupportedEndpoint(ServerCapability.audioSpeech)
    suspend fun me(): UserPublic
    suspend fun logout()
    suspend fun evictIdleConnections() {}
    suspend fun workspaces(): HappyClawApiClient.WorkspacesWithSessions
    suspend fun agents(): List<AgentProfile>
    suspend fun automations(): List<AutomationItem>
}

class ApiAppService(private val api: HappyClawApiClient) : AppService, WorkflowService by ApiWorkflowService(api), PlatformService by ApiPlatformService(api), VaultService by ApiVaultService(api) {
    override suspend fun login(username: String, password: String) = api.login(username, password)
    override suspend fun verifyTwoFactor(challenge: String, code: String) = api.verifyTwoFactor(challenge, code)
    override suspend fun pair(code: String) = api.redeemPairingCode(code, android.os.Build.MODEL)
    override suspend fun synthesizeSpeech(text: String, voice: String, isDemo: Boolean, model: String?) =
        api.synthesizeSpeech(text, voice, isDemo, model)
    override suspend fun me() = api.me().user
    override suspend fun logout() = api.logout()
    override suspend fun evictIdleConnections() = api.evictIdleConnections()
    override suspend fun workspaces() = api.fetchWorkspacesWithSessions()
    override suspend fun agents() = api.fetchAgentProfiles()
    override suspend fun automations() = api.fetchAutomations()
    override fun close() = api.close()
}

interface AppSocket : Closeable {
    val events: Flow<HappyClawSocketEvent>
    fun reconnect() {}
}

class ApiAppSocket(private val socket: HappyClawWebSocketClient) : AppSocket {
    override val events = socket.events()
    override fun reconnect() = socket.reconnect()
    override fun close() = socket.close()
}

interface NetworkMonitor {
    val available: Flow<Boolean>
    /** Signals a default network handoff, successful validation, or an IP, DNS or route change. */
    val changes: Flow<Unit> get() = kotlinx.coroutines.flow.emptyFlow()
}

/** TODO: Implement on-device/remote dictation through this provider; keep the mic hidden until then. */
interface VoiceDictation { fun cancel() }

interface AppearanceRepository {
    val preferences: Flow<AppearancePreferences>
    suspend fun save(value: AppearancePreferences)
}
