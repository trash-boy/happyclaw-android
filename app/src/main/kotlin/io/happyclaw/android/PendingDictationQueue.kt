package io.happyclaw.android

import io.happyclaw.kit.HappyClawApiError
import io.happyclaw.kit.ServerCredentials
import io.happyclaw.kit.rethrowIfCancellation
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

/** AppStore confines queue mutations and draft edits to the main dispatcher. Only the explicit
 * retry action reads audio. The expiry timer and network callbacks never start an upload. */
class PendingDictationQueue internal constructor(
    filesDir: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private companion object {
        const val LIMIT = 5
        const val TTL = 24 * 60 * 60 * 1000L
        const val MAX_CLOCK_SKEW = 10 * 60 * 1000L
    }

    // Keep the canonical workspace#agent:session key bound to the WAV in one atomic rename.
    // A fixed-size fingerprint avoids path separators, filename limits and exposing raw IDs.
    private fun originId(key: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(key.toByteArray()))

    private class Entry(val file: File, val created: Long, val sequence: Long, val origin: String?) {
        // The head unit may correct its clock backwards when cellular service returns.
        fun validAt(time: Long) = time - created in -MAX_CLOCK_SKEW until TTL
    }

    private val directory = File(filesDir, "pending_dictations")
    private var owner: String? = null
    private var revision = 0L
    private val entries = MutableStateFlow<List<Entry>>(emptyList())
    private val mutableCount = MutableStateFlow(0)
    internal val count = mutableCount.asStateFlow()
    private val busy = MutableStateFlow(false)
    internal val retrying = busy.asStateFlow()

    // A different server or account must never inherit files, even after a process death
    // between replacing credentials and retiring the previous session.
    private fun accountKey(credentials: ServerCredentials): String {
        val identity = "${credentials.serverURL}\u0000${credentials.username}"
        return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    internal fun reset(credentials: ServerCredentials? = null) {
        owner = credentials?.let(::accountKey)
        clear()
    }

    internal suspend fun restore(credentials: ServerCredentials) {
        val startedAt = ++revision
        val prefix = accountKey(credentials)
        val (files, saved) = withContext(io) {
            val files = directory.listFiles().orEmpty()
            files to files.mapNotNull { file ->
                val parts = file.nameWithoutExtension.split('_', limit = 4)
                val created = parts.getOrNull(1)?.toLongOrNull()
                val sequence = parts.getOrNull(2)?.toLongOrNull()
                // Legacy three-part files have no trustworthy destination. Ask before writing.
                if (parts[0] == prefix && created != null && sequence != null &&
                    file.extension == "wav" && file.isFile && file.length() > 0
                ) Entry(file, created, sequence, parts.getOrNull(3)) else null
            }.sortedBy { it.sequence }
        }
        if (revision != startedAt) return
        revision++
        owner = prefix
        val time = now()
        val keep = saved.filter { it.validAt(time) }.takeLast(LIMIT)
        val retained = keep.map { it.file }.toSet()
        files.forEach { if (it !in retained) it.delete() }
        publish(keep)
    }

    private fun publish(items: List<Entry>) {
        entries.value = items
        mutableCount.value = items.size
    }

    internal suspend fun enqueue(source: File, target: String): Boolean {
        currentCoroutineContext().ensureActive()
        val prefix = owner ?: return false
        if (target.isBlank()) return false
        val origin = originId(target)
        prune()
        val size = source.length()
        if (!source.isFile || size == 0L || (!directory.isDirectory && !directory.mkdirs())) return false
        if (moveIntoQueue(source, prefix, origin)) return true

        // Some head units mount cacheDir separately. Stage on the destination volume so
        // a crash during the copy cannot leave a partial WAV eligible for retry.
        val startedAt = revision
        return try {
            val staged = File.createTempFile("recording-", ".tmp", directory)
            try {
                withContext(io) {
                    java.nio.file.Files.newOutputStream(staged.toPath(), java.nio.file.StandardOpenOption.WRITE).use { out ->
                        source.inputStream().use { it.copyTo(out) }
                    }
                }
                currentCoroutineContext().ensureActive()
                if (revision != startedAt || staged.length() != size || !moveIntoQueue(staged, prefix, origin)) return false
                source.delete()
                true
            } finally {
                staged.delete()
            }
        } catch (_: IOException) {
            false
        }
    }

    private fun moveIntoQueue(source: File, prefix: String, origin: String): Boolean {
        val created = now()
        val sequence = (entries.value.lastOrNull()?.sequence ?: 0L) + 1
        val target = File(directory, "${prefix}_${created}_${sequence}_$origin.wav")
        if (!source.renameTo(target)) return false
        val next = entries.value + Entry(target, created, sequence, origin)
        next.dropLast(LIMIT).forEach { it.file.delete() }
        publish(next.takeLast(LIMIT))
        return true
    }

    internal class ClearRequest(val count: Int, val confirm: () -> Boolean)

    internal fun requestClear(): ClearRequest? {
        prune()
        val batch = entries.value
        if (batch.isEmpty() || busy.value) return null
        return ClearRequest(batch.size) {
            // Even a full queue can have replaced a recording while the dialog was up.
            if (busy.value || entries.value !== batch) false else {
                clear()
                true
            }
        }
    }

    internal fun clear() {
        revision++
        directory.listFiles()?.forEach { it.delete() }
        publish(emptyList())
    }

    internal fun prune() {
        val time = now()
        val expired = entries.value.filterNot { it.validAt(time) }
        if (expired.isNotEmpty()) {
            expired.forEach { it.file.delete() }
            publish(entries.value - expired.toSet())
        }
    }

    internal suspend fun watchExpiry() {
        entries.collectLatest { items ->
            val oldest = items.minOfOrNull { it.created } ?: return@collectLatest
            // A monotonic delay can finish before wall-clock expiry after a time correction.
            while (entries.value === items) {
                delay((TTL - (now() - oldest)).coerceIn(0L, TTL))
                prune()
            }
        }
    }

    /** Snapshot the confirmed batch. A later recording needs a separate tap. */
    internal suspend fun retry(
        store: WorkflowStore, target: String, generation: Long, language: String?,
        onBlankDiscarded: () -> Unit = {},
        confirmCurrent: suspend (String) -> Boolean = { false },
    ): Int? {
        if (busy.value || store.isDemo || store.isOffline || store.isAudioTranscribeUnsupported) return null
        busy.value = true
        try {
            prune()
            val origins = store.pendingDictationOrigins().associateBy(::originId)
            for (entry in entries.value) {
                if (entry !in entries.value) continue
                val bytes = withContext(io) { entry.file.readBytes() }
                prune()
                if (entry !in entries.value) continue
                if (store.dictationTarget(target, generation, target) == null) return R.string.car_voice_changed
                val result = store.transcribeDictationAudio(bytes, language = language, expectedGeneration = generation)
                currentCoroutineContext().ensureActive()
                prune()
                if (entry !in entries.value) continue
                val words = result.text.trim()
                if (words.isNotEmpty()) {
                    if (store.dictationTarget(target, generation, target) == null) return R.string.car_voice_changed
                    val origin = origins[entry.origin]
                    if (origin == null || !store.appendPendingDictation(origin, generation, words)) {
                        val confirmed = confirmCurrent(words)
                        currentCoroutineContext().ensureActive()
                        prune()
                        if (!confirmed || entry !in entries.value) continue
                        if (!store.appendDictation(target, generation, words)) return R.string.car_voice_changed
                    }
                }
                entry.file.delete()
                publish(entries.value - entry)
                if (words.isEmpty()) onBlankDiscarded()
            }
            return null
        } catch (e: HappyClawApiError.Unauthorized) {
            return R.string.login_expired
        } catch (e: HappyClawApiError.UnsupportedEndpoint) {
            return R.string.car_voice_server_unsupported
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            return R.string.car_voice_retry_failed
        } finally {
            busy.value = false
        }
    }
}
