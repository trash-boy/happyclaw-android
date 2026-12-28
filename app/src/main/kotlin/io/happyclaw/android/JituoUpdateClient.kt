package io.happyclaw.android

import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody

// OkHttp accepts some malformed input (such as a missing authority separator) as a URL.
internal fun updateHttpsUrl(raw: String): HttpUrl? {
    val uri = runCatching { URI(raw) }.getOrNull() ?: return null
    if (uri.host == null || uri.rawUserInfo != null || !uri.scheme.equals("https", ignoreCase = true)) return null
    return raw.toHttpUrlOrNull()?.takeIf { it.isHttps }
}

@Serializable
internal data class JituoManifest(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val notes: String,
) {
    init {
        require(versionCode > 0 && versionName.isNotBlank())
        require(updateHttpsUrl(apkUrl) != null)
        require(sha256.matches(Regex("[0-9a-fA-F]{64}")))
    }
}

internal class ApkChecksumMismatch : IOException()

internal class JituoUpdateClient(client: OkHttpClient = OkHttpClient()) {
    // Same-scheme redirects support CDNs without permitting a downgrade to cleartext.
    private val http = client.newBuilder().followSslRedirects(false).build()
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun check(url: String, localVersion: Int): JituoManifest? = withContext(Dispatchers.IO) {
        fetch(requireNotNull(updateHttpsUrl(url)), timeoutSeconds = 20) { body ->
            // Bound memory even for an unknown-length or compressed response.
            val source = body.source()
            require(!source.request(256 * 1024L + 1))
            json.decodeFromString<JituoManifest>(source.readUtf8()).takeIf { it.versionCode > localVersion }
        }
    }

    suspend fun download(
        manifest: JituoManifest,
        cacheDir: File,
        progress: (Long, Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val url = requireNotNull(updateHttpsUrl(manifest.apkUrl))
        val directory = File(cacheDir, "updates")
        check(directory.mkdirs() || directory.isDirectory)
        val files = directory.listFiles() ?: throw IOException()
        for (old in files) {
            if (old.isFile && old.extension.equals("apk", ignoreCase = true)) check(old.delete())
        }
        val apk = File.createTempFile("update-", ".apk", directory)
        try {
            fetch(url) { body ->
                val total = body.contentLength()
                var received = 0L
                val buffer = ByteArray(32 * 1024)
                val input = body.byteStream()
                apk.outputStream().use { output ->
                    while (true) {
                        ensureActive()
                        val size = input.read(buffer)
                        if (size == -1) break
                        output.write(buffer, 0, size)
                        received += size
                        progress(received, total)
                    }
                }
                check(received > 0 && (total < 0 || received == total))
                // Hash the closed file that FileProvider will actually hand to the installer.
                val digest = MessageDigest.getInstance("SHA-256")
                apk.inputStream().use { file ->
                    while (true) {
                        ensureActive()
                        val size = file.read(buffer)
                        if (size == -1) break
                        digest.update(buffer, 0, size)
                    }
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(manifest.sha256, ignoreCase = true)) throw ApkChecksumMismatch()
            }
            apk
        } catch (failure: Throwable) {
            apk.delete()
            throw failure
        }
    }

    // Execute on the caller's IO worker so cancellation closes a blocked read and cleanup
    // finishes before another attempt can start writing in the same directory.
    private suspend fun <T> fetch(
        url: HttpUrl,
        timeoutSeconds: Long = 0,
        read: (ResponseBody) -> T,
    ): T = suspendCancellableCoroutine { pending ->
        val call = http.newCall(Request.Builder().url(url).build())
        if (timeoutSeconds > 0) call.timeout().timeout(timeoutSeconds, TimeUnit.SECONDS)
        pending.invokeOnCancellation { call.cancel() }
        pending.resumeWith(runCatching {
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                read(response.body ?: throw IOException())
            }
        })
    }
}
