package io.happyclaw.android

import io.happyclaw.domain.*
import io.happyclaw.kit.*
import java.nio.file.Files
import java.security.InvalidKeyException
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class PersistenceTest {
    private val credentials = ServerCredentials("https://claw.example", "alice", "secret")

    @Test fun credentialReaderReturnsDecodedCredentials() {
        var cleared = false
        val actual = readCredentialRecord({ "ciphertext" }, { HappyClawJson.encodeToString(credentials) }, { cleared = true })
        assertEquals(credentials, actual)
        assertFalse(cleared)
    }

    @Test fun absentCredentialDoesNotDecryptOrClear() {
        assertNull(readCredentialRecord({ null }, { error("must not decrypt") }, { error("must not clear") }))
    }

    @Test fun badTagKeyInvalidationMissingKeyAndInvalidRecordAreCleared() {
        for (error in listOf(AEADBadTagException(), InvalidKeyException("invalidated"), IllegalStateException("missing key"), IllegalArgumentException("bad record"))) {
            var cleared = false
            assertNull(readCredentialRecord({ "record" }, { throw error }, { cleared = true }))
            assertTrue(cleared)
        }
    }

    @Test fun malformedCredentialJsonIsCleared() {
        for (json in listOf("{broken", "{}", "null", "[]")) {
            var cleared = false
            assertNull(readCredentialRecord({ "record" }, { json }, { cleared = true }))
            assertTrue(cleared)
        }
    }

    @Test fun wrongPreferenceRecordTypeIsCleared() {
        var cleared = false
        assertNull(readCredentialRecord({ throw ClassCastException() }, { it }, { cleared = true }))
        assertTrue(cleared)
    }

    @Test fun signOutMarkerSurvivesRestartAndFailedLoginUntilNewCredentialsCommit() {
        val directory = Files.createTempDirectory("hc-logout").toFile()
        try {
            val marker = SignedOutMarker(directory)
            assertFalse(marker.blocksRestore())
            repeat(2) {
                marker.save(ServerCredentials("", "", "")) { error("must not use the encrypted store") }
            }
            assertEquals(0L, directory.listFiles()!!.single().length())
            val restarted = SignedOutMarker(directory)
            assertTrue(restarted.blocksRestore())
            assertThrows(IllegalStateException::class.java) { restarted.save(credentials) { false } }
            assertThrows(InvalidKeyException::class.java) { restarted.save(credentials) { throw InvalidKeyException() } }
            assertTrue(SignedOutMarker(directory).blocksRestore())
            restarted.save(credentials) {
                assertTrue(restarted.blocksRestore())
                true
            }
            assertFalse(SignedOutMarker(directory).blocksRestore())
        } finally { directory.deleteRecursively() }
    }

    @Test fun snapshotRoundTripScopesByAccountAndServerButNotToken() = runBlocking {
        val directory = Files.createTempDirectory("hc-snapshot").toFile()
        try {
            val disk = DiskStateSnapshotStore(directory)
            val snapshot = StateSnapshot(workspaces = HappyClawFixtures.workspaces, agents = HappyClawFixtures.agentProfiles,
                automations = HappyClawFixtures.automations)
            disk.save(credentials, snapshot)
            assertEquals(snapshot, disk.read(credentials.copy(sessionToken = "new-token")))
            assertNull(disk.read(credentials.copy(username = "bob")))
            assertNull(disk.read(credentials.copy(serverURL = "https://other.example")))
            assertFalse(directory.listFiles()!!.single().readText().contains("secret"))
            disk.clear(credentials)
            assertNull(disk.read(credentials))
        } finally { directory.deleteRecursively() }
    }

    @Test fun missingSnapshotIsAlreadyClearButDeletionErrorsAreReported() = runBlocking {
        val directory = Files.createTempDirectory("hc-snapshot").toFile()
        try {
            val disk = DiskStateSnapshotStore(directory)
            disk.clear(credentials)
            disk.save(credentials, StateSnapshot())
            val target = directory.listFiles()!!.single()
            val partial = directory.resolve("${target.name}.tmp")
            Files.move(target.toPath(), partial.toPath())
            disk.clear(credentials)
            assertFalse(partial.exists())

            Files.createDirectory(target.toPath())
            target.resolve("child").writeText("occupied")
            partial.writeText("interrupted")
            val failure = runCatching { disk.clear(credentials) }.exceptionOrNull()
            assertTrue(failure is java.io.IOException)
            assertFalse(partial.exists())
        } finally { directory.deleteRecursively() }
    }

    @Test fun corruptSnapshotIsDisposable() = runBlocking {
        val directory = Files.createTempDirectory("hc-snapshot").toFile()
        try {
            val disk = DiskStateSnapshotStore(directory)
            disk.save(credentials, StateSnapshot())
            directory.listFiles()!!.single().writeText("{broken")
            assertNull(disk.read(credentials))
            assertTrue(directory.listFiles()!!.isEmpty())
        } finally { directory.deleteRecursively() }
    }

    @Test fun appearanceDecodingUsesDefaultsForCorruptionAndLegacySerif() {
        assertEquals(AppearancePreferences(), decodeAppearance("{broken"))
        assertEquals(AppearancePreferences(), decodeAppearance(null))
        assertEquals(HCFontFamily.serif, decodeAppearance("""{"useAnthropicSerif":true}""").fontFamily)
        assertEquals(24.0, decodeAppearance("""{"codeFontSize":100}""").codeFontSize, 0.0)
    }
}
