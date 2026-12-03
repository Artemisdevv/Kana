package com.artemis.ebookreader.feature.reader

import java.net.URLDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderSearchTest {
    @Test fun encodesTheEntireSelectionWithoutDictionaryNormalization() {
        val selection = "  You're café & 雪? #1  "
        val url = searchUrl(selection)
        assertTrue(url.startsWith("https://www.google.com/search?q="))
        assertEquals(selection, URLDecoder.decode(url.substringAfter("?q="), "UTF-8"))
    }
}
