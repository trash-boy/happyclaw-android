package io.happyclaw.kit

import io.happyclaw.kit.HappyClawApiClient.Companion.enc
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

suspend fun HappyClawApiClient.createWorkspace(
    name: String,
    folder: String? = null,
    executionMode: String = "host",
    agentProfileId: String? = null,
): WorkspaceGroup {
    val env =
        request(
            "POST",
            "/api/groups",
            body =
                obj(
                    "name" to name,
                    "execution_mode" to executionMode,
                    "agent_profile_id" to agentProfileId,
                ),
        )
    val jid = env.str("jid") ?: "web:${UUID.randomUUID()}"
    return (env["group"] as? JsonObject)?.let { decodeWorkspace(jid, it) }
        ?: WorkspaceGroup(
            jid = jid,
            name = name,
            folder = folder ?: name,
            executionMode = executionMode,
        )
}

suspend fun HappyClawApiClient.renameWorkspace(jid: String, name: String) {
    request("PATCH", "/api/groups/${enc(jid)}", body = obj("name" to name))
}

suspend fun HappyClawApiClient.deleteWorkspace(jid: String) {
    request("DELETE", "/api/groups/${enc(jid)}")
}

suspend fun HappyClawApiClient.renameSession(
    workspaceJid: String,
    sessionId: String,
    name: String,
) {
    request(
        "PATCH",
        "/api/groups/${enc(workspaceJid)}/sessions/${enc(sessionId)}",
        body = obj("name" to name),
    )
}

suspend fun HappyClawApiClient.deleteSession(workspaceJid: String, sessionId: String) {
    request("DELETE", "/api/groups/${enc(workspaceJid)}/sessions/${enc(sessionId)}")
}

suspend fun HappyClawApiClient.resetSession(workspaceJid: String, sessionId: String) {
    request(
        "POST",
        "/api/groups/${enc(workspaceJid)}/reset-session",
        body = obj("agentId" to sessionId),
    )
}

suspend fun HappyClawApiClient.clearHistory(workspaceJid: String, sessionId: String) {
    request(
        "POST",
        "/api/groups/${enc(workspaceJid)}/clear-history",
        body = obj("agentId" to sessionId),
    )
}

suspend fun HappyClawApiClient.fetchModelOptions(workspaceJid: String, sessionId: String? = null): List<ModelOptionItem> =
    try { buildModelConnections(
            request("GET", "/api/groups/${enc(workspaceJid)}/model-options")["options"]
                as? JsonArray ?: JsonArray(emptyList())
        )
        .flatMap { it.models }
    } catch (e: HappyClawApiError.UnsupportedEndpoint) {
        if (e.capability != ServerCapability.modelOptions || sessionId == null) throw e
        fetchModelSelection(workspaceJid, sessionId).options
    }

suspend fun HappyClawApiClient.fetchModelSelection(
    workspaceJid: String,
    sessionId: String,
): SessionModelSelectionState =
    decodeModelSelection(
        request(
            "GET",
            "/api/groups/${enc(workspaceJid)}/model-selection",
            mapOf("agentId" to sessionId),
        )
    )

suspend fun HappyClawApiClient.updateModelSelection(
    workspaceJid: String,
    sessionId: String,
    modelConfigId: String?,
    model: String?,
    effort: String? = null,
): SessionModelSelectionState =
    decodeModelSelection(
        request(
            "PUT",
            "/api/groups/${enc(workspaceJid)}/model-selection",
            body =
                obj(
                    "agentId" to sessionId,
                    "modelConfigId" to modelConfigId,
                    "model" to model,
                    "effort" to effort,
                    includeNulls = true,
                ),
        )
    )

@Serializable
data class SessionHydrationPayload(
    val messages: List<ChatMessage>,
    val hasMore: Boolean,
    val modelSelection: SessionModelSelectionState?,
    val followUps: List<QueuedFollowUp>,
    val contextUsage: ContextUsage?,
)

