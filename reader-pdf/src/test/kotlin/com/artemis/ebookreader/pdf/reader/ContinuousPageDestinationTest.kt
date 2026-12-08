package com.artemis.ebookreader.pdf.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class ContinuousPageDestinationTest {
    @Test
    fun topAlignsMiddlePageWhenNaturalScrollAllowsIt() {
        assertEquals(
            1_200f,
            continuousPageScrollStart(1_210f, 10f, 600f, 1f, 3_000f),
            .01f,
        )
    }

    @Test
    fun firstPageStartsAtNaturalTopWithoutAddingBlankSpace() {
        assertEquals(
            0f,
            continuousPageScrollStart(8f, 8f, 600f, 1f, 1_620f),
            .01f,
        )
    }

    @Test
    fun lastPageClampsWhenTopAlignmentWouldPassDocumentEnd() {
        assertEquals(
            1_020f,
            continuousPageScrollStart(1_110f, 10f, 600f, 1f, 1_620f),
            .01f,
        )
    }

    @Test
    fun zoomTopAlignsRequestedPageAndPreservesNaturalBounds() {
        val start = continuousPageScrollStart(1_010f, 10f, 600f, 2f, 2_000f)
        assertEquals(1_000f, start, .01f)
        assertEquals(10f, 1_010f - start, .01f)
    }

    @Test
    fun shortTwoPageDocumentClampsLastPageWithoutCreatingOuterWhitespace() {
        val first = continuousPageScrollStart(10f, 10f, 600f, 1f, 820f)
        val last = continuousPageScrollStart(410f, 10f, 600f, 1f, 820f)
        assertEquals(0f, first, .01f)
        assertEquals(220f, last, .01f)
    }
}
