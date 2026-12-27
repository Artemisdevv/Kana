package com.artemis.ebookreader

import com.artemis.ebookreader.pdf.reader.GuardedPdfSession
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.graphics.PointF
import android.graphics.BitmapFactory
import android.net.Uri
import android.system.Os
import android.view.View
import androidx.fragment.app.FragmentContainerView
import androidx.fragment.app.commitNow
import androidx.lifecycle.withResumed
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.data.library.Book
import com.artemis.ebookreader.data.library.Bookmark
import com.artemis.ebookreader.data.library.Highlight
import com.artemis.ebookreader.data.storage.copyAndHash
import com.artemis.ebookreader.formats.BookFormats
import com.artemis.ebookreader.formats.ConversionDetail
import com.artemis.ebookreader.formats.ConversionFailure
import com.artemis.ebookreader.formats.ConversionProblem
import com.artemis.ebookreader.data.library.BookFormat
import com.artemis.ebookreader.data.library.ImportSummary
import com.artemis.ebookreader.data.library.PdfLibraryIntegration
import com.artemis.ebookreader.data.library.displayName
import com.artemis.ebookreader.data.library.matchesSearch
import com.artemis.ebookreader.data.preferences.BookDisplayName
import com.artemis.ebookreader.data.library.PdfPageProgress
import com.artemis.ebookreader.data.library.decodePdfPosition
import com.artemis.ebookreader.data.library.pdfPageProgress
import com.artemis.ebookreader.pdf.reader.PdfReaderPreferences
import com.artemis.ebookreader.pdf.reader.PdfReadingPosition
import com.artemis.ebookreader.data.library.DeleteFailure
import com.artemis.ebookreader.data.library.HighlightColor
import com.artemis.ebookreader.data.library.ImportResult
import com.artemis.ebookreader.data.library.LibraryDatabase
import com.artemis.ebookreader.data.library.LibraryRepository
import com.artemis.ebookreader.data.library.RenameResult
import com.artemis.ebookreader.data.library.StorageCategory
import com.artemis.ebookreader.data.library.StoragePaths
import com.artemis.ebookreader.data.library.IntegrityIssueKind
import com.artemis.ebookreader.data.library.scanLibraryStorage
import com.artemis.ebookreader.feature.history.groupHistory
import com.artemis.ebookreader.feature.reader.ReaderActivity
import com.artemis.ebookreader.feature.reader.ReaderPageTurns
import com.artemis.ebookreader.publication.BookFailure
import com.artemis.ebookreader.publication.BookProblem
import com.artemis.ebookreader.publication.SavedLocation
import com.artemis.ebookreader.publication.bookmarkPoint
import com.artemis.ebookreader.publication.matchesBookmarkFallback
import com.artemis.ebookreader.publication.resumeLocator
import com.artemis.ebookreader.publication.withChapterBreaks
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.readium.r2.navigator.epub.EpubNavigatorFactory
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.navigator.epub.EpubPreferences
import org.readium.r2.navigator.input.TapEvent
import org.readium.r2.shared.ExperimentalReadiumApi
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.util.Url
import org.readium.r2.shared.util.mediatype.MediaType
import org.readium.r2.shared.util.use

class ReadingWorkflowTest {
    private val pdfClient = PdfClientMappings()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "workflow-${UUID.randomUUID()}.db"
    private val files = File(context.cacheDir, name)
    private lateinit var database: LibraryDatabase
    private lateinit var library: LibraryRepository

    @Before
    fun openDatabase() {
        database = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
        library = LibraryRepository(context, database.libraryDao(), files)
    }

    @After
    fun removeDatabase() {
        database.close()
        context.deleteDatabase(name)
        files.deleteRecursively()
    }

    @Test
    fun concurrentDuplicatesKeepOnePersistentBookAndCover() = runBlocking {
        val content = epub("Harbor Test")
        val first = async { library.importBook("first.epub") { content.inputStream() } }
        val second = async { library.importBook("renamed.epub") { content.inputStream() } }
        assertEquals(setOf(ImportResult.Added, ImportResult.Duplicate), setOf(first.await(), second.await()))
        val before = library.library.first().single()
        assertEquals("Harbor Test", before.book.title)
        assertEquals("Test Author", before.book.authorLine)
        assertTrue(library.cover(before.book.assetSha256).isFile)
        database.close()
        openDatabase()
        assertEquals(before, library.library.first().single())
        library.openBook(before.book.bookId).use {
            assertEquals(2, it.publication.readingOrder.size)
            assertNull(it.readingState)
        }
    }

    @Test
    fun pdfImportsShareTheLibraryAndRetainAnIndependentPageCheckpoint() = runBlocking {
        files.mkdirs()
        val report = File(files, "Report.pdf").apply {
            writeBytes(pdf(info = "/Title (Field report) /Author (R. Author)", language = "fr-CA"))
        }
        val epub = File(files, "Existing.epub").apply { writeBytes(epub("Existing EPUB")) }
        val unreadable = File(files, "Unavailable.pdf")
        val corrupt = File(files, "Corrupt.pdf").apply { writeText("%PDF-1.4\nMissing pages") }
        val uris = listOf(report, epub, unreadable, corrupt, report).map(Uri::fromFile)
        assertEquals(ImportSummary(2, 1, 0, 2), library.importBooks(uris))
        pdfClient.verify()
        val entry = library.library.first().single { it.format == "pdf" }
        val book = entry.book
        assertEquals("Field report", book.title)
        assertEquals("R. Author", book.authorLine)
        assertEquals("fr-CA", book.language)
        assertEquals(2, book.pdfPageCount)
        assertEquals("Report.pdf", book.originalFilename)
        assertEquals(report.length(), entry.fileSize)
        assertTrue(entry.matchesSearch("PDF"))
        assertTrue(entry.matchesSearch("author"))
        assertEquals(BookFormat.Pdf, library.formatOf(book.bookId))
        val thumbnail = BitmapFactory.decodeFile(library.cover(book.assetSha256).path)
        assertNotNull(thumbnail)
        assertEquals(512, thumbnail.width)
        assertEquals(256, thumbnail.height)
        thumbnail.recycle()
        expect(BookProblem.Unsupported) { library.openBook(book.bookId).close() }
        expect(BookProblem.Unsupported) { library.openPaginationPublication(book.assetSha256).close() }
        assertTrue(library.library.first().single { it.book.bookId == book.bookId }.available)

        val fallback = File(files, "Untitled fixture.pdf").apply { writeBytes(pdf()) }
        assertEquals(ImportResult.Added, library.importBook(Uri.fromFile(fallback)))
        val blank = library.library.first().single { it.book.sourceName == fallback.name }.book
        assertEquals("Untitled fixture", blank.displayName(BookDisplayName.BookTitle))
        assertEquals("", blank.authorLine)
        assertNull(blank.language)

        val point = PdfReadingPosition(page = 1, x = .34f, y = .65f, zoom = 2f)
        val (_, token) = checkNotNull(library.pdfCheckpoint(book.bookId))
        library.recordPdfReading(book.bookId, token, true, point, 100)
        assertEquals(book, library.history.first().single().book)
        assertEquals(book, library.recent.first().single().book)
        val details = checkNotNull(library.details(book.bookId).first())
        // Page-based progress: page index 1 (0-based) of 2 = page 2 of 2, the final page.
        assertEquals(PdfPageProgress(2, 2), details.shelf.pdfPageProgress())
        assertEquals(1.0, details.shelf.pdfPageProgress()!!.fraction, 0.0001)
        // PDFs no longer store the page-position string as section/chapter.
        assertNull(details.chapter)
        assertNull(database.paginationCacheDao().read(book.assetSha256, "any"))

        database.close()
        openDatabase()
        assertEquals(point, library.pdfCheckpoint(book.bookId)?.first)
        val reset = checkNotNull(library.resetReading(book.bookId))
        library.recordPdfReading(book.bookId, token, false, point, 200)
        assertTrue(library.history.first().isEmpty())
        library.undoReset(reset)
        assertEquals(point, library.pdfCheckpoint(book.bookId)?.first)
        assertNotNull(library.deleteBook(book.bookId))
        assertFalse(library.cover(book.assetSha256).exists())
        assertFalse(File(files, "books/${book.assetSha256}.pdf").exists())
        assertTrue(library.history.first().isEmpty())
        assertTrue(library.recent.first().isEmpty())
    }