suspend fun HappyClawApiClient.fetchSessionHydration(
    workspaceJid: String,
    sessionId: String,
    limit: Int = 50,
): SessionHydrationPayload {
    val env = try {
        request(
            "GET",
            "/api/groups/${enc(workspaceJid)}/sessions/${enc(sessionId)}/hydrate",
            mapOf("limit" to "$limit"),
        )
    } catch (e: HappyClawApiError.UnsupportedEndpoint) {
        if (e.capability != ServerCapability.sessionHydration) throw e
        val page = fetchMessagesPage(workspaceJid, sessionId, limit)
        suspend fun <T> optional(read: suspend () -> T): T? = try { read() }
            catch (_: HappyClawApiError.UnsupportedEndpoint) { null }
        return SessionHydrationPayload(page.messages, page.hasMore,
            optional { fetchModelSelection(workspaceJid, sessionId) },
            optional { fetchFollowUps(SessionAddress.runtimeJid(workspaceJid, sessionId)) }.orEmpty(),
            optional { fetchContextUsage(workspaceJid, sessionId) })
    }
    val messages = env["messages"] ?: throw HappyClawApiError.DecodingError("缺少 messages 字段")
    return SessionHydrationPayload(
        ordered(decode(messages)),
        env.bool("hasMore") ?: false,
        (env["modelSelection"] as? JsonObject)?.let(::decodeModelSelection),
        list(env, "followUps"),
        env["contextUsage"]?.takeUnless { it == JsonNull }?.let { decode(it) },
    )
}

suspend fun HappyClawApiClient.fetchAgentProfiles(): List<AgentProfile> =
    list(request("GET", "/api/agent-profiles"), "profiles", "items")

suspend fun HappyClawApiClient.fetchAutomations(): List<AutomationItem> =
    list(request("GET", "/api/automations"), "automations", "items")

suspend fun HappyClawApiClient.pauseAutomation(id: String) {
    request("POST", "/api/automations/${enc(id)}/pause")
}

suspend fun HappyClawApiClient.resumeAutomation(id: String) {
    request("POST", "/api/automations/${enc(id)}/resume")
}

suspend fun HappyClawApiClient.runAutomationNow(id: String) {
    request("POST", "/api/automations/${enc(id)}/run")
}

suspend fun HappyClawApiClient.fetchAutomationRuns(id: String): List<AutomationRunRecord> =
    list(request("GET", "/api/automations/${enc(id)}/runs"), "runs")

suspend fun HappyClawApiClient.fetchWorkItems(): List<WorkItem> {
    val env = request("GET", "/api/work-items", mapOf("needs" to "me"))
    return rawList(env, "items", "workItems").map(::decodeWorkItem)
}

suspend fun HappyClawApiClient.fetchMemoryItems(
    workspaceJid: String,
    query: String? = null,
): List<WorkspaceMemoryItem> {
    val search = !query.isNullOrBlank()
    suspend fun page(cursor: String? = null) = request(
            "GET",
            "/api/memory/workspaces/${enc(workspaceJid)}/items" + if (search) "/search" else "",
            if (search) mapOf("q" to query) else mapOf("cursor" to cursor),
        )
    val env = page()
    return if (search && env["hits"] is JsonArray)
        (env.getValue("hits") as JsonArray).map { decode(it.jsonObject.getValue("item")) }
    else if (search) list(env, "items")
    else {
        val items = list<WorkspaceMemoryItem>(env, "items").toMutableList()
        val seen = mutableSetOf<String>()
        var cursor = env.str("nextCursor")
        while (!cursor.isNullOrEmpty()) {
            if (!seen.add(cursor)) throw HappyClawApiError.DecodingError("记忆分页游标重复")
            val next = page(cursor)
            items += list<WorkspaceMemoryItem>(next, "items")
            cursor = next.str("nextCursor")
        }
        items.distinctBy { it.id }
    }
}

