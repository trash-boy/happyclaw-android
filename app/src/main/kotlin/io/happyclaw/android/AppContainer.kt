package io.happyclaw.android

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.domain.HCTextSizeScale
import io.happyclaw.kit.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

private val Context.appearanceDataStore by preferencesDataStore("appearance")

internal fun defaultAppearancePreferences(jituo: Boolean = BuildConfig.JITUO): AppearancePreferences =
    AppearancePreferences(textSize = if (jituo) HCTextSizeScale.comfortable else HCTextSizeScale.standard)

class AppearanceStore(
    private val context: Context,
    private val defaults: AppearancePreferences = defaultAppearancePreferences(),
) : AppearanceRepository {
    private val key = stringPreferencesKey("preferences")
    override val preferences = context.appearanceDataStore.data
        .catch { if (it is IOException) emit(androidx.datastore.preferences.core.emptyPreferences()) else throw it }
        .map { values -> decodeAppearance(values[key], defaults) }

    override suspend fun save(value: AppearancePreferences) {
        context.appearanceDataStore.edit { it[key] = HappyClawJson.encodeToString(value) }
    }
}

internal fun decodeAppearance(
    raw: String?,
    defaults: AppearancePreferences = AppearancePreferences(),
): AppearancePreferences {
    if (raw == null) return defaults
    return runCatching {
        val element = HappyClawJson.parseToJsonElement(raw) as? JsonObject ?: return defaults
        val decoded = HappyClawJson.decodeFromJsonElement<AppearancePreferences>(element)
        val hasExplicitTextSize = element["textSize"]?.let { it !is JsonNull } == true
        if (!hasExplicitTextSize && defaults.textSize != AppearancePreferences().textSize) {
            decoded.copy(textSize = defaults.textSize)
        } else {
            decoded
        }
    }.getOrDefault(defaults)
}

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
