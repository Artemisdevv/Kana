package com.artemis.ebookreader.pdf.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class PageTranslationBoundsTest {
    @Test fun shortPageCentersAcrossZoomAndViewportChanges() {
        assertEquals(290f to 290f, pageTranslationBounds(10f, 400f, 1f, 1000))
        assertEquals(80f to 80f, pageTranslationBounds(10f, 400f, 2f, 1000))
        assertEquals(-20f to -20f, pageTranslationBounds(10f, 400f, 2f, 800))
        assertEquals(-120f to -20f, pageTranslationBounds(10f, 400f, 2f, 700))
    }

    @Test fun scrolledRowAllowsBothEdgesAndRecentersWhenZoomedOut() {
        val bounds = pageTranslationBounds(-100f, 1200f, 2f, 1000)
        assertEquals(-1200f to 200f, bounds)
        assertEquals(100f to 100f, pageTranslationBounds(-100f, 1200f, .8f, 1000))
    }
}
