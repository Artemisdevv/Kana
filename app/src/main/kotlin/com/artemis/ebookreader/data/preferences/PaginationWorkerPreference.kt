package com.artemis.ebookreader.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

internal enum class PaginationWorkerPreference(val key: String) {
    Automatic("automatic"),
    Single("single"),
    Dual("dual");

    companion object {
        fun fromKey(key: String?): PaginationWorkerPreference = entries.firstOrNull { it.key == key } ?: Automatic
    }
}

internal val Context.paginationWorkerStore by preferencesDataStore(
    name = "pagination_workers",
)

internal class PaginationWorkerSettings(private val store: DataStore<Preferences>, scope: CoroutineScope) {
    /** Null means the persisted value has not loaded; readers wait before starting a session. */
    val preference = store.data
        .catch { error -> if (error is IOException) emit(emptyPreferences()) else throw error }
        .map { PaginationWorkerPreference.fromKey(it[PreferenceKey]) }
        .stateIn(scope, SharingStarted.Eagerly, null as PaginationWorkerPreference?)

    suspend fun setPreference(preference: PaginationWorkerPreference) {
        store.edit { it[PreferenceKey] = preference.key }
    }

    private companion object { val PreferenceKey = stringPreferencesKey("pagination_workers") }
}
