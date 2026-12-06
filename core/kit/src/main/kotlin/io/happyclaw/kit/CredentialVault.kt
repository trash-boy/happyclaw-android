package io.happyclaw.kit

import io.happyclaw.kit.HappyClawApiClient.Companion.enc
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable data class CredentialEntry(
    val id: String, val key: String, val expose_to_agents: Boolean = false,
    val env_var_name: String? = null, val updated_at: String = "", val updated_by: String = "",
    val source_id: String? = null, val source_key: String? = null, val source_missing: Boolean = false,
    val expires_at: String? = null, val expiring_soon: Boolean = false, val expired: Boolean = false,
    val expiry_alert: String? = null, val expiry_alert_effective: String? = null,
)
// Missing fields identify older servers; do not infer refresh-token pairing on the client.
val CredentialEntry.supportsExpiryAlert: Boolean get() = expiry_alert in listOf("auto", "off") && expiry_alert_effective in listOf("auto", "off")
val CredentialEntry.automaticallyRenews: Boolean get() = expiry_alert == "auto" && expiry_alert_effective == "off"
@Serializable data class CredentialApp(
    val id: String, val name: String, val slug: String, val icon: String? = null,
    val url: String? = null, val notes: String = "", val updated_at: String = "",
    val entries: List<CredentialEntry> = emptyList(),
    val sources: List<CredentialSource> = emptyList(), val login_helper: CredentialLoginHelper? = null,
    val expires_at: String? = null, val expiring_soon: Boolean = false, val expired: Boolean = false,
)
@Serializable data class CredentialAuditItem(
    val id: Long, val action: String, val entry_key: String? = null,
    val actor: String, val created_at: String,
)
@Serializable data class CredentialAuditPage(val items: List<CredentialAuditItem> = emptyList(), val nextCursor: Long? = null)
@Serializable data class ServerVersion(val version: String? = null, val revision: String? = null, val dirty: Boolean? = null, val builtAt: Long? = null) {
    val display get() = listOfNotNull(version, revision?.take(7)).joinToString(" · ")
}

suspend fun HappyClawApiClient.fetchCredentialApps(): List<CredentialApp> = list(request("GET", "/api/credentials"), "apps")
suspend fun HappyClawApiClient.fetchCredentialApp(id: String): CredentialApp = decode(request("GET", vaultPath(id)).getValue("app"))
suspend fun HappyClawApiClient.createCredentialApp(name: String, slug: String, url: String?, notes: String): CredentialApp =
    decode(request("POST", "/api/credentials/apps", body = obj("name" to name, "slug" to slug, "url" to url, "notes" to notes)).getValue("app"))
suspend fun HappyClawApiClient.updateCredentialApp(id: String, name: String, slug: String, url: String?, notes: String) {
    request("PATCH", vaultPath(id), body = obj("name" to name, "slug" to slug, "url" to url, "notes" to notes, includeNulls = true))
}
suspend fun HappyClawApiClient.deleteCredentialApp(id: String) { request("DELETE", vaultPath(id)) }
suspend fun HappyClawApiClient.bulkCredentialEntries(id: String, entries: Map<String, String>) {
    request("PUT", vaultPath(id), body = buildJsonObject { put("entries", JsonObject(entries.mapValues { JsonPrimitive(it.value) })) })
}
suspend fun HappyClawApiClient.addCredentialEntry(app: String, key: String, value: String, expose: Boolean, env: String?) {
    request("POST", "${vaultPath(app)}/entries", body = obj("key" to key, "value" to value, "expose_to_agents" to expose, "env_var_name" to env))
}
suspend fun HappyClawApiClient.updateCredentialEntry(app: String, id: String, value: String?, expose: Boolean, env: String?, expiryAlert: String? = null) {
    require(expiryAlert == null || expiryAlert in listOf("auto", "off"))
    request("PATCH", "${vaultPath(app)}/entries/${enc(id)}", body = buildJsonObject {
        value?.let { put("value", it) }; put("expose_to_agents", expose); put("env_var_name", env?.let(::JsonPrimitive) ?: JsonNull)
        expiryAlert?.let { put("expiry_alert", it) }
    })
}
suspend fun HappyClawApiClient.deleteCredentialEntry(app: String, id: String) { request("DELETE", "${vaultPath(app)}/entries/${enc(id)}") }
suspend fun HappyClawApiClient.revealCredentialEntry(app: String, id: String): String =
    request("POST", "${vaultPath(app)}/entries/${enc(id)}/reveal", body = obj()).required("value")
suspend fun HappyClawApiClient.fetchCredentialAudit(before: Long? = null): CredentialAuditPage =
    decode(request("GET", "/api/credentials/audit", mapOf("before" to before?.toString())))
