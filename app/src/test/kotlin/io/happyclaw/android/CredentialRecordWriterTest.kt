package io.happyclaw.android

import io.happyclaw.kit.HappyClawJson
import io.happyclaw.kit.ServerCredentials
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.util.concurrent.CancellationException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class CredentialRecordWriterTest {
    private val credentials = ServerCredentials("https://claw.example", "alice", "secret")
    private val validKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test fun healthyKeyIsUsedOnceWithoutDeletion() {
        var lookups = 0
        val record = encryptCredentialRecord(credentials, { lookups++; validKey }, { error("unexpected deletion") })

        assertEquals(1, lookups)
        assertEquals(credentials, decrypt(record, validKey))
    }

    @Test fun invalidKeyAtCipherInitIsReplacedAndNewRecordCanBeRead() {
        // An invalid AES key length makes the JVM cipher reject the key at init.
        var key: SecretKey? = SecretKeySpec(ByteArray(15), "AES")
        val events = mutableListOf<String>()
        val record = encryptCredentialRecord(
            credentials,
            getOrCreateKey = {
                events += "lookup"
                key ?: validKey.also {
                    events += "generate"
                    key = it
                }
            },
            deleteKey = {
                events += "delete"
                key = null
            },
        )

        assertEquals(listOf("lookup", "delete", "lookup", "generate"), events)
        assertEquals(credentials, decrypt(record, validKey))
    }

    @Test fun failedKeyLookupAlsoRecovers() {
        var deleted = false
        val record = encryptCredentialRecord(
            credentials,
            getOrCreateKey = { if (deleted) validKey else throw KeyStoreException("stale alias") },
            deleteKey = { deleted = true },
        )

        assertEquals(credentials, decrypt(record, validKey))
    }

    @Test fun secondSecurityFailureEscapesWithoutAnotherDeletion() {
        var lookups = 0
        var deletions = 0
        val retryFailure = InvalidKeyException("replacement rejected")
        val thrown = assertThrows(InvalidKeyException::class.java) {
            encryptCredentialRecord(
                credentials,
                getOrCreateKey = {
                    if (++lookups == 1) throw GeneralSecurityException("invalidated")
                    throw retryFailure
                },
                deleteKey = { deletions++ },
            )
        }

        assertSame(retryFailure, thrown)
        assertEquals(2, lookups)
        assertEquals(1, deletions)
    }

    @Test fun failedDeletionStopsRecovery() {
        var lookups = 0
        val failure = KeyStoreException("deletion failed")
        val thrown = assertThrows(KeyStoreException::class.java) {
            encryptCredentialRecord(
                credentials,
                getOrCreateKey = { lookups++; throw InvalidKeyException() },
                deleteKey = { throw failure },
            )
        }

        assertSame(failure, thrown)
        assertEquals(1, lookups)
    }

    @Test fun cancellationAndUnrelatedFailuresDoNotDeleteOrRetry() {
        for (failure in listOf(CancellationException(), IllegalStateException())) {
            var lookups = 0
            val thrown = assertThrows(IllegalStateException::class.java) {
                encryptCredentialRecord(
                    credentials,
                    getOrCreateKey = { lookups++; throw failure },
                    deleteKey = { error("unexpected deletion") },
                )
            }
            assertSame(failure, thrown)
            assertEquals(1, lookups)
        }
    }

    private fun decrypt(record: ByteArray, key: SecretKey): ServerCredentials {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, record.copyOfRange(0, 12)))
        cipher.updateAAD("io.happyclaw.android.credentials.v1".toByteArray())
        return HappyClawJson.decodeFromString<ServerCredentials>(
            cipher.doFinal(record.copyOfRange(12, record.size)).decodeToString()
        )
    }
}
