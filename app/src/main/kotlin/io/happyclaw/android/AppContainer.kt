package io.happyclaw.android

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.HappyClawAppearanceMode
import io.happyclaw.kit.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString

private val Context.appearanceDataStore by preferencesDataStore("appearance")

class AppearanceStore(private val context: Context) : AppearanceRepository {
    private val key = stringPreferencesKey("preferences")
    override val initialPreferences = defaultAppearance(carMode = BuildConfig.JITUO)
    override val preferences = context.appearanceDataStore.data
        .catch { if (it is IOException) emit(androidx.datastore.preferences.core.emptyPreferences()) else throw it }
        .map { values -> decodeAppearance(values[key], initialPreferences) }

    override suspend fun save(value: AppearancePreferences) {
        context.appearanceDataStore.edit { it[key] = HappyClawJson.encodeToString(value) }
    }
}

// Some head units never update Android's night flag. Use the same fallback before and after disk I/O.
internal fun defaultAppearance(carMode: Boolean) = AppearancePreferences(
    appearanceMode = if (carMode) HappyClawAppearanceMode.dark else HappyClawAppearanceMode.system,
)

internal fun decodeAppearance(raw: String?, fallback: AppearancePreferences = AppearancePreferences()): AppearancePreferences =
    raw?.let { runCatching { HappyClawJson.decodeFromString<AppearancePreferences>(it) }.getOrNull() }
        ?: fallback

class AppContainer(context: Context) {
    // Authenticated snapshots are account-scoped above. Avoid a shared HTTP disk cache across logins.
    private val http = HappyClawApiClient.defaultClient
    val credentials: CredentialStore = KeystoreCredentialStore(context.applicationContext)
    val appearance = AppearanceStore(context.applicationContext)
    val appStore = AppStore(credentials, appearance,
        loginMethods = DataStoreLoginMethodRepository(context),
        serviceFactory = { server, token -> ApiAppService(HappyClawApiClient(server, token, client = http, enableResponseCache = true)) },
        text = { context.applicationContext.getString(it) },
        snapshots = DiskStateSnapshotStore(File(context.cacheDir, "state-v1")),
        networkMonitor = AndroidNetworkMonitor(context.applicationContext),
        socketFactory = { ApiAppSocket(HappyClawWebSocketClient(it.serverURL, it.sessionToken, client = http)) })
}

class HappyClawApplication : Application() {
    val container: AppContainer by lazy { AppContainer(this) }
}