suspend fun HappyClawApiClient.fetchServerVersion(): ServerVersion = decode(request("GET", "/api/version"))
private fun vaultPath(id: String) = "/api/credentials/apps/${enc(id)}"

object CredentialInput {
    fun validEnvName(value: String) = value.isEmpty() || Regex("[A-Z_][A-Z0-9_]*").matches(value)
    fun slug(name: String): String = name.lowercase(java.util.Locale.ROOT).replace(Regex("[^a-z0-9_-]+"), "-").trim('-', '_').take(64).ifEmpty { "app" }

    /** dotenv-style editor: split only at the first '=', preserve quoted # and embedded '='. */
    fun parseBulk(text: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        text.lineSequence().forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith('#')) return@forEachIndexed
            fun invalid(): Nothing = throw IllegalArgumentException("${index + 1}")
            if (!line.contains('=')) invalid()
            val key = line.substringBefore('=').trim()
            if (key.isEmpty() || key.length > 128 || key.any { it.code < 32 || it.code == 127 } || result.containsKey(key)) invalid()
            val input = line.substringAfter('=').trim()
            val value = if (input.startsWith('"') || input.startsWith('\'')) {
                val quote = input.first(); val out = StringBuilder(); var i = 1; var closed = false
                while (i < input.length) {
                    val c = input[i++]
                    if (c == quote) { closed = true; break }
                    if (c == '\\' && quote == '"' && i < input.length) {
                        val next = input[i++]
                        out.append(when (next) { 'n' -> '\n'; 'r' -> '\r'; 't' -> '\t'; else -> next })
                    } else out.append(c)
                }
                if (!closed || input.substring(i).trim().let { it.isNotEmpty() && !it.startsWith('#') }) invalid()
                out.toString()
            } else input.replace(Regex("\\s+#.*$"), "").trimEnd()
            if (value.length > 32768) invalid()
            result[key] = value
        }
        require(result.size <= 200)
        require(HappyClawJson.encodeToString(JsonObject.serializer(), JsonObject(result.mapValues { JsonPrimitive(it.value) })).toByteArray().size < 250 * 1024)
        return result
    }
}

/** Public helper metadata. Executable paths/arguments are deliberately ignored. */
@Serializable data class CredentialLoginHelper(val timeout_seconds: Int = 300, val methods: List<CredentialLoginMethod> = emptyList())
@Serializable data class CredentialLoginMethod(val id: String, val label: String)
@Serializable data class CredentialSource(
    val id: String, val app_id: String = "", val path: String, val format: String,
    val key_prefix: String = "", val last_synced_at: String? = null, val last_error: String? = null,
)
@Serializable data class CredentialLoginEvent(
    val type: String, val seq: Long, val message: String? = null,
    val data: String? = null, val image: String? = null, val id: String? = null,
    val label: String? = null, val kind: String? = null, val options: List<String> = emptyList(),
    val keys: List<String> = emptyList(),
    val code: String? = null, val hint: String? = null,
)
@Serializable data class CredentialLoginPage(val events: List<CredentialLoginEvent> = emptyList(), val seq: Long = 0, val done: Boolean = false)
suspend fun HappyClawApiClient.fetchCredentialSources(app: String): List<CredentialSource> = list(request("GET", "${vaultPath(app)}/sources"), "sources")
suspend fun HappyClawApiClient.syncCredentialSource(app: String, source: String): CredentialSource =
    decode(request("POST", "${vaultPath(app)}/sources/${enc(source)}/sync", body = obj()).getValue("source"))
suspend fun HappyClawApiClient.startCredentialLogin(app: String, method: String? = null): String =
    request("POST", "${vaultPath(app)}/login", body = obj("method" to method)).required("sessionId")
suspend fun HappyClawApiClient.pollCredentialLogin(app: String, session: String, after: Long): CredentialLoginPage =
    decode(request("GET", "${vaultPath(app)}/login/${enc(session)}", mapOf("after" to after.toString())))
suspend fun HappyClawApiClient.answerCredentialLogin(app: String, session: String, id: String, value: String) {
    request("POST", "${vaultPath(app)}/login/${enc(session)}/answer", body = obj("id" to id, "value" to value))
}
suspend fun HappyClawApiClient.cancelCredentialLogin(app: String, session: String) {
    request("POST", "${vaultPath(app)}/login/${enc(session)}/cancel", body = obj())
}
val CredentialApp.needsRenewal: Boolean get() = expired || expiring_soon || entries.any { it.expired || it.expiring_soon }
fun List<CredentialApp>.expiryFirst(): List<CredentialApp> = sortedByDescending { it.needsRenewal }
