package io.happyclaw.kit

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

@Serializable
data class ServerCredentials(
    val serverURL: String,
    val username: String,
    val sessionToken: String,
) {
    override fun toString() =
        "ServerCredentials(serverURL=$serverURL, username=$username, sessionToken=<redacted>)"
}

interface CredentialStore {
    suspend fun read(): ServerCredentials?

    suspend fun save(credentials: ServerCredentials)

    suspend fun clear()
}

/** App-layer lifecycle/connectivity adapters can call forceReconnect when this becomes true. */
interface NetworkMonitor {
    val isReachable: Flow<Boolean>
}

interface SpeechRecognizer {
    fun transcribe(): Flow<String>

    fun stop()
}

/** Platform credential exchange is intentionally supplied by a later Android auth feature. */
interface PasskeyProvider {
    suspend fun assertion(request: String): String
}
