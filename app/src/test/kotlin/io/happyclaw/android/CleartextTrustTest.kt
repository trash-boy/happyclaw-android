package io.happyclaw.android

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.happyclaw.kit.ServerUrl
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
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
}
