package com.artemis.ebookreader.pdf

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfCapabilityTest {
    @Test fun readingStartsAtOreo() {
        assertFalse(PdfCapability.supports(24))
        assertFalse(PdfCapability.supports(25))
        assertTrue(PdfCapability.supports(26))
        assertTrue(PdfCapability.supports(29))
    }
}
