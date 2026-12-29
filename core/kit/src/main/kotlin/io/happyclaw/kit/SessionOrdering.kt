package io.happyclaw.kit

import java.net.InetAddress
import java.time.Instant
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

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
    /** Resolve once for login, restore, API and WebSocket. Never downgrade on a TLS failure. */
    fun connection(raw: String): HttpUrl = connectionOrNull(raw) ?: throw HappyClawApiError.InvalidBaseUrl()

    fun connectionOrNull(raw: String): HttpUrl? {
        val value = raw.trim()
        // OkHttp tolerates missing or extra slashes. Never interpret a scheme as the host.
        val target = value.substringAfter("://")
        if (target.isEmpty() || target.startsWith('/') || '\\' in value ||
            ("://" !in value && ":/" in value)) return null
        val url = if ("://" in value) {
            value.toHttpUrlOrNull()
        } else {
            // Like Apple, accept a bare IPv6 address. An IPv6 address with a port needs brackets.
            val host = value.substringBefore('/')
            val authority = if (host.count { it == ':' } > 1 && '[' !in host && '@' !in host)
                "[$host]${value.removePrefix(host)}" else value
            val secure = "https://$authority".toHttpUrlOrNull() ?: return null
            // Reparse to preserve an explicit :443 even when choosing HTTP for a LAN host.
            if (isLocal(secure.host)) "http://$authority".toHttpUrlOrNull() else secure
        } ?: return null
        return url.newBuilder().username("").password("").query(null).fragment(null)
            .encodedPath(url.encodedPath.trimEnd('/').ifEmpty { "/" }).build()
    }

    /** OkHttp canonicalizes case, IDNs, IPv6 brackets and default ports. Paths never grant separate trust. */
    fun cleartextOrigin(url: HttpUrl): String? = if (url.isHttps) null else
        HttpUrl.Builder().scheme(url.scheme).host(url.host).port(url.port).build().toString().trimEnd('/')

    private val localLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    private val numericHost = Regex("[0-9]+|0x[0-9a-f]+")

    private fun isLocal(host: String): Boolean {
        val name = host.removeSuffix(".")
        if (name == "localhost") return true
        if (name.endsWith(".local") || name.endsWith(".lan")) return name.split('.').all(localLabel::matches)
        if (localLabel.matches(host) && !numericHost.matches(host)) return true
        // Only parse IP literals validated by OkHttp. Never resolve a DNS name to decide on HTTP.
        if (':' in name) {
            val address = InetAddress.getByName(name)
            return address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress ||
                (address is java.net.Inet6Address && (address.address[0].toInt() and 0xfe) == 0xfc)
        }
        val octets = name.split('.')
        if (octets.size != 4) return false
        val (first, second) = octets.map { part ->
            // Reject signs and leading zeroes (ambiguous octal notation).
            part.toIntOrNull()?.takeIf { it in 0..255 && it.toString() == part } ?: return false
        }
        return first == 127 || first == 10 || first == 172 && second in 16..31 ||
            first == 192 && second == 168 || first == 169 && second == 254 || first == 100 && second in 64..127
    }

    /** Legacy Swift normalization retained for snapshot keys. Use connection() for network decisions. */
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
