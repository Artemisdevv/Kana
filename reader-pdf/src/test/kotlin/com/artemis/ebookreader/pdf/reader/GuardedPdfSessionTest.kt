package com.artemis.ebookreader.pdf.reader

import org.junit.Assert.*
import org.junit.Test

class GuardedPdfSessionTest {
    private val point = PdfReadingPosition(4, .2f, .5f, 1f)
    private var writes = 0
    private val delegate = object : PdfReadingSession {
        override val position = point
        override fun save(position: PdfReadingPosition, pageCount: Int, title: String) { writes++ }
    }

    @Test fun linkedCheckpointRequiresTheOpenedDescriptorOnEveryReopen() {
        val guard = GuardedPdfSession(delegate, expectedDigest = "original")
        assertNull(guard.position)
        guard.save(point, 6, "title")
        assertTrue(guard.opened("original"))
        assertEquals(point, guard.position)
        guard.save(point, 6, "title")
        guard.beginOpen()
        assertNull(guard.position)
        assertFalse(guard.opened("replacement"))
        assertFalse(guard.opened(null))
        assertNull(guard.position)
        guard.save(point, 6, "title")
        assertEquals(1, writes)
    }

    @Test fun ordinaryOpenPinsDescriptorAcrossWritesAndRejectsReplacementOnReopen() {
        val guard = GuardedPdfSession(delegate, fingerprint = true)
        assertFalse(guard.opened(null))
        guard.save(point, 6, "unknown")
        assertEquals(0, writes)
        assertTrue(guard.opened("A"))
        repeat(20) { guard.save(point.copy(y = it / 20f), 6, "original") }
        assertEquals("A", guard.expectedDigest)
        guard.beginOpen()
        guard.save(point, 6, "pending")
        assertFalse(guard.opened("B"))
        assertEquals("A", guard.expectedDigest)
        assertNull(guard.position)
        guard.save(point, 6, "replacement")
        assertEquals(20, writes)
        guard.beginOpen()
        assertTrue(guard.opened("A"))
        assertEquals(point, guard.position)
    }

    @Test fun importedSessionRetainsPositionAndGeneration() {
        val guard = GuardedPdfSession(delegate, generation = 5L)
        guard.beginOpen()
        assertEquals(5L, guard.generation)
        assertEquals(point, guard.position)
        guard.save(point, 6, "title")
        assertEquals(1, writes)
    }
}
