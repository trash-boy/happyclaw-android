package io.happyclaw.kit

import java.time.Instant

object SessionOrdering {
    fun sort(sessions: List<SessionInfo>): List<SessionInfo> =
        sessions.sortedWith(
            compareByDescending<SessionInfo> { it.isPinned }
                .thenByDescending { parse(it.lastActiveAt ?: it.createdAt) }
                .thenBy { it.id }
        )

    private fun parse(value: String) =
        runCatching { Instant.parse(value) }.getOrDefault(Instant.EPOCH)
}

object ServerUrl {
    /** Mirrors AppStore.normalizeServerURL, including IPv6 and non-443 port rules. */
    fun normalize(raw: String): String {
        val value = raw.trim().trimEnd('/')
        if (value.isEmpty() || value.startsWith("http://") || value.startsWith("https://"))
            return value
        val hostPart = value.substringBefore('/')
        val ipv6 = hostPart.startsWith('[')
        val host = if (ipv6) hostPart else hostPart.substringBeforeLast(':', hostPart).lowercase()
        val port = if (!ipv6 && ':' in hostPart) hostPart.substringAfterLast(':') else null
        val local =
            host == "localhost" ||
                host.endsWith(".local") ||
                host.endsWith(".lan") ||
                ipv6 ||
                host.split('.').filter { it.isNotEmpty() }.all { it.all(Char::isDigit) }
        return (if (local || port != null && port != "443") "http://" else "https://") + value
    }
}
