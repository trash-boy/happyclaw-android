package io.happyclaw.kit

/** Optional routes vary with the self-hosted server version. Core auth/chat reads stay required. */
enum class ServerCapability {
    modelOptions, modelSelection, contextUsage, turnTraces, followUps,
    agentProfiles, automations, automationRuns, workItems, memory, skills,
    mcpServers, plugins, channelAccounts, usage, monitor;

    companion object {
        internal fun forRequest(method: String, path: String): ServerCapability? {
            if (path.matches(Regex("/api/groups/[^/]+/model-selection"))) return modelSelection
            if (path == "/api/follow-ups" || path.matches(Regex("/api/follow-ups/[^/]+/action"))) return followUps
            if (method != "GET") return null
            return when {
                path.matches(Regex("/api/groups/[^/]+/model-options")) -> modelOptions
                path.matches(Regex("/api/groups/[^/]+/context-usage")) -> contextUsage
                path.matches(Regex("/api/groups/[^/]+/turn-traces/[^/]+")) -> turnTraces
                path == "/api/agent-profiles" -> agentProfiles
                path == "/api/automations" -> automations
                path.matches(Regex("/api/automations/[^/]+/runs")) -> automationRuns
                path == "/api/work-items" -> workItems
                path.startsWith("/api/memory/workspaces/") -> memory
                path == "/api/skills" -> skills
                path == "/api/mcp-servers" -> mcpServers
                path == "/api/plugins" -> plugins
                path == "/api/channel-accounts" -> channelAccounts
                path == "/api/usage/stats" -> usage
                path == "/api/status" -> monitor
                else -> null
            }
        }
    }
}
