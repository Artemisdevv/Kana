package com.artemis.ebookreader

import android.content.Intent
import androidx.core.content.FileProvider
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.app.Selection
import com.artemis.ebookreader.app.completionTime
import com.artemis.ebookreader.data.backup.*
import com.artemis.ebookreader.data.library.*
import com.artemis.ebookreader.pdf.reader.PdfReadingPosition
import com.artemis.ebookreader.publication.SavedLocation
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.readium.r2.shared.util.use

class RestoreInteractionDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext
    private val name = "interactions-${UUID.randomUUID()}.db"
    // FileProvider can serve only the test's private subtree here.
    private val root = File(context.cacheDir, "pdf-shares/$name")
    private fun open() = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
    private fun asset(filename: String) = runner.context.assets.open(filename).use { it.readBytes() }
    private val archive = File(root, "test.kanabk")
    private val destination = object : BackupDestination {
        override fun open() = archive.outputStream()
        override fun remove() = archive.delete()
    }

    private fun persistent(
        exercise: suspend (LibraryDao, LibraryRepository) -> Unit,
        reopened: suspend (LibraryDao) -> Unit,
    ) = runBlocking {
        check(root.mkdirs())
        try {
            val db = open()
            try {
                val dao = db.libraryDao()
                exercise(dao, LibraryRepository(context, dao, root, db))
            } finally { db.close() }
            val next = open()
            try { reopened(next.libraryDao()) } finally { next.close() }
        } finally {
            context.deleteDatabase(name)
            root.deleteRecursively()
        }
    }

    @Test fun matchingAdditionRetiresLink() = addition(linked = true, changed = false)
    @Test fun mismatchedAdditionPreservesLink() = addition(linked = true, changed = true)
    @Test fun providerChangesAfterVerification() = addition(linked = true, changed = true, swap = true)
    @Test fun ordinaryAdditionRetiresHistory() = addition(linked = false, changed = false)

    private fun addition(linked: Boolean, changed: Boolean, swap: Boolean = false) {
        val file = File(root, "fixture.pdf")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.pdf-share", file)
        val original = asset("text.pdf")
        val replacement = original.copyOf().apply { this[7] = '5'.code.toByte() }
        fun digest(bytes: ByteArray) = checkNotNull(externalDigest({ bytes.inputStream() }, {}))
        val expected = digest(original)
        val imported = if (changed) replacement else original
        val key = if (linked) "kana-linked:$expected:$uri" else uri.toString()
        val previous = ExternalPdfReading(key, "Original", 456, "pdf:1:1:0.3:0.5:1.0", 2, true)
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val resolver = context.contentResolver
        fun held() = resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            persistent({ dao, library ->
                file.writeBytes(if (swap) original else imported)
                context.grantUriPermission(context.packageName, uri, flags or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                resolver.takePersistableUriPermission(uri, flags)
                assertTrue(held())
                dao.saveExternalPdfReading(previous)
                val integration = PdfLibraryIntegration(context, library, dao, scope)
                if (swap) {
                    resolver.openFileDescriptor(uri, "r")!!.use { descriptor ->
                        val bytes = android.os.ParcelFileDescriptor.AutoCloseInputStream(
                            android.os.ParcelFileDescriptor.dup(descriptor.fileDescriptor)).use { it.readBytes() }
                        assertEquals(expected, digest(bytes))
                    }
                    file.writeBytes(replacement)
                }
                val result = integration.addPdfToLibrary(uri, PdfReadingPosition(0, .2f, .3f, 1f), 2)
                assertEquals(digest(imported), dao.book(result.bookId)!!.assetSha256)
                assertNotNull(dao.readingState(result.bookId)?.locator)
            }, { dao ->
                assertEquals(if (changed) previous else null, dao.externalPdfReading(uri.toString()))
                assertEquals(changed, held())
                assertEquals(digest(imported), dao.catalogBooks().single().assetSha256)
            })
        } finally {
            scope.cancel()
            if (held()) resolver.releasePersistableUriPermission(uri, flags)
            context.revokeUriPermission(uri, flags)
        }
    }

    @Test fun malformedExternalHistoryRejectsExportWithoutChangingRowsOrTime() {
        val row = ExternalPdfReading("content://fixture/doc", "PDF", 1, "pdf:2:1:0:0:1:bad", 2, false)
        persistent({ dao, library ->
            dao.saveExternalPdfReading(row)
            val result = library.backupOperation().run(destination, setOf(Category.HISTORY)) as BackupResult.Failure
            assertTrue(result.cause is InvalidExternalCheckpoint)
            assertTrue(result.destinationRemoved)
            assertFalse(archive.exists())
            assertEquals(42L, result.completionTime { 99L } ?: 42L)
            assertEquals(1, decodePdfPosition(row.checkpoint)?.currentPageIndex)
            assertNull(decodeArchivePdfPosition(row.checkpoint))
        }, { dao -> assertEquals(row, dao.backupExternal().single()) })
    }

    @Test fun historyOnlyReplacementFencesClearedSessionsAndReopensWithoutLosingProgress() {
        lateinit var epub: String
        lateinit var pdf: String
        lateinit var other: String
        persistent({ dao, library ->
            for (filename in listOf("alice.epub", "text.pdf", "kana4a8c52.fb2")) {
                assertEquals(ImportResult.Added, library.importBook(filename) { asset(filename).inputStream() })
            }
            val ids = dao.catalogBooks().associate { it.sourceName to it.bookId }
            epub = ids.getValue("alice.epub")
            pdf = ids.getValue("text.pdf")
            other = ids.getValue("kana4a8c52.fb2")
            // History contains reset markers for two books and a live entry for the third.
            for (id in listOf(epub, pdf)) dao.insertReadingState(ReadingState(id, null, historyHiddenAt = 12))
            dao.insertReadingState(ReadingState(other, 50))
            val selection = Selection(setOf(Category.HISTORY), replace = true)
            assertTrue(library.backupOperation().run(destination, selection.categories) is BackupResult.Success)
            dao.updateReadingState(ReadingState(epub, 100, 100, progression = .7))
            dao.updateReadingState(ReadingState(pdf, 100, 100, "pdf:1:1:0:0:1"))
            val oldPdf = checkNotNull(library.pdfCheckpoint(pdf))
            val oldBook = library.openBook(epub)
            val unaffected = library.openBook(other)
            try {
                val input = BackupInput { archive.inputStream() }
                val preview = library.restoreOperation().inspect(input, selection.categories, replace = true)
                val result = library.restoreOperation().restore(input, selection.options(preview))
                assertTrue(result.toString(), result is RestoreResult.Success)
                withTimeout(5000) {
                    library.awaitStaleSession(epub, oldBook.readingGeneration)
                    library.awaitStaleSession(pdf, oldPdf.second)
                }
                library.recordReading(oldBook, 200, null)
                library.recordPdfReading(pdf, oldPdf.second, true, PdfReadingPosition(0, 0f, 0f, 1f), 200)
                assertEquals(ReadingState(epub, null, 100, progression = .7, historyHiddenAt = 12), dao.readingState(epub))
                assertEquals(ReadingState(pdf, null, 100, "pdf:1:1:0:0:1", historyHiddenAt = 12), dao.readingState(pdf))
                library.recordReading(unaffected, 250, null)
                assertEquals(250L, dao.readingState(other)?.lastReadAt)
            } finally {
                oldBook.close()
                unaffected.close()
            }
            library.openBook(epub).use { fresh ->
                assertEquals(.7, fresh.readingState!!.progression!!, 0.0)
                val loc = checkNotNull(fresh.publication.locatorFromLink(fresh.publication.readingOrder.first()))
                library.recordReading(fresh, 300, null)
                library.recordReading(fresh, 310, SavedLocation(loc.copy(
                    locations = loc.locations.copy(progression = .8, totalProgression = .8))))
            }
            val (position, generation) = checkNotNull(library.pdfCheckpoint(pdf))
            assertEquals(1, position?.page)
            library.recordPdfReading(pdf, generation, true, PdfReadingPosition(0, .2f, .3f, 1f), 300)
            library.recordPdfReading(pdf, generation, false, PdfReadingPosition(0, .4f, .5f, 1f), 310)
        }, { dao ->
            for (id in listOf(epub, pdf)) {
                val state = checkNotNull(dao.readingState(id))
                assertEquals(310L, state.positionUpdatedAt)
                assertNull(state.historyHiddenAt)
            }
            assertEquals(.8, dao.readingState(epub)!!.progression!!, 0.0)
            assertEquals("pdf:1:0:0.4:0.5:1.0", dao.readingState(pdf)?.locator)
            assertEquals(250L, dao.readingState(other)?.lastReadAt)
        })
    }
}
