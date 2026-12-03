package com.artemis.ebookreader.feature.reader

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.app.EBookReaderApplication
import com.artemis.ebookreader.app.MainActivity
import com.artemis.ebookreader.data.dictionary.*
import com.artemis.ebookreader.data.preferences.DictionarySettings
import com.artemis.ebookreader.ui.theme.EBookReaderTheme
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DictionarySheetIntegrationTest {
    @Test fun offlineLookupCompletesWhileAutomaticOnlineRequestIsPending() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as EBookReaderApplication
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val file = File(context.cacheDir, "${UUID.randomUUID()}.preferences_pb")
        val settings = DictionarySettings(PreferenceDataStoreFactory.create(scope = scope) { file }, scope)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val completed = CompletableDeferred<Unit>()
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            assertTrue(withTimeout(5_000) { settings.automatic.first { it != null } } == true)
            instrumentation.runOnMainSync {
                activity.setContent {
                    EBookReaderTheme {
                        ReaderDictionarySheet("hello", app.offlineDictionary, settings, false, false,
                            onlineLookup = {
                                started.complete(Unit)
                                release.await()
                                completed.complete(Unit)
                                DictionaryResult.Missing
                            }, networkAvailable = { true }, onDismiss = {})
                    }
                }
            }
            withTimeout(10_000) { started.await() }
            instrumentation.sendStatus(0, Bundle().apply { putString("dictionary_stage", "online started") })
            val offline = withTimeout(10_000) { app.offlineDictionary.lookup(checkNotNull(dictionaryQuery("hello"))) }
            assertTrue(offline is DictionaryResult.Found)
            assertFalse(release.isCompleted)
            instrumentation.sendStatus(0, Bundle().apply { putString("dictionary_stage", "offline lookup completed") })
            release.complete(Unit)
            withTimeout(10_000) { completed.await() }
        } finally {
            release.complete(Unit)
            instrumentation.runOnMainSync { activity.finish() }
            job.cancelAndJoin()
            file.delete()
        }
    }
}
