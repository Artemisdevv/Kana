package com.artemis.ebookreader.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

internal interface UpdatePreferences {
    val automatic: Flow<Boolean>
    val dismissedReleaseCode: Flow<Long?>
    suspend fun setAutomatic(enabled: Boolean)
    suspend fun reserveAutomaticCheck(now: Long): Boolean
    suspend fun dismissRelease(code: Long)
}

internal class UpdateSettings(private val store: DataStore<Preferences>) : UpdatePreferences {
    override val automatic = store.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { it[automaticKey] ?: true }
    override val dismissedReleaseCode = store.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { it[dismissedReleaseKey] }

    override suspend fun setAutomatic(enabled: Boolean) {
        store.edit { it[automaticKey] = enabled }
    }

    override suspend fun reserveAutomaticCheck(now: Long): Boolean {
        var reserved = false
        store.edit { preferences ->
            if (preferences[automaticKey] != false && automaticCheckDue(now, preferences[lastCheckKey])) {
                preferences[lastCheckKey] = now
                reserved = true
            }
        }
        return reserved
    }

    override suspend fun dismissRelease(code: Long) { store.edit { it[dismissedReleaseKey] = code } }

    private companion object {
        val automaticKey = booleanPreferencesKey("automatic_update_checks")
        val lastCheckKey = longPreferencesKey("last_automatic_update_check")
        val dismissedReleaseKey = longPreferencesKey("dismissed_update_release_code")
    }
}

internal fun automaticCheckDue(now: Long, previous: Long?): Boolean =
    previous == null || now < previous || now - previous >= 24 * 60 * 60 * 1_000L

internal fun shouldPromptForRelease(releaseCode: Long, dismissedReleaseCode: Long?): Boolean =
    releaseCode != dismissedReleaseCode
