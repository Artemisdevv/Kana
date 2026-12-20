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

    @Test fun importedSessionRetainsPositionAndGeneration() {
        val guard = GuardedPdfSession(delegate, generation = 5L)
        guard.beginOpen()
        assertEquals(5L, guard.generation)
        assertEquals(point, guard.position)
        guard.save(point, 6, "title")
        assertEquals(1, writes)
    }
}
