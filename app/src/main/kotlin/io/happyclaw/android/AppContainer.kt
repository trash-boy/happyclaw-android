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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val Context.appearanceDataStore by preferencesDataStore("appearance")

class AppearanceStore(private val context: Context) : AppearanceRepository {
    private val key = stringPreferencesKey("preferences")
    override val preferences = context.appearanceDataStore.data
        .catch { if (it is IOException) emit(androidx.datastore.preferences.core.emptyPreferences()) else throw it }
        .map { values -> decodeAppearance(values[key]) }

    override suspend fun save(value: AppearancePreferences) {
        context.appearanceDataStore.edit { it[key] = HappyClawJson.encodeToString(value) }
    }
}

internal fun defaultAppearance(jituo: Boolean = BuildConfig.JITUO) =
    if (jituo) AppearancePreferences(appearanceMode = HappyClawAppearanceMode.dark) else AppearancePreferences()

internal fun decodeAppearance(raw: String?, jituo: Boolean = BuildConfig.JITUO): AppearancePreferences {
    if (raw == null) return defaultAppearance(jituo)
    return try {
        val fields = HappyClawJson.parseToJsonElement(raw).jsonObject
        val saved = HappyClawJson.decodeFromJsonElement<AppearancePreferences>(fields)
        // Legacy records can lack a mode. Explicit system is persisted too (encodeDefaults = true).
        val mode = fields["appearanceMode"]?.jsonPrimitive?.content
        if (jituo && HappyClawAppearanceMode.entries.none { it.name == mode }) {
            saved.copy(appearanceMode = HappyClawAppearanceMode.dark)
        } else saved
    } catch (e: CancellationException) {
        throw e
    } catch (_: IllegalArgumentException) {
        defaultAppearance(jituo)
    }
}

class AppContainer(context: Context) {
    // Authenticated snapshots are account-scoped above. Avoid a shared HTTP disk cache across logins.
    private val http = HappyClawApiClient.defaultClient
    internal val vaultClipboard: VaultClipboard? by lazy { createVaultClipboard(context) }
    internal val updates by lazy {
        JituoUpdates.create(context.cacheDir, client = {
            JituoUpdateClient(ApkArchiveVerifier.android(context.applicationContext))
        })
    }
    val credentials: CredentialStore = KeystoreCredentialStore(context.applicationContext)
    val appearance = AppearanceStore(context.applicationContext)
    val appStore = AppStore(credentials, appearance,
        loginMethods = DataStoreLoginMethodRepository(context),
        dictationCacheDir = context.cacheDir,
        speechCache = EncryptedSpeechDiskCache(File(context.cacheDir, "speech-v1")),
        serviceFactory = { server, token -> ApiAppService(HappyClawApiClient(server, token, client = http, enableResponseCache = true)) },
        text = { context.applicationContext.getString(it) },
        snapshots = DiskStateSnapshotStore(File(context.cacheDir, "state-v1")),
        networkMonitor = AndroidNetworkMonitor(context.applicationContext),
        pendingDictations = if (BuildConfig.JITUO) PendingDictationQueue(context.filesDir) else null,
        socketFactory = { ApiAppSocket(HappyClawWebSocketClient(it.serverURL, it.sessionToken, client = http)) })
}

class HappyClawApplication : Application() {
    val container: AppContainer by lazy { AppContainer(this) }
}