    @Test
    fun pdfPageProgressReportsFirstPageFraction() = runBlocking {
        files.mkdirs()
        val report = File(files, "Report.pdf").apply {
            writeBytes(pdf(info = "/Title (Field report) /Author (R. Author)", language = "fr-CA"))
        }
        assertEquals(ImportResult.Added, library.importBook(Uri.fromFile(report)))
        val book = library.library.first().single { it.format == "pdf" }.book
        assertEquals(2, book.pdfPageCount)

        // Page index 0 (0-based) of 2 = page 1 of 2.
        val point = PdfReadingPosition(page = 0, x = 0.1f, y = 0.2f, zoom = 1.5f)
        val (_, token) = checkNotNull(library.pdfCheckpoint(book.bookId))
        library.recordPdfReading(book.bookId, token, true, point, 100)

        val details = checkNotNull(library.details(book.bookId).first())
        assertEquals(PdfPageProgress(1, 2), details.shelf.pdfPageProgress())
        assertEquals(0.5, details.shelf.pdfPageProgress()!!.fraction, 0.0001)
        // Exact resume: position, zoom and pan preserved.
        assertEquals(point, library.pdfCheckpoint(book.bookId)?.first)
    }

    @Test
    fun pdfCheckpointDecodesLegacyFormatWithoutCurrentPageIndex() = runBlocking {
        // Old format: "pdf:1:page:x:y:zoom" (6 parts, no currentPageIndex field).
        val legacy = "pdf:1:1:0.34:0.65:2.0"
        val position = decodePdfPosition(legacy)!!
        assertEquals(1, position.page)
        assertEquals(0.34f, position.x)
        assertEquals(0.65f, position.y)
        assertEquals(2f, position.zoom)
        // Legacy format defaults currentPageIndex to page.
        assertEquals(1, position.currentPageIndex)

        // New format: "pdf:2:page:x:y:zoom:currentPageIndex" (7 parts).
        val current = "pdf:2:1:0.34:0.65:2.0:0"
        val currentPosition = decodePdfPosition(current)!!
        assertEquals(0, currentPosition.currentPageIndex)

        // Invalid formats are rejected.
        assertNull(decodePdfPosition("pdf:3:1:0.34:0.65:2.0"))
        assertNull(decodePdfPosition("pdf:1:1:0.34:0.65"))
        assertNull(decodePdfPosition("not-a-checkpoint"))
    }

    @Test
    fun optInHistoryStoresOnlyTheSourceAndViewportAndHidesWhenDisabled() = runBlocking {
        val preferences = PdfReaderPreferences(context)
        val previous = preferences.externalHistory
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val dao = database.libraryDao()
        val integration = PdfLibraryIntegration(context, library, dao, scope)
        val uri = Uri.parse("content://invalid.kana.test/reading.pdf")
        suspend fun verified() = (integration.pdfReadingSession(null, uri) as GuardedPdfSession).also {
            assertNull(it.position)
            assertTrue(it.opened("a".repeat(64)))
        }
        val point = PdfReadingPosition(1, .3f, .4f, 2.2f)
        try {
            preferences.externalHistory = false
            verified().save(point, 3, "Reading.pdf")
            withContext(Dispatchers.Main) { Unit }
            assertNull(dao.externalPdfReading(uri.toString()))
            assertTrue(library.externalPdfHistory.first().isEmpty())

            preferences.externalHistory = true
            verified().save(point, 3, "Reading.pdf")
            val saved = withTimeout(5_000) { library.externalPdfHistory.first { it.size == 1 }.single() }
            assertEquals(uri.toString(), saved.uri)
            assertFalse(saved.ownsReadGrant)
            assertEquals(point, verified().position)
            assertTrue(library.library.first().isEmpty())
            assertTrue(library.recent.first().isEmpty())

            preferences.externalHistory = false
            assertTrue(library.externalPdfHistory.first().isEmpty())
            assertNull(integration.pdfReadingSession(null, uri)?.position)
            integration.removeExternalReading(uri)
            assertNull(dao.externalPdfReading(uri.toString()))
        } finally {
            scope.cancel()
            preferences.externalHistory = previous
        }
    }

    @Test
    fun renamePreservesIdentityReadingDataAndByteForByteExport() = runBlocking {
        val book = add("Rename fixture")
        val other = add("Existing filename")
        val checkpoint = secondChapter(book)
        library.recordReading(book, 100, checkpoint)
        val bookmark = library.saveBookmark(book, checkpoint, "Second chapter", 1, 200)
        val before = database.libraryDao().readingState(book.bookId)
        val source = File(files, "books/${book.assetSha256}.epub")
        val bytes = source.readBytes()

        assertEquals(RenameResult.Conflict, library.renameBook(book.bookId, checkNotNull(other.sourceName).uppercase()))
        assertEquals(RenameResult.InvalidName, library.renameBook(book.bookId, "../bad"))
        assertEquals(RenameResult.Renamed, library.renameBook(book.bookId, "Renamed.EPUB"))
        val renamed = checkNotNull(library.details(book.bookId).first()).shelf.book
        assertEquals(book.copy(sourceName = "Renamed.epub"), renamed)
        assertEquals(before, database.libraryDao().readingState(book.bookId))
        assertEquals(bookmark, library.bookmarks(renamed).first().single().record)
        assertEquals(ImportResult.Duplicate, library.importBook("different.epub") { bytes.inputStream() })

        val exported = ByteArrayOutputStream()
        library.writeBookCopy(book.bookId) { exported }
        assertArrayEquals(bytes, exported.toByteArray())
        assertArrayEquals(bytes, source.readBytes())
    }

    @Test
    fun progressResetRejectsWritesFromAnEarlierReaderEvenAfterReopening() = runBlocking {
        val book = add("Stale locator")
        val checkpoint = secondChapter(book)
        library.openBook(book.bookId).use { old ->
            library.recordReading(old, 100, checkpoint)
            library.saveBookmark(book, checkpoint, "Second chapter", 1, 120)
            assertNotNull(library.resetReading(book.bookId))
            library.recordReading(old, 150, null)
            assertTrue(library.history.first().isEmpty())

            library.openBook(book.bookId).use { fresh ->
                assertNull(fresh.readingState)
                library.recordReading(fresh, 200, null)
                library.recordReading(old, 250, checkpoint)
                val restored = checkNotNull(database.libraryDao().readingState(book.bookId))
                assertNull(restored.locator)
                assertEquals(200L, restored.lastReadAt)
            }
            assertEquals(1, checkNotNull(library.details(book.bookId).first()).bookmarkCount)
        }
    }

