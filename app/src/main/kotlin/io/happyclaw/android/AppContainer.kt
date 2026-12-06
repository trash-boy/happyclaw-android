package io.happyclaw.android

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.kit.*
import java.io.File
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import okhttp3.Cache

private val Context.appearanceDataStore by preferencesDataStore("appearance")

class AppearanceStore(private val context: Context) {
    private val key = stringPreferencesKey("preferences")
    val preferences =
        context.appearanceDataStore.data.map { values ->
            values[key]?.let { HappyClawJson.decodeFromString<AppearancePreferences>(it) }
                ?: AppearancePreferences()
        }

    suspend fun save(value: AppearancePreferences) {
        context.appearanceDataStore.edit { it[key] = HappyClawJson.encodeToString(value) }
    }
}

class AppContainer(context: Context) {
    private val http =
        HappyClawApiClient.defaultClient
            .newBuilder()
            .cache(Cache(File(context.cacheDir, "http"), 120L * 1024 * 1024))
            .build()
    val credentials: CredentialStore = KeystoreCredentialStore(context.applicationContext)
    val appearance = AppearanceStore(context.applicationContext)

    fun api(credentials: ServerCredentials) =
        HappyClawApiClient(
            credentials.serverURL,
            credentials.sessionToken,
            client = http,
            enableResponseCache = true,
        )

    fun socket(credentials: ServerCredentials) =
        HappyClawWebSocketClient(credentials.serverURL, credentials.sessionToken, client = http)
}

class HappyClawApplication : Application() {
    val container: AppContainer by lazy { AppContainer(this) }
}
