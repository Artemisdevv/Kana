package com.artemis.ebookreader.data.dictionary

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class OnlineLookupPolicyTest {
    private val query = DictionaryQuery("word", "word")

    @Test fun disabledAndOfflineRequestsNeverCallProviderButManualCan() = runBlocking {
        var calls = 0
        val provider: suspend (DictionaryQuery) -> DictionaryResult = { calls++; DictionaryResult.Missing }
        assertNull(loadOnlineDefinition(query, null, false, { true }, provider))
        assertNull(loadOnlineDefinition(query, false, false, { true }, provider))
        assertEquals(DictionaryResult.Unavailable, loadOnlineDefinition(query, true, false, { false }, provider))
        assertEquals(0, calls)
        assertEquals(DictionaryResult.Missing, loadOnlineDefinition(query, false, true, { true }, provider))
        assertEquals(DictionaryResult.Missing, loadOnlineDefinition(query, true, false, { true }, provider))
        assertEquals(2, calls)
    }

    @Test fun cancellationPreventsLateProviderResponseFromBeingPublished() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var published = false
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            loadOnlineDefinition(query, true, false, { true }) {
                withContext(NonCancellable) { entered.complete(Unit); finish.await() }
                DictionaryResult.Missing
            }
            published = true
        }
        entered.await()
        job.cancel()
        finish.complete(Unit)
        job.cancelAndJoin()
        assertFalse(published)
    }
}
