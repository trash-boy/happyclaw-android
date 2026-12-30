package io.happyclaw.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.happyclaw.kit.*
import java.io.File
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

private const val ALIAS = "io.happyclaw.android.credentials.v1"

internal data class CredentialClearResult(
    val invalidated: Boolean,
    val failure: Exception? = null,
)

internal interface ConfirmingCredentialStore : CredentialStore {
    suspend fun clearConfirmed(): CredentialClearResult
}

/**
 * Credentials are one authenticated AES-GCM record; only ciphertext and the IV leave the Keystore.
 */
internal class KeystoreCredentialStore(context: Context) : ConfirmingCredentialStore {
    private val preferences =
        context.getSharedPreferences("happyclaw_credentials", Context.MODE_PRIVATE)
    private val signedOut by lazy { SignedOutMarker(context.noBackupFilesDir) }
    private val lock = Any()

    private fun key(create: Boolean = true): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let {
            return it
        }
        check(create) { "Credential key missing" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply {
                init(
                    KeyGenParameterSpec.Builder(
                            ALIAS,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                        )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build()
                )
            }
            .generateKey()
    }

    private fun deleteKey() {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS)
    }

    override suspend fun read(): ServerCredentials? =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                if (signedOut.blocksRestore()) return@synchronized null
                readCredentialRecord(
                    readRecord = { preferences.getString("record", null) },
                    decrypt = { record ->
                        val bytes = Base64.decode(record, Base64.NO_WRAP)
                        require(bytes.size >= 28) { "Invalid credential record" }
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, key(create = false),
                            GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
                        cipher.updateAAD(ALIAS.toByteArray())
                        cipher.doFinal(bytes.copyOfRange(12, bytes.size)).decodeToString()
                    },
                    clearRecord = {
                        preferences.edit().remove("record").commit()
                        // An invalidated key must not poison the next successful login write.
                        runCatching { deleteKey() }
                        Unit
                    },
                )
            }
        }

    override suspend fun save(credentials: ServerCredentials) {
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                signedOut.save(credentials) {
                    val bytes = encryptCredentialRecord(credentials, { key() }, ::deleteKey)
                    preferences.edit()
                        .putString("record", Base64.encodeToString(bytes, Base64.NO_WRAP))
                        .commit()
                }
            }
        }
    }

    override suspend fun clear() {
        clearConfirmed().failure?.let { throw it }
    }

    override suspend fun clearConfirmed(): CredentialClearResult =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                clearCredentialRecordConfirmed(::deleteKey) { preferences.edit().clear().commit() }
            }
        }
}

/** Empty write-ahead flag, independent of the credential record and its signed-out fallback. */
class SessionClearMarker(directory: File, private val io: CoroutineDispatcher = Dispatchers.IO) {
    private val file = File(directory, "session-clear-pending")

    suspend fun isPending(): Boolean = withContext(io) { !Files.notExists(file.toPath()) }

    suspend fun begin() = withContext(io) {
        file.createNewFile()
        check(Files.exists(file.toPath())) { "Could not confirm pending sign-out" }
    }

    suspend fun finish() = withContext(io) {
        Files.deleteIfExists(file.toPath())
        Unit
    }
}

/** The fallback must work even when neither the Keystore nor SharedPreferences is writable. */
internal class SignedOutMarker(directory: File) {
    private val marker = File(directory, "credentials-signed-out")

    // Unknown file status must not grant access to a possibly retired account.
    fun blocksRestore(): Boolean = !Files.notExists(marker.toPath())

    // Writing must positively confirm the marker file exists on disk.
    fun isConfirmed(): Boolean = Files.exists(marker.toPath())

    fun save(credentials: ServerCredentials, commitRecord: () -> Boolean) {
        if (credentials.sessionToken.isBlank()) {
            marker.createNewFile()
            check(isConfirmed()) { "Sign-out marker creation failed" }
            return
        }
        check(commitRecord()) { "Credential write failed" }
        Files.deleteIfExists(marker.toPath())
    }
}

/** Invalidate the ciphertext first and report whether either key or record removal confirmed invalidation. */
internal fun clearCredentialRecordConfirmed(
    deleteKey: () -> Unit,
    removeRecord: () -> Boolean,
): CredentialClearResult {
    // Defer any key error until removal has run. A failed commit must never mask cancellation.
    val keyFailure = try {
        deleteKey()
        null
    } catch (e: Exception) { e }
    val removalFailure = try {
        check(removeRecord()) { "Credential removal failed" }
        null
    } catch (e: Exception) { e }
    val failure = when {
        removalFailure == null -> keyFailure
        keyFailure == null || keyFailure === removalFailure -> removalFailure
        keyFailure is CancellationException -> {
            keyFailure.addSuppressed(removalFailure)
            keyFailure
        }
        else -> {
            removalFailure.addSuppressed(keyFailure)
            removalFailure
        }
    }
    return CredentialClearResult(
        invalidated = keyFailure == null || removalFailure == null,
        failure = failure,
    )
}

/** Invalidate the ciphertext first, even if SharedPreferences cannot persist its removal. */
internal fun clearCredentialRecord(deleteKey: () -> Unit, removeRecord: () -> Boolean) {
    clearCredentialRecordConfirmed(deleteKey, removeRecord).failure?.let { throw it }
}

internal fun encryptCredentialRecord(
    credentials: ServerCredentials,
    getOrCreateKey: () -> SecretKey,
    deleteKey: () -> Unit,
): ByteArray {
    val plaintext = HappyClawJson.encodeToString(credentials).toByteArray()

    fun encrypt(): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        cipher.updateAAD(ALIAS.toByteArray())
        return cipher.iv + cipher.doFinal(plaintext)
    }

    return try {
        encrypt()
    } catch (_: GeneralSecurityException) {
        // A stale alias can survive logout with no record for read() to check.
        deleteKey()
        encrypt()
    }
}
