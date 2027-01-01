package io.happyclaw.android

import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.CarDestination
import io.happyclaw.kit.*
import java.nio.file.Files
import javax.crypto.KeyGenerator
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CockpitParkingAndNavigationTest {
    @Test fun encryptedParkingMemoIsolatesAccountsNeverWritesPlaintextAndClearsCleanly() = runTest {
        val dir = Files.createTempDirectory("parking-memo-test").toFile()
        try {
            val secret = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            var now = 1_700_000_000_000L
            val store = CockpitParkingMemoStore(
                directory = dir,
                readKey = { secret },
                createKey = { secret },
                clock = { now },
            )
            val saved = store.save("https://a.example", "user-1", "  B2 层 C08 柱旁  ")
            assertEquals("B2 层 C08 柱旁", saved.note)
            assertEquals(now, saved.updatedAtEpochMs)

            // Ciphertext on disk must never contain plaintext note bytes.
            val files = dir.listFiles().orEmpty().filter { it.isFile }
            assertEquals(1, files.size)
            assertFalse(files.single().readBytes().decodeToString().contains("C08"))

            assertEquals(saved, store.read("https://a.example", "user-1"))
            assertNull(store.read("https://a.example", "user-2"))
            assertNull(store.read("https://b.example", "user-1"))

            // Copying account-1 ciphertext onto account-2 slot must fail GCM AAD authentication.
            now += 5_000
            store.save("https://a.example", "user-2", "B3 层 A01")
            val allFiles = dir.listFiles().orEmpty().sortedBy { it.lastModified() }
            assertEquals(2, allFiles.size)
            allFiles[0].copyTo(allFiles[1], overwrite = true)
            assertNull(store.read("https://a.example", "user-2"))

            store.clear("https://a.example", "user-1")
            assertNull(store.read("https://a.example", "user-1"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun realAccountWithoutConnectorNeverReceivesDemoTelemetry() = runTest {
        var unsupportedServiceCalls = 0
        val fakeService = object : AppService by CarDictationTest.DictationFakeService() {
            override suspend fun cockpitSnapshot(): CockpitSnapshot {
                unsupportedServiceCalls++
                throw HappyClawApiError.UnsupportedEndpoint(ServerCapability.cockpitSnapshot)
            }
        }
        val appStore = AppStore(
            credentials = MemoryCredentials(),
            appearanceRepository = MemoryAppearance(),
            serviceFactory = { _, _ -> fakeService },
            snapshots = MemorySnapshots(),
            scope = backgroundScope,
            autoRestore = false,
        )
        appStore.signIn("https://car.example", "driver", "password").join()
        appStore.platforms.cockpitSnapshot()?.join()
        advanceUntilIdle()

        assertEquals(1, unsupportedServiceCalls)
        assertFalse(appStore.state.value.isDemo)
        assertNull(appStore.state.value.platform.cockpitSnapshot)
        assertTrue(ServerCapability.cockpitSnapshot in appStore.state.value.workflow.unsupported)
        appStore.close()
    }

    @Test fun evaPromptAndFallbackTriggerWhenContainerMapFails() {
        val dest = CarDestination("虹桥火车站 P9", "31.19,121.32")
        assertEquals("Hi EVA，导航去 虹桥火车站 P9", evaNavigationPhrase(dest))
        assertFalse(hasGeoMapReceiver(null, dest))

        var evaOpened = false
        val copied = mutableListOf<String>()
        launchCarNavigation(
            destination = dest,
            launch = { throw IllegalStateException("No geo activity in sandbox") },
            copy = { copied += it },
            showToast = {},
            onMapUnavailable = { evaOpened = true },
        )
        assertTrue(evaOpened)
        assertEquals(listOf("31.19,121.32"), copied)
    }
}
