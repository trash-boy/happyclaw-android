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

    @Test fun carDefaultAppearanceUsesComfortableTextSizeAndPreservesExplicitUserChoice() {
        val phoneDefaults = defaultAppearancePreferences(jituo = false)
        val carDefaults = defaultAppearancePreferences(jituo = true)
        assertEquals(HCTextSizeScale.standard, phoneDefaults.textSize)
        assertEquals(HCTextSizeScale.comfortable, carDefaults.textSize)

        assertEquals(HCTextSizeScale.comfortable, decodeAppearance(null, carDefaults).textSize)
        assertEquals(HCTextSizeScale.comfortable, decodeAppearance("{broken", carDefaults).textSize)
        assertEquals(HCTextSizeScale.comfortable, decodeAppearance("""{"textSize":null}""", carDefaults).textSize)

        val legacyColorOnly = decodeAppearance("""{"colorScheme":"paper"}""", carDefaults)
        assertEquals(HappyClawColorScheme.paper, legacyColorOnly.colorScheme)
        assertEquals(HCTextSizeScale.comfortable, legacyColorOnly.textSize)

        val savedStandard = HappyClawJson.encodeToString(AppearancePreferences(textSize = HCTextSizeScale.standard))
        assertEquals(HCTextSizeScale.standard, decodeAppearance(savedStandard, carDefaults).textSize)

        val savedLarge = HappyClawJson.encodeToString(AppearancePreferences(textSize = HCTextSizeScale.large))
        assertEquals(HCTextSizeScale.large, decodeAppearance(savedLarge, carDefaults).textSize)
    }
}
