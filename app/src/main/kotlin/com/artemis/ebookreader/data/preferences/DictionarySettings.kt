package com.artemis.ebookreader.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

internal class DictionarySettings(private val store: DataStore<Preferences>, scope: CoroutineScope) {
    // Null until the persisted preference is read: do not send a request before
    // we know whether the user previously disabled automatic lookup.
    val automatic = store.data.map { it[automaticKey] ?: true }
        .catch { if (it is IOException) emit(false) else throw it }
        .stateIn(scope, SharingStarted.Eagerly, null as Boolean?)

    suspend fun setAutomatic(enabled: Boolean) { store.edit { it[automaticKey] = enabled } }

    private companion object { val automaticKey = booleanPreferencesKey("automatic_online_definitions") }
}
