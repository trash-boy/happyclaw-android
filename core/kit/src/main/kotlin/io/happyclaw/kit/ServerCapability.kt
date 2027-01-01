package io.happyclaw.kit

/** Optional routes vary with the self-hosted server version. Core auth/chat reads stay required. */
enum class ServerCapability {
    credentialSources, credentialLogin, credentials, serverVersion, sessions, sessionHydration, twoFactor, pairing, modelOptions, modelSelection, contextUsage, turnTraces, followUps,
    agentProfiles, automations, automationRuns, workItems, memory, skills,
    mcpServers, plugins, channelAccounts, usage, monitor, billing, workItemDetails, workItemActions, memoryDetails, memoryVersions, pluginToggle, skillToggle, mcpToggle, memoryActions, automationRunActions, audioTranscribe, audioSpeech, cockpitSnapshot;

    companion object {
        internal fun forRequest(method: String, path: String): ServerCapability? {
            if (method == "POST" && path == "/api/audio/speech") return audioSpeech
            // A missing status route is compatible with older POST-only servers.
            if (method == "POST" && path == "/api/audio/transcribe") return audioTranscribe
            if (path.matches(Regex("/api/credentials/apps/[^/]+/sources(?:/.*)?"))) return credentialSources
            if (path.matches(Regex("/api/credentials/apps/[^/]+/login(?:/.*)?"))) return credentialLogin
            if (path == "/api/credentials" || path.startsWith("/api/credentials/")) return credentials
            if (path == "/api/version") return serverVersion
            if (path == "/api/auth/login/2fa") return twoFactor
            if (path == "/api/auth/pair-codes/redeem") return pairing
            if (method == "GET" && path.matches(Regex("/api/groups/[^/]+/sessions"))) return sessions
            if (method == "GET" && path.matches(Regex("/api/groups/[^/]+/sessions/[^/]+/hydrate"))) return sessionHydration
            if (path.matches(Regex("/api/groups/[^/]+/model-selection"))) return modelSelection
            if (path == "/api/follow-ups" || path.matches(Regex("/api/follow-ups/[^/]+/action"))) return followUps
            if (path.matches(Regex("/api/plugins/enabled/[^/]+"))) return pluginToggle
            if (path.matches(Regex("/api/work-items/[^/]+/(approve|stop)"))) return workItemActions
            if (method != "GET") return when {
                path.matches(Regex("/api/skills/[^/]+")) -> skillToggle
                path.matches(Regex("/api/mcp-servers/[^/]+")) -> mcpToggle
                path.startsWith("/api/memory/workspaces/") -> memoryActions
                path.matches(Regex("/api/automations/[^/]+/runs/.+")) -> automationRunActions
                else -> null
            }
            return when {
                path.matches(Regex("/api/groups/[^/]+/model-options")) -> modelOptions
                path.matches(Regex("/api/groups/[^/]+/context-usage")) -> contextUsage
                path.matches(Regex("/api/groups/[^/]+/turn-traces/[^/]+")) -> turnTraces
                path == "/api/agent-profiles" -> agentProfiles
                path == "/api/automations" -> automations
                path.matches(Regex("/api/automations/[^/]+/runs")) -> automationRuns
                path == "/api/work-items" -> workItems
                path.matches(Regex("/api/work-items/[^/]+")) -> workItemDetails
                path.endsWith("/versions") && path.startsWith("/api/memory/") -> memoryVersions
                path.matches(Regex("/api/memory/workspaces/[^/]+/items/[^/]+")) && !path.endsWith("/search") -> memoryDetails
                path.startsWith("/api/billing/my/") -> billing
                path.startsWith("/api/memory/workspaces/") -> memory
                path == "/api/skills" -> skills
                path == "/api/mcp-servers" -> mcpServers
                path == "/api/plugins" -> plugins
                path == "/api/channel-accounts" -> channelAccounts
                path == "/api/usage/stats" -> usage
                path == "/api/status" -> monitor
                path == "/api/cockpit/snapshot" -> cockpitSnapshot
                else -> null
            }
        }
    }
}
