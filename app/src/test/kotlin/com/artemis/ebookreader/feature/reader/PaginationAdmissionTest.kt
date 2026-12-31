package com.artemis.ebookreader.feature.reader

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PaginationAdmissionTest {
    @Test
    fun workersUseTheSameSettleTimeAndWaitForRendering() = runBlocking {
        var time = 1_000L
        val admission = PaginationAdmission { time }
        admission.touch(true)
        admission.rendering(true)
        val first = async(start = CoroutineStart.UNDISPATCHED) { admission.await(250, 0) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { admission.await(750, 0) }

        admission.touch(false)
        assertFalse(first.isCompleted)
        assertFalse(second.isCompleted)

        time = 2_000
        admission.rendering(false)
        time = 2_250
        assertEquals(2_000L, withTimeout(2_000) { first.await() })
        assertFalse(second.isCompleted)

        time = 2_750
        assertEquals(2_000L, withTimeout(2_000) { second.await() })
    }

    @Test
    fun waitCanBeCancelledDuringForegroundLayout() = runBlocking {
        val admission = PaginationAdmission { 1_000 }
        admission.layout(true)
        val worker = async(start = CoroutineStart.UNDISPATCHED) { admission.await(250, 0) }
        assertFalse(worker.isCompleted)
        worker.cancelAndJoin()
        assertTrue(worker.isCancelled)
    }
}
