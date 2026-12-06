package io.happyclaw.android

import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.kit.*
import java.io.Closeable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Narrow boundary keeps the state machine testable without Android or a live server. */
interface AppService : Closeable {
    suspend fun login(username: String, password: String): LoginOutcome
    suspend fun verifyTwoFactor(challenge: String, code: String): LoginOutcome.Authenticated
    suspend fun pair(code: String): LoginOutcome.Authenticated
    suspend fun me(): UserPublic
    suspend fun logout()
    suspend fun workspaces(): HappyClawApiClient.WorkspacesWithSessions
    suspend fun agents(): List<AgentProfile>
    suspend fun automations(): List<AutomationItem>
}

class ApiAppService(private val api: HappyClawApiClient) : AppService {
    override suspend fun login(username: String, password: String) = api.login(username, password)
    override suspend fun verifyTwoFactor(challenge: String, code: String) = api.verifyTwoFactor(challenge, code)
    override suspend fun pair(code: String) = api.redeemPairingCode(code, "HappyClaw Android")
    override suspend fun me() = api.me().user
    override suspend fun logout() = api.logout()
    override suspend fun workspaces() = api.fetchWorkspacesWithSessions()
    override suspend fun agents() = api.fetchAgentProfiles()
    override suspend fun automations() = api.fetchAutomations()
    override fun close() = api.close()
}

interface AppSocket : Closeable {
    val connected: Flow<Boolean>
}

class ApiAppSocket(private val socket: HappyClawWebSocketClient) : AppSocket {
    override val connected = socket.events().map {
        // Full chat event reduction is wired when chat screens are ported.
        it !is HappyClawSocketEvent.Disconnected
    }
    override fun close() = socket.close()
}

interface AppearanceRepository {
    val preferences: Flow<AppearancePreferences>
    suspend fun save(value: AppearancePreferences)
}
