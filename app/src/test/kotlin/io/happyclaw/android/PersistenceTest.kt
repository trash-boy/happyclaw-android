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

    @Test fun missingOrUnreadableAppearanceStartsDarkOnlyInTheCar() {
        val car = defaultAppearance(carMode = true)
        val phone = defaultAppearance(carMode = false)
        assertEquals(AppearancePreferences(appearanceMode = HappyClawAppearanceMode.dark), car)
        assertEquals(AppearancePreferences(), phone)
        for (raw in listOf(null, "", "null", "{broken", "[]")) {
            assertEquals(car, decodeAppearance(raw, car))
            assertEquals(phone, decodeAppearance(raw, phone))
        }
    }

    @Test fun savedModesIncludingSystemAndLegacyPreferencesOverrideCarDefault() {
        val car = defaultAppearance(carMode = true)
        for (mode in HappyClawAppearanceMode.entries) {
            val saved = AppearancePreferences(appearanceMode = mode, colorScheme = HappyClawColorScheme.iris,
                separateLightDarkThemes = true, darkColorScheme = HappyClawColorScheme.midnight, codeFontSize = 17.0)
            assertEquals(saved, decodeAppearance(HappyClawJson.encodeToString(saved), car))
        }
        val legacy = decodeAppearance("""{"useAnthropicSerif":true}""", car)
        assertEquals(HappyClawAppearanceMode.system, legacy.appearanceMode)
        assertEquals(HCFontFamily.serif, legacy.fontFamily)
    }

    @Test fun appearanceDecodingUsesDefaultsForCorruptionAndLegacySerif() {
        assertEquals(AppearancePreferences(), decodeAppearance("{broken"))
        assertEquals(AppearancePreferences(), decodeAppearance(null))
        assertEquals(HCFontFamily.serif, decodeAppearance("""{"useAnthropicSerif":true}""").fontFamily)
        assertEquals(24.0, decodeAppearance("""{"codeFontSize":100}""").codeFontSize, 0.0)
    }
}
