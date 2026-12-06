package com.artemis.ebookreader.pdf

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import io.legere.pdfiumandroid.PdfDocument
import io.legere.pdfiumandroid.PdfiumCore
import java.io.Closeable

/** Pdfium adapter. Call every method from a worker thread; Pdfium's own document lock
 * protects native calls, while this wrapper serializes open/render/close ownership. */
class PdfiumDocumentOpener : PdfDocumentOpener {
    override fun open(context: Context, uri: Uri): PdfDocumentSession {
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalArgumentException("The selected PDF could not be opened")
        return try {
            val pdfium = PdfiumCore(context.applicationContext)
            val document = pdfium.newDocument(descriptor)
            PdfiumSession(document, descriptor)
        } catch (error: Throwable) {
            descriptor.close()
            throw error
        }
    }

    private class PdfiumSession(
        private val document: PdfDocument,
        private val descriptor: ParcelFileDescriptor,
    ) : PdfDocumentSession {
        private var closed = false

        override val pageCount: Int
            @Synchronized get() {
                checkOpen()
                return document.getPageCount()
            }

        @Synchronized
        override fun pageSize(pageIndex: Int): PdfPageSize {
            checkOpen()
            check(pageIndex in 0 until document.getPageCount())
            val page = requireNotNull(document.openPage(pageIndex))
            return page.use {
                PdfPageSize(it.getPageWidthPoint().toFloat(), it.getPageHeightPoint().toFloat())
            }
        }

        @Synchronized
        override fun pageSizes(): List<PdfPageSize> {
            checkOpen()
            // At 72 DPI the bulk API's pixel dimensions represent PDF points. This avoids
            // opening and closing each native page individually on documents with many pages.
            return document.getPageSizes(72).map { PdfPageSize(it.width.toFloat(), it.height.toFloat()) }
        }

        @Synchronized
        override fun renderPage(pageIndex: Int, widthPixels: Int): Bitmap {
            checkOpen()
            require(widthPixels > 0)
            check(pageIndex in 0 until document.getPageCount())
            val page = requireNotNull(document.openPage(pageIndex))
            return page.use {
                val widthPoints = it.getPageWidthPoint().coerceAtLeast(1)
                val heightPoints = it.getPageHeightPoint().coerceAtLeast(1)
                val heightPixels = (widthPixels.toDouble() * heightPoints / widthPoints)
                    .toInt().coerceAtLeast(1)
                Bitmap.createBitmap(widthPixels, heightPixels, Bitmap.Config.ARGB_8888).also { bitmap ->
                    it.renderPageBitmap(bitmap, 0, 0, widthPixels, heightPixels)
                }
            }
        }

        @Synchronized
        override fun renderPageTile(
            pageIndex: Int,
            fullWidthPixels: Int,
            tileLeft: Int,
            tileTop: Int,
            tileWidth: Int,
            tileHeight: Int,
        ): Bitmap {
            checkOpen()
            require(fullWidthPixels > 0 && tileLeft >= 0 && tileTop >= 0 && tileWidth > 0 && tileHeight > 0)
            check(pageIndex in 0 until document.getPageCount())
            val page = requireNotNull(document.openPage(pageIndex))
            return page.use {
                val widthPoints = it.getPageWidthPoint().coerceAtLeast(1)
                val heightPoints = it.getPageHeightPoint().coerceAtLeast(1)
                val fullHeight = (fullWidthPixels.toDouble() * heightPoints / widthPoints).toInt().coerceAtLeast(1)
                require(tileLeft + tileWidth <= fullWidthPixels && tileTop + tileHeight <= fullHeight)
                Bitmap.createBitmap(tileWidth, tileHeight, Bitmap.Config.ARGB_8888).also { bitmap ->
                    it.renderPageBitmap(bitmap, -tileLeft, -tileTop, fullWidthPixels, fullHeight)
                }
            }
        }

        @Synchronized
        override fun close() {
            if (closed) return
            closed = true
            try {
                document.close()
            } finally {
                descriptor.close()
            }
        }

        private fun checkOpen() = check(!closed) { "PDF document is closed" }
    }
}
