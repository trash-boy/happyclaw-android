package io.happyclaw.android

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first

/** Nonsecret method IDs only; isolated by server/account and vault app. */
interface LoginMethodRepository {
    suspend fun lastMethod(owner: String, app: String): String?
    suspend fun saveMethod(owner: String, app: String, method: String)
}

class MemoryLoginMethodRepository : LoginMethodRepository {
    private val methods = mutableMapOf<Pair<String, String>, String>()
    override suspend fun lastMethod(owner: String, app: String) = methods[owner to app]
    override suspend fun saveMethod(owner: String, app: String, method: String) { methods[owner to app] = method }
}

private val Context.loginMethodDataStore by preferencesDataStore("vault-login-methods")
class DataStoreLoginMethodRepository(private val store: DataStore<Preferences>) : LoginMethodRepository {
    constructor(context: Context) : this(context.applicationContext.loginMethodDataStore)
    private fun key(owner: String, app: String): Preferences.Key<String> {
        val bytes = "$owner\u0000$app".toByteArray(Charsets.UTF_8)
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return stringPreferencesKey(hash)
    }
    override suspend fun lastMethod(owner: String, app: String): String? = store.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }.first()[key(owner, app)]
    override suspend fun saveMethod(owner: String, app: String, method: String) {
        store.edit { it[key(owner, app)] = method }
    }
}
