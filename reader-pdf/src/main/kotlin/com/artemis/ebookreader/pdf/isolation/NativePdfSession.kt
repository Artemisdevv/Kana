package com.artemis.ebookreader.pdf.isolation

import android.graphics.Bitmap
import android.graphics.RectF
import com.artemis.ebookreader.pdf.*
import io.legere.pdfiumandroid.PdfDocument
import kotlin.math.roundToInt

internal class NativePdfSession(
    private val document: PdfDocument,
) : PdfDocumentSession {
    private var closed = false

    fun metadata(pageCount: Int, language: String?): PdfImportMetadata {
        val meta = document.getDocumentMeta()
        return PdfImportMetadata(
            meta.title?.trim()?.takeIf(String::isNotEmpty),
            meta.author?.trim()?.takeIf(String::isNotEmpty),
            pageCount,
            language,
        )
    }

    fun firstPageThumbnail(): Bitmap = requireNotNull(document.openPage(0)).use { page ->
        val width = page.getPageWidthPoint().coerceAtLeast(1)
        val height = page.getPageHeightPoint().coerceAtLeast(1)
        val scale = 512.0 / maxOf(width, height)
        val thumbnailWidth = (width * scale).roundToInt().coerceAtLeast(1)
        val thumbnailHeight = (height * scale).roundToInt().coerceAtLeast(1)
        val bitmap = allocatePixels(thumbnailWidth, thumbnailHeight)
        try {
            page.renderPageBitmap(bitmap, 0, 0, thumbnailWidth, thumbnailHeight)
            bitmap
        } catch (failure: Throwable) {
            bitmap.recycle()
            throw failure
        }
    }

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
            allocatePixels(widthPixels, heightPixels).also { bitmap ->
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
            allocatePixels(tileWidth, tileHeight).also { bitmap ->
                it.renderPageBitmap(bitmap, -tileLeft, -tileTop, fullWidthPixels, fullHeight)
            }
        }
    }

    @Synchronized
    override fun searchPage(query: String, pageIndex: Int): PdfSearchPageResult {
        checkOpen()
        if (query.isBlank() || pageIndex !in 0 until document.getPageCount()) return PdfSearchPageResult(0, emptyList())
        val page = requireNotNull(document.openPage(pageIndex))
        return page.use { pdfPage ->
            val displayWidth = pdfPage.getPageWidthPoint().coerceAtLeast(1)
            val displayHeight = pdfPage.getPageHeightPoint().coerceAtLeast(1)
            pdfPage.openTextPage().use { textPage ->
                // No MatchCase flag: PDFium's default comparison is case-insensitive.
                requireNotNull(textPage.findStart(query, emptySet(), 0)).use { result ->
                    val matches = ArrayList<List<RectF>>()
                    var matchCount = 0
                    var retainedRectCount = 0
                    var found = result.findNext()
                    while (found) {
                        matchCount++
                        if (matches.size < MAX_PAGE_SEARCH_MATCHES && retainedRectCount < MAX_PAGE_SEARCH_RECTS) {
                            val start = result.getSchResultIndex()
                            val ranges = textPage.textPageGetRectsForRanges(intArrayOf(start, result.getSchCount())).orEmpty()
                            if (retainedRectCount + ranges.size <= MAX_PAGE_SEARCH_RECTS) {
                                matches += ranges.map { range ->
                                    // Use PDFium's viewport transform with sub-point precision.
                                    val rect = pdfPage.mapRectToDevice(
                                        0, 0, displayWidth * 4, displayHeight * 4, 0, range.rect,
                                    )
                                    RectF(
                                        minOf(rect.left, rect.right) / 4f, minOf(rect.top, rect.bottom) / 4f,
                                        maxOf(rect.left, rect.right) / 4f, maxOf(rect.top, rect.bottom) / 4f,
                                    )
                                }
                                retainedRectCount += ranges.size
                            }
                        }
                        found = result.findNext()
                    }
                    PdfSearchPageResult(matchCount, matches)
                }
            }
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        // The binding owns the descriptor after newDocument succeeds.
        document.close()
    }

    private fun checkOpen() = check(!closed) { "PDF document is closed" }

    companion object {
        private const val MAX_PAGE_SEARCH_MATCHES = 20_000
        private const val MAX_PAGE_SEARCH_RECTS = 40_000
    }
}
