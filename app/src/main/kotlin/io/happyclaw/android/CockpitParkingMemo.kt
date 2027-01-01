package io.happyclaw.android

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.happyclaw.kit.HappyClawJson
import io.happyclaw.kit.rethrowIfCancellation
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

private const val PARKING_KEY_ALIAS = "io.happyclaw.android.parking.v1"
private const val PARKING_NONCE_BYTES = 12

@Serializable
internal data class ParkingSpotMemo(
    val note: String,
    val updatedAtEpochMs: Long,
)

private fun parkingKeyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

private fun generateParkingKey(): SecretKey {
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    generator.init(
        KeyGenParameterSpec.Builder(
            PARKING_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
    )
    return generator.generateKey()
}

/**
 * Zero-GPS, account-isolated encrypted local parking spot memo store.
 * Ciphertext binds `(serverOrigin, accountId)` as AES-256-GCM AAD and never falls back to plaintext.
 */
internal class CockpitParkingMemoStore(
    private val directory: File,
    private val readKey: () -> SecretKey? = { parkingKeyStore().getKey(PARKING_KEY_ALIAS, null) as? SecretKey },
    private val createKey: () -> SecretKey = ::generateParkingKey,
    private val clock: () -> Long = System::currentTimeMillis,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()

    private fun accountDigest(serverOrigin: String, accountId: String): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in listOf(serverOrigin.trim(), accountId.trim())) {
            val bytes = part.toByteArray()
            digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
        return digest.digest()
    }

    private fun fileFor(digest: ByteArray): File =
        File(directory, "memo-" + digest.take(16).joinToString("") { "%02x".format(it) } + ".gcm")

    suspend fun read(serverOrigin: String, accountId: String): ParkingSpotMemo? = withContext(dispatcher) {
        if (accountId.isBlank()) return@withContext null
        mutex.withLock {
            val digest = accountDigest(serverOrigin, accountId)
            val file = fileFor(digest)
            if (!file.isFile) return@withLock null
            val secret = try {
                readKey()
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                null
            } ?: run {
                file.delete()
                return@withLock null
            }
            try {
                val raw = file.readBytes()
                if (raw.size <= PARKING_NONCE_BYTES + 16) {
                    file.delete()
                    return@withLock null
                }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, raw, 0, PARKING_NONCE_BYTES))
                cipher.updateAAD(digest)
                val plaintext = cipher.doFinal(raw, PARKING_NONCE_BYTES, raw.size - PARKING_NONCE_BYTES)
                HappyClawJson.decodeFromString<ParkingSpotMemo>(plaintext.decodeToString())
                    .takeIf { it.note.isNotBlank() }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                file.delete()
                null
            }
        }
    }

    suspend fun save(serverOrigin: String, accountId: String, rawNote: String): ParkingSpotMemo = withContext(dispatcher) {
        val cleaned = rawNote.trim().take(120)
        require(accountId.isNotBlank() && cleaned.isNotEmpty()) { "Parking note and accountId must not be blank" }
        mutex.withLock {
            val digest = accountDigest(serverOrigin, accountId)
            val secret = readKey() ?: createKey()
            val memo = ParkingSpotMemo(note = cleaned, updatedAtEpochMs = clock())
            val payload = HappyClawJson.encodeToString(memo).toByteArray()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secret)
            check(cipher.iv.size == PARKING_NONCE_BYTES)
            cipher.updateAAD(digest)
            val encrypted = ByteBuffer.allocate(PARKING_NONCE_BYTES + payload.size + 16)
                .put(cipher.iv)
                .put(cipher.doFinal(payload))
                .array()
            directory.mkdirs()
            val target = fileFor(digest)
            val temp = File.createTempFile("parking-", ".tmp", directory)
            try {
                temp.outputStream().use { out ->
                    out.write(encrypted)
                    out.fd.sync()
                }
                Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                temp.delete()
            }
            memo
        }
    }

    suspend fun clear(serverOrigin: String, accountId: String) = withContext(dispatcher) {
        if (accountId.isBlank()) return@withContext
        mutex.withLock {
            fileFor(accountDigest(serverOrigin, accountId)).delete()
        }
    }
}
