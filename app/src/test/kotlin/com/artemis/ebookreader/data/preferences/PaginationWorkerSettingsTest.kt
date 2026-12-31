package com.artemis.ebookreader.data.preferences

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PaginationWorkerSettingsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun missingPreferenceDefaultsToAutomaticForExistingAndNewInstallations() = runBlocking {
        val file = File(folder.newFolder(), "reader.preferences_pb")
        withSettings(file) { settings ->
            assertEquals(PaginationWorkerPreference.Automatic, awaitPreference(settings))
        }
        withSettings(file) { settings ->
            assertEquals(PaginationWorkerPreference.Automatic, awaitPreference(settings))
        }
    }

    @Test fun explicitPreferencePersistsAcrossSettingsInstances() = runBlocking {
        val file = File(folder.newFolder(), "reader.preferences_pb")
        withSettings(file) { settings ->
            awaitPreference(settings)
            settings.setPreference(PaginationWorkerPreference.Dual)
            assertEquals(PaginationWorkerPreference.Dual, awaitPreference(settings, PaginationWorkerPreference.Dual))
        }
        withSettings(file) { settings ->
            assertEquals(PaginationWorkerPreference.Dual, awaitPreference(settings, PaginationWorkerPreference.Dual))
        }
    }

    private suspend fun awaitPreference(
        settings: PaginationWorkerSettings,
        expected: PaginationWorkerPreference? = null,
    ) = withTimeout(5_000) {
        if (expected == null) settings.preference.first { it != null }
        else settings.preference.first { it == expected }
    }

    private suspend fun withSettings(file: File, block: suspend (PaginationWorkerSettings) -> Unit) {
        val job = Job()
        val scope = CoroutineScope(job + Dispatchers.IO)
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            block(PaginationWorkerSettings(store, scope))
        } finally { job.cancel(); job.join() }
    }
}
