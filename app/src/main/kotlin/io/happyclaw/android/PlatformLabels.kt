package io.happyclaw.android

import io.happyclaw.domain.*

internal fun WebFeatureDescriptor.titleResource(): Int = when (id) {
    "credentials" -> R.string.vault_title
    "chat" -> R.string.feature_chat
    "workspaces" -> R.string.feature_workspaces
    "agents" -> R.string.feature_agents
    "automations" -> R.string.feature_automations
    "memory" -> R.string.feature_memory
    "work-items" -> R.string.feature_work_items
    "skills" -> R.string.feature_skills
    "mcp-servers" -> R.string.feature_mcp_servers
    "plugins" -> R.string.feature_plugins
    "channels" -> R.string.feature_channels
    "usage" -> R.string.feature_usage
    "monitor" -> R.string.feature_monitor
    "appearance" -> R.string.feature_appearance
    "voice-input" -> R.string.feature_voice_input
    "settings" -> R.string.feature_settings
    "web-parity" -> R.string.feature_web_parity
    else -> R.string.platform
}
internal fun WebFeatureDescriptor.subtitleResource(): Int = when (id) {
    "credentials" -> R.string.vault_subtitle
    "chat" -> R.string.feature_chat_subtitle
    "workspaces" -> R.string.feature_workspaces_subtitle
    "agents" -> R.string.feature_agents_subtitle
    "automations" -> R.string.feature_automations_subtitle
    "memory" -> R.string.feature_memory_subtitle
    "work-items" -> R.string.feature_work_items_subtitle
    "skills" -> R.string.feature_skills_subtitle
    "mcp-servers" -> R.string.feature_mcp_servers_subtitle
    "plugins" -> R.string.feature_plugins_subtitle
    "channels" -> R.string.feature_channels_subtitle
    "usage" -> R.string.feature_usage_subtitle
    "monitor" -> R.string.feature_monitor_subtitle
    "appearance" -> R.string.feature_appearance_subtitle
    "voice-input" -> R.string.feature_voice_input_subtitle
    "settings" -> R.string.feature_settings_subtitle
    "web-parity" -> R.string.feature_web_parity_subtitle
    else -> R.string.platform
}
internal fun PlatformDestination.capability(): io.happyclaw.kit.ServerCapability? = when (this) {
    PlatformDestination.credentials -> io.happyclaw.kit.ServerCapability.credentials
    PlatformDestination.memory -> io.happyclaw.kit.ServerCapability.memory
    PlatformDestination.workItems -> io.happyclaw.kit.ServerCapability.workItems
    PlatformDestination.skills -> io.happyclaw.kit.ServerCapability.skills
    PlatformDestination.mcpServers -> io.happyclaw.kit.ServerCapability.mcpServers
    PlatformDestination.plugins -> io.happyclaw.kit.ServerCapability.plugins
    PlatformDestination.channels -> io.happyclaw.kit.ServerCapability.channelAccounts
    PlatformDestination.usage -> io.happyclaw.kit.ServerCapability.usage
    PlatformDestination.monitor -> io.happyclaw.kit.ServerCapability.monitor
    else -> null
}
