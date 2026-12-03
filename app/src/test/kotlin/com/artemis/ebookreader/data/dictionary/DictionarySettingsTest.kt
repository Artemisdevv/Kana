package com.artemis.ebookreader.data.dictionary

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.artemis.ebookreader.data.preferences.DictionarySettings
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

class DictionarySettingsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun defaultsToEnabledAndPersistsDisabledState() = runBlocking {
        val file = File(folder.newFolder(), "dictionary.preferences_pb")
        suspend fun useSettings(block: suspend (DictionarySettings) -> Unit) {
            val job = Job()
            val scope = CoroutineScope(job + Dispatchers.IO)
            try {
                val settings = DictionarySettings(PreferenceDataStoreFactory.create(scope = scope) { file }, scope)
                block(settings)
            } finally { job.cancel(); job.join() }
        }
        useSettings { settings ->
            assertEquals(true, withTimeout(5000) { settings.automatic.first { it != null } })
            settings.setAutomatic(false)
            assertEquals(false, withTimeout(5000) { settings.automatic.first { it == false } })
        }
        useSettings { settings -> assertEquals(false, withTimeout(5000) { settings.automatic.first { it != null } }) }
    }
}
