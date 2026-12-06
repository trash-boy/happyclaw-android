package io.happyclaw.kit

import kotlinx.serialization.json.*

val HappyClawJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
    explicitNulls = false
    encodeDefaults = true
}

internal fun normalizeModel(type: String, element: JsonElement): JsonElement {
    val m = element.jsonObject.toMutableMap()
    fun fallback(key: String, vararg names: String) {
        if (m[key] == null || m[key] == JsonNull)
            names
                .firstNotNullOfOrNull { m[it]?.takeUnless { v -> v == JsonNull } }
                ?.let { m[key] = it }
    }
    fun attachments() {
        val a = m["attachments"]
        val parsed =
            if (a is JsonPrimitive && a.isString)
                runCatching { HappyClawJson.parseToJsonElement(a.content) }.getOrNull()
            else a
        m["attachments"] =
            (parsed as? JsonArray)?.takeIf {
                it.isNotEmpty() &&
                    runCatching { HappyClawJson.decodeFromJsonElement<List<MessageAttachment>>(it) }
                        .isSuccess
            } ?: JsonNull
    }
    when (type) {
        "SessionInfo" -> {
            val latest = m["latest_message"] as? JsonObject
            val latestBot = latest?.get("is_from_me") as? JsonPrimitive
            if (latestBot != null) m["latest_message"] = JsonObject(latest + ("is_from_me" to
                (latestBot.booleanOrNull?.let { JsonPrimitive(it) } ?: latestBot.intOrNull?.let { JsonPrimitive(it != 0) } ?: JsonNull)))
            if (m["last_active_at"] == null || m["last_active_at"] == JsonNull)
                latest?.get("timestamp")?.let { m["last_active_at"] = it }
            if (m["last_message_preview"] == null || m["last_message_preview"] == JsonNull)
                latest?.get("content")?.let { m["last_message_preview"] = it }
        }
        "ChatMessage" -> {
            for (k in listOf("is_from_me", "has_trace")) {
                val p = m[k] as? JsonPrimitive
                m[k] =
                    p?.booleanOrNull?.let { JsonPrimitive(it) }
                        ?: p?.intOrNull?.let { JsonPrimitive(it != 0) }
                        ?: if (k == "is_from_me") JsonPrimitive(false) else JsonNull
            }
            attachments()
        }
        "QueuedFollowUp" -> attachments()
        "AgentProfile" -> {
            fallback("is_built_in", "is_default")
            fallback("model_summary", "model")
        }
        "AutomationItem" -> {
            if (
                (m["prompt"] as? JsonPrimitive)?.contentOrNull.isNullOrEmpty() &&
                    !(m["scriptCommand"] as? JsonPrimitive)?.contentOrNull.isNullOrEmpty()
            )
                m["prompt"] = m.getValue("scriptCommand")
            fallback("nextRunAt", "nextFireAt")
            fallback("lastRunAt", "lastFiredAt")
        }
        "AutomationRunRecord" -> {
            fallback("startedAt", "firedAt", "createdAt")
            fallback("summary", "resultText", "error")
        }
        "WorkspaceMemoryItem" -> {
            if (
                (m["kind"] as? JsonPrimitive)?.contentOrNull !in
                    MemoryKind.entries.map { it.rawValue }
            )
                m["kind"] = JsonPrimitive("fact")
            m["updatedAt"]?.takeUnless { it == JsonNull }?.let { m["updated_at"] = it }
        }
    }
    return JsonObject(m)
}

sealed interface LoginOutcome {
    data class Authenticated(val user: UserPublic, val sessionToken: String) : LoginOutcome

    data class MfaRequired(val challenge: String) : LoginOutcome
}

object SessionAddress {
    fun runtimeJid(workspaceJid: String, sessionId: String) = "$workspaceJid#agent:$sessionId"

    fun split(runtimeJid: String): Pair<String, String?> {
        val index = runtimeJid.indexOf("#agent:")
        return if (index < 0) runtimeJid to null
        else runtimeJid.substring(0, index) to runtimeJid.substring(index + 7).ifEmpty { null }
    }
}
