package io.happyclaw.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.happyclaw.kit.*
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

private const val ALIAS = "io.happyclaw.android.credentials.v1"

/**
 * Credentials are one authenticated AES-GCM record; only ciphertext and the IV leave the Keystore.
 */
class KeystoreCredentialStore(context: Context) : CredentialStore {
    private val preferences =
        context.getSharedPreferences("happyclaw_credentials", Context.MODE_PRIVATE)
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
                val bytes = encryptCredentialRecord(credentials, { key() }, ::deleteKey)
                check(
                    preferences
                        .edit()
                        .putString("record", Base64.encodeToString(bytes, Base64.NO_WRAP))
                        .commit()
                ) {
                    "Credential write failed"
                }
            }
        }
    }

    override suspend fun clear() {
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                check(preferences.edit().clear().commit()) { "Credential removal failed" }
            }
        }
    }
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