suspend fun HappyClawApiClient.createMemoryItem(
    workspaceJid: String,
    kind: MemoryKind,
    title: String,
    content: String,
): WorkspaceMemoryItem {
    val env =
        request(
            "POST",
            "/api/memory/workspaces/${enc(workspaceJid)}/items",
            body = obj("kind" to kind.rawValue, "title" to title, "content" to content),
        )
    return env["item"]?.takeUnless { it == JsonNull }?.let { decode(it) }
        ?: WorkspaceMemoryItem(
            id = UUID.randomUUID().toString(),
            kind = kind,
            title = title,
            content = content,
        )
}

suspend fun HappyClawApiClient.updateMemoryItem(
    workspaceJid: String,
    itemId: String,
    expectedRevision: Int,
    title: String? = null,
    content: String? = null,
): WorkspaceMemoryItem =
    decode(
        request(
                "PATCH",
                "/api/memory/workspaces/${enc(workspaceJid)}/items/${enc(itemId)}",
                body =
                    obj(
                        "expectedRevision" to expectedRevision,
                        "title" to title,
                        "content" to content,
                    ),
            )
            .getValue("item")
    )

suspend fun HappyClawApiClient.forgetMemoryItem(
    workspaceJid: String,
    itemId: String,
    expectedRevision: Int,
    reason: String? = null,
) {
    request(
        "DELETE",
        "/api/memory/workspaces/${enc(workspaceJid)}/items/${enc(itemId)}",
        body = obj("expectedRevision" to expectedRevision, "reason" to reason),
    )
}

suspend fun HappyClawApiClient.fetchSkills(): List<SkillItem> =
    rawList(request("GET", "/api/skills"), "skills", "items").map {
        SkillItem(
            id = it.required("id"),
            name = it.str("name") ?: it.required("id"),
            description = it.str("description"),
            source = it.str("source"),
            enabled = it.bool("enabled") ?: true,
        )
    }

suspend fun HappyClawApiClient.toggleSkill(id: String, enabled: Boolean) {
    request("PATCH", "/api/skills/${enc(id)}", body = obj("enabled" to enabled))
}

suspend fun HappyClawApiClient.fetchMcpServers(): List<McpServerItem> =
    rawList(request("GET", "/api/mcp-servers"), "servers", "items").map {
        val enabled = it.bool("enabled") ?: true
        val status =
            it.str("status")
                ?: if (!enabled) "disabled"
                else if (it.bool("runtimeAvailable") == false) "unavailable" else "connected"
        McpServerItem(
            id = it.str("sourceKey") ?: it.str("source")?.let { source -> "$source:${it.required("id")}" } ?: it.required("id"),
            name = it.str("name") ?: it.required("id"),
            // Older servers omit transport/type for stdio entries; infer from command/url.
            transport =
                it.str("transport")
                    ?: it.str("type")
                    ?: if (it.str("command") != null) "stdio"
                    else if (it.str("url") != null) "http" else null,
            status = status,
            enabled = enabled,
            toolCount = it.int("toolCount"),
            readOnly = it.bool("readonly") ?: false,
        )
    }

suspend fun HappyClawApiClient.toggleMcpServer(id: String, enabled: Boolean) {
    val source = id.substringBefore(':').takeIf { it in setOf("system", "user") }
    val serverId = if (source == null) id else id.substringAfter(':')
    request("PATCH", "/api/mcp-servers/${enc(serverId)}", query = mapOf("source" to source), body = obj("enabled" to enabled))
}

suspend fun HappyClawApiClient.fetchPlugins(): List<PluginItem> {
    val env = request("GET", "/api/plugins")
    val rows = rawList(env, "plugins") + rawList(env, "marketplaces").flatMap { marketplace ->
        rawList(marketplace, "plugins").map { JsonObject(it + ("marketplace" to JsonPrimitive(marketplace.required("name")))) }
    }
    return rows.mapNotNull { raw ->
        val id = raw.str("fullId") ?: raw.str("id") ?: return@mapNotNull null
        PluginItem(
            id = id,
            name = raw.str("name") ?: id,
            marketplace = raw.str("marketplace"),
            description = raw.str("description"),
            enabled = raw.bool("enabled") ?: true,
        )
    }.distinctBy { it.id }
}

