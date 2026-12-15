package com.artemis.ebookreader

import android.content.Intent
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.data.library.BookFormat
import com.artemis.ebookreader.data.library.HighlightColor
import com.artemis.ebookreader.data.library.ImportResult
import com.artemis.ebookreader.data.library.LibraryDatabase
import com.artemis.ebookreader.data.library.LibraryRepository
import com.artemis.ebookreader.data.library.readingFormat
import com.artemis.ebookreader.data.library.sourceExtension
import com.artemis.ebookreader.data.library.sourceLabel
import com.artemis.ebookreader.data.storage.copyAndHash
import com.artemis.ebookreader.feature.library.createExportDocument
import com.artemis.ebookreader.formats.ConversionFailure
import com.artemis.ebookreader.formats.ConversionProblem
import com.artemis.ebookreader.publication.BookFailure
import com.artemis.ebookreader.publication.BookProblem
import com.artemis.ebookreader.publication.SavedLocation
import com.artemis.ebookreader.publication.resumeLocator
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.readium.r2.shared.util.use

class MobiWorkflowTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val testContext = instrumentation.context
    private val name = "mobi-${UUID.randomUUID()}.db"
    private val root = File(context.cacheDir, "pdf-shares/$name").apply { mkdirs() }
    private fun database() = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
    private var db = database()
    private var library = LibraryRepository(context, db.libraryDao(), root)

    @After
    fun cleanup() {
        db.close()
        context.deleteDatabase(name)
        root.deleteRecursively()
    }

    private fun assetBytes(filename: String): ByteArray {
        assumeTrue("Stage tools/mobi-fixtures samples first", filename in testContext.assets.list("").orEmpty())
        return testContext.assets.open(filename).use { it.readBytes() }
    }

    private fun assertStorageAndLibraryEmpty() {
        assertTrue(File(root, "books").list().orEmpty().isEmpty())
        assertTrue(File(root, "book-staging").list().orEmpty().isEmpty())
        assertTrue(File(root, "book-covers").list().orEmpty().isEmpty())
    }

    // Priority 1 — Safety and compatibility

    @Test
    fun rejectsProtectedMobiAndRecovers() = runBlocking {
        val synthetic = mobiProtected()
        try {
            library.importBook("protected.mobi") { synthetic.inputStream() }
            fail("Expected protected synthetic MOBI to be rejected")
        } catch (failure: BookFailure) {
            assertEquals(BookProblem.Protected, failure.problem)
        }
        assertStorageAndLibraryEmpty()
        assertTrue(library.library.first().isEmpty())
        assertTrue(db.libraryDao().files().isEmpty())

        val drmBytes = assetBytes("sample-drm-v1.mobi")
        try {
            library.importBook("sample-drm-v1.mobi") { drmBytes.inputStream() }
            fail("Expected DRM MOBI to be rejected")
        } catch (failure: BookFailure) {
            assertEquals(BookProblem.Protected, failure.problem)
        }
        assertStorageAndLibraryEmpty()
        assertTrue(library.library.first().isEmpty())

        val valid = mobiNovel("Recovered")
        assertEquals(ImportResult.Added, library.importBook("recovered.mobi") { valid.inputStream() })
        assertEquals(1, library.library.first().size)
    }

    @Test
    fun rejectsMalformedAndTruncatedMobisAndRecovers() = runBlocking {
        for ((index, bytes) in malformedMobis().withIndex()) {
            try {
                library.importBook("malformed-$index.mobi") { bytes.inputStream() }
                fail("Accepted malformed MOBI $index")
            } catch (failure: BookFailure) {
                assertTrue(
                    "Unexpected problem ${failure.problem} for malformed MOBI $index",
                    failure.problem in setOf(BookProblem.Corrupt, BookProblem.TooLarge),
                )
            }
            assertStorageAndLibraryEmpty()
            assertTrue(library.library.first().isEmpty())
            assertTrue(db.libraryDao().files().isEmpty())
        }

        val truncated = mobiNovel("Truncated").let { it.copyOf(it.size / 2) }
        try {
            library.importBook("truncated.mobi") { truncated.inputStream() }
            fail("Accepted truncated MOBI")
        } catch (failure: BookFailure) {
            assertTrue(
                "Unexpected problem ${failure.problem} for truncated MOBI",
                failure.problem in setOf(BookProblem.Corrupt, BookProblem.TooLarge),
            )
        }
        assertStorageAndLibraryEmpty()

        val valid = mobiNovel("After malformed")
        assertEquals(ImportResult.Added, library.importBook("valid.mobi") { valid.inputStream() })
        assertEquals(1, library.library.first().size)
    }

    @Test
    fun azw3EndToEndWorkflow() = runBlocking {
        val bytes = assetBytes("alice.azw3")
        assertEquals(ImportResult.Added, library.importBook("alice.azw3") { bytes.inputStream() })

        val shelf = library.library.first().single()
        val book = shelf.book
        val id = book.bookId
        val asset = db.libraryDao().files().single()
        assertEquals("azw3", shelf.format)
        assertEquals("AZW3", shelf.sourceLabel)
        assertEquals(BookFormat.Azw3, library.formatOf(id))
        assertEquals(BookFormat.Epub, asset.readingFormat)
        assertEquals("azw3", asset.sourceExtension)
        assertTrue(book.title, "Alice" in book.title)
        assertEquals(copyAndHash(bytes.inputStream()).sha256, asset.sourceSha256)
        assertNotEquals(asset.sourceSha256, book.assetSha256)

        val epub = File(root, "books/${book.assetSha256}.epub")
        val original = File(root, "books/${asset.sourceSha256}.azw3")
        val cover = library.cover(book.assetSha256)
        assertArrayEquals(bytes, original.readBytes())
        assertTrue(epub.isFile && cover.isFile)
        if (InstrumentationRegistry.getArguments().getString("checkEpub") == "true") {
            instrumentation.sendStatus(0, android.os.Bundle().apply {
                putString(
                    "stream",
                    "\nAZW3 fixture=" + android.util.Base64.encodeToString(epub.readBytes(), android.util.Base64.NO_WRAP) + "\n",
                )
            })
        }

        val location = library.openBook(id).use { opened ->
            val publication = opened.publication
            assertTrue(publication.readingOrder.size > 3)
            assertTrue(publication.tableOfContents.isNotEmpty())
            val firstParts = mutableListOf<String>()
            for (link in publication.readingOrder) {
                firstParts.add(publication.get(link)!!.use { it.read().getOrNull()!!.decodeToString() })
            }
            val firstText = firstParts.joinToString("\n")
            assertTrue("Alice" in firstText && "Rabbit" in firstText)
            SavedLocation(checkNotNull(publication.locatorFromLink(publication.readingOrder[2])))
        }
        library.recordReading(book, 100, location)

        val timestamp = epub.lastModified()
        db.close()
        db = database()
        library = LibraryRepository(context, db.libraryDao(), root)

        assertEquals(ImportResult.Duplicate, library.importBook("copy.azw3") { bytes.inputStream() })
        assertEquals(timestamp, epub.lastModified())
        assertEquals("azw3", library.history.first().single().format)

        library.openBook(id).use { opened ->
            val saved = SavedLocation.decode(opened.readingState?.locator, book.assetSha256)
            assertEquals(location.locator, opened.publication.resumeLocator(saved, "portrait", null))
        }

        val exportIntent = shelf.createExportDocument("Book")
        assertEquals("alice.azw3", exportIntent?.getStringExtra(Intent.EXTRA_TITLE))
        assertEquals("application/vnd.amazon.ebook", exportIntent?.type)
        val copy = ByteArrayOutputStream()
        library.writeBookCopy(id) { copy }
        assertArrayEquals(bytes, copy.toByteArray())

        val send = library.shareOriginal(id)
        assertEquals("application/vnd.amazon.ebook", send.type)
        val uri = checkNotNull(send.clipData?.getItemAt(0)?.uri)
        assertArrayEquals(bytes, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })

        assertTrue(original.delete())
        assertEquals(ImportResult.Relinked, library.importBook(null) { bytes.inputStream() })
        assertTrue(original.isFile)
        assertEquals(timestamp, epub.lastModified())

        assertTrue(epub.delete())
        assertEquals(ImportResult.Relinked, library.importBook(null) { bytes.inputStream() })
        assertTrue(epub.isFile)

        library.deleteBook(id)
        assertFalse(epub.exists() || original.exists() || cover.exists())
        assertTrue(library.library.first().isEmpty())
        assertTrue(db.libraryDao().files().isEmpty())
    }

    @Test
    fun azw3RejectsTruncatedAndCleansUpCrashAndCancellation() = runBlocking {
        val bytes = assetBytes("alice.azw3")
        val truncated = bytes.copyOf(bytes.size / 2)
        try {
            library.importBook("truncated.azw3") { truncated.inputStream() }
            fail("Expected truncated AZW3 to be rejected")
        } catch (failure: BookFailure) {
            assertTrue(
                "Unexpected problem ${failure.problem}",
                failure.problem in setOf(BookProblem.Corrupt, BookProblem.TooLarge),
            )
        }
        assertStorageAndLibraryEmpty()

        val reading = "c".repeat(64)
        val source = "d".repeat(64) + ".azw3"
        val leftovers = listOf(
            File(root, "books/$reading.epub"),
            File(root, "books/$source"),
            File(root, "book-staging/pending-$reading-$source"),
        )
        leftovers.forEach {
            it.parentFile?.mkdirs()
            it.createNewFile()
        }
        library = LibraryRepository(context, db.libraryDao(), root)
        library.recover()
        assertFalse(leftovers.any { it.exists() })

        val job = launch(Dispatchers.IO) {
            library.importBook("cancel.azw3") { bytes.inputStream() }
        }
        withTimeout(10000) {
            while (File(root, "book-staging").list().orEmpty().isEmpty()) delay(1)
        }
        job.cancelAndJoin()
        assertStorageAndLibraryEmpty()
        assertTrue(library.library.first().isEmpty())
        assertTrue(db.libraryDao().files().isEmpty())
    }

    @Test
    fun hybridMobisImportAndOpenLegacyRendition() = runBlocking {
        for (filename in listOf("sample-ncx.mobi", "sample-unicode-huffdic.mobi", "sample-unicode-uncompressed.mobi")) {
            val bytes = assetBytes(filename)
            assertEquals(ImportResult.Added, library.importBook(filename) { bytes.inputStream() })
        }
        val shelf = library.library.first()
        assertEquals(3, shelf.size)
        for (entry in shelf) {
            assertEquals("mobi", entry.format)
            library.openBook(entry.book.bookId).use { opened ->
                assertTrue(opened.publication.readingOrder.isNotEmpty())
                val firstHtml = opened.publication.get(opened.publication.readingOrder.first())!!
                    .use { it.read().getOrNull()!!.decodeToString() }
                assertTrue(firstHtml.isNotBlank())
            }
        }
    }

    @Test
    fun failedCommitAndCrashRecovery() = runBlocking {
        val bytes = mobiNovel("Restart")
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER fail_mobi_add BEFORE INSERT ON books BEGIN SELECT RAISE(ABORT, 'test'); END")
        try {
            library.importBook("book.mobi") { bytes.inputStream() }
            fail("Expected Room failure")
        } catch (_: android.database.SQLException) {
        }
        sql.execSQL("DROP TRIGGER fail_mobi_add")

        assertStorageAndLibraryEmpty()
        assertTrue(db.libraryDao().files().isEmpty())
        assertTrue(library.library.first().isEmpty())

        assertEquals(ImportResult.Added, library.importBook("book.mobi") { bytes.inputStream() })
        val trash = File(root, "book-trash").apply { mkdirs() }
        val moved = File(root, "books").listFiles()!!
        assertEquals(2, moved.size)
        moved.forEach { assertTrue(it.renameTo(File(trash, it.name))) }

        val reading = "a".repeat(64)
        val source = "b".repeat(64) + ".mobi"
        val leftovers = listOf(
            File(root, "books/$reading.epub"),
            File(root, "books/$source"),
            File(root, "book-staging/pending-$reading-$source"),
        )
        leftovers.forEach {
            it.parentFile?.mkdirs()
            it.createNewFile()
        }

        library = LibraryRepository(context, db.libraryDao(), root)
        library.recover()
        assertTrue(moved.all { it.isFile })
        assertFalse(leftovers.any { it.exists() })
    }

    // Priority 2 — Conversion fidelity

    @Test
    fun illustratedMobiConversionFidelity() = runBlocking {
        val bytes = mobiIllustrated()
        assertEquals(ImportResult.Added, library.importBook("tide.mobi") { bytes.inputStream() })

        val shelf = library.library.first().single()
        val book = shelf.book
        val asset = db.libraryDao().files().single()
        assertEquals("mobi", shelf.format)
        assertEquals("潮 & Tide", book.title)
        assertEquals("Ada River", book.authorLine)
        assertEquals("Harbor Press", book.publisher)
        assertEquals("en", book.language)
        assertEquals(copyAndHash(bytes.inputStream()).sha256, asset.sourceSha256)
        assertNotEquals(asset.sourceSha256, book.assetSha256)

        val epub = File(root, "books/${book.assetSha256}.epub")
        assertTrue(epub.isFile)
        assertTrue(library.cover(book.assetSha256).isFile)

        ZipFile(epub).use { archive ->
            val first = archive.entries().nextElement()
            assertEquals("mimetype", first.name)
            assertEquals(ZipEntry.STORED, first.method)
            val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            for (entry in archive.entries().asSequence()) {
                if (entry.name.substringAfterLast('.') in setOf("opf", "xml", "xhtml")) {
                    archive.getInputStream(entry).use { factory.newDocumentBuilder().parse(it) }
                }
            }
            fun read(path: String) = archive.getInputStream(archive.getEntry(path)).bufferedReader().use { it.readText() }
            assertNotNull(archive.getEntry("image-0.png"))
            val chapter1 = read("chapter-1.xhtml")
            val chapter2 = read("chapter-2.xhtml")
            assertTrue(chapter1, "Waves" in chapter1 && "海" in chapter1 && "image-0.png" in chapter1)
            for (token in listOf("Moonlight", "Луна", "<table", "Midnight", "chapter-2.xhtml#a")) {
                assertTrue(token, token in chapter2)
            }
            assertFalse("javascript:" in chapter1 || "javascript:" in chapter2)
            assertFalse("<script" in chapter1 || "<script" in chapter2)
            assertFalse("https://invalid.example" in chapter1 || "https://invalid.example" in chapter2)
        }

        library.openBook(book.bookId).use { opened ->
            val publication = opened.publication
            assertEquals(2, publication.readingOrder.size)
            assertEquals("Tide", publication.tableOfContents.first().title)
            assertEquals("Night", publication.tableOfContents.first().children.single().title)
        }
    }

    @Test
    fun publishedFrankensteinAndPeterRabbitFidelity() = runBlocking {
        val frankBytes = assetBytes("frankenstein.mobi")
        assertEquals(ImportResult.Added, library.importBook("frankenstein.mobi") { frankBytes.inputStream() })
        val frankShelf = library.library.first().single { "Frankenstein" in it.book.title }
        assertEquals("mobi", frankShelf.format)
        assertTrue(frankShelf.book.authorLine.isNotBlank())
        library.openBook(frankShelf.book.bookId).use { opened ->
            val publication = opened.publication
            assertTrue(publication.readingOrder.size > 5)
            assertTrue(publication.tableOfContents.size > 5)
            val sampleParts = mutableListOf<String>()
            for (link in publication.readingOrder.take(3)) {
                sampleParts.add(publication.get(link)!!.use { it.read().getOrNull()!!.decodeToString() })
            }
            val sampleText = sampleParts.joinToString("\n")
            assertTrue("Walton" in sampleText || "Frankenstein" in sampleText)
        }

        val peterBytes = assetBytes("peter.mobi")
        assertEquals(ImportResult.Added, library.importBook("peter.mobi") { peterBytes.inputStream() })
        val peterShelf = library.library.first().single { "Peter Rabbit" in it.book.title }
        assertEquals("mobi", peterShelf.format)
        assertTrue(library.cover(peterShelf.book.assetSha256).isFile)
        val peterEpub = File(root, "books/${peterShelf.book.assetSha256}.epub")
        ZipFile(peterEpub).use { archive ->
            val images = archive.entries().asSequence().filter { it.name.startsWith("image-") }.toList()
            assertTrue("Expected >= 20 images in Peter Rabbit, got ${images.size}", images.size >= 20)
        }
        library.openBook(peterShelf.book.bookId).use { opened ->
            val publication = opened.publication
            assertTrue(publication.readingOrder.isNotEmpty())
            assertTrue(publication.tableOfContents.isNotEmpty())
            val allParts = mutableListOf<String>()
            for (link in publication.readingOrder) {
                allParts.add(publication.get(link)!!.use { it.read().getOrNull()!!.decodeToString() })
            }
            val allHtml = allParts.joinToString("\n")
            assertTrue("Peter" in allHtml)
            assertTrue("McGregor" in allHtml)
        }
    }

    // Priority 3 — Production integration

    @Test
    fun duplicateDetectionSharingPositionRestorationAndDeletion() = runBlocking {
        val bytes = mobiIllustrated()
        assertEquals(ImportResult.Added, library.importBook("tide.mobi") { bytes.inputStream() })

        val shelf = library.library.first().single()
        val book = shelf.book
        val id = book.bookId
        val asset = db.libraryDao().files().single()
        assertEquals(BookFormat.Mobi, library.formatOf(id))
        assertEquals(BookFormat.Epub, asset.readingFormat)
        assertEquals("mobi", asset.sourceExtension)
        assertEquals(copyAndHash(bytes.inputStream()).sha256, asset.sourceSha256)
        assertNotEquals(asset.sourceSha256, book.assetSha256)

        val epub = File(root, "books/${book.assetSha256}.epub")
        val original = File(root, "books/${asset.sourceSha256}.mobi")
        val cover = library.cover(book.assetSha256)
        assertArrayEquals(bytes, original.readBytes())
        assertTrue(epub.isFile && cover.isFile)

        // Exact reading-position restoration + bookmark/highlight persistence
        val location = library.openBook(id).use { opened ->
            val publication = opened.publication
            SavedLocation(checkNotNull(publication.locatorFromLink(publication.readingOrder[1])))
        }
        library.recordReading(book, 100, location)
        library.saveBookmark(book, location, "Night", 1, 120)
        library.saveHighlight(
            id,
            location.locator.copy(text = org.readium.r2.shared.publication.Locator.Text(highlight = "Moonlight")),
            "Night",
            1,
            HighlightColor.Blue,
            "A note",
        )

        val timestamp = epub.lastModified()
        db.close()
        db = database()
        library = LibraryRepository(context, db.libraryDao(), root)

        // Duplicate detection preserves existing converted EPUB and state
        assertEquals(ImportResult.Duplicate, library.importBook("renamed-copy.bin") { bytes.inputStream() })
        assertEquals(timestamp, epub.lastModified())
        assertEquals("mobi", library.history.first().single().format)
        assertEquals(1, library.bookmarks(book).first().size)
        assertEquals(1, library.highlights(id).first().size)

        library.openBook(id).use { opened ->
            val saved = SavedLocation.decode(opened.readingState?.locator, book.assetSha256)
            assertEquals(location.locator, opened.publication.resumeLocator(saved, "portrait", null))
        }

        // Original-file sharing & export
        val exportIntent = shelf.createExportDocument("Book")
        assertEquals("tide.mobi", exportIntent?.getStringExtra(Intent.EXTRA_TITLE))
        assertEquals("application/x-mobipocket-ebook", exportIntent?.type)
        val copy = ByteArrayOutputStream()
        library.writeBookCopy(id) { copy }
        assertArrayEquals(bytes, copy.toByteArray())

        val send = library.shareOriginal(id)
        assertEquals("application/x-mobipocket-ebook", send.type)
        val uri = checkNotNull(send.clipData?.getItemAt(0)?.uri)
        assertArrayEquals(bytes, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })

        // Relink when original or converted EPUB is missing
        assertTrue(original.delete())
        assertEquals(ImportResult.Relinked, library.importBook(null) { bytes.inputStream() })
        assertTrue(original.isFile)
        assertEquals(timestamp, epub.lastModified())

        assertTrue(epub.delete())
        assertEquals(ImportResult.Relinked, library.importBook(null) { bytes.inputStream() })
        assertTrue(epub.isFile)

        // Deletion and asset cleanup
        library.deleteBook(id)
        assertFalse(epub.exists() || original.exists() || cover.exists())
        assertTrue(library.library.first().isEmpty())
        assertTrue(db.libraryDao().files().isEmpty())
    }

    @Test
    fun importCancellationCleansTemporaryFiles() = runBlocking {
        val bytes = largeMobi(paragraphs = 30000)
        val job = launch(Dispatchers.IO) {
            library.importBook("large-cancel.mobi") { bytes.inputStream() }
        }
        withTimeout(10000) {
            while (File(root, "book-staging").list().orEmpty().isEmpty()) delay(1)
        }
        job.cancelAndJoin()
        assertStorageAndLibraryEmpty()
        assertTrue(library.library.first().isEmpty())
        assertTrue(db.libraryDao().files().isEmpty())
    }

    // Priority 4 — Large files

    @Test
    fun largeMobiConversionAndResourceMeasurement() = runBlocking {
        val bytes = largeMobi(paragraphs = 30000)
        val peak = java.util.concurrent.atomic.AtomicLong()
        val sample = launch(Dispatchers.IO) {
            while (isActive) {
                val rss = File("/proc/self/status").useLines { lines -> lines.first { it.startsWith("VmRSS:") } }
                    .filter(Char::isDigit).toLong()
                peak.set(maxOf(peak.get(), rss))
                delay(20)
            }
        }
        val elapsed = try {
            kotlin.system.measureTimeMillis {
                assertEquals(ImportResult.Added, library.importBook("stations.mobi") { bytes.inputStream() })
            }
        } finally {
            sample.cancelAndJoin()
        }

        val asset = db.libraryDao().files().single()
        val book = library.library.first().single().book
        instrumentation.sendStatus(0, android.os.Bundle().apply {
            putString(
                "stream",
                "\nMOBI large ms=$elapsed source=${asset.sourceBytes} epub=${asset.byteLength} sampledPeakRssKiB=${peak.get()}\n",
            )
        })
        assertEquals("Stations", book.title)
        assertTrue(asset.byteLength > 0)
        library.openBook(book.bookId).use { opened ->
            val publication = opened.publication
            assertTrue(publication.readingOrder.size > 1)
            val lastHtml = publication.get(publication.readingOrder.last())!!
                .use { it.read().getOrNull()!!.decodeToString() }
            assertTrue("Station 29999" in lastHtml)
        }
    }
}
