package io.happyclaw.android

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class LoginMethodRepositoryTest {
    @Test fun dataStorePersistsOnlyMethodIdsAndSeparatesAppsAndAccounts() = runBlocking {
        val directory = Files.createTempDirectory("hc-login-methods").toFile()
        val file = directory.resolve("methods.preferences_pb")
        var scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            var dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
            var repository = DataStoreLoginMethodRepository(dataStore)
            assertNull(repository.lastMethod("server/alice", "a"))
            repository.saveMethod("server/alice", "a", "sms")
            repository.saveMethod("server/alice", "b", "cookie")
            repository.saveMethod("server/bob", "a", "qrcode")
            scope.coroutineContext.job.cancelAndJoin()
            scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
            repository = DataStoreLoginMethodRepository(dataStore)
            assertEquals("sms", repository.lastMethod("server/alice", "a"))
            assertEquals("cookie", repository.lastMethod("server/alice", "b"))
            assertEquals("qrcode", repository.lastMethod("server/bob", "a"))
            assertNull(repository.lastMethod("other-server/alice", "a"))
            assertEquals(setOf("sms", "cookie", "qrcode"), dataStore.data.first().asMap().values.toSet())
        } finally { scope.coroutineContext.job.cancelAndJoin(); directory.deleteRecursively() }
    }
}
