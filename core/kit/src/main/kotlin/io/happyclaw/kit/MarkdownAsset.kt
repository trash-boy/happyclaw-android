package io.happyclaw.kit

import java.io.ByteArrayOutputStream
import java.util.Base64
import okhttp3.HttpUrl

/** Web markdownImageSrc.ts: root-relative URLs are NOT workspace paths. */
sealed interface MarkdownAsset {
    data class Workspace(val jid: String, val sessionId: String?, val path: String) : MarkdownAsset
    data class Remote(val url: String) : MarkdownAsset
    data class Inline(val uri: String) : MarkdownAsset

    companion object {
        const val MAX_BYTES = 20 * 1024 * 1024
        private val scheme = Regex("^[a-z][a-z0-9+.-]*:", RegexOption.IGNORE_CASE)
        private val escaped = Regex("(?:%[0-9a-fA-F]{2})+")
        // decodeURI semantics: preserve reserved escapes and literal '+'.
        fun decodePath(value: String): String = escaped.replace(value) { run ->
            val bytes = run.value.chunked(3)
            buildString {
                var pending = ""
                fun flush() {
                    while (pending.isNotEmpty()) {
                        var length = pending.length
                        var decoded: String? = null
                        while (length > 0 && decoded == null) {
                            decoded = runCatching {
                                val raw = pending.take(length).chunked(3).map { it.drop(1).toInt(16).toByte() }.toByteArray()
                                Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(raw)).toString()
                            }.getOrNull()
                            if (decoded == null) length -= 3
                        }
                        if (decoded == null) { append(pending.take(3)); pending = pending.drop(3) }
                        else { append(decoded); pending = pending.drop(length) }
                    }
                }
                for (byte in bytes) {
                    if (byte.drop(1).toInt(16).toChar() in ";/?:@&=+$,#\u0021'()*[]") { flush(); append(byte) }
                    else pending += byte
                }
                flush()
            }
        }

        fun resolve(value: String, messageJid: String?, link: Boolean = false): MarkdownAsset? {
            if (value.isBlank() || value.startsWith('#')) return null
            if (value.startsWith("data:", true)) return if (!link) Inline(value) else null
            if (value.startsWith("https://", true) || value.startsWith("http://", true)) return Remote(value)
            if (scheme.containsMatchIn(value) || value.startsWith('/')) return null
            val (jid, session) = messageJid?.let(SessionAddress::split) ?: return null
            val path = decodePath(if (link) value.substringBefore('?').substringBefore('#') else value)
            // Reject traversal before sending; the server additionally checks symlinks/root containment.
            val parts = mutableListOf<String>()
            for (part in path.split('/')) when (part) {
                "", "." -> Unit
                ".." -> if (parts.isEmpty()) return null else parts.removeAt(parts.lastIndex)
                else -> { if ('\u0000' in part || '\\' in part) return null; parts += part }
            }
            if (parts.isEmpty()) return null
            return Workspace(jid, session, parts.joinToString("/"))
        }

        fun isImage(path: String) = path.substringBefore('?').substringBefore('#').substringAfterLast('.').lowercase() in
            setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif")
    }
}

fun MarkdownAsset.Workspace.fileUrl(base: HttpUrl, preview: Boolean = false): HttpUrl = base.newBuilder()
    .addPathSegments("api/groups").addPathSegment(jid).addPathSegments("files/${if (preview) "preview" else "download"}")
    .addPathSegment(Base64.getUrlEncoder().withoutPadding().encodeToString(path.toByteArray(Charsets.UTF_8)))
    .apply { sessionId?.let { addQueryParameter("agentId", it) } }.build()

fun decodeMarkdownInlineImage(uri: String): ByteArray {
    require(uri.length <= MarkdownAsset.MAX_BYTES * 3 + 1024) { "Image too large" }
    val metadata = uri.substringBefore(',')
    require(metadata.startsWith("data:image/", true) && ',' in uri)
    val data = uri.substringAfter(',')
    val bytes = if (metadata.endsWith(";base64", true)) Base64.getDecoder().decode(data)
        else ByteArrayOutputStream().use { output ->
            var index = 0
            while (index < data.length) {
                if (data[index] == '%') {
                    require(index + 2 < data.length)
                    output.write(data.substring(index + 1, index + 3).toInt(16)); index += 3
                } else {
                    val codepoint = data.codePointAt(index)
                    output.write(String(Character.toChars(codepoint)).toByteArray(Charsets.UTF_8))
                    index += Character.charCount(codepoint)
                }
                require(output.size() <= MarkdownAsset.MAX_BYTES) { "Image too large" }
            }
            output.toByteArray()
        }
    require(bytes.size <= MarkdownAsset.MAX_BYTES) { "Image too large" }
    return bytes
}