suspend fun HappyClawApiClient.fetchChannelAccounts(): List<ChannelAccountItem> =
    rawList(request("GET", "/api/channel-accounts"), "accounts", "items").map {
        ChannelAccountItem(
            id = it.required("id"),
            provider = it.str("provider") ?: it.str("channelType") ?: "im",
            name = it.str("name") ?: it.required("id"),
            status = it.str("status") ?: "connected",
            enabled = it.bool("enabled") ?: true,
            pairedCount = it.int("pairedCount"),
        )
    }

suspend fun HappyClawApiClient.fetchUsageSummary(): UsageSummary {
    val raw = request("GET", "/api/usage/stats")
    val summary = raw["summary"] as? JsonObject
    if (summary == null)
        return UsageSummary(
            totalTokens = raw.int("totalTokens") ?: 0,
            totalRequests = raw.int("totalRequests") ?: 0,
            cacheHitRate = raw.double("cacheHitRate"),
            estimatedCostUSD = raw.double("estimatedCostUSD"),
            byModel = list(raw, "byModel"),
        )
    val input = summary.int("totalInputTokens") ?: summary.int("inputTokens") ?: 0
    val output = summary.int("totalOutputTokens") ?: summary.int("outputTokens") ?: 0
    val cacheRead = summary.int("cacheReadTokens") ?: 0
    val denominator = input + cacheRead + (summary.int("cacheCreationTokens") ?: 0)
    val byModel =
        rawList(raw, "breakdown")
            .filter { !it.str("model").isNullOrEmpty() }
            .groupBy { it.required("model") }
            .map { (name, rows) ->
                val cost =
                    rows.sumOf {
                        it.double("cost_usd") ?: it.double("provider_estimated_cost_usd") ?: 0.0
                    }
                UsageModelStat(
                    model = name,
                    inputTokens = rows.sumOf { it.int("input_tokens") ?: 0 },
                    outputTokens = rows.sumOf { it.int("output_tokens") ?: 0 },
                    costUSD = cost.takeIf { it > 0 },
                )
            }
            .sortedByDescending { it.totalTokens }
    return UsageSummary(
        totalTokens = summary.int("totalTokens") ?: input + output,
        totalRequests = summary.int("runCount") ?: summary.int("totalMessages") ?: 0,
        cacheHitRate =
            if (denominator > 0) cacheRead.toDouble() / denominator else raw.double("cacheHitRate"),
        estimatedCostUSD =
            summary.double("totalCostUSD") ?: summary.double("providerEstimatedCostUSD"),
        byModel = byModel.ifEmpty { list(raw, "byModel") },
    )
}

suspend fun HappyClawApiClient.fetchMonitorStatus(): MonitorSystemStatus {
    val raw = request("GET", "/api/status")
    val seconds = raw.int("uptime")
    val display =
        raw.str("uptimeDisplay")?.takeIf(String::isNotEmpty)
            ?: if (seconds != null && seconds >= 0) {
                val days = seconds / 86400
                val hours = seconds % 86400 / 3600
                val mins = seconds % 3600 / 60
                when {
                    days > 0 -> "${days}天 ${hours}小时 ${mins}分"
                    hours > 0 -> "${hours}小时 ${mins}分"
                    else -> "${mins}分钟"
                }
            } else raw.int("queueLength")?.let { "队列等待 $it" } ?: "运行正常"
    val versions = raw["claudeCodeVersions"] as? JsonObject
    return MonitorSystemStatus(
        healthy = raw.bool("healthy") ?: raw.bool("ok") ?: true,
        version =
            raw.str("version") ?: versions?.str("host") ?: versions?.str("latest") ?: "HappyClaw",
        activeSessions =
            raw.int("activeSessions")
                ?: raw.int("activeTotal")
                ?: rawList(raw, "groups").count { it.bool("active") == true },
        activeContainers = raw.int("activeContainers") ?: 0,
        uptimeDisplay = display,
    )
}

internal fun JsonObject.required(key: String): String =
    str(key) ?: throw HappyClawApiError.DecodingError("缺少 $key 字段")

