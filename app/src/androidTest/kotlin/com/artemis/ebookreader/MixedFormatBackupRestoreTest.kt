package com.artemis.ebookreader

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.data.backup.BackupDestination
import com.artemis.ebookreader.data.backup.BackupInput
import com.artemis.ebookreader.data.backup.Category
import com.artemis.ebookreader.data.backup.BackupResult
import com.artemis.ebookreader.data.backup.Recovery
import com.artemis.ebookreader.data.backup.RestoreOptions
import com.artemis.ebookreader.data.backup.RestoreResult
import com.artemis.ebookreader.data.library.*
import com.artemis.ebookreader.publication.SavedLocation
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.readium.r2.shared.util.use

class MixedFormatBackupRestoreTest {
    private val pdfClient = PdfClientMappings()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val testContext = instrumentation.context

    private fun assetBytes(filename: String): ByteArray {
        assertTrue("Asset missing: $filename", filename in testContext.assets.list("").orEmpty())
        return testContext.assets.open(filename).use { it.readBytes() }
    }

    private data class LibCtx(
        val library: LibraryRepository,
        val db: LibraryDatabase,
        val root: File,
        val dbName: String,
    )

    private fun newLibrary(): LibCtx {
        val dbName = "mixed-${UUID.randomUUID()}.db"
        val root = File(context.cacheDir, dbName.removeSuffix(".db")).apply { mkdirs() }
        val db = Room.databaseBuilder(context, LibraryDatabase::class.java, dbName).build()
        val library = LibraryRepository(context, db.libraryDao(), root)
        return LibCtx(library, db, root, dbName)
    }

    private fun closeLib(ctx: LibCtx) {
        ctx.db.close()
        context.deleteDatabase(ctx.dbName)
        ctx.root.deleteRecursively()
    }

    private fun shelfBySourceName(shelf: List<ShelfBook>, sourceName: String): ShelfBook =
        shelf.first { it.book.sourceName == sourceName }

    @Test fun reopenPdfAfterLegacyBackup() = runBlocking {
        org.junit.Assume.assumeTrue(com.artemis.ebookreader.pdf.PdfCapability.available)
        val archive = File(context.cacheDir, "pdf-return.kanabk")
        val target = newLibrary()
        try {
            val result = target.library.restoreOperation().restore(
                BackupInput { archive.inputStream() }, RestoreOptions(Category.full, replace = false))
            assertTrue(result.toString(), result is RestoreResult.Success)
            val dao = target.db.libraryDao()
            val book = dao.library().first().single { it.format == "pdf" }.book
            val checkpoint = "pdf:1:1:0.5:0.5:1.0"
            assertEquals(checkpoint, dao.readingState(book.bookId)?.locator)
            assertEquals(checkpoint, dao.bookmarks(book.bookId).first().single().locator)
            assertEquals(checkpoint, target.library.detachedPdfs().first().single().checkpoint)
            val file = File(target.root, "books/${book.assetSha256}.pdf")
            assertArrayEquals(assetBytes("text.pdf"), file.readBytes())
            com.artemis.ebookreader.pdf.PdfiumDocumentOpener().open(context, android.net.Uri.fromFile(file)).use {
                assertEquals(2, it.pageCount)
                it.renderPage(1, 306).recycle()
            }
        } finally {
            closeLib(target)
        }
    }

