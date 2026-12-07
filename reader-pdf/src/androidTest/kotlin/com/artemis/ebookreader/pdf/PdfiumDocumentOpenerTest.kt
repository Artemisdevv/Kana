package com.artemis.ebookreader.pdf

import android.graphics.Bitmap
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfiumDocumentOpenerTest {
    @Test
    fun opensSizesRendersAndClosesDocument() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pdfFile = File(context.cacheDir, "pdfium-phase1-smoke.pdf")
        InstrumentationRegistry.getInstrumentation().context.assets.open("text.pdf").use { input ->
            pdfFile.outputStream().use(input::copyTo)
        }

        val session = PdfiumDocumentOpener().open(context, Uri.fromFile(pdfFile))
        try {
            assertEquals(2, session.pageCount)
            val pageSize = session.pageSize(0)
            assertEquals(612f, pageSize.widthPoints, 0f)
            assertEquals(792f, pageSize.heightPoints, 0f)
            val pageSizes = session.pageSizes()
            assertEquals(2, pageSizes.size)
            assertEquals(pageSize, pageSizes[0])

            val bitmap = session.renderPage(0, 306)
            try {
                assertEquals(306, bitmap.width)
                assertEquals(396, bitmap.height)
                assertEquals(Bitmap.Config.ARGB_8888, bitmap.config)
            } finally {
                bitmap.recycle()
            }

            val fullPage = session.renderPage(0, 612)
            val tile = session.renderPageTile(0, 612, 0, 0, 256, 256)
            val offsetTile = session.renderPageTile(0, 612, 256, 256, 256, 256)
            try {
                assertEquals(256, tile.width)
                assertEquals(256, tile.height)
                for (y in 0 until tile.height step 16) {
                    for (x in 0 until tile.width step 16) {
                        assertEquals(fullPage.getPixel(x, y), tile.getPixel(x, y))
                    }
                }
                for (y in 0 until offsetTile.height step 16) {
                    for (x in 0 until offsetTile.width step 16) {
                        assertEquals(fullPage.getPixel(x + 256, y + 256), offsetTile.getPixel(x, y))
                    }
                }
            } finally {
                fullPage.recycle()
                tile.recycle()
                offsetTile.recycle()
            }
        } finally {
            session.close()
        }
        assertThrows(IllegalStateException::class.java) { session.pageCount }
        pdfFile.delete()
    }

    @Test
    fun nativeSearchIsCaseInsensitiveAndReturnsMatchRectangles() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pdfFile = File(context.cacheDir, "pdfium-search-smoke.pdf")
        InstrumentationRegistry.getInstrumentation().context.assets.open("text.pdf").use { input ->
            pdfFile.outputStream().use(input::copyTo)
        }
        val session = PdfiumDocumentOpener().open(context, Uri.fromFile(pdfFile))
        try {
            val firstPage = session.searchPage("FIXTURE", 0)
            assertEquals(1, firstPage.matchCount)
            assertEquals(1, firstPage.matches.size)
            assertTrue(firstPage.matches.single().isNotEmpty())
            val secondPage = session.searchPage("SEARCHABLE", 1)
            assertEquals(1, secondPage.matchCount)
            assertEquals(1, secondPage.matches.size)
            assertTrue(secondPage.matches.single().isNotEmpty())
            assertTrue(secondPage.matches.single().all { it.top >= 0f && it.bottom <= 792f })
            assertTrue(session.searchPage("e", 0).matchCount > 1)
            assertEquals(0, session.searchPage("no such phrase", 0).matchCount)
        } finally {
            session.close()
            pdfFile.delete()
        }
    }

    @Test
    fun searchHandlesLandscapePagesAndRasterOnlyPagesWithoutOcr() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val mixedFile = copyAsset("mixed-orientation.pdf", "pdf-search-mixed.pdf")
        val mixed = PdfiumDocumentOpener().open(context, Uri.fromFile(mixedFile))
        try {
            assertEquals(792f, mixed.pageSize(1).widthPoints, 0f)
            assertEquals(612f, mixed.pageSize(1).heightPoints, 0f)
            val match = mixed.searchPage("LANDSCAPE", 1).matches.single().single()
            assertTrue(match.left >= 0f && match.right <= 792f)
            assertTrue(match.top >= 0f && match.bottom <= 612f)
        } finally {
            mixed.close()
            mixedFile.delete()
        }

        val scanFile = copyAsset("scan-like-image.pdf", "pdf-search-scan.pdf")
        val scan = PdfiumDocumentOpener().open(context, Uri.fromFile(scanFile))
        try {
            assertEquals(0, scan.searchPage("page", 0).matchCount)
        } finally {
            scan.close()
            scanFile.delete()
        }
    }

    @Test
    fun rotatedPageSearchRectanglesAlignWithRenderedTextPixels() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = copyAsset("rotated-text.pdf", "pdf-search-rotated.pdf")
        val session = PdfiumDocumentOpener().open(context, Uri.fromFile(file))
        try {
            val size = session.pageSize(0)
            val matchRect = session.searchPage("FIXTURE", 0).matches.single().reduce { a, b ->
                android.graphics.RectF(minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom))
            }
            assertTrue(matchRect.left >= 0f && matchRect.right <= size.widthPoints)
            assertTrue("size=$size matchRect=$matchRect", matchRect.top >= 0f && matchRect.bottom <= size.heightPoints)
            val bitmap = session.renderPage(0, 612)
            try {
                val sx = bitmap.width / size.widthPoints
                val sy = bitmap.height / size.heightPoints
                var darkPixels = 0
                var minDarkX = bitmap.width
                var minDarkY = bitmap.height
                var maxDarkX = -1
                var maxDarkY = -1
                for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
                    val pixel = bitmap.getPixel(x, y)
                    if (android.graphics.Color.red(pixel) < 100 && android.graphics.Color.green(pixel) < 100 && android.graphics.Color.blue(pixel) < 100) {
                        minDarkX = minOf(minDarkX, x); minDarkY = minOf(minDarkY, y)
                        maxDarkX = maxOf(maxDarkX, x); maxDarkY = maxOf(maxDarkY, y)
                    }
                }
                for (y in (matchRect.top * sy).toInt().coerceAtLeast(0)..(matchRect.bottom * sy).toInt().coerceAtMost(bitmap.height - 1)) {
                    for (x in (matchRect.left * sx).toInt().coerceAtLeast(0)..(matchRect.right * sx).toInt().coerceAtMost(bitmap.width - 1)) {
                        val pixel = bitmap.getPixel(x, y)
                        if (android.graphics.Color.red(pixel) < 100 && android.graphics.Color.green(pixel) < 100 && android.graphics.Color.blue(pixel) < 100) darkPixels++
                    }
                }
                assertTrue("Search rectangle $matchRect should overlap rendered word pixels; bitmap=${bitmap.width}x${bitmap.height}; darkBounds=[$minDarkX,$minDarkY,$maxDarkX,$maxDarkY]", darkPixels > 0)
            } finally {
                bitmap.recycle()
            }
        } finally {
            session.close()
            file.delete()
        }
    }

    @Test
    fun multilineSearchHighlightsBothPrintedLinesAcrossRotationsAndCrop() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = copyAsset("multiline-search.pdf", "pdf-search-multiline.pdf")
        try {
            PdfiumDocumentOpener().open(context, Uri.fromFile(file)).use { session ->
                assertEquals(4, session.pageCount)
                repeat(session.pageCount) { page ->
                    val result = session.searchPage("multiline search", page)
                    assertEquals("page ${page + 1}", 1, result.matchCount)
                    val (first, second) = result.matches.single().also { assertEquals(2, it.size) }
                    assertTrue("Fragments must not fill the gap between lines", !android.graphics.RectF.intersects(first, second))
                    val size = session.pageSize(page)
                    for (width in listOf(548, 1096)) {
                        val bitmap = session.renderPage(page, width)
                        try {
                            val sx = bitmap.width / size.widthPoints
                            val sy = bitmap.height / size.heightPoints
                            for (rect in listOf(first, second)) {
                                assertTrue("page=$page size=$size rect=$rect",
                                    rect.left >= 0 && rect.top >= 0 && rect.right <= size.widthPoints && rect.bottom <= size.heightPoints)
                                val xRange = (rect.left * sx).toInt() until (rect.right * sx).toInt()
                                val yRange = (rect.top * sy).toInt() until (rect.bottom * sy).toInt()
                                assertTrue("page=$page width=$width rect=$rect",
                                    yRange.any { y -> xRange.any { x -> android.graphics.Color.red(bitmap.getPixel(x, y)) < 100 } })
                            }
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
            }
        } finally {
            file.delete()
        }
    }

    private fun copyAsset(asset: String, name: String): File {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, name)
        InstrumentationRegistry.getInstrumentation().context.assets.open(asset).use { input ->
            file.outputStream().use(input::copyTo)
        }
        return file
    }
}
