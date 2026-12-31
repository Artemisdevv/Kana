package com.artemis.ebookreader

import android.content.Intent
import android.net.Uri
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.data.library.*
import com.artemis.ebookreader.data.storage.copyAndHash
import com.artemis.ebookreader.feature.library.createExportDocument
import com.artemis.ebookreader.publication.BookFailure
import com.artemis.ebookreader.publication.BookProblem
import com.artemis.ebookreader.publication.SavedLocation
import com.artemis.ebookreader.publication.resumeLocator
import com.artemis.ebookreader.ui.bookProblemMessage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.readium.r2.shared.util.use

// Original synthetic fixtures. No external books or network access required.
internal fun novelFb2(title: String) = """<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0">
<description><title-info><book-title>$title</book-title><lang>en</lang></title-info></description>
<body><section><title><p>First chapter</p></title><p>A lantern floated out of the bay.</p></section>
<section><title><p>Second chapter</p></title><p>It returned with the tide.</p></section></body></FictionBook>"""

class Fb2WorkflowTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val name = "fb2-${UUID.randomUUID()}.db"
    private val root = File(context.cacheDir, "pdf-shares/$name").apply { mkdirs() }
    private fun database() = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
    private var db = database()
    private var library = LibraryRepository(context, db.libraryDao(), root)

    @After fun cleanup() {
        db.close()
        context.deleteDatabase(name)
        root.deleteRecursively()
    }

    private fun zip(content: ByteArray, path: String = "novel.fb2") = ByteArrayOutputStream().also { buffer ->
        ZipOutputStream(buffer).use {
            it.putNextEntry(ZipEntry(path))
            it.write(content)
        }
    }.toByteArray()

    private fun illustrated() = """<?xml version="1.0" encoding="UTF-8"?>
        <FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0" xmlns:l="http://www.w3.org/1999/xlink">
        <stylesheet type="text/css">.aside {text-align: center; background:url(https://invalid.example)}</stylesheet>
        <description><title-info><author><first-name>Ada</first-name><last-name>River</last-name></author>
        <book-title>灯 &amp; Tide</book-title><coverpage><image l:href="#cover"/></coverpage><lang>zh</lang>
        </title-info><document-info><id>river-1</id></document-info><publish-info><publisher>Harbor</publisher><year>2025</year></publish-info></description>
        <body><section id="one"><title><p>潮</p></title>
        <epigraph><p><strong>Waves</strong> <emphasis>return</emphasis></p></epigraph>
        <image l:href="#cover"/><section><title><p>Night</p></title>
        <p><style name="aside">Moonlight</style><a type="note" l:href="#n">1</a></p>
        <poem><stanza><v>Луна</v><v>海</v></stanza></poem>
        <table><tr><th>Time</th><td>Midnight</td></tr></table>
        <p><a l:href="javascript:alert(1)">untrusted</a></p></section></section></body>
        <body name="notes"><section id="n"><title><p>Note</p></title><p><a l:href="#one">Return</a></p></section></body>
        <binary id="cover" content-type="image/png">iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=</binary>
        </FictionBook>""".trimIndent().toByteArray()

    @Test fun zippedFb2AllowsDirectoriesButRequiresOnePayload() = runBlocking {
        val content = novelFb2("Nested").toByteArray()
        fun archive(vararg names: String) = ByteArrayOutputStream().also { buffer ->
            ZipOutputStream(buffer).use { zip ->
                for (name in names) {
                    zip.putNextEntry(ZipEntry(name))
                    if (!name.endsWith('/')) zip.write(content)
                    zip.closeEntry()
                }
            }
        }.toByteArray()
        val bytes = archive("books/", "books/novel.fb2")
        assertEquals(ImportResult.Added, library.importBook("Nested.fb2.zip") { bytes.inputStream() })
        library.openBook(library.library.first().single().book.bookId).close()
        for (invalid in listOf(archive("../", "novel.fb2"), archive("books/", "a.fb2", "b.fb2"))) {
            try {
                library.importBook("invalid.fb2.zip") { invalid.inputStream() }
                fail("Accepted an unsafe or ambiguous archive")
            } catch (failure: BookFailure) {
                assertTrue(failure.problem in setOf(BookProblem.Unsafe, BookProblem.Unsupported))
            }
        }
        assertEquals(1, library.library.first().size)
    }

    @Test fun missingIllustrationsReportContentLossForPlainAndZippedBooks() = runBlocking {
        val bytes = """<FictionBook><body><section><image href="#missing"/></section></body></FictionBook>""".toByteArray()
        for ((filename, input) in listOf("empty.fb2" to bytes, "empty.fb2.zip" to zip(bytes))) {
            try {
                library.importBook(filename) { input.inputStream() }
                fail("Imported an empty publication")
            } catch (failure: BookFailure) {
                assertEquals(BookProblem.ContentLoss, failure.problem)
                assertEquals(R.string.book_conversion_content_loss, bookProblemMessage(failure.problem))
            }
            assertTrue(library.library.first().isEmpty())
        }
    }

    @Test fun illustratedRoundTrip() = runBlocking {
        val bytes = illustrated()
        val elapsed = kotlin.system.measureTimeMillis {
            assertEquals(ImportResult.Added, library.importBook("灯.fb2") { bytes.inputStream() })
        }
        val shelf = library.library.first().single()
        val book = shelf.book
        val asset = db.libraryDao().files().single()
        val id = book.bookId
        assertEquals("fb2", shelf.format)
        assertEquals("灯 & Tide", book.title)
        assertEquals("Ada River", book.authorLine)
        assertEquals("zh", book.language)
        assertEquals("Harbor", book.publisher)
        assertEquals("river-1", book.identifier)
        assertEquals(copyAndHash(bytes.inputStream()).sha256, asset.sourceSha256)
        assertEquals(2, asset.converterVersion)
        assertNotEquals(asset.sourceSha256, book.assetSha256)
        val epub = File(root, "books/${book.assetSha256}.epub")
        val original = File(root, "books/${asset.sourceSha256}.fb2")
        report("illustrated ms=$elapsed source=${bytes.size} epub=${epub.length()}")
        assertArrayEquals(bytes, original.readBytes())
        assertEquals(book.assetSha256, epub.inputStream().use { copyAndHash(it) }.sha256)
        assertTrue(library.cover(book.assetSha256).isFile)
        if (InstrumentationRegistry.getArguments().getString("checkEpub") == "true") {
            report("fixture=" + android.util.Base64.encodeToString(epub.readBytes(), android.util.Base64.NO_WRAP))
        }
        ZipFile(epub).use { archive ->
            val first = archive.entries().nextElement()
            assertEquals("mimetype", first.name)
            assertEquals(ZipEntry.STORED, first.method)
            fun read(path: String) = archive.getInputStream(archive.getEntry(path)).bufferedReader().use { it.readText() }
            archive.entries().asSequence().filter { it.name.substringAfterLast('.') in setOf("opf", "xml", "xhtml") }.forEach {
                archive.getInputStream(it).use { input ->
                    javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                        .newDocumentBuilder().parse(input)
                }
            }
            val chapter = read("chapter-1.xhtml")
            for (token in listOf("Луна", "海", "<table", "<strong", "<em ", "<blockquote", "image-1.png", "chapter-2.xhtml#a", "noteref")) {
                assertTrue(token, token in chapter)
            }
            assertFalse("javascript:" in chapter)
            assertTrue("chapter-1.xhtml#a" in read("chapter-2.xhtml"))
            assertTrue("text-align:center" in read("style.css"))
            assertFalse("https:" in read("style.css"))
        }
        val location = library.openBook(id).use {
            val publication = it.publication
            assertEquals("Night", publication.tableOfContents.first().children.single().title)
            assertEquals(2, publication.readingOrder.size)
            SavedLocation(checkNotNull(publication.locatorFromLink(publication.readingOrder[1])))
        }
        library.recordReading(book, 100, location)
        library.saveBookmark(book, location, "Note", 1, 120)
        library.saveHighlight(id, location.locator.copy(text = org.readium.r2.shared.publication.Locator.Text(highlight = "Return")),
            "Note", 1, HighlightColor.Blue, "A note")
        val timestamp = epub.lastModified()
        db.close()
        db = database()
        library = LibraryRepository(context, db.libraryDao(), root)
        assertEquals(ImportResult.Duplicate, library.importBook("new.bin") { bytes.inputStream() })
        assertEquals(timestamp, epub.lastModified())
        assertEquals("fb2", library.history.first().single().format)
        assertEquals(1, library.bookmarks(book).first().size)
        assertEquals(1, library.highlights(id).first().size)
        library.openBook(id).use {
            val saved = SavedLocation.decode(it.readingState?.locator, book.assetSha256)
            assertEquals(location.locator, it.publication.resumeLocator(saved, "portrait", null))
        }
        library.openPaginationPublication(book.assetSha256).use { assertEquals(2, it.readingOrder.size) }
        assertTrue(original.delete())
        assertEquals(ImportResult.Relinked, library.importBook(null) { bytes.inputStream() })
        assertEquals(timestamp, epub.lastModified())
        assertTrue(epub.delete())
        assertEquals(ImportResult.Relinked, library.importBook(null) { bytes.inputStream() })
        assertTrue(epub.isFile)
        library.deleteBook(id)
        assertFalse(epub.exists() || original.exists() || library.cover(book.assetSha256).exists())
        assertTrue(library.library.first().isEmpty())
    }

    @Test fun folderBatchIdentityFailureRepairAndCancellation() = runBlocking {
        val first = File(root, "one/book.fb2").apply { parentFile!!.mkdirs(); writeText(novelFb2("First")) }
        val second = File(root, "two/book.fb2").apply { parentFile!!.mkdirs(); writeText(novelFb2("Second")) }
        val renamed = first.copyTo(File(root, "renamed.fb2"))
        val broken = File(root, "misleading.epub").apply { writeText("invalid") }
        val reports = mutableListOf<ImportSummary>()
        val result = library.importBatch(listOf(first, broken, renamed, second), { reports.add(it) }) {
            library.importBook(it.name, it::inputStream)
        }
        assertEquals(ImportSummary(2, 1, 0, 1), result)
        assertEquals(4, reports.size)
        assertTrue(("book.fb2" to first.length()) in library.sourceHints())
        val digest = first.inputStream().use { copyAndHash(it).sha256 }
        val original = File(root, "books/$digest.fb2")
        assertTrue(original.delete())
        val job = launch {
            library.importBatch(listOf(renamed, second), {
                assertEquals(ImportSummary(0, 0, 1, 0), it)
                cancel()
            }) { library.importBook(it.name, it::inputStream) }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(original.exists())
        assertEquals(2, library.library.first().size)
        assertTrue(listOf(first, second, renamed, broken).all { it.exists() })
    }

    @Test fun compressedLegacyShareAndBulk() = runBlocking {
        val xml = "<?xml version=\"1.0\" encoding=\"windows-1251\"?>" + novelFb2("Маяк")
        val bytes = zip(xml.toByteArray(charset("windows-1251")))
        val file = File(root, "legacy.fb2.zip").apply { writeBytes(bytes) }
        val second = File(root, "other.bin").apply { writeText(novelFb2("出航")) }
        assertEquals(ImportSummary(2, 1, 0, 0), library.importBooks(listOf(file, file, second).map(Uri::fromFile)))
        val entry = library.library.first().single { it.book.title == "Маяк" }
        assertTrue(entry.matchesSearch("fb2"))
        assertEquals(BookFormat.Fb2, library.formatOf(entry.book.bookId))
        assertEquals(file.name, entry.createExportDocument("Book")?.getStringExtra(Intent.EXTRA_TITLE))
        val copy = ByteArrayOutputStream()
        library.writeBookCopy(entry.book.bookId) { copy }
        assertArrayEquals(bytes, copy.toByteArray())
        val send = library.shareOriginal(entry.book.bookId)
        assertEquals("application/zip", send.type)
        val uri = checkNotNull(send.clipData?.getItemAt(0)?.uri)
        assertArrayEquals(bytes, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
        assertEquals(RenameResult.Renamed, library.renameBook(entry.book.bookId, "New"))
        assertEquals("New.fb2.zip", db.libraryDao().book(entry.book.bookId)?.sourceName)
    }

    @Test fun unicodeAndXmlEntities() = runBlocking {
        val text = "<?xml version=\"1.0\" encoding=\"UTF-16\"?>" +
            novelFb2("星 &amp; 🌊").replace("with the tide", "with &#x6D77; &amp; the tide")
        val bytes = text.toByteArray(Charsets.UTF_16)
        assertEquals(ImportResult.Added, library.importBook("test.fb2") { bytes.inputStream() })
        val shelf = library.library.first().single()
        assertEquals("星 & 🌊", shelf.book.title)
        assertEquals("application/x-fictionbook+xml", shelf.createExportDocument("Book")?.type)
        val uri = library.shareOriginal(shelf.book.bookId).clipData!!.getItemAt(0).uri!!
        assertArrayEquals(bytes, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
        library.openBook(shelf.book.bookId).use { opened ->
            val publication = opened.publication
            val second = publication.get(publication.readingOrder[1])!!.use { it.read().getOrNull()!!.decodeToString() }
            assertTrue(second, "海 &amp; the tide" in second)
        }
    }

    @Test fun hostileAndAbortedInputs() = runBlocking {
        val valid = novelFb2("Local")
        val hostile = listOf(
            "<!DOCTYPE FictionBook [<!ENTITY x SYSTEM 'file:///etc/passwd'>]>$valid",
            valid.dropLast(17),
            valid.replace("A lantern", "x".repeat(600000)),
            valid.replace("A lantern", "&unknown;"),
            valid.replace("A lantern", "<![CDATA[" + "<".repeat(600000) + "]]>"),
            valid.replace("A lantern", "<section>".repeat(110)),
            valid.replace("</FictionBook>", "<binary id=\"x\">!===</binary></FictionBook>"),
            valid.replace("<body>", "<body><section id=\"same\"/><section id=\"same\"/>"),
        ).map { it.toByteArray() } + listOf(zip(valid.toByteArray(), "../escape.fb2"),
            zip(ByteArray(2_000_000) { 65 }), zip(valid.toByteArray()).dropLast(10).toByteArray())
        for ((i, bytes) in hostile.withIndex()) {
            try {
                library.importBook("bad.fb2") { bytes.inputStream() }
                fail("Accepted input $i")
            } catch (_: IOException) { }
        }
        val source = File(root, "large.fb2")
        source.bufferedWriter().use { out ->
            out.write("<FictionBook><body><section>")
            repeat(50000) { out.write("<p>Wave $it returned.</p>") }
            out.write("</section></body></FictionBook>")
        }
        val job = launch(Dispatchers.IO) { library.importBook("large.fb2") { source.inputStream() } }
        withTimeout(10000) { while ((File(root, "book-staging").list()?.size ?: 0) < 2) delay(1) }
        job.cancelAndJoin()
        assertTrue(File(root, "book-staging").list().orEmpty().isEmpty())
        assertTrue(File(root, "books").list().orEmpty().isEmpty())
        assertTrue(library.library.first().isEmpty())
    }

    @Test fun failedCommitAndCrashRecovery() = runBlocking {
        val bytes = novelFb2("Restart").toByteArray()
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER fail_add BEFORE INSERT ON books BEGIN SELECT RAISE(ABORT, 'test'); END")
        try {
            library.importBook("book.fb2") { bytes.inputStream() }
            fail("Expected Room failure")
        } catch (_: android.database.SQLException) { }
        sql.execSQL("DROP TRIGGER fail_add")
        assertTrue(File(root, "books").list().orEmpty().isEmpty())
        assertTrue(File(root, "book-staging").list().orEmpty().isEmpty())
        assertTrue(db.libraryDao().files().isEmpty())
        assertEquals(ImportResult.Added, library.importBook("book.fb2") { bytes.inputStream() })
        val asset = db.libraryDao().files().single()
        val trash = File(root, "book-trash").apply { mkdirs() }
        val moved = File(root, "books").listFiles()!!
        assertEquals(2, moved.size)
        moved.forEach { assertTrue(it.renameTo(File(trash, it.name))) }
        val reading = "a".repeat(64)
        val source = "b".repeat(64) + ".fb2"
        val leftovers = listOf(File(root, "books/$reading.epub"), File(root, "books/$source"),
            File(root, "book-staging/pending-$reading-$source"))
        leftovers.forEach { it.createNewFile() }
        library = LibraryRepository(context, db.libraryDao(), root)
        library.recover()
        assertTrue(moved.all { it.isFile })
        assertTrue(leftovers.none { it.exists() })
        sql.execSQL("UPDATE imported_files SET converterVersion = 0")
        assertEquals(ImportResult.Duplicate, library.importBook("book.fb2") { bytes.inputStream() })
        assertTrue(File(root, "books/${asset.sha256}.epub").delete())
        assertEquals(ImportResult.Relinked, library.importBook("book.fb2") { bytes.inputStream() })
        assertEquals(2, db.libraryDao().files().single().converterVersion)
        assertEquals(asset.sha256, db.libraryDao().files().single().sha256)
    }

    private suspend fun restart() {
        library = LibraryRepository(context, db.libraryDao(), root)
        library.recover()
    }

    @Test fun independentAvailabilityAndReconciliation() = runBlocking {
        val bytes = novelFb2("Recovery").toByteArray()
        library.importBook("recovery.fb2") { bytes.inputStream() }
        val asset = db.libraryDao().files().single()
        val id = library.library.first().single().book.bookId
        val original = File(root, "books/${asset.sourceSha256}.fb2")
        val epub = File(root, "books/${asset.sha256}.epub")
        val normalized = epub.readBytes()
        assertTrue(original.delete())
        restart()
        var row = library.library.first().single()
        assertTrue(row.available && !row.originalAvailable)
        library.openBook(id).use { assertEquals(2, it.publication.readingOrder.size) }
        original.writeBytes(bytes)
        epub.writeBytes(ByteArray(normalized.size))
        restart()
        row = library.library.first().single()
        assertTrue(!row.available && row.originalAvailable)
        assertTrue(epub.delete())
        restart()
        val copy = ByteArrayOutputStream()
        library.writeBookCopy(id) { copy }
        assertArrayEquals(bytes, copy.toByteArray())
        val uri = library.shareOriginal(id).clipData!!.getItemAt(0).uri!!
        assertArrayEquals(bytes, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
        epub.writeBytes(normalized)
        original.writeBytes(ByteArray(bytes.size))
        restart()
        row = library.library.first().single()
        assertTrue(row.available && !row.originalAvailable)
        original.writeBytes(bytes)
        restart()
        row = library.library.first().single()
        assertTrue(row.available && row.originalAvailable)
        assertTrue(original.delete())
        library.deleteBook(id)
        assertFalse(epub.exists())
        assertTrue(db.libraryDao().files().isEmpty())
    }

    @Test fun compatibleReplacementPreservesPositions() = replacement(true)
    @Test fun unprovenReplacementQuarantinesLocatorsAndRollsBackOnFailure() = replacement(false)

    private fun replacement(compatible: Boolean) = runBlocking {
        val bytes = novelFb2("Old edition").toByteArray()
        library.importBook("old.fb2") { bytes.inputStream() }
        val dao = db.libraryDao()
        val current = dao.files().single()
        val book = library.library.first().single().book
        val id = book.bookId
        val location = library.openBook(id).use { session ->
            SavedLocation(checkNotNull(session.publication.locatorFromLink(session.publication.readingOrder.first())))
        }
        // Model a missing historical ZIP with a distinct container digest.
        val old = current.copy(sha256 = "d".repeat(64), state = "MISSING", converterVersion = 1,
            spineHash = if (compatible) checkNotNull(current.spineHash) else null)
        dao.updateFile(current.copy(sourceSha256 = null))
        dao.insertFile(old)
        assertEquals(1, dao.switchAsset(id, current.sha256, old.sha256))
        dao.deleteFileRow(current.sha256)
        assertTrue(File(root, "books/${current.sha256}.epub").delete())
        val historical = checkNotNull(dao.book(id))
        library.recordReading(historical, 300, location)
        val mark = library.saveBookmark(historical, location, "Chapter", 0, 200)
        library.saveHighlight(id, location.locator.copy(text = org.readium.r2.shared.publication.Locator.Text(
            highlight = "unmatched passage")), "Chapter", 0, HighlightColor.Blue, "Keep me")
        library.saveHighlight(id, location.locator.copy(text = org.readium.r2.shared.publication.Locator.Text(
            before = "A lantern ", highlight = "floated", after = " out of the bay.")), "Chapter", 0, HighlightColor.Green)
        if (!compatible) {
            val sql = db.openHelper.writableDatabase
            sql.execSQL("CREATE TRIGGER block_switch BEFORE UPDATE OF assetSha256 ON books BEGIN SELECT RAISE(ABORT,'fail'); END")
            try {
                library.importBook("again.fb2") { bytes.inputStream() }
                fail("Expected rollback")
            } catch (_: android.database.SQLException) { }
            sql.execSQL("DROP TRIGGER block_switch")
            assertEquals(old, dao.files().single())
            assertEquals(historical, dao.book(id))
            assertEquals(mark, dao.bookmarks(id).first().single())
            assertFalse(File(root, "books/${current.sha256}.epub").exists())
            assertTrue(File(root, "book-staging").list().orEmpty().isEmpty())
        }
        assertEquals(ImportResult.Relinked, library.importBook("again.fb2") { bytes.inputStream() })
        restart()
        assertEquals(book, dao.book(id))
        assertEquals(300L, dao.readingState(id)?.lastReadAt)
        assertEquals(mark.bookmarkId, dao.bookmarks(id).first().single().bookmarkId)
        assertEquals("Keep me", dao.highlights(id).first().single { it.note != null }.note)
        assertEquals(!compatible, library.library.first().single().unresolved)
        val state = checkNotNull(dao.readingState(id))
        if (compatible) {
            assertNotNull(SavedLocation.decode(state.locator, book.assetSha256))
            assertEquals(1, library.bookmarks(book).first().size)
            assertEquals(2, library.highlights(id).first().size)
        } else {
            assertNull(state.locator)
            assertNull(state.progression)
            assertTrue(library.bookmarks(book).first().isEmpty())
            assertEquals("floated", library.highlights(id).first().single().record.selectedText)
            library.recordReading(book, 400, location)
            assertNotNull(SavedLocation.decode(dao.unresolvedPositions(id).single().previous.locator, old.sha256))
        }
    }

    @Test fun exportSerializesRepairAndDeletionWithoutBlockingOtherBooks() = runBlocking {
        val bytes = novelFb2("Pinned").toByteArray()
        library.importBook("one.fb2") { bytes.inputStream() }
        val book = library.library.first().single().book
        val id = book.bookId
        library.importBook("two.fb2") { novelFb2("Other").byteInputStream() }
        val other = library.library.first().single { it.book.bookId != id }.book
        assertTrue(File(root, "books/${book.assetSha256}.epub").delete())
        val ready = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        val copy = ByteArrayOutputStream()
        val exporting = async(Dispatchers.IO) {
            library.writeBookCopy(id) {
                ready.complete(Unit)
                check(release.await(20, java.util.concurrent.TimeUnit.SECONDS))
                copy
            }
        }
        try {
            withTimeout(5000) { ready.await() }
            val repairing = launch(Dispatchers.IO) { library.importBook("one.fb2") { bytes.inputStream() } }
            withTimeout(5000) { while (File(root, "book-staging").list().orEmpty().isEmpty()) delay(5) }
            repairing.cancelAndJoin()
            assertTrue(File(root, "book-staging").list().orEmpty().isEmpty())
            assertEquals(book, db.libraryDao().book(id))
            val deletion = async(Dispatchers.IO) { library.deleteBook(id) }
            withTimeout(5000) { library.openBook(other.bookId).close() }
            assertFalse(deletion.isCompleted)
            release.countDown()
            exporting.await()
            assertNotNull(deletion.await())
            assertArrayEquals(bytes, copy.toByteArray())
            assertNull(db.libraryDao().book(id))
        } finally {
            release.countDown()
        }
    }

    @Test fun replacementCrashMarkersRespectRoomOwnership() = runBlocking {
        val bytes = novelFb2("Journal").toByteArray()
        library.importBook("journal.fb2") { bytes.inputStream() }
        val live = db.libraryDao().files().single()
        val other = "9".repeat(64)
        val staging = File(root, "book-staging")
        for (committed in listOf(false, true)) {
            val pair = if (committed) "$other-${live.sha256}" else "${live.sha256}-$other"
            val marker = File(staging, "replace-$pair").apply { createNewFile() }
            val incoming = File(staging, "incoming-1234.part").apply { writeText("partial") }
            val scratch = File(staging, "normalized-1234.part").apply { writeText("partial") }
            val stale = File(root, "books/$other.epub").apply { writeText("abandoned") }
            restart()
            assertFalse(marker.exists() || stale.exists() || scratch.exists() || incoming.exists())
            assertEquals(live, db.libraryDao().files().single())
            assertArrayEquals(bytes, File(root, "books/${live.sourceSha256}.fb2").readBytes())
            assertTrue(File(root, "books/${live.sha256}.epub").isFile)
        }
    }

    @Test fun cancellationDuringReconversionPreservesCatalogAndSource() = runBlocking {
        val bytes = novelFb2("Cancel").replace("A lantern", "A lantern".repeat(30000)).toByteArray()
        library.importBook("cancel.fb2") { bytes.inputStream() }
        val dao = db.libraryDao()
        val old = dao.files().single().copy(state = "MISSING", converterVersion = 1)
        dao.updateFile(old)
        assertTrue(File(root, "books/${old.sha256}.epub").delete())
        val job = launch(Dispatchers.IO) { library.importBook("cancel.fb2") { bytes.inputStream() } }
        withTimeout(10000) {
            while (File(root, "book-staging").list().orEmpty().none { it.startsWith("normalized-") }) delay(1)
        }
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(old, dao.files().single())
        assertArrayEquals(bytes, File(root, "books/${old.sourceSha256}.fb2").readBytes())
        assertTrue(File(root, "book-staging").list().orEmpty().isEmpty())
        assertEquals(ImportResult.Relinked, library.importBook("cancel.fb2") { bytes.inputStream() })
    }

    @Test fun largeNovel() = runBlocking {
        val file = File(root, "novel.fb2")
        file.bufferedWriter().use { out ->
            out.write("<FictionBook><body><section><title><p>The tide</p></title>")
            repeat(60000) { out.write("<p>At station $it the tide rose again. A silver light moved on the water, beyond the river mouth.</p>") }
            out.write("</section></body></FictionBook>")
        }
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
            kotlin.system.measureTimeMillis { library.importBook("novel.fb2") { file.inputStream() } }
        } finally { sample.cancelAndJoin() }
        val asset = db.libraryDao().files().single()
        report("large ms=$elapsed source=${asset.sourceBytes} epub=${asset.byteLength} sampledPeakRssKiB=${peak.get()}")
        library.openBook(library.library.first().single().book.bookId).use {
            assertTrue(it.publication.readingOrder.size > 1)
        }
    }

    private fun report(value: String) = instrumentation.sendStatus(0, android.os.Bundle().apply {
        putString("stream", "\nFB2 $value\n")
    })
}
