package io.happyclaw.android

import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer

// OkHttp accepts some malformed input (such as a missing authority separator) as a URL.
internal fun updateHttpsUrl(raw: String): HttpUrl? {
    val uri = try { URI(raw) } catch (_: URISyntaxException) { return null }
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

internal class ApkTooLarge : IOException()
internal class InsufficientUpdateSpace : IOException()

internal class JituoUpdateClient(
    private val verifier: ApkArchiveVerifier,
    client: OkHttpClient = OkHttpClient(),
    private val maxBytes: Long = 200L * 1024 * 1024,
    private val usableSpace: (File) -> Long = { it.usableSpace },
    private val totalTimeoutMillis: Long = 10 * 60_000L,
    private val idleTimeoutMillis: Long = 30_000L,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    init { require(maxBytes > 0 && totalTimeoutMillis > 0 && idleTimeoutMillis > 0) }

    private class WireLimit(val maxBytes: Long)

    // Same-scheme redirects support CDNs without permitting a downgrade to cleartext.
    private val http = client.newBuilder().followSslRedirects(false)
        .readTimeout(idleTimeoutMillis, TimeUnit.MILLISECONDS)
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            val limit = chain.request().tag(WireLimit::class.java) ?: return@addNetworkInterceptor response
            val body = response.body ?: return@addNetworkInterceptor response
            if (!response.isSuccessful) return@addNetworkInterceptor response
            // Bound raw wire bytes before OkHttp's BridgeInterceptor applies transparent gzip decoding.
            val bounded = object : ForwardingSource(body.source()) {
                private var wireBytes = 0L
                override fun read(sink: Buffer, byteCount: Long): Long {
                    val remaining = limit.maxBytes - wireBytes
                    val cap = if (remaining < Long.MAX_VALUE) remaining + 1 else Long.MAX_VALUE
                    val count = super.read(sink, minOf(byteCount, cap))
                    if (count == -1L) return -1L
                    if (count > remaining) throw ApkTooLarge()
                    wireBytes += count
                    return count
                }
            }
            response.newBuilder()
                .body(bounded.buffer().asResponseBody(body.contentType(), body.contentLength()))
                .build()
        }
        .build()
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun check(url: String, localVersion: Int): JituoManifest? = withContext(Dispatchers.IO) {
        fetch(requireNotNull(updateHttpsUrl(url)), timeoutMillis = 20_000) { body, _ ->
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
    ): File {
        var published: File? = null
        try {
            return withContext(Dispatchers.IO) {
                val url = requireNotNull(updateHttpsUrl(manifest.apkUrl))
                val directory = File(cacheDir, "updates")
                check(directory.mkdirs() || directory.isDirectory)
                for (old in directory.listFiles() ?: throw IOException()) {
                    if (old.isFile && (old.extension.equals("apk", ignoreCase = true) ||
                            (old.name.startsWith("update-") && old.extension == "part"))) check(old.delete())
                }
                val available = usableSpace(cacheDir)
                if (available <= 0) throw InsufficientUpdateSpace()
                val part = File.createTempFile("update-", ".part", directory)
                try {
                    fetch(url, totalTimeoutMillis, maxWireBytes = maxBytes) { body, wireLength ->
                        if (wireLength > maxBytes) throw ApkTooLarge()
                        writePart(body, part, available, progress)
                    }
                    verifyPart(part, manifest)
                    ensureActive()
                    val apk = File(directory, "${part.nameWithoutExtension}.apk")
                    Files.move(part.toPath(), apk.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    published = apk
                    apk
                } finally {
                    part.delete()
                }
            }
        } catch (cancelled: CancellationException) {
            // Cancellation can win the dispatch back to main after the atomic move.
            published?.let { file ->
                withContext(NonCancellable + Dispatchers.IO) { file.delete() }
            }
            throw cancelled
        }
    }

    private fun CoroutineScope.writePart(
        body: ResponseBody,
        part: File,
        available: Long,
        progress: (Long, Long) -> Unit,
    ) {
        val total = body.contentLength()
        if (total > maxBytes) throw ApkTooLarge()
        val required = if (total < 0) maxBytes else total
        if (available < required) throw InsufficientUpdateSpace()
        var received = 0L
        var reported = 0L
        var lastReport = 0L
        val source = body.source()
        val buffer = ByteArray(32 * 1024)
        part.outputStream().use { output ->
            while (true) {
                ensureActive()
                // Bound time to the next payload bytes, including chunk framing.
                source.timeout().deadline(idleTimeoutMillis, TimeUnit.MILLISECONDS)
                val size = source.read(buffer)
                if (size == -1) break
                if (size > maxBytes - received) throw ApkTooLarge()
                output.write(buffer, 0, size)
                received += size
                val now = nanoTime()
                if (reported == 0L || now - lastReport >= TimeUnit.MILLISECONDS.toNanos(200)) {
                    progress(received, total)
                    lastReport = now
                    reported = received
                }
            }
        }
        check(received > 0 && (total < 0 || received == total))
        if (reported != received) progress(received, total)
    }

    // Hash and inspect the same closed file before publishing it to FileProvider.
    private fun CoroutineScope.verifyPart(part: File, manifest: JituoManifest) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32 * 1024)
        part.inputStream().use { file ->
            while (true) {
                ensureActive()
                val size = file.read(buffer)
                if (size == -1) break
                digest.update(buffer, 0, size)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(manifest.sha256, ignoreCase = true)) throw ApkChecksumMismatch()
        ensureActive()
        verifier.verify(part, manifest.versionCode)
    }

    // Execute on the caller's IO worker so cancellation closes a blocked read and cleanup
    // finishes before another attempt can start writing in the same directory.
    private suspend fun <T> fetch(
        url: HttpUrl,
        timeoutMillis: Long,
        maxWireBytes: Long? = null,
        read: (ResponseBody, Long) -> T,
    ): T = suspendCancellableCoroutine { pending ->
        val request = Request.Builder().url(url).apply {
            if (maxWireBytes != null) tag(WireLimit::class.java, WireLimit(maxWireBytes))
        }.build()
        val call = http.newCall(request)
        call.timeout().timeout(timeoutMillis, TimeUnit.MILLISECONDS)
        pending.invokeOnCancellation { call.cancel() }
        val result = try {
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                // Transparent gzip decoding removes Content-Length from the application response.
                val wireLength = response.networkResponse?.header("Content-Length")?.toLongOrNull() ?: -1L
                read(response.body ?: throw IOException(), wireLength)
            }
        } catch (failure: Exception) {
            // call.cancel() may surface as a socket error while execute/read is blocking.
            pending.context.ensureActive()
            // Complete the continuation and propagate the original exception, including cancellation.
            pending.resumeWith(Result.failure(failure))
            return@suspendCancellableCoroutine
        }
        pending.resumeWith(Result.success(result))
    }
}
