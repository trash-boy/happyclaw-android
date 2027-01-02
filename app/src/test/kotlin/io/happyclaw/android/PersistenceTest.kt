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

    @Test fun buildDefaultAppliesOnlyToMissingOrInvalidModesAndPreservesOtherPreferences() {
        for (car in listOf(false, true)) {
            val expected = if (car) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.system
            for (raw in listOf(null, "{broken", "{}", "null", """{"appearanceMode":null}""", """{"appearanceMode":"old"}""")) {
                assertEquals(AppearancePreferences(appearanceMode = expected), decodeAppearance(raw, car))
            }
            val legacy = decodeAppearance("""{"carAutoNight":true,"useAnthropicSerif":true}""", car)
            assertEquals(expected, legacy.appearanceMode)
            assertTrue(legacy.carAutoNight)
            assertEquals(HCFontFamily.serif, legacy.fontFamily)
        }
        assertEquals(defaultAppearance(BuildConfig.JITUO), decodeAppearance(null))
    }

    @Test fun savedModesIncludingSystemSurviveCarAndStandardRestartsWithAutoNight() {
        val noon = java.time.Clock.fixed(java.time.Instant.parse("2026-12-01T12:00:00Z"), java.time.ZoneOffset.UTC)
        val night = java.time.Clock.offset(noon, java.time.Duration.ofHours(8))
        for (mode in HappyClawAppearanceMode.entries) {
            val saved = AppearancePreferences(appearanceMode = mode, carAutoNight = true, textSize = HCTextSizeScale.large)
            val raw = HappyClawJson.encodeToString(saved)
            assertEquals(saved, decodeAppearance(raw, jituo = false))
            val car = decodeAppearance(raw, jituo = true)
            assertEquals(saved, car)
            assertEquals(mode == HappyClawAppearanceMode.dark, car.resolveDark(false, true, noon))
            assertEquals(mode != HappyClawAppearanceMode.light, car.resolveDark(true, true, noon))
            assertTrue(car.resolveDark(false, true, night))
            assertEquals(mode == HappyClawAppearanceMode.dark, car.resolveDark(false, false, night))
        }
    }

    @Test fun appearanceDecodingUsesDefaultsForCorruptionAndLegacySerif() {
        assertEquals(AppearancePreferences(), decodeAppearance("{broken", jituo = false))
        assertEquals(AppearancePreferences(), decodeAppearance(null, jituo = false))
        assertEquals(HCFontFamily.serif, decodeAppearance("""{"useAnthropicSerif":true}""").fontFamily)
        assertEquals(24.0, decodeAppearance("""{"codeFontSize":100}""").codeFontSize, 0.0)
    }
}