internal fun rawList(env: JsonObject, vararg names: String): List<JsonObject> =
    names
        .firstNotNullOfOrNull { env[it]?.takeUnless { v -> v == JsonNull } }
        ?.jsonArray
        ?.map { it.jsonObject } ?: emptyList()

internal fun decodeModelSelection(env: JsonObject): SessionModelSelectionState {
    val connections =
        buildModelConnections(
            env["options"] as? JsonArray ?: JsonArray(emptyList()),
            env.str("selectedModelConfigId"),
            env.str("selectedModel"),
        )
    val default = env["default"] as? JsonObject
    return SessionModelSelectionState(
        selectedModelConfigId = env.str("selectedModelConfigId"),
        selectedModel = env.str("selectedModel"),
        selectedEffort = env.str("selectedEffort"),
        defaultSource =
            ModelDefaultSource.entries.firstOrNull { it.rawValue == default?.str("source") }
                ?: ModelDefaultSource.none,
        defaultModelConfigId = default?.str("modelConfigId"),
        defaultModel = default?.str("model"),
        defaultEffort = default?.str("effort"),
        defaultConnectionMissing = default?.bool("connectionMissing") ?: false,
        connections = connections,
        options = connections.flatMap { it.models },
    )
}

internal fun buildModelConnections(
    raw: JsonArray,
    pinnedConfigId: String? = null,
    pinnedModel: String? = null,
): List<ModelConnectionOption> =
    raw.map { entry ->
        val provider = entry.jsonObject
        val id = provider.str("id") ?: UUID.randomUUID().toString()
        val name = provider.str("name") ?: provider.str("id") ?: "默认连接"
        val kind =
            ModelConnectionKind.entries.firstOrNull { it.rawValue == provider.str("kind") }
                ?: ModelConnectionKind.official
        val codex = provider["codex"] as? JsonObject
        val needsReauth = codex?.bool("needsReauth") ?: false
        val usable = (provider.bool("usable") ?: true) && !needsReauth
        val own = provider.str("model").orEmpty().trim()
        val pinned = pinnedModel?.trim()?.takeIf { pinnedConfigId == id && it.isNotEmpty() }
        val items = mutableListOf<ModelOptionItem>()
        fun add(
            model: String,
            displayName: String = model,
            source: JsonObject? = null,
            isCodex: Boolean = false,
        ) {
            val explicit = source?.get("efforts") as? JsonArray
            val efforts =
                explicit?.map { it.jsonPrimitive.content }?.takeIf { it.isNotEmpty() }
                    ?: if (!isCodex && source?.str("effortsSource") == "none")
                        listOf("low", "medium", "high", "max")
                    else emptyList()
            items.add(
                ModelOptionItem(
                    model = model,
                    displayName = displayName,
                    provider = name,
                    modelConfigId = id,
                    connectionKind = kind,
                    contextWindow = if (isCodex) null else source?.int("contextWindow"),
                    efforts = efforts,
                    defaultEffort =
                        source?.str("defaultEffort")
                            ?: if (isCodex) codex?.str("defaultEffort") else null,
                    effortsSource =
                        if (isCodex) codex?.str("source") else source?.str("effortsSource"),
                    usable = usable,
                    needsReauth = if (isCodex) needsReauth else false,
                )
            )
        }
        if (kind == ModelConnectionKind.codex && codex != null) {
            val models = rawList(codex, "models")
            if (pinned != null && models.none { it.str("value") == pinned })
                add(pinned, isCodex = true)
            if (models.isNotEmpty())
                models.forEach {
                    add(it.required("value"), it.str("label") ?: it.required("value"), it, true)
                }
            else
                (codex.str("defaultModel") ?: provider.str("model"))
                    ?.takeIf(String::isNotEmpty)
                    ?.let { add(it, isCodex = true) }
        } else {
            val models = rawList(provider, "models")
            if (models.isNotEmpty()) {
                if (pinned != null && pinned != own && models.none { it.str("id") == pinned })
                    add(pinned)
                if (own.isEmpty()) add("", "由中转站决定")
                else if (models.none { it.str("id") == own }) add(own)
                models.forEach {
                    add(
                        it.required("id"),
                        it.str("displayName")
                            ?: it.str("label")
                            ?: it.str("name")
                            ?: it.required("id"),
                        it,
                    )
                }
            } else add(own, own.ifEmpty { "由中转站决定" })
        }
        ModelConnectionOption(
            id = id,
            name = name,
            kind = kind,
            defaultModel = codex?.str("defaultModel") ?: provider.str("model"),
            usable = usable,
            needsReauth = needsReauth,
            models = items,
        )
    }