    @Test fun pdfTransferAcrossCapabilityBoundary() = runBlocking {
        val archive = File(context.cacheDir, "pdf-transfer.kanabk")
        val legacy = android.os.Build.VERSION.SDK_INT < 26
        val source = newLibrary()
        try {
            val dao = source.db.libraryDao()
            val pdf = assetBytes("text.pdf")
            val checkpoint = "pdf:1:1:0.5:0.5:1.0"
            if (!legacy) {
                assertEquals(ImportResult.Added, source.library.importBook("text.pdf") { pdf.inputStream() })
                val book = dao.library().first().single().book
                dao.insertReadingState(ReadingState(book.bookId, 100, 100, checkpoint))
                dao.saveBookmark(Bookmark("pdf-mark", book.bookId, "page-2", checkpoint, null, null, 50, 1, null, null))
                dao.saveExternalPdfReading(ExternalPdfReading("content://example/document", "External", 80, checkpoint, 2, false))
            } else {
                val failure = runCatching { source.library.importBook("text.pdf") { pdf.inputStream() } }.exceptionOrNull()
                assertEquals(com.artemis.ebookreader.publication.BookProblem.PdfUnavailable,
                    (failure as com.artemis.ebookreader.publication.BookFailure).problem)
                val discovery = discover("root", Children { _, visit ->
                    visit("a", "text.PDF", false, 12)
                    visit("b", "alice.epub", false, 30)
                }, pdfAvailable = com.artemis.ebookreader.pdf.PdfCapability.available)
                assertEquals(1, discovery.counts.skippedPdfs)
                assertEquals("alice.epub", discovery.books.single().name)
                val explanation = context.getString(R.string.folder_pdf_skipped, discovery.counts.skippedPdfs)
                assertTrue(explanation.contains("Android 8.0"))
                android.util.Log.i("KanaIsolation", explanation)
                assertEquals(ImportResult.Added, source.library.importBook("alice.epub") { assetBytes("alice.epub").inputStream() })
                source.library.openBook(dao.library().first().single().book.bookId).use {
                    assertTrue(it.publication.readingOrder.isNotEmpty())
                }
                val result = source.library.restoreOperation().restore(
                    BackupInput { archive.inputStream() }, RestoreOptions(Category.full, replace = false))
                assertTrue(result.toString(), result is RestoreResult.Success)
                val book = dao.library().first().single { it.format == "pdf" }.book
                assertEquals(2, book.pdfPageCount)
                assertEquals(checkpoint, dao.readingState(book.bookId)?.locator)
                assertEquals(checkpoint, dao.bookmarks(book.bookId).first().single().locator)
                assertEquals(checkpoint, source.library.detachedPdfs().first().single().checkpoint)
                assertArrayEquals(pdf, File(source.root, "books/${book.assetSha256}.pdf").readBytes())
                assertTrue(runCatching { source.library.importedPdf(book.bookId) }.isFailure)
            }
            val output = if (legacy) File(context.cacheDir, "pdf-return.kanabk") else archive
            val result = source.library.backupOperation().run(object : BackupDestination {
                override fun open() = output.outputStream()
                override fun remove() = output.delete()
            }, Category.full)
            assertTrue(result.toString(), result is BackupResult.Success)
            pdfClient.verify()
        } finally {
            closeLib(source)
        }
    }

