package com.artemis.ebookreader.pdf

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri

/** Minimal engine boundary owned by the PDF module; no EPUB/Readium types cross it. */
interface PdfDocumentSession : AutoCloseable {
    val pageCount: Int
    fun pageSize(pageIndex: Int): PdfPageSize
    /** Implementations should prefer a single engine metadata pass for large documents. */
    fun pageSizes(): List<PdfPageSize> = (0 until pageCount).map(::pageSize)
    fun renderPage(pageIndex: Int, widthPixels: Int): Bitmap
    fun renderPageTile(
        pageIndex: Int,
        fullWidthPixels: Int,
        tileLeft: Int,
        tileTop: Int,
        tileWidth: Int,
        tileHeight: Int,
    ): Bitmap
}

data class PdfPageSize(val widthPoints: Float, val heightPoints: Float)

/** Created on demand when a PDF is opened so browsing and EPUB reading never initialize PDFium. */
fun interface PdfDocumentOpener {
    fun open(context: Context, uri: Uri): PdfDocumentSession
}
