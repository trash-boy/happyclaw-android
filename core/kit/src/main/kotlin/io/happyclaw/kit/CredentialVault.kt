package io.happyclaw.kit

import io.happyclaw.kit.HappyClawApiClient.Companion.enc
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable data class CredentialEntry(
    val id: String, val key: String, val expose_to_agents: Boolean = false,
    val env_var_name: String? = null, val updated_at: String = "", val updated_by: String = "",
)
@Serializable data class CredentialApp(
    val id: String, val name: String, val slug: String, val icon: String? = null,
    val url: String? = null, val notes: String = "", val updated_at: String = "",
    val entries: List<CredentialEntry> = emptyList(),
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
suspend fun HappyClawApiClient.updateCredentialEntry(app: String, id: String, value: String?, expose: Boolean, env: String?) {
    request("PATCH", "${vaultPath(app)}/entries/${enc(id)}", body = buildJsonObject {
        value?.let { put("value", it) }; put("expose_to_agents", expose); put("env_var_name", env?.let(::JsonPrimitive) ?: JsonNull)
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