    @Test
    fun mixedFormatBackupRestoreRoundTrip() = runBlocking {
        val source = newLibrary()
        try {
            val sourceDao = source.db.libraryDao()

            // ---------- IMPORT ALL SIX FORMATS ----------
            val epubBytes = assetBytes("alice.epub")
            val pdfBytes = assetBytes("text.pdf")
            val fb2Bytes = assetBytes("kana4a8c52.fb2")
            val fb2ZipBytes = assetBytes("kana4a8c52.fb2.zip")
            val mobiBytes = assetBytes("frankenstein.mobi")
            val azw3Bytes = assetBytes("alice.azw3")

            assertEquals(ImportResult.Added, source.library.importBook("alice.epub") { epubBytes.inputStream() })
            assertEquals(ImportResult.Added, source.library.importBook("text.pdf") { pdfBytes.inputStream() })
            assertEquals(ImportResult.Added, source.library.importBook("kana4a8c52.fb2") { fb2Bytes.inputStream() })
            assertEquals(ImportResult.Added, source.library.importBook("kana4a8c52.fb2.zip") { fb2ZipBytes.inputStream() })
            assertEquals(ImportResult.Added, source.library.importBook("frankenstein.mobi") { mobiBytes.inputStream() })
            assertEquals(ImportResult.Added, source.library.importBook("alice.azw3") { azw3Bytes.inputStream() })

            val sourceShelf = sourceDao.library().first()
            assertEquals(6, sourceShelf.size)

            val sourceAssets = sourceDao.files().associateBy { it.sha256 }

            // Find books by source name (format alone collides for fb2/fb2.zip).
            val epubShelf = shelfBySourceName(sourceShelf, "alice.epub")
            val pdfShelf = shelfBySourceName(sourceShelf, "text.pdf")
            val fb2Shelf = shelfBySourceName(sourceShelf, "kana4a8c52.fb2")
            val fb2ZipShelf = shelfBySourceName(sourceShelf, "kana4a8c52.fb2.zip")
            val mobiShelf = shelfBySourceName(sourceShelf, "frankenstein.mobi")
            val azw3Shelf = shelfBySourceName(sourceShelf, "alice.azw3")

            // ---------- POPULATE READING DATA ----------
            // EPUB
            val epubBook = epubShelf.book
            val epubId = epubBook.bookId
            val epubLoc = source.library.openBook(epubId).use { opened ->
                val pub = opened.publication
                val loc = checkNotNull(pub.locatorFromLink(pub.readingOrder.first()))
                SavedLocation(loc.copy(
                    title = "Chapter 1",
                    locations = loc.locations.copy(progression = 0.25, totalProgression = 0.5),
                ))
            }
            source.library.recordReading(epubBook, 1000L, epubLoc)
            source.library.saveBookmark(epubBook, epubLoc, "Chapter 1", 0, 1000L)
            source.library.saveHighlight(
                epubId,
                epubLoc.locator.copy(
                    text = org.readium.r2.shared.publication.Locator.Text(highlight = "highlighted text")
                ),
                "Chapter 1", 0, HighlightColor.Blue, "A note"
            )

            // FB2
            val fb2Book = fb2Shelf.book
            val fb2Id = fb2Book.bookId
            val fb2Loc = source.library.openBook(fb2Id).use { opened ->
                val pub = opened.publication
                val loc = checkNotNull(pub.locatorFromLink(pub.readingOrder.first()))
                SavedLocation(loc)
            }
            source.library.recordReading(fb2Book, 2000L, fb2Loc)

            // MOBI
            val mobiBook = mobiShelf.book
            val mobiId = mobiBook.bookId
            val mobiLoc = source.library.openBook(mobiId).use { opened ->
                val pub = opened.publication
                val loc = checkNotNull(pub.locatorFromLink(pub.readingOrder.first()))
                SavedLocation(loc.copy(
                    locations = loc.locations.copy(progression = 0.5, totalProgression = 0.75),
                ))
            }
            source.library.recordReading(mobiBook, 3000L, mobiLoc)
            source.library.saveBookmark(mobiBook, mobiLoc, "Mobi chapter", 1, 3000L)

            // AZW3
            val azw3Book = azw3Shelf.book
            val azw3Id = azw3Book.bookId
            val azw3Loc = source.library.openBook(azw3Id).use { opened ->
                val pub = opened.publication
                val loc = checkNotNull(pub.locatorFromLink(pub.readingOrder.first()))
                SavedLocation(loc)
            }
            source.library.recordReading(azw3Book, 4000L, azw3Loc)

            // PDF: history only (openBook unsupported for PDF readingFormat)
            val pdfBook = pdfShelf.book
            val pdfId = pdfBook.bookId
            source.library.recordReading(pdfBook, 5000L, null)

            // ---------- BACKUP ----------
            val backupFile = File(source.root, "mixed-backup.kanabk")
            val destination = object : BackupDestination {
                override fun open() = backupFile.outputStream()
                override fun remove() = backupFile.delete()
            }

            val backupResult = source.library.backupOperation().run(destination, Category.full)
            assertTrue("Backup should succeed: $backupResult", backupResult is BackupResult.Success)
            assertTrue(backupFile.isFile)
            assertTrue(backupFile.length() > 0)
            println("Backup size: ${backupFile.length()} bytes")

            // ---------- TARGET LIBRARY (RESTORE) ----------
            val target = newLibrary()
            try {
                val targetDao = target.db.libraryDao()
                assertEquals(0, targetDao.library().first().size)

                val input = BackupInput { backupFile.inputStream() }

                // Inspect first.
                val preview = target.library.restoreOperation().inspect(input, Category.full, replace = false)
                assertEquals(6, preview.books)
                println("Restore preview: books=${preview.books}, newBooks=${preview.newBooks}, existingBooks=${preview.existingBooks}")

                // Restore.
                val restoreResult = target.library.restoreOperation().restore(
                    input,
                    RestoreOptions(Category.full, replace = false)
                )
                assertTrue("Restore should succeed: $restoreResult", restoreResult is RestoreResult.Success)
                pdfClient.verify()
                val restoreSuccess = restoreResult as RestoreResult.Success
                assertEquals(Recovery.NONE, restoreSuccess.recovery)

                // Verify all six formats present in target.
                val targetShelf = targetDao.library().first()
                assertEquals(6, targetShelf.size)
                val targetFormats = targetShelf.map { it.format }.toSet()
                assertTrue("Missing epub", "epub" in targetFormats)
                assertTrue("Missing pdf", "pdf" in targetFormats)
                assertTrue("Missing fb2", "fb2" in targetFormats)
                assertTrue("Missing mobi", "mobi" in targetFormats)
                assertTrue("Missing azw3", "azw3" in targetFormats)

                // Verify hashes match source (by assetSha256, preserved across restore).
                val targetAssets = targetDao.files().associateBy { it.sha256 }
                val sourceAssetDigests = sourceAssets.keys.toSet()
                val targetAssetDigests = targetAssets.keys.toSet()
                assertEquals(sourceAssetDigests, targetAssetDigests)

                for ((sha, asset) in targetAssets) {
                    val sourceAsset = sourceAssets.getValue(sha)
                    assertEquals("Source SHA mismatch for $sha", sourceAsset.sourceSha256, asset.sourceSha256)
                    assertEquals("Format mismatch for $sha", sourceAsset.format, asset.format)
                }

                // Verify metadata matches (by assetSha256).
                val targetBookByAsset = targetShelf.associateBy { it.book.assetSha256 }
                val sourceBookByAsset = sourceShelf.associateBy { it.book.assetSha256 }
                assertEquals(sourceBookByAsset.keys.toSet(), targetBookByAsset.keys.toSet())

                for ((assetSha, srcShelf) in sourceBookByAsset) {
                    val tgtShelf = targetBookByAsset.getValue(assetSha)
                    assertEquals("Title mismatch for $assetSha", srcShelf.book.title, tgtShelf.book.title)
                    assertEquals("Author mismatch for $assetSha", srcShelf.book.authorLine, tgtShelf.book.authorLine)
                    assertEquals("Format mismatch for $assetSha", srcShelf.format, tgtShelf.format)
                }

                // Verify reading data restored (lookup target book IDs by assetSha256).
                val epubAssetSha = epubShelf.book.assetSha256
                val fb2AssetSha = fb2Shelf.book.assetSha256
                val mobiAssetSha = mobiShelf.book.assetSha256
                val azw3AssetSha = azw3Shelf.book.assetSha256
                val pdfAssetSha = pdfShelf.book.assetSha256

                val epubTargetId = targetBookByAsset.getValue(epubAssetSha).book.bookId
                val fb2TargetId = targetBookByAsset.getValue(fb2AssetSha).book.bookId
                val mobiTargetId = targetBookByAsset.getValue(mobiAssetSha).book.bookId
                val azw3TargetId = targetBookByAsset.getValue(azw3AssetSha).book.bookId
                val pdfTargetId = targetBookByAsset.getValue(pdfAssetSha).book.bookId

                val epubState = requireNotNull(targetDao.readingState(epubTargetId))
                assertEquals(1000L, epubState.lastReadAt)
                assertNotNull(epubState.locator)

                val fb2State = requireNotNull(targetDao.readingState(fb2TargetId))
                assertEquals(2000L, fb2State.lastReadAt)

                val mobiState = requireNotNull(targetDao.readingState(mobiTargetId))
                assertEquals(3000L, mobiState.lastReadAt)

                val azw3State = requireNotNull(targetDao.readingState(azw3TargetId))
                assertEquals(4000L, azw3State.lastReadAt)

                val pdfState = requireNotNull(targetDao.readingState(pdfTargetId))
                assertEquals(5000L, pdfState.lastReadAt)

                // Verify bookmarks and highlights restored.
                val epubBookmarks = targetDao.bookmarks(epubTargetId).first()
                assertEquals(1, epubBookmarks.size)

                val epubHighlights = targetDao.highlights(epubTargetId).first()
                assertEquals(1, epubHighlights.size)

                val mobiBookmarks = targetDao.bookmarks(mobiTargetId).first()
                assertEquals(1, mobiBookmarks.size)

                // Verify publication reopening in target.
                target.library.openBook(epubTargetId).use { opened ->
                    assertTrue(opened.publication.readingOrder.isNotEmpty())
                    val saved = SavedLocation.decode(opened.readingState?.locator, epubAssetSha)
                    assertNotNull(saved)
                }
                target.library.openBook(fb2TargetId).use { opened ->
                    assertTrue(opened.publication.readingOrder.isNotEmpty())
                }
                target.library.openBook(mobiTargetId).use { opened ->
                    assertTrue(opened.publication.readingOrder.isNotEmpty())
                }
                target.library.openBook(azw3TargetId).use { opened ->
                    assertTrue(opened.publication.readingOrder.isNotEmpty())
                }

                // ---------- DEDUPLICATION: RESTORE SAME ARCHIVE AGAIN ----------
                val input2 = BackupInput { backupFile.inputStream() }
                val preview2 = target.library.restoreOperation().inspect(input2, Category.full, replace = false)
                println("Second restore preview: books=${preview2.books}, newBooks=${preview2.newBooks}, existingBooks=${preview2.existingBooks}")
                assertEquals(0, preview2.newBooks)
                assertEquals(6, preview2.existingBooks)

                val restoreResult2 = target.library.restoreOperation().restore(
                    input2,
                    RestoreOptions(Category.full, replace = false)
                )
                assertTrue("Second restore should succeed: $restoreResult2", restoreResult2 is RestoreResult.Success)
                val restoreSuccess2 = restoreResult2 as RestoreResult.Success

                val targetShelfAfter = targetDao.library().first()
                assertEquals(6, targetShelfAfter.size)
                assertEquals(0, restoreSuccess2.counts.restored)
                assertEquals(0, restoreSuccess2.counts.merged)
                assertEquals(0, restoreSuccess2.counts.unresolved)

                val targetAssetsAfter = targetDao.files().associateBy { it.sha256 }
                assertEquals(sourceAssetDigests, targetAssetsAfter.keys.toSet())

                println("Mixed format backup/restore round trip PASSED")
            } finally {
                closeLib(target)
            }
        } finally {
            closeLib(source)
        }
    }
}
