package com.artemis.ebookreader.pdf.isolation

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class ParserAdmissionTest {
    @Test fun reservationsIncludeInFlightWorkAndLeaveVisibleHeadroom() {
        val budget = PixelBudget(100)
        val slot = requireNotNull(budget.reserve(20))
        val pinned = requireNotNull(budget.reserve(50))
        assertNull(budget.reserve(6, optional = true))
        val visible = requireNotNull(budget.reserve(30))
        assertNull(budget.reserve(1))
        assertNull(budget.reserve(Long.MAX_VALUE))
        pinned.close()
        pinned.close()
        assertNull(budget.reserve(51))
        visible.close()
        slot.close()
        assertNotNull(budget.reserve(100))
    }

    @Test fun concurrentReservationsCannotOvercommit() {
        val budget = PixelBudget(100)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val jobs = List(20) { pool.submit<Boolean> { budget.reserve(10) != null } }
            assertEquals(10, jobs.count { it.get() })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun excessLegacySessionsWaitForReleaseAndCanCancel() {
        val pool = LegacyParsers(listOf(String::class.java, Int::class.java))
        val a = pool.acquire { false }
        val b = pool.acquire { false }
        assertNotEquals(a.service, b.service)
        assertThrows(ParserLost::class.java) { pool.acquire { true } }
        val worker = Executors.newSingleThreadExecutor()
        try {
            val started = CountDownLatch(1)
            val next = worker.submit<LegacyParsers.Lease> {
                started.countDown()
                pool.acquire { false }
            }
            assertTrue(started.await(1, TimeUnit.SECONDS))
            assertFalse(next.isDone)
            a.release()
            a.release()
            assertEquals(a.service, next.get(1, TimeUnit.SECONDS).service)
            b.release()
        } finally {
            worker.shutdownNow()
        }
    }

    @Test fun watchdogExpiresWhileSubmissionIsBlockedAndRejectsLateSuccess() {
        val blocked = CountDownLatch(1)
        val expired = CountDownLatch(1)
        val calls = AtomicInteger()
        val worker = Executors.newSingleThreadExecutor()
        try {
            val result = worker.submit {
                assertThrows(ParserLost::class.java) {
                    RequestDeadline.run(100, { calls.incrementAndGet(); expired.countDown() }) {
                        blocked.await(5, TimeUnit.SECONDS)
                    }
                }
            }
            assertTrue(expired.await(2, TimeUnit.SECONDS))
            assertFalse(result.isDone)
            blocked.countDown()
            result.get(2, TimeUnit.SECONDS)
            assertEquals(1, calls.get())
        } finally {
            blocked.countDown()
            worker.shutdownNow()
        }
    }

    @Test fun completedRequestsDisarmDeadlines() {
        val expired = CountDownLatch(1)
        assertEquals(42, RequestDeadline.run(50, { expired.countDown() }) { 42 })
        assertFalse(expired.await(150, TimeUnit.MILLISECONDS))
    }
}
