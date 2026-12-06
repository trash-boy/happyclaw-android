package io.happyclaw.kit

import java.net.URI
import java.net.URLDecoder
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class HCPairingLink(val serverURL: String, val code: String) {
    val id
        get() = "$serverURL#$code"

    val hostDisplay
        get() = formatHostDisplay(serverURL)

    companion object {
        fun parse(raw: String): HCPairingLink? =
            runCatching {
                    val uri = URI(raw.trim())
                    val query =
                        uri.rawQuery.orEmpty().split('&').map {
                            it.substringBefore('=') to
                                URLDecoder.decode(
                                    it.substringAfter('=', "").replace("+", "%2B"),
                                    "UTF-8",
                                )
                        }
                    val code =
                        query
                            .firstOrNull { it.first == "code" }
                            ?.second
                            ?.trim()
                            ?.takeIf { it.length >= 16 } ?: return null
                    val scheme = uri.scheme?.lowercase()
                    fun normalized(value: String?): HttpUrl? =
                        value
                            ?.trim()
                            ?.trimEnd('/')
                            ?.takeIf {
                                it.startsWith("http://", true) || it.startsWith("https://", true)
                            }
                            ?.toHttpUrlOrNull()
                    val server = query.firstOrNull { it.first == "server" }?.second
                    val url =
                        when (scheme) {
                            "happyclaw" -> {
                                if (
                                    uri.host?.lowercase() != "pair" &&
                                        !uri.path.orEmpty().lowercase().startsWith("/pair")
                                )
                                    return null
                                normalized(server) ?: return null
                            }
                            "http",
                            "https" ->
                                normalized(server)
                                    ?: if (uri.path.orEmpty().lowercase().startsWith("/pair"))
                                        raw.trim()
                                            .toHttpUrlOrNull()
                                            ?.newBuilder()
                                            ?.encodedPath("/")
                                            ?.query(null)
                                            ?.fragment(null)
                                            ?.build()
                                    else null
                            else -> null
                        } ?: return null
                    HCPairingLink(url.toString().trimEnd('/'), code)
                }
                .getOrNull()

        fun formatHostDisplay(raw: String): String {
            val url = raw.toHttpUrlOrNull() ?: return raw
            val host = if (':' in url.host) "[${url.host}]" else url.host
            return if (url.port == (if (url.isHttps) 443 else 80)) host else "$host:${url.port}"
        }
    }
}

suspend fun HappyClawApiClient.redeemPairingCode(
    code: String,
    deviceName: String? = null,
): LoginOutcome.Authenticated =
    authenticate("/api/auth/pair-codes/redeem", obj("code" to code, "device_name" to deviceName))
        as? LoginOutcome.Authenticated ?: throw HappyClawApiError.DecodingError("配对响应缺少用户信息")
