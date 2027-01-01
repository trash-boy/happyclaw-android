package io.happyclaw.android

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.happyclaw.kit.HappyClawApiClient
import io.happyclaw.kit.rethrowIfCancellation
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val ALIAS = "io.happyclaw.android.speech.v1"
private const val HEADER = 8 + 12 // authenticated creation time and provider-generated GCM nonce
private const val TAG = 16
private const val MAX_AUDIO = HappyClawApiClient.MAX_SPEECH_BYTES
private const val TTL = 24 * 60 * 60 * 1000L
private val RECORD_SIZE = (HEADER + TAG + 1L)..(HEADER + TAG + MAX_AUDIO.toLong())

private fun speechStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

private fun createSpeechKey(): SecretKey {
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    generator.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256).build())
    return generator.generateKey()
}

internal data class SpeechCacheKey(
    val serverOrigin: String, val accountId: String, val workspaceScope: String,
    val normalizedSentence: String, val voice: String, val formatVersion: Int = 1, val model: String? = null,
) {
    fun digest(): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        // Length prefixes prevent ambiguous field boundaries, even for user-controlled text.
        for (field in listOf(serverOrigin, accountId, workspaceScope, normalizedSentence, voice, formatVersion.toString(), model.orEmpty())) {
            val bytes = field.toByteArray()
            hash.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            hash.update(bytes)
        }
        return hash.digest()
    }
}

/** Only ciphertext lives in this private directory. Loading never holds the disk lock across HTTP. */
class EncryptedSpeechDiskCache internal constructor(
    private val directory: File,
    private val key: () -> SecretKey? = { speechStore().getKey(ALIAS, null) as? SecretKey },
    private val createKey: () -> SecretKey = ::createSpeechKey,
    private val discardKey: () -> Unit = { speechStore().deleteEntry(ALIAS) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxBytes: Long = 64L * 1024 * 1024,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lock = Mutex()
    private val generation = AtomicLong()
    private var cleared = 0L

    /** Retire in-flight loads immediately. The next disk operation also waits for the purge. */
    fun invalidate(scope: CoroutineScope): Job {
        generation.incrementAndGet()
        return scope.launch(dispatcher) { lock.withLock { purgeIfNeeded() } }
    }

    private fun purgeIfNeeded() {
        val requested = generation.get()
        if (cleared != requested && directory.deleteRecursively()) cleared = requested
    }

    internal suspend fun getOrLoad(entry: SpeechCacheKey, load: suspend () -> ByteArray): ByteArray {
        val epoch = generation.get()
        val digest = entry.digest()
        val file = File(directory, digest.joinToString("") { "%02x".format(it) } + ".gcm")
        suspend fun checkCurrent() {
            currentCoroutineContext().ensureActive()
            if (generation.get() != epoch) throw CancellationException("Retired speech request")
        }
        suspend fun disk(write: ByteArray?): ByteArray? = withContext(dispatcher) {
            lock.withLock {
                checkCurrent()
                try {
                    purgeIfNeeded()
                    if (cleared != epoch) return@withLock null
                    if (write != null && write.size + HEADER + TAG > maxBytes) return@withLock null
                    // Check the alias even on a miss. Never mix records from two keys, even if
                    // the alias disappeared while HTTP was in flight or cleanup failed.
                    val secret = key() ?: run {
                        if (!directory.deleteRecursively() || write == null) return@withLock null
                        createKey()
                    }
                    val now = clock()
                    prune(now)
                    if (write == null) return@withLock if (file.isFile) decrypt(file, digest, now, secret) else null
                    val encrypted = encrypt(write, digest, now, secret)
                    directory.mkdirs()
                    val temp = File.createTempFile("speech-", ".tmp", directory)
                    try {
                        temp.outputStream().use { it.write(encrypted); it.fd.sync() }
                        checkCurrent()
                        Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                        file.setLastModified(now)
                        prune(now, file)
                    } finally { temp.delete() }
                } catch (error: IOException) {
                    // Storage may be full or evicted while in use. Never retry with unencrypted audio.
                    file.delete()
                } catch (error: Exception) {
                    error.rethrowIfCancellation()
                    // A missing, replaced or invalidated Keystore key makes every entry suspect.
                    directory.deleteRecursively()
                    try { discardKey() } catch (failure: Exception) { failure.rethrowIfCancellation() }
                }
                null
            }
        }
        val hit = disk(null)
        checkCurrent()
        if (hit != null) return hit
        val audio = load()
        checkCurrent()
        require(audio.size in 1..MAX_AUDIO)
        disk(audio)
        checkCurrent()
        return audio
    }

    private fun encrypt(audio: ByteArray, digest: ByteArray, now: Long, secret: SecretKey): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret)
        check(cipher.iv.size == 12)
        val buffer = ByteBuffer.allocate(HEADER + audio.size + TAG).putLong(now).put(cipher.iv)
        cipher.updateAAD(digest)
        cipher.updateAAD(buffer.array(), 0, HEADER)
        return buffer.put(cipher.doFinal(audio)).array()
    }

    private fun fresh(created: Long, now: Long) = created in 0..now && now - created < TTL

    private fun decrypt(file: File, digest: ByteArray, now: Long, secret: SecretKey): ByteArray? {
        // Pruning is best effort. Validate the actual record even if enumeration or deletion failed.
        if (file.length() !in RECORD_SIZE) return null
        val bytes = file.readBytes()
        if (bytes.size.toLong() !in RECORD_SIZE || !fresh(ByteBuffer.wrap(bytes).long, now)) return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, bytes, 8, 12))
        cipher.updateAAD(digest)
        cipher.updateAAD(bytes, 0, HEADER)
        val audio = cipher.doFinal(bytes, HEADER, bytes.size - HEADER)
        file.setLastModified(now)
        return audio
    }

    private fun prune(now: Long, newest: File? = null) {
        val files = directory.listFiles() ?: return
        var size = 0L
        val live = files.filter { file ->
            val valid = file.extension == "gcm" && file.length() in RECORD_SIZE &&
                try { DataInputStream(file.inputStream()).use { fresh(it.readLong(), now) } }
                catch (_: IOException) { false }
            if (valid) size += file.length() else file.delete()
            valid
        }
        if (size <= maxBytes) return
        for (file in live.sortedBy { if (it == newest) Long.MAX_VALUE else it.lastModified() }) {
            if (size <= maxBytes) break
            val length = file.length()
            if (file.delete()) size -= length
        }
    }
}
