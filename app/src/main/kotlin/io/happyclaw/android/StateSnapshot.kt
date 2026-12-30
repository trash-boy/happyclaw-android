package io.happyclaw.android

import io.happyclaw.kit.*
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
data class StateSnapshot(
    val workspaces: List<WorkspaceGroup> = emptyList(),
    val sessionsByWorkspace: Map<String, List<SessionInfo>> = emptyMap(),
    val agents: List<AgentProfile> = emptyList(),
    val automations: List<AutomationItem> = emptyList(),
    val selectedWorkspaceJid: String? = null,
    val selectedSessionId: String? = null,
    val favoriteModelKeys: List<String> = emptyList(),
)

interface StateSnapshotStore {
    suspend fun read(credentials: ServerCredentials): StateSnapshot?
    suspend fun save(credentials: ServerCredentials, value: StateSnapshot)
    suspend fun clear(credentials: ServerCredentials)
}

/** Account-scoped, disposable SWR data; never contains passwords or session tokens. */
class DiskStateSnapshotStore(private val directory: File) : StateSnapshotStore {
    private fun file(credentials: ServerCredentials): File {
        val identity = HappyClawJson.encodeToString(listOf(ServerUrl.normalize(credentials.serverURL), credentials.username))
        val name = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(directory, "$name.json")
    }

    override suspend fun read(credentials: ServerCredentials): StateSnapshot? = withContext(Dispatchers.IO) {
        val target = file(credentials)
        try {
            if (target.exists()) HappyClawJson.decodeFromString<StateSnapshot>(target.readText()) else null
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            target.delete()
            null
        }
    }

    override suspend fun save(credentials: ServerCredentials, value: StateSnapshot) = withContext(Dispatchers.IO) {
        directory.mkdirs()
        val target = file(credentials)
        val temporary = File(directory, "${target.name}.tmp")
        temporary.writeText(HappyClawJson.encodeToString(value))
        if (!temporary.renameTo(target)) {
            temporary.delete()
            throw IOException("Snapshot replacement failed")
        }
    }

    override suspend fun clear(credentials: ServerCredentials) = withContext(Dispatchers.IO) {
        val target = file(credentials)
        try {
            Files.deleteIfExists(target.toPath())
        } finally {
            // A failed or interrupted write may have left a partial snapshot behind.
            Files.deleteIfExists(File(directory, "${target.name}.tmp").toPath())
        }
        Unit
    }
}