/** The Apple web bridge remains a capability probe, with no platform Passkey implementation. */
data class ServerProbeResult(
    val reachable: Boolean,
    val initialized: Boolean,
    val supportsApplePasskeyBridge: Boolean,
    val errorMessage: String? = null,
)

suspend fun HappyClawApiClient.probeServer(): ServerProbeResult =
    try {
        val status = authStatus()
        ServerProbeResult(true, status.initialized, probeAppleBridge())
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        ServerProbeResult(false, false, false, e.message)
    }

internal fun decodeWorkItem(raw: JsonObject): WorkItem = HappyClawJson.decodeFromJsonElement(JsonObject(raw + mapOf(
    "title" to JsonPrimitive(raw.str("title") ?: raw.str("subject") ?: raw.required("id")),
    "status" to JsonPrimitive(raw.str("status") ?: "open"),
    "summary" to (raw["lastSummary"]?.takeUnless { it == JsonNull } ?: raw["summary"] ?: JsonNull),
)))

suspend fun HappyClawApiClient.fetchWorkItem(id: String): WorkItem =
    decodeWorkItem(request("GET", "/api/work-items/${enc(id)}").getValue("item").jsonObject)

suspend fun HappyClawApiClient.actOnWorkItem(id: String, approve: Boolean): WorkItem =
    decodeWorkItem(request("POST", "/api/work-items/${enc(id)}/${if (approve) "approve" else "stop"}").getValue("item").jsonObject)

suspend fun HappyClawApiClient.fetchMemoryItem(workspaceJid: String, itemId: String): WorkspaceMemoryItem =
    decode(request("GET", "/api/memory/workspaces/${enc(workspaceJid)}/items/${enc(itemId)}").getValue("item"))

suspend fun HappyClawApiClient.fetchMemoryVersions(workspaceJid: String, itemId: String, cursor: String? = null): MemoryVersionPage =
    decode(request("GET", "/api/memory/workspaces/${enc(workspaceJid)}/items/${enc(itemId)}/versions", cursor?.let { mapOf("cursor" to it) } ?: emptyMap()))

suspend fun HappyClawApiClient.togglePlugin(id: String, enabled: Boolean) {
    request("PATCH", "/api/plugins/enabled/${enc(id)}", body = obj("enabled" to enabled))
}

/** The server owns monetary formatting; keep the wallet value in USD. */
suspend fun HappyClawApiClient.fetchBillingBalance(): BillingBalance {
    val balance = request("GET", "/api/billing/my/balance")
    val subscription = request("GET", "/api/billing/my/subscription")
    val quota = request("GET", "/api/billing/my/quota")
    return BillingBalance(
        planName = (subscription["plan"] as? JsonObject)?.str("name").orEmpty(),
        balanceDisplay = java.lang.String.format(java.util.Locale.US, "$%.2f", balance.double("balance_usd") ?: 0.0),
        quotaUsedRatio = (quota.double("warningPercent") ?: 0.0) / 100.0,
        autoRenew = (subscription["subscription"] as? JsonObject)?.bool("auto_renew") ?: false,
    )
}

suspend fun HappyClawApiClient.cancelAutomationRun(id: String, runId: String) {
    request("POST", "/api/automations/${enc(id)}/runs/${enc(runId)}/cancel")
}
suspend fun HappyClawApiClient.markAutomationRunsRead(id: String, runIds: List<String>) {
    request("POST", "/api/automations/${enc(id)}/runs/read", body = buildJsonObject { put("runIds", JsonArray(runIds.map(::JsonPrimitive))) })
}
