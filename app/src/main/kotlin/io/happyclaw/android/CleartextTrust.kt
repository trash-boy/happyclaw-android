package io.happyclaw.android

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.happyclaw.kit.rethrowIfCancellation
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first

internal class AudioUploadDeclined : Exception("Audio upload declined")

/** A fresh instance for each decision, including retries against the same origin. */
class CleartextPrompt internal constructor(val origin: String, val audioUpload: Boolean) {
    internal val answer = CompletableDeferred<Boolean>()
}

interface CleartextTrust {
    suspend fun contains(origin: String): Boolean
    suspend fun remember(origin: String)
}

internal class MemoryCleartextTrust : CleartextTrust {
    private val origins = mutableSetOf<String>()
    override suspend fun contains(origin: String) = origin in origins
    override suspend fun remember(origin: String) { origins.add(origin) }
}

private val Context.cleartextTrustStore by preferencesDataStore("cleartext-trust")

internal class DataStoreCleartextTrust(private val store: DataStore<Preferences>) : CleartextTrust {
    constructor(context: Context) : this(context.applicationContext.cleartextTrustStore)

    private val origins = stringSetPreferencesKey("origins")
    override suspend fun contains(origin: String) = origin in store.data
        .catch { error ->
            if (error !is IOException) throw error
            error.rethrowIfCancellation()
            emit(emptyPreferences())
        }
        .first()[origins].orEmpty()
    override suspend fun remember(origin: String) {
        store.edit { it[origins] = it[origins].orEmpty() + origin }
    }
}
