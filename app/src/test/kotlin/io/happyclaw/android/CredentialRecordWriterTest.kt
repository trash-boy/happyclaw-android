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

    @Test fun clearDeletesKeyBeforeRemovingRecord() {
        val events = mutableListOf<String>()
        clearCredentialRecord({ events += "delete" }, { events += "remove"; true })
        assertEquals(listOf("delete", "remove"), events)
    }

    @Test fun failedCommitLeavesCiphertextUnreadableEvenAfterKeyRecreation() {
        var key: SecretKey? = validKey
        val record = encryptCredentialRecord(credentials, { checkNotNull(key) }, { error("unexpected deletion") })
        assertThrows(IllegalStateException::class.java) {
            clearCredentialRecord({ key = null }, { false })
        }
        assertEquals(null, key)
        val replacement = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        assertThrows(GeneralSecurityException::class.java) { decrypt(record, replacement) }
    }

    @Test fun throwingRemovalStillInvalidatesKeyAndReportsError() {
        var deletions = 0
        val failure = IllegalStateException("preferences unavailable")
        val thrown = assertThrows(IllegalStateException::class.java) {
            clearCredentialRecord({ deletions++ }, { throw failure })
        }
        assertSame(failure, thrown)
        assertEquals(1, deletions)
    }

    @Test fun failedKeyDeletionStillRemovesRecordAndReportsError() {
        var removals = 0
        val failure = KeyStoreException("key unavailable")
        val thrown = assertThrows(KeyStoreException::class.java) {
            clearCredentialRecord({ throw failure }, { removals++; true })
        }
        assertSame(failure, thrown)
        assertEquals(1, removals)
    }

    @Test fun onlyFailureOfBothKeyAndRecordRemovalLeavesInvalidationUnconfirmed() {
        val failedKey = { throw KeyStoreException("unavailable") }
        val keyDeleted = clearCredentialRecordConfirmed({}, { false })
        assertEquals(true, keyDeleted.invalidated)
        assertEquals(IllegalStateException::class.java, keyDeleted.failure?.javaClass)
        val recordRemoved = clearCredentialRecordConfirmed(failedKey, { true })
        assertEquals(true, recordRemoved.invalidated)
        assertEquals(KeyStoreException::class.java, recordRemoved.failure?.javaClass)
        val neither = clearCredentialRecordConfirmed(failedKey, { false })
        assertEquals(false, neither.invalidated)
        assertEquals(IllegalStateException::class.java, neither.failure?.javaClass)
    }

    @Test fun failedCommitCannotMaskKeyDeletionCancellation() {
        val cancellation = CancellationException("key deletion cancelled")
        var removals = 0
        val thrown = assertThrows(CancellationException::class.java) {
            clearCredentialRecord({ throw cancellation }, { removals++; false })
        }
        assertSame(cancellation, thrown)
        assertEquals(1, removals)
        assertEquals(IllegalStateException::class.java, thrown.suppressed.single().javaClass)
    }

    @Test fun removalCancellationPreservesConcurrentKeyFailure() {
        val failure = KeyStoreException("key unavailable")
        val cancellation = CancellationException("removal cancelled")
        val thrown = assertThrows(CancellationException::class.java) {
            clearCredentialRecord({ throw failure }, { throw cancellation })
        }
        assertSame(cancellation, thrown)
        assertSame(failure, thrown.suppressed.single())
    }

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