    @Test
    fun deletionRollsBackStagedFilesWhenRoomFailsThenCleansOwnedData() = runBlocking {
        val book = add("Safe deletion")
        val original = File(files, "original.epub").apply {
            writeBytes(File(files, "books/${book.assetSha256}.epub").readBytes())
        }
        val chapter = secondChapter(book)
        library.recordReading(book, 100, chapter)
        library.saveBookmark(book, chapter, "Second chapter", 1, 200)

        database.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER block_book_delete BEFORE DELETE ON imported_files
            BEGIN SELECT RAISE(ABORT, 'forced test failure'); END
        """.trimIndent())
        val failure = runCatching { library.deleteBook(book.bookId) }.exceptionOrNull() as DeleteFailure
        assertFalse(failure.recoveryPending)
        assertArrayEquals(original.readBytes(), File(files, "books/${book.assetSha256}.epub").readBytes())
        assertTrue(library.cover(book.assetSha256).isFile)
        assertEquals(1, library.history.first().size)
        assertEquals(1, library.bookmarks(book).first().size)

        database.openHelper.writableDatabase.execSQL("DROP TRIGGER block_book_delete")
        assertFalse(checkNotNull(library.deleteBook(book.bookId)).cleanupPending)
        assertTrue(original.isFile)
        assertFalse(File(files, "books/${book.assetSha256}.epub").exists())
        assertFalse(library.cover(book.assetSha256).exists())
        assertNull(library.details(book.bookId).first())
        assertNull(database.libraryDao().readingState(book.bookId))
        assertTrue(library.bookmarks(book).first().isEmpty())
        assertTrue(library.history.first().isEmpty())
        assertTrue(library.recent.first().isEmpty())
    }

    @Test
    fun startupRestoresStagedFilesFromAnInterruptedDeletion() = runBlocking {
        val book = add("Deletion recovery")
        val source = File(files, "books/${book.assetSha256}.epub")
        val cover = library.cover(book.assetSha256)
        val trash = File(files, "book-trash").apply { mkdirs() }
        assertTrue(source.renameTo(File(trash, source.name)))
        assertTrue(cover.renameTo(File(trash, cover.name)))
        val reopened = LibraryRepository(context, database.libraryDao(), files)
        reopened.recover()
        assertTrue(source.isFile)
        assertTrue(cover.isFile)
        assertTrue(reopened.library.first().single().available)
    }

    @Test
    fun cancellingOneSelectedCopyLeavesCompletedExportsAndImportedFilesIntact() = runBlocking {
        val first = add("Completed export")
        val second = add("Cancelled export")
        val firstCopy = ByteArrayOutputStream()
        library.writeBookCopy(first.bookId) { firstCopy }
        val firstSource = File(files, "books/${first.assetSha256}.epub")
        val secondSource = File(files, "books/${second.assetSha256}.epub")
        val secondBytes = secondSource.readBytes()
        val failure = runCatching {
            var checks = 0
            library.writeBookCopy(second.bookId, checkCancellation = {
                if (++checks > 1) throw CancellationException("Fixture cancellation")
            }) { ByteArrayOutputStream() }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertArrayEquals(firstSource.readBytes(), firstCopy.toByteArray())
        assertArrayEquals(secondBytes, secondSource.readBytes())
        assertEquals(setOf(first.bookId, second.bookId), library.library.first().map { it.book.bookId }.toSet())
    }

    @Test
    fun aSelectedBookDeletionFailureLeavesThatBookAvailableForRetry() = runBlocking {
        val first = add("First selected deletion")
        val second = add("Second selected deletion")
        val position = secondChapter(second)
        library.recordReading(second, 100, position)
        library.saveBookmark(second, position, "Second chapter", 1, 120)
        database.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER fail_second_delete BEFORE DELETE ON imported_files
            WHEN OLD.sha256 = '${second.assetSha256}'
            BEGIN SELECT RAISE(ABORT, 'forced per-book failure'); END
        """.trimIndent())
        val deleted = library.deleteBook(first.bookId)
        val failed = runCatching { library.deleteBook(second.bookId) }.exceptionOrNull()
        assertNotNull(deleted)
        assertTrue(failed is DeleteFailure)
        assertEquals(second.bookId, library.library.first().single().book.bookId)
        assertTrue(File(files, "books/${second.assetSha256}.epub").isFile)
        assertEquals(1, library.bookmarks(second).first().size)
        assertEquals(second.bookId, library.history.first().single().book.bookId)
        database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_second_delete")
        assertNotNull(library.deleteBook(second.bookId))
        assertTrue(library.library.first().isEmpty())
    }

    @Test
    fun nativeLocatorSurvivesDatabaseReopenAndRestoresMatchingChapter() = runBlocking {
        val book = add("Resume Test")
        val saved = library.openBook(book.bookId).use { opened ->
            val publication = opened.publication
            val chapter = checkNotNull(publication.locatorFromLink(publication.readingOrder[1]))
            val page = chapter.copy(locations = chapter.locations.copy(progression = 0.6, totalProgression = 0.8))
            val anchor = chapter.copy(text = Locator.Text(highlight = "The harbor lamp was visible."))
            SavedLocation(page, anchor, "portrait")
        }
        val encoded = saved.encode(book.assetSha256)
        assertEquals(saved, SavedLocation.decode(encoded, book.assetSha256))
        assertNull(SavedLocation.decode(encoded, "different digest"))
        assertNull(SavedLocation.decode("broken json", book.assetSha256))
        val future = JSONObject(encoded).put("version", 999).toString()
        assertNull(SavedLocation.decode(future, book.assetSha256))

        library.recordReading(book, 100, saved)
        database.close()
        openDatabase()
        library.openBook(book.bookId).use { opened ->
            val state = checkNotNull(opened.readingState)
            val decoded = SavedLocation.decode(state.locator, book.assetSha256)
            assertEquals(saved.locator, opened.publication.resumeLocator(decoded, "portrait", state.progression))
            assertEquals(saved.reflowAnchor, opened.publication.resumeLocator(decoded, "landscape", state.progression))
            assertNotNull(opened.publication.resumeLocator(null, "portrait", state.progression))
            assertNull(opened.publication.resumeLocator(null, "portrait", null))
        }
    }

    @OptIn(ExperimentalReadiumApi::class)
    @Test
    fun paginatedNavigatorTurnsForwardBackwardAndViaTocForBothChapterStructures() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        for (title in listOf("Separate spine", "Shared spine", "FB2 novel", "MOBI novel")) {
            val sharedSpine = title == "Shared spine"
            val fb2 = title == "FB2 novel"
            val mobi = title == "MOBI novel"
            val (source, filename) = when {
                fb2 -> novelFb2(title).toByteArray() to "$title.fb2"
                mobi -> mobiNovel(title) to "$title.mobi"
                else -> epub(title, sharedSpine) to "$title.epub"
            }
            assertEquals(ImportResult.Added, library.importBook(filename) { source.inputStream() })
            val book = library.library.first().single { it.book.title == title }.book
            val activity = instrumentation.startActivitySync(
                Intent(context, ReaderActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ) as ReaderActivity
            try {
                library.openBook(book.bookId).use { opened ->
                    val publication = opened.publication
                    assertEquals(if (sharedSpine) 1 else 2, publication.readingOrder.size)
                    val firstResource = checkNotNull(publication.get(publication.readingOrder.first()))
                        .use { checkNotNull(it.read().getOrNull()).decodeToString() }
                    assertEquals(sharedSpine, firstResource.contains(":where([id=\"two\"]){break-before:column}"))
                    val factory = EpubNavigatorFactory(publication).createFragmentFactory(
                        initialLocator = null,
                        initialPreferences = EpubPreferences(scroll = false),
                    )
                    withContext(Dispatchers.Main) {
                        val navigator = withTimeout(10_000) {
                            activity.lifecycle.withResumed {
                                val host = FragmentContainerView(activity).apply { id = View.generateViewId() }
                                activity.setContentView(host)
                                activity.supportFragmentManager.fragmentFactory = factory
                                val fragment = factory.instantiate(activity.classLoader, EpubNavigatorFragment::class.java.name)
                                    as EpubNavigatorFragment
                                activity.supportFragmentManager.commitNow { add(host.id, fragment) }
                                fragment
                            }
                        }
                        try {
                            awaitChapterPage(navigator, "First chapter")
                            val turns = ReaderPageTurns(navigator)
                            val viewport = navigator.publicationView
                            val center = TapEvent(PointF(viewport.width * 0.5f, viewport.height * 0.5f))
                            val next = center.copy(point = PointF(viewport.width * 0.85f, center.point.y))
                            val previous = center.copy(point = PointF(viewport.width * 0.15f, center.point.y))
                            assertFalse(turns.onTap(center))
                            assertTrue(turns.onTap(next))
                            awaitChapterPage(navigator, "Second chapter")
                            assertTrue(turns.onTap(previous))
                            awaitChapterPage(navigator, "First chapter")
                            assertTrue(navigator.go(publication.tableOfContents[1]))
                            awaitChapterPage(navigator, "Second chapter")
                            if (fb2 || mobi) {
                                navigator.submitPreferences(EpubPreferences(
                                    scroll = false, publisherStyles = false, fontSize = 1.3,
                                    fontFamily = org.readium.r2.navigator.preferences.FontFamily("serif"),
                                    theme = org.readium.r2.navigator.preferences.Theme.DARK,
                                ))
                                val select = """
                                    (function() {
                                        const p = document.querySelector('p');
                                        if (!p || !p.textContent.includes('tide')) return '';
                                        const range = document.createRange();
                                        range.selectNodeContents(p);
                                        const selection = window.getSelection();
                                        selection.removeAllRanges();
                                        selection.addRange(range);
                                        return selection.toString();
                                    })()
                                """.trimIndent()
                                withTimeout(10000) {
                                    while (navigator.evaluateJavascript(select) != JSONObject.quote("It returned with the tide.")) delay(100)
                                }
                                awaitChapterPage(navigator, "Second chapter")
                            }
                        } finally {
                            activity.supportFragmentManager.commitNow(allowStateLoss = true) { remove(navigator) }
                        }
                    }
                }
                val exported = ByteArrayOutputStream()
                library.writeBookCopy(book.bookId) { exported }
                assertArrayEquals(source, exported.toByteArray())
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
            }
        }
    }

    @OptIn(ExperimentalReadiumApi::class)
    private suspend fun awaitChapterPage(navigator: EpubNavigatorFragment, expected: String) {
        val visibleHeadings = """
            [...document.querySelectorAll('h1')].filter(heading => {
                const rect = heading.getBoundingClientRect();
                return rect.left >= 0 && rect.left < innerWidth && rect.top >= 0 && rect.top < innerHeight;
            }).map(heading => heading.textContent).join(',');
        """.trimIndent()
        withTimeout(12_000) {
            while (navigator.evaluateJavascript(visibleHeadings) != JSONObject.quote(expected)) delay(80)
        }
    }

    @Test
    fun chapterBreaksPreserveAuthoredCssAndIgnoreUntypedNestedSections() {
        val input = """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
            <head><style>#two{break-before:avoid}</style></head><body><article>
            <section id="one" epub:type="chapter"><h1>First</h1><p>A paragraph.</p></section>
            <section id="two" epub:type="chapter"><header><h1 id="title-two">Second</h1></header><p>Another paragraph.</p></section>
            <section id="aside"><h2>A subsection</h2><p>Unmarked text.</p></section>
            </article></body></html>
        """.trimIndent()
        val rendered = withChapterBreaks(input.toByteArray(), mapOf("one" to 1, "title-two" to 1, "aside" to 1))
            .decodeToString()
        assertTrue(rendered.contains(":where([id=\"two\"]){break-before:column}"))
        assertTrue(rendered.contains("</script><style>#two{break-before:avoid}</style>"))
        assertEquals(input, rendered.replace(Regex("<script>.*?</script>", RegexOption.DOT_MATCHES_ALL), ""))
        val untyped = input.replace(" epub:type=\"chapter\"", "")
        assertArrayEquals(untyped.toByteArray(), withChapterBreaks(untyped.toByteArray(), mapOf("one" to 1, "two" to 1)))
    }

    @Test
    fun historyUpdatesInPlaceAndSortsByMostRecentRead() = runBlocking {
        val first = add("First Book")
        val second = add("Second Book")
        assertTrue(library.history.first().isEmpty())
        library.recordReading(first, 100, null)
        library.recordReading(second, 200, null)
        assertEquals(second.bookId, library.recent.first().first().book.bookId)
        library.recordReading(first, 300, null)
        val history = library.history.first()
        assertEquals(listOf(first.bookId, second.bookId), history.map { it.book.bookId })
        assertEquals(listOf(300L, 200L), history.map { it.lastReadAt })
        assertEquals(first.bookId, library.recent.first().first().book.bookId)
    }

    @Test
    fun historyResetMakesBookUnreadInHomeAndHistoryAndPreservesTheImport() = runBlocking {
        val book = add("Reading Reset")
        val other = add("Other Reading")
        val location = secondChapter(book)
        val file = File(files, "books/${book.assetSha256}.epub")
        val cover = library.cover(book.assetSha256)
        val epubBytes = file.readBytes()
        val coverBytes = cover.readBytes()
        library.recordReading(other, 100, null)
        library.recordReading(book, 200, location)
        assertEquals(book.bookId, library.recent.first().first().book.bookId)

        assertNotNull(library.resetReading(book.bookId))
        assertEquals(listOf(other.bookId), library.history.first().map { it.book.bookId })
        assertEquals(listOf(other.bookId), library.recent.first().map { it.book.bookId })
        val inLibrary = library.library.first().single { it.book.bookId == book.bookId }
        assertEquals(book, inLibrary.book)
        assertTrue(inLibrary.available)
        assertEquals(0.0, inLibrary.progression)
        assertNull(inLibrary.lastReadAt)
        assertArrayEquals(epubBytes, file.readBytes())
        assertArrayEquals(coverBytes, cover.readBytes())
        val cleared = checkNotNull(database.libraryDao().readingState(book.bookId))
        assertNull(cleared.locator)
        assertNull(cleared.positionUpdatedAt)
        assertNull(cleared.section)

        library.recordReading(book, 250, location)
        assertEquals(cleared, database.libraryDao().readingState(book.bookId))
        library.openBook(book.bookId).use { opened ->
            assertNull(opened.readingState)
            assertNull(opened.publication.resumeLocator(null, "portrait", null))
        }
        library.recordReading(book, 300, null)
        assertEquals(listOf(book.bookId, other.bookId), library.history.first().map { it.book.bookId })
        assertEquals(300L, library.history.first().first().lastReadAt)
        assertNull(database.libraryDao().readingState(book.bookId)?.locator)
    }

    @Test
    fun undoRestoresTheEntireCheckpointAndOriginalOrdering() = runBlocking {
        val book = add("Restore Reading")
        val other = add("More Recent Reading")
        val location = secondChapter(book)
        library.recordReading(book, 100, location)
        library.recordReading(other, 200, null)
        val original = checkNotNull(database.libraryDao().readingState(book.bookId))

        val reset = checkNotNull(library.resetReading(book.bookId))
        library.undoReset(reset.copy(token = reset.token - 1))
        assertEquals(listOf(other.bookId), library.history.first().map { it.book.bookId })
        library.undoReset(reset)
        assertEquals(original, database.libraryDao().readingState(book.bookId))
        assertEquals(listOf(other.bookId, book.bookId), library.history.first().map { it.book.bookId })
        assertEquals(listOf(other.bookId, book.bookId), library.recent.first().map { it.book.bookId })
        library.openBook(book.bookId).use {
            assertEquals(location, SavedLocation.decode(it.readingState?.locator, book.assetSha256))
        }

        val earlier = checkNotNull(library.resetReading(book.bookId))
        library.recordReading(book, 300, null)
        library.undoReset(earlier)
        assertEquals(300L, library.history.first().first().lastReadAt)
        assertNull(database.libraryDao().readingState(book.bookId)?.locator)
        val latest = checkNotNull(library.resetReading(book.bookId))
        library.undoReset(earlier)
        assertEquals(listOf(other.bookId), library.history.first().map { it.book.bookId })
        library.undoReset(latest)
        assertEquals(300L, library.history.first().first().lastReadAt)
    }

    private suspend fun secondChapter(book: Book): SavedLocation = library.openBook(book.bookId).use { opened ->
        val chapter = checkNotNull(opened.publication.locatorFromLink(opened.publication.readingOrder[1]))
        SavedLocation(
            chapter.copy(
                title = "Second chapter",
                locations = chapter.locations.copy(progression = 0.6, totalProgression = 0.8),
            ),
        )
    }

    @Test
    fun homeLimitsToFiveAndHistoryGroupsByLocalDayAndSearches() = runBlocking {
        val zone = ZoneId.of("Asia/Kolkata")
        val times = listOf(
            "2026-11-22T17:00:00Z", "2026-11-22T17:30:00Z", "2026-11-22T18:00:00Z",
            "2026-11-22T18:20:00Z", "2026-11-22T18:35:00Z", "2026-11-22T19:00:00Z",
        )
        for ((index, time) in times.withIndex()) {
            val book = add("Volume ${index + 1}")
            library.recordReading(book, Instant.parse(time).toEpochMilli(), null)
        }
        val history = library.history.first()
        assertEquals(history.take(5), library.recent.first())
        val grouped = groupHistory(history, "", zone)
        assertEquals(listOf(LocalDate.of(2026, 11, 23), LocalDate.of(2026, 11, 22)), grouped.keys.toList())
        assertEquals(listOf(2, 4), grouped.values.map { it.size })
        assertEquals(history, grouped.values.flatten())
        assertEquals(listOf("Volume 3"), groupHistory(history, " VOLUME 3 ", zone).values.flatten().map { it.book.title })
        assertEquals(history, groupHistory(history, "test author", zone).values.flatten())
    }

    @Test
    fun bookmarksSurviveReopenAndHistoryResetAndSupportUndoAndCascade() = runBlocking {
        val book = add("Bookmarked book")
        val checkpoint = secondChapter(book)
        library.recordReading(book, 100, null)
        library.recordReading(book, 200, checkpoint)
        val marker = library.saveBookmark(book, checkpoint, "Second chapter", 1, 250)
        database.close()
        openDatabase()

        val stored = library.bookmarks(book).first().single()
        assertEquals(marker, stored.record)
        assertEquals(checkpoint.locator, stored.location.locator)
        val reset = checkNotNull(library.resetReading(book.bookId))
        assertEquals(marker, library.bookmarks(book).first().single().record)
        library.undoReset(reset)
        assertEquals(marker, library.bookmarks(book).first().single().record)

        assertTrue(library.removeBookmark(marker))
        assertTrue(library.bookmarks(book).first().isEmpty())
        assertEquals(marker, library.restoreBookmark(marker))
        assertEquals(marker, library.bookmarks(book).first().single().record)

        database.openHelper.writableDatabase.execSQL("DELETE FROM books WHERE bookId = ?", arrayOf(book.bookId))
        assertTrue(library.bookmarks(book).first().isEmpty())
    }

    @Test
    fun bookmarkTextPointDeduplicatesAfterLayoutChangesAndKeepsDistinctPassages() = runBlocking {
        val book = add("Bookmark anchors")
        val native = secondChapter(book).locator
        fun location(offset: Int, progression: Double, layout: String): SavedLocation {
            val locator = native.copy(locations = native.locations.copy(progression = progression))
            val point = mapOf("cssSelector" to "body > :nth-child(2)", "textNodeIndex" to 0, "charOffset" to offset)
            val anchor = locator.copy(
                locations = locator.locations.copy(otherLocations = mapOf("domRange" to mapOf("start" to point))),
                text = Locator.Text(highlight = "The harbor lamp was visible."),
            )
            return SavedLocation(locator, anchor, layout)
        }
        val original = location(4, 0.41, "portrait")
        val reflowed = location(4, 0.32, "landscape")
        val first = async { library.saveBookmarkWithResult(book, original, "Second chapter", 1, 100) }
        val second = async { library.saveBookmarkWithResult(book, reflowed, "Second chapter", 1, 200) }
        val firstSave = first.await()
        val secondSave = second.await()
        assertEquals(firstSave.bookmark.bookmarkId, secondSave.bookmark.bookmarkId)
        assertTrue(firstSave.inserted xor secondSave.inserted)
        assertEquals(4, library.bookmarks(book).first().single().location.bookmarkPoint?.charOffset)
        assertTrue(original.locator.matchesBookmarkFallback(location(4, 0.41001, "portrait").locator))
        assertFalse(original.locator.matchesBookmarkFallback(reflowed.locator))

        val earlier = library.saveBookmark(book, location(1, 0.12, "portrait"), "Second chapter", 1, 300)
        assertEquals(listOf(earlier.bookmarkId, firstSave.bookmark.bookmarkId), library.bookmarks(book).first().map { it.record.bookmarkId })
    }

    @Test
    fun storageInspectionAccountsForFilesOnceAndPreservesRecoveryCandidates() = runBlocking {
        val book = add("Storage fixture")
        val missing = add("Missing storage fixture")
        val missingPayload = File(files, "books/${missing.assetSha256}.epub")
        assertTrue(missingPayload.delete())
        val recorded = secondChapter(book)
        library.recordReading(book, 100, recorded)
        library.saveBookmark(book, recorded, "Chapter", 1, 120)

        val orphanDigest = "c".repeat(64)
        fun fixture(relative: String, bytes: Int) = File(files, relative).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(bytes) { 1 })
        }
        val lost = fixture("books/$orphanDigest.epub", 40)
        val orphanedCover = fixture("book-covers/$orphanDigest.jpg", 30)
        val scratch = fixture("book-staging/book-123.part", 20)
        val dictionary = fixture("no_backup/dictionary/wordnet.sqlite", 55)
        val reading = fixture("databases/ebook-reader.db-wal", 60)
        val preferences = fixture("datastore/reader_appearance.preferences_pb", 15)
        val webCache = fixture("cache/active-webview", 25)
        val unexpected = File(files, "book-staging/book-456.part")
        Os.symlink(lost.path, unexpected.path)

        val paths = StoragePaths(
            files, File(files, "books"), File(files, "book-covers"), File(files, "book-staging"), File(files, "book-trash"),
            dictionary.parentFile!!, webCache.parentFile!!, File(files, "code_cache"), preferences.parentFile!!,
            File(reading.parentFile, "ebook-reader.db"),
        )
        val reopened = LibraryRepository(context, database.libraryDao(), files)
        reopened.recover()
        val storage = scanLibraryStorage(paths, database.libraryDao().storageCatalog(), emptySet(), true) {}
        assertEquals(2, storage.overview.importedBooks)
        assertEquals(1, storage.overview.booksOnDevice)
        assertEquals(55L, storage.overview.sizes[StorageCategory.Dictionary])
        assertEquals(75L, storage.overview.sizes[StorageCategory.ReadingData])
        assertEquals(45L, storage.overview.sizes[StorageCategory.Cache])
        assertEquals(20L, storage.overview.removableBytes)
        assertEquals(storage.overview.importedBytes + 40L, storage.overview.sizes[StorageCategory.Books])
        assertEquals(
            setOf(IntegrityIssueKind.Missing, IntegrityIssueKind.UnreferencedBooks, IntegrityIssueKind.OrphanedCovers,
                IntegrityIssueKind.AbandonedImports, IntegrityIssueKind.Unexpected),
            storage.issues.map { it.kind }.toSet(),
        )
        assertTrue(lost.isFile && orphanedCover.isFile && scratch.isFile)
        assertEquals(20L, reopened.clearStorageCache().bytes)
        assertFalse(scratch.exists())
        assertTrue(lost.isFile && orphanedCover.isFile && dictionary.isFile && webCache.isFile && unexpected.exists())
        assertEquals(100L, database.libraryDao().readingState(book.bookId)?.lastReadAt)
        assertEquals(1, reopened.bookmarks(book).first().size)
        assertNotNull(database.libraryDao().book(missing.bookId))
    }

    @Test
    fun concurrentImportScratchIsExcludedFromInspectionAndCleanup() = runBlocking {
        val opened = CountDownLatch(1)
        val release = CountDownLatch(1)
        val source = epub("Import in progress")
        val import = async {
            library.importBook("active.epub") {
                opened.countDown()
                check(release.await(15, TimeUnit.SECONDS))
                source.inputStream()
            }
        }
        try {
            assertTrue(withContext(Dispatchers.IO) { opened.await(10, TimeUnit.SECONDS) })
            val storage = library.storageReport(checkIntegrity = true)
            assertEquals(0, storage.overview.removableFiles)
            assertTrue(storage.issues.none { it.kind == IntegrityIssueKind.AbandonedImports })
            assertEquals(0, library.clearStorageCache().removed)
        } finally {
            release.countDown()
        }
        assertEquals(ImportResult.Added, import.await())
        assertEquals("Import in progress", library.library.first().single().book.title)
    }

    @Test
    fun highlightsSurviveReopenRenameAndResetAndAreCascadeDeletedWithTheirBook() = runBlocking {
        val book = add("Saved passages")
        val quote = secondChapter(book).locator.copy(text = Locator.Text(
            before = "Before ", highlight = "a passage\nover two lines", after = " After.",
        ))
        library.recordReading(book, 100, SavedLocation(quote))
        assertTrue(library.saveHighlight(book.bookId, quote, "Second chapter", 1, HighlightColor.Blue, "Original note"))
        val original = library.highlights(book.bookId).first().single()
        database.close()
        openDatabase()
        assertEquals(original, library.highlights(book.bookId).first().single())

        val repaginated = quote.copy(locations = quote.locations.copy(progression = 0.2, fragments = listOf("page-break")))
        assertTrue(library.saveHighlight(book.bookId, repaginated, "Second chapter", 1, HighlightColor.Purple))
        assertFalse(library.saveHighlight(book.bookId, repaginated, "Second chapter", 1, HighlightColor.Purple))
        val recolored = library.highlights(book.bookId).first().single()
        assertEquals(original.record.highlightId, recolored.record.highlightId)
        assertEquals(original.locator, recolored.locator)
        assertEquals(HighlightColor.Purple, recolored.color)
        assertEquals("Original note", recolored.record.note)

        assertFalse(library.saveHighlight(book.bookId, repaginated, "Second chapter", 1, HighlightColor.Yellow, "Edited note"))
        val edited = library.highlights(book.bookId).first().single()
        assertEquals(HighlightColor.Purple, edited.color)
        assertEquals("Edited note", edited.record.note)
        assertTrue(library.setHighlightNote(book.bookId, edited.record.highlightId, null))
        assertNull(library.highlights(book.bookId).first().single().record.note)
        assertTrue(library.setHighlightNote(book.bookId, edited.record.highlightId, "Restored note"))

        assertEquals(RenameResult.Renamed, library.renameBook(book.bookId, "Renamed annotation fixture"))
        assertNotNull(library.resetReading(book.bookId))
        assertTrue(library.history.first().isEmpty())
        val afterReset = library.highlights(book.bookId).first().single()
        assertEquals("Restored note", afterReset.record.note)
        val removed = checkNotNull(library.removeHighlight(book.bookId, afterReset.record.highlightId))
        assertTrue(library.highlights(book.bookId).first().isEmpty())
        assertTrue(library.restoreHighlight(removed))
        assertEquals(afterReset, library.highlights(book.bookId).first().single())
        assertNotNull(library.deleteBook(book.bookId))
        assertTrue(library.highlights(book.bookId).first().isEmpty())
    }

    @Test
    fun v4MigrationPreservesExistingBooksReadingStateAndBookmarksBeforeAddingHighlights() = runBlocking {
        database.close()
        createLegacyDatabase(4) {
            val digest = "b".repeat(64)
            execSQL("INSERT INTO imported_files VALUES (?, 'epub', 10, 'PRESENT')", arrayOf(digest))
            execSQL(
                "INSERT INTO books VALUES ('legacy', ?, 'Existing title', '[]', NULL, NULL, NULL, 'Book.epub', 1)",
                arrayOf(digest),
            )
            execSQL("INSERT INTO reading_state VALUES ('legacy', 200, 150, 'legacy locator', 'Chapter', 0.5, NULL)")
            execSQL("INSERT INTO bookmarks VALUES ('marker','legacy','key','bookmark locator','Chapter',NULL,100,0,NULL,NULL)")
        }
        openDatabase()
        val book = library.history.first().single().book
        val dao = database.libraryDao()
        assertEquals("Book.epub", book.sourceName)
        assertEquals("legacy locator", dao.readingState("legacy")?.locator)
        assertEquals("marker", dao.bookmarks("legacy").first().single().bookmarkId)
        assertTrue(library.highlights("legacy").first().isEmpty())
        val locator = Locator(
            href = checkNotNull(Url("chapter.xhtml")), mediaType = MediaType.XHTML,
            text = Locator.Text(before = "Before ", highlight = "A saved passage", after = " after."),
        )
        library.saveHighlight("legacy", locator, "Chapter", 0, HighlightColor.Green)
        assertEquals("A saved passage", library.highlights("legacy").first().single().record.selectedText)
        assertEquals("marker", dao.bookmarks("legacy").first().single().bookmarkId)
    }

    @Test
    fun v1MigrationPreservesReadingStateAndSupportsBookmarks() = runBlocking {
        database.close()
        createLegacyDatabase(1) {
            val digest = "a".repeat(64)
            execSQL("INSERT INTO imported_files VALUES (?, 'epub', 10, 'PRESENT')", arrayOf(digest))
            execSQL(
                "INSERT INTO books VALUES ('existing', ?, 'Existing book', '[]', NULL, NULL, NULL, NULL, 1)",
                arrayOf(digest),
            )
            execSQL("INSERT INTO reading_state VALUES ('existing', 200, 150, 'original locator', 'Chapter', 0.5)")
        }
        openDatabase()
        val existingBook = library.history.first().single().book
        assertEquals("Existing book", existingBook.title)
        val state = checkNotNull(database.libraryDao().readingState("existing"))
        assertEquals("original locator", state.locator)
        assertEquals(150L, state.positionUpdatedAt)
        assertEquals(0.5, state.progression)
        assertNull(state.historyHiddenAt)
        assertTrue(library.bookmarks(existingBook).first().isEmpty())
        val locator = Locator(href = checkNotNull(Url("chapter.xhtml")), mediaType = MediaType.XHTML)
        val marker = library.saveBookmark(existingBook, SavedLocation(locator), "Chapter", 0, 300)
        assertEquals(marker, library.bookmarks(existingBook).first().single().record)
        assertEquals(state, database.libraryDao().readingState("existing"))
    }

    @Test
    fun v5MigrationPreservesReadingDataAndCreatesAnEmptyPaginationCache() = runBlocking {
        database.close()
        val digest = "c".repeat(64)
        val locator = SavedLocation(
            Locator(checkNotNull(Url("chapter.xhtml")), MediaType.XHTML),
            layout = "legacy-layout",
        ).encode(digest)
        createLegacyDatabase(5) {
            execSQL("INSERT INTO imported_files VALUES (?, 'epub', 10, 'PRESENT')", arrayOf(digest))
            execSQL(
                "INSERT INTO books VALUES ('legacy', ?, 'Existing book', '[]', NULL, NULL, NULL, 'Book.epub', 1)",
                arrayOf(digest),
            )
            execSQL("INSERT INTO reading_state VALUES ('legacy', 200, 150, ?, 'Chapter', 0.5, NULL)", arrayOf(locator))
            execSQL("INSERT INTO bookmarks VALUES ('marker','legacy','key',?,'Chapter','Excerpt',100,0,NULL,NULL)", arrayOf(locator))
            execSQL(
                "INSERT INTO highlights VALUES ('highlight','legacy','range',?,'Passage','Chapter','yellow','Note',100,150,0,0.5)",
                arrayOf(locator),
            )
        }
        openDatabase()
        val dao = database.libraryDao()
        val cache = database.paginationCacheDao()
        assertEquals(digest, library.history.first().single().book.assetSha256)
        assertEquals("PRESENT", dao.file(digest)?.state)
        val reading = checkNotNull(dao.readingState("legacy"))
        assertEquals(locator, reading.locator)
        assertEquals(150L, reading.positionUpdatedAt)
        assertEquals(200L, reading.lastReadAt)
        assertEquals(locator, dao.bookmarks("legacy").first().single().locator)
        val highlight = dao.highlights("legacy").first().single()
        assertEquals("Passage", highlight.selectedText)
        assertEquals("Note", highlight.note)

        database.openHelper.readableDatabase.query("SELECT COUNT(*) FROM pagination_cache").use {
            assertTrue(it.moveToFirst())
            assertEquals(0, it.getInt(0))
        }
        cache.append(digest, "test-layout", "", "3,")
        cache.append(digest, "test-layout", "3,", "3,5,")
        cache.append(digest, "test-layout", "3,", "3,7,")
        cache.discard(digest, "test-layout", "3,")
        assertEquals("3,5,", cache.read(digest, "test-layout"))
    }

    @Test fun populatedV7ThroughV8AndV9() = populatedMigration(7)
    @Test fun populatedV8ThroughV9() = populatedMigration(8)

    private fun populatedMigration(version: Int) = runBlocking {
        database.close()
        val checkpoint = "pdf:1:2:0.0:0.5:1.0"
        createLegacyDatabase(version) {
            for (i in 1..4) {
                val digest = i.toString().repeat(64)
                val format = if (i <= 2) "epub" else "pdf"
                execSQL("INSERT INTO imported_files (sha256,format,byteLength,state) VALUES (?,?,42,'PRESENT')",
                    arrayOf(digest, format))
                execSQL("INSERT INTO books VALUES (?,?,'Existing','[]','en',NULL,NULL,?,1,?,?)",
                    arrayOf<Any?>("b$i", digest, "book$i.$format", if (i > 2) 8 else null, "book$i.$format"))
                execSQL("INSERT INTO reading_state VALUES (?,?,100,?,'Chapter',0.5,NULL)",
                    arrayOf<Any?>("b$i", 200 + i, if (i <= 2) "locator$i" else checkpoint))
                if (i <= 2) {
                    execSQL("INSERT INTO bookmarks VALUES (? ,?,'key','locator','Chapter','Quote',100,0,0.1,0.5)",
                        arrayOf("mark$i", "b$i"))
                    execSQL("INSERT INTO highlights VALUES (?,?,'range','locator','Passage','Chapter','yellow','Note',100,150,0,0.5)",
                        arrayOf("highlight$i", "b$i"))
                    execSQL("INSERT INTO pagination_cache VALUES (?, 'layout', '3,5,')", arrayOf(digest))
                }
            }
            execSQL("INSERT INTO external_pdf_history VALUES ('content://external/1','External',500,?,8,1)", arrayOf(checkpoint))
            if (version == 8) {
                execSQL("INSERT INTO imported_files VALUES (?, 'fb2', 24, 'MISSING', ?, 36, 1)",
                    arrayOf("a".repeat(64), "b".repeat(64)))
                execSQL("INSERT INTO books VALUES ('converted',?,'Converted','[]',NULL,NULL,NULL,'old.fb2',42,NULL,'old.fb2')",
                    arrayOf("a".repeat(64)))
            }
        }
        openDatabase()
        val dao = database.libraryDao()
        val history = dao.history().first()
        assertEquals(listOf("b4", "b3", "b2", "b1"), history.map { it.book.bookId })
        assertEquals(4, dao.files().count { it.sourceSha256 == null })
        for (row in history) {
            val id = row.book.bookId
            val asset = checkNotNull(dao.file(row.book.assetSha256))
            assertNull(asset.sourceSha256)
            assertNull(asset.sourceBytes)
            assertNull(asset.spineHash)
            assertTrue(row.available && row.originalAvailable && !row.unresolved)
            val saved = checkNotNull(dao.readingState(id))
            assertEquals(200L + id.last().digitToInt(), saved.lastReadAt)
            assertEquals(0.5, saved.progression)
            if (row.format == "pdf") {
                assertEquals(2, decodePdfPosition(row.pdfCheckpoint)?.currentPageIndex)
                assertEquals(8, row.book.pdfPageCount)
            } else {
                assertEquals("locator${id.last()}", saved.locator)
                assertEquals("Quote", dao.bookmarks(id).first().single().excerpt)
                assertEquals("Note", dao.highlights(id).first().single().note)
                assertEquals("3,5,", database.paginationCacheDao().read(asset.sha256, "layout"))
            }
        }
        val external = dao.externalPdfHistory().first().single()
        assertEquals(checkpoint, external.checkpoint)
        assertTrue(external.ownsReadGrant)
        if (version == 8) {
            val old = checkNotNull(dao.convertedFile("b".repeat(64)))
            assertEquals(1, old.converterVersion)
            assertEquals(36L, old.sourceBytes)
            assertEquals("MISSING", old.state)
            assertNull(old.spineHash)
        }
    }

    @Test
    fun productionV6MigrationKeepsEpubReadingDataAndCache() = runBlocking {
        database.close()
        val digest = "d".repeat(64)
        createLegacyDatabase(6) {
            execSQL("INSERT INTO imported_files VALUES (?, 'epub', 10, 'PRESENT')", arrayOf(digest))
            execSQL(
                "INSERT INTO books VALUES ('legacy', ?, 'Existing book', '[]', 'en', NULL, NULL, 'Book.epub', 1)",
                arrayOf(digest),
            )
            execSQL("INSERT INTO reading_state VALUES ('legacy', 200, 150, 'locator', 'Chapter', 0.5, NULL)")
            execSQL("INSERT INTO bookmarks VALUES ('bookmark','legacy','key','locator','Chapter',NULL,100,0,NULL,NULL)")
            execSQL(
                "INSERT INTO highlights VALUES ('highlight','legacy','range','locator','Passage','Chapter','yellow','Note',100,150,0,0.5)",
            )
            execSQL("INSERT INTO pagination_cache VALUES (?, 'layout', '3,5,')", arrayOf(digest))
        }
        openDatabase()
        val dao = database.libraryDao()
        val book = library.history.first().single().book
        assertEquals("Existing book", book.title)
        assertEquals("en", book.language)
        assertNull(book.pdfPageCount)
        assertNull(book.originalFilename)
        assertEquals("locator", dao.readingState(book.bookId)?.locator)
        assertEquals(.5, dao.readingState(book.bookId)?.progression)
        assertEquals("bookmark", dao.bookmarks(book.bookId).first().single().bookmarkId)
        assertEquals("highlight", dao.highlights(book.bookId).first().single().highlightId)
        assertEquals("3,5,", database.paginationCacheDao().read(digest, "layout"))
        assertTrue(dao.externalPdfHistory().first().isEmpty())
    }

    @Test
    fun aResourceRetainedByTheWebViewRejectsReadsAfterPublicationClose() = runBlocking {
        val bytes = epub("Closed resource")
        assertEquals(ImportResult.Added, library.importBook("quit.epub") { bytes.inputStream() })
        val book = library.library.first().single().book
        val opened = library.openBook(book.bookId)
        val resource = opened.use { checkNotNull(it.publication.get(it.publication.readingOrder.first())) }
        resource.use { assertNull(it.read().getOrNull()) }
    }

    private fun createLegacyDatabase(version: Int, seed: SQLiteDatabase.() -> Unit) {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val schema = assets.open("${LibraryDatabase::class.java.name}/$version.json").bufferedReader().use {
            JSONObject(it.readText()).getJSONObject("database")
        }
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(path, null).use { legacy ->
            val tables = schema.getJSONArray("entities")
            for (index in 0 until tables.length()) {
                val table = tables.getJSONObject(index)
                val tableName = table.getString("tableName")
                legacy.execSQL(table.getString("createSql").replace("\${TABLE_NAME}", tableName))
                val indices = table.optJSONArray("indices")
                for (entry in 0 until (indices?.length() ?: 0)) {
                    val sql = requireNotNull(indices).getJSONObject(entry).getString("createSql")
                    legacy.execSQL(sql.replace("\${TABLE_NAME}", tableName))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (index in 0 until setup.length()) legacy.execSQL(setup.getString(index))
            legacy.seed()
            legacy.version = version
        }
    }

    @Test
    fun directoryEntriesImportAndRecoverWithoutReplacingThePublication() = runBlocking {
        val bytes = epub("Directory", directory = "META-INF/")
        assertEquals(ImportResult.Added, library.importBook("Directory.epub") { bytes.inputStream() })
        val book = library.library.first().single().book
        val dao = database.libraryDao()
        val asset = requireNotNull(dao.file(book.assetSha256))
        val saved = secondChapter(book)
        library.recordReading(book, 100, saved)
        val locator = saved.locator.toJSON().toString()
        val bookmark = Bookmark("mark", book.bookId, "location", locator, "Chapter", null, 100, 1, 0.5, 0.5)
        val highlight = Highlight("highlight", book.bookId, "range", locator, "Lamp", "Chapter",
            "yellow", "note", 100, 100, 1, 0.5)
        dao.insertBookmark(bookmark)
        dao.insertHighlight(highlight)
        val state = dao.readingState(book.bookId)
        dao.setAvailability(book.assetSha256, "MISSING")
        database.close()
        openDatabase()
        library.recover()
        val recovered = database.libraryDao()
        assertEquals(asset, recovered.file(book.assetSha256))
        assertEquals(book, recovered.book(book.bookId))
        assertEquals(state, recovered.readingState(book.bookId))
        assertEquals(listOf(bookmark), recovered.bookmarks(book.bookId).first())
        assertEquals(listOf(highlight), recovered.highlights(book.bookId).first())
        library.openBook(book.bookId).use { assertEquals(2, it.publication.readingOrder.size) }
        library.openPaginationPublication(book.assetSha256).use { assertEquals(2, it.readingOrder.size) }
        assertEquals(ImportResult.Duplicate, library.importBook("Renamed.epub") { bytes.inputStream() })
        assertArrayEquals(bytes, File(files, "books/${book.assetSha256}.epub").readBytes())
    }

    @Test
    fun archivePathChecksRejectMalformedDirectoriesAndPreserveAvailability() = runBlocking {
        val dao = database.libraryDao()
        val paths = listOf("/", "/absolute/", "\\absolute/", "a//", "a//b/", "../", "a/../", "a\\..\\b/",
            "a\\", "C:/", "a:b/", "a\u0000b/")
        for (path in paths) {
            val bytes = epub("Unsafe", directory = path)
            expect(BookProblem.Unsafe) { library.importBook("Unsafe.epub") { bytes.inputStream() } }
        }
        assertTrue(library.library.first().isEmpty())
        val bytes = epub("Unsafe", directory = "../")
        val file = File(files, "books")
        file.mkdirs()
        val copied = copyAndHash(bytes.inputStream())
        val stored = File(file, "${copied.sha256}.epub")
        stored.writeBytes(bytes)
        val failure = org.junit.Assert.assertThrows(ConversionFailure::class.java) {
            BookFormats.checkArchiveDirectory(stored) {}
        }
        assertEquals(ConversionProblem.Unsafe, failure.problem)
        assertEquals(ConversionDetail.ArchivePath, failure.detail)
        dao.addToLibrary(com.artemis.ebookreader.data.library.ImportedFile(copied.sha256, "epub", copied.size, "PRESENT"),
            Book("unsafe", copied.sha256, "Unsafe", "[]", null, null, null, "Unsafe.epub", 1))
        expect(BookProblem.Unsafe) { library.openBook("unsafe").close() }
        assertEquals("PRESENT", dao.file(copied.sha256)?.state)
        assertArrayEquals(bytes, stored.readBytes())
    }

    @Test
    fun archiveDirectoryCannotContainHiddenPayload() = runBlocking {
        val bytes = ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use {
                it.putNextEntry(ZipEntry("folder/"))
                it.write(byteArrayOf(1))
                it.closeEntry()
            }
        }.toByteArray()
        expect(BookProblem.Corrupt) { library.importBook("invalid.epub") { bytes.inputStream() } }
        assertTrue(library.library.first().isEmpty())
    }

    @Test
    fun unreadableMissingAndCorruptFilesPreserveRecoverableState() = runBlocking {
        val broken = "Broken file".toByteArray()
        expect(BookProblem.PdfCorrupt) { library.importBook("document.pdf") { broken.inputStream() } }
        expect(BookProblem.Corrupt) { library.importBook("broken.epub") { broken.inputStream() } }
        try {
            library.importBook("unreadable.epub") { throw IOException("Provider denied read") }
            fail("Expected an unreadable source failure")
        } catch (_: IOException) {
            assertTrue(library.library.first().isEmpty())
        }
        val content = epub("Recoverable Book")
        assertEquals(ImportResult.Added, library.importBook("original.epub") { content.inputStream() })
        val book = library.library.first().single().book
        library.recordReading(book, 100, null)
        val internal = File(files, "books/${book.assetSha256}.epub")
        assertTrue(internal.delete())
        expect(BookProblem.Missing) { library.openBook(book.bookId).close() }
        val missing = library.history.first().single()
        assertFalse(missing.available)
        assertEquals(100L, missing.lastReadAt)
        assertEquals(ImportResult.Relinked, library.importBook("renamed.epub") { content.inputStream() })
        internal.writeBytes(ByteArray(content.size))
        expect(BookProblem.Corrupt) { library.openBook(book.bookId).close() }
        assertTrue(library.history.first().single().available)
        internal.writeBytes(ByteArray(1))
        expect(BookProblem.Corrupt) { library.openBook(book.bookId).close() }
        assertTrue(library.history.first().single().available)
        assertEquals(ImportResult.Relinked, library.importBook("original.epub") { content.inputStream() })
        assertEquals(book.bookId, library.history.first().single().book.bookId)
        library.openBook(book.bookId).close()
    }

    private suspend fun add(title: String): Book {
        assertEquals(ImportResult.Added, library.importBook("$title.epub") { epub(title).inputStream() })
        return library.library.first().single { it.book.title == title }.book
    }

    private suspend fun expect(problem: BookProblem, operation: suspend () -> Unit) {
        try {
            operation()
            fail("Expected $problem")
        } catch (failure: BookFailure) {
            assertEquals(problem, failure.problem)
        }
    }

    private fun pdf(info: String = "", language: String? = null): ByteArray {
        val lang = language?.let { "/Lang ($it)" }.orEmpty()
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R $lang >>",
            "<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 800 400] >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 400 800] >>",
            "<< $info >>",
        )
        val content = StringBuilder("%PDF-1.4\n")
        val offsets = objects.mapIndexed { index, entry ->
            content.length.also { content.append("${index + 1} 0 obj\n$entry\nendobj\n") }
        }
        val table = content.length
        content.append("xref\n0 6\n0000000000 65535 f \n")
        offsets.forEach { content.append(String.format(Locale.ROOT, "%010d 00000 n \n", it)) }
        content.append("trailer\n<< /Size 6 /Root 1 0 R /Info 5 0 R >>\nstartxref\n$table\n%%EOF\n")
        return content.toString().toByteArray(Charsets.US_ASCII)
    }

    private fun epub(title: String, sharedSpine: Boolean = false, directory: String? = null): ByteArray {
        val result = ByteArrayOutputStream()
        ZipOutputStream(result).use { zip ->
            val mimetype = "application/epub+zip".toByteArray()
            zip.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimetype.size.toLong()
                crc = CRC32().apply { update(mimetype) }.value
            })
            zip.write(mimetype)
            zip.closeEntry()

            fun entry(name: String, content: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }

            if (directory != null) entry(directory, byteArrayOf())
            entry("META-INF/container.xml", """
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>
            """.trimIndent().toByteArray())
            val secondSpine = if (sharedSpine) "" else """<itemref idref="two"/>"""
            entry("book.opf", """
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="id">urn:ebookreader:test</dc:identifier>
                    <dc:title>$title</dc:title><dc:creator>Test Author</dc:creator><dc:language>en</dc:language>
                    <meta property="dcterms:modified">2020-01-01T00:00:00Z</meta>
                  </metadata>
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <item id="one" href="one.xhtml" media-type="application/xhtml+xml"/>
                    <item id="two" href="two.xhtml" media-type="application/xhtml+xml"/>
                    <item id="cover" href="cover.png" media-type="image/png" properties="cover-image"/>
                  </manifest>
                  <spine><itemref idref="one"/>$secondSpine</spine>
                </package>
            """.trimIndent().toByteArray())
            val firstHref = if (sharedSpine) "one.xhtml#one" else "one.xhtml"
            val secondHref = if (sharedSpine) "one.xhtml#two" else "two.xhtml"
            entry("nav.xhtml", """
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                  <head><title>Contents</title></head><body><nav epub:type="toc"><ol>
                    <li><a href="$firstHref">First chapter</a></li>
                    <li><a href="$secondHref">Second chapter</a></li>
                  </ol></nav></body>
                </html>
            """.trimIndent().toByteArray())
            val firstResource = if (sharedSpine) """
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                <head><title>$title</title></head><body>
                <section id="one" epub:type="chapter"><h1>First chapter</h1><p>We sailed at dawn.</p></section>
                <section id="two" epub:type="chapter"><h1>Second chapter</h1><p>The harbor lamp was visible.</p></section>
                </body></html>
            """.trimIndent() else chapter("First chapter", "<p>We sailed at dawn.</p>")
            entry("one.xhtml", firstResource.toByteArray())
            entry("two.xhtml", chapter("Second chapter", "<p>The harbor lamp was visible.</p>").toByteArray())
            val image = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
            val cover = ByteArrayOutputStream()
            image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, cover)
            image.recycle()
            entry("cover.png", cover.toByteArray())
        }
        return result.toByteArray()
    }

    private fun chapter(title: String, body: String) = """
        <html xmlns="http://www.w3.org/1999/xhtml">
          <head><title>$title</title></head><body><h1>$title</h1>$body</body>
        </html>
    """.trimIndent()
}
