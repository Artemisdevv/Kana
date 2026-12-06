package com.artemis.ebookreader.pdf

import android.graphics.Bitmap
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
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
}
