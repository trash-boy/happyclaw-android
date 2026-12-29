package io.happyclaw.android

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import io.happyclaw.kit.ServerUrl
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test

class CleartextTrustTest {
    @Test fun dataStoreReopensWithOnlyTheApprovedOrigins() = runBlocking {
        val dir = Files.createTempDirectory("cleartext-trust").toFile()
        val file = dir.resolve("trust.preferences_pb")
        val origin = checkNotNull(ServerUrl.cleartextOrigin(ServerUrl.connection("http://NAS.local:80/a?code=test")))
        try {
            repeat(2) { pass ->
                val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
                try {
                    val data = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
                    val trust = DataStoreCleartextTrust(data)
                    if (pass == 0) {
                        assertFalse(trust.contains(origin))
                        coroutineScope {
                            launch { trust.remember(origin) }
                            launch { trust.remember("http://[::1]:3000") }
                        }
                    }
                    assertTrue(trust.contains("http://nas.local"))
                    assertFalse(trust.contains("http://nas.local:3000"))
                    assertFalse(trust.contains("http://other.local"))
                    assertEquals(setOf("http://nas.local", "http://[::1]:3000"), data.data.first().asMap().values.single())
                } finally { scope.coroutineContext.job.cancelAndJoin() }
            }
        } finally { dir.deleteRecursively() }
    }

    private fun brokenStore(failure: IOException) = object : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { throw failure }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = throw failure
    }

    @Test fun dataStoreReadFailureTreatsOriginAsUntrusted() = runBlocking {
        val broken = brokenStore(IOException("corrupt"))
        assertFalse(DataStoreCleartextTrust(broken).contains("http://nas.local"))
    }

    @Test fun cancelledDataStoreReadDoesNotRequestTrust() {
        val cancelled = CancellationException("cancelled read")
        val trust = DataStoreCleartextTrust(brokenStore(IOException("wrapped", cancelled)))
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            runBlocking { trust.contains("http://nas.local") }
        })
    }
}
