package com.artemis.ebookreader

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.data.backup.*
import com.artemis.ebookreader.app.completionTime
import com.artemis.ebookreader.data.library.BackupRows
import com.artemis.ebookreader.data.library.ExternalPdfReading
import com.artemis.ebookreader.data.library.contentIdentity
import com.artemis.ebookreader.data.library.localDocument
import com.artemis.ebookreader.data.library.LibraryDatabase
import com.artemis.ebookreader.data.library.LibraryRepository
import com.artemis.ebookreader.data.library.ReadingState
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class BackupDeviceTest {
    @Test fun finalByteLimitAndRefusedRemovalNeverAdvanceCompletionTime() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        try {
            val target = File(root, "private.kanabk")
            var attempts = 0
            val destination = object : BackupDestination {
                override fun open() = target.outputStream()
                override fun remove(): Boolean { attempts++; return false }
            }
            val snapshot = Snapshot(BackupRows(), emptyMap(), mapOf("app_amoled_black" to true), createdAt = 42)
            val source = SnapshotSource { _, _, emit -> emit(snapshot) }
            val categories = setOf(Category.SETTINGS)
            val good = BackupOperation(source, "device").run(destination, categories)
            assertTrue(good is BackupResult.Success)
            val prior = good.completionTime { 123L }
            val capacity = target.length() - 1
            val result = BackupOperation(source, "device", ReadLimits(compressed = capacity)).run(destination, categories)
            assertTrue(result is BackupResult.Failure && result.cause is BackupLimitExceeded && !result.destinationRemoved)
            assertEquals(capacity, target.length())
            assertEquals(1, attempts)
            assertEquals(123L, result.completionTime { 456L } ?: prior)
            assertTrue(runCatching {
                target.inputStream().use { input ->
                    ArchiveInput(input, ReadLimits()) {}.read { java.io.ByteArrayOutputStream() }
                }
            }.isFailure)
        } finally { root.deleteRecursively() }
        Unit
    }

    @Test fun failedPublicationFencesQueuedRoomWritesUntilStartupReplay() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val dao = db.libraryDao()
            val library = LibraryRepository(context, dao, root)
            library.importBook("incoming.fb2") { novelFb2("Incoming").byteInputStream() }
            val incoming = dao.catalogBooks().single()
            val file = File(root, "fault.kanabk")
            val categories = Category.full - Category.READER - Category.SETTINGS
            val dest = object : BackupDestination {
                override fun open() = file.outputStream()
                override fun remove() = file.delete()
            }
            assertTrue(library.backupOperation().run(dest, categories) is BackupResult.Success)
            library.deleteBook(incoming.bookId)
            library.importBook("existing.fb2") { novelFb2("Existing").byteInputStream() }
            val book = dao.catalogBooks().single()
            library.recordReading(book, 100, null)
            val baseline = dao.backupRows(true, true, true, true)
            val obstruction = File(root, "books/${incoming.assetSha256}.epub")
            val journal = File(root, "restore-v1")
            val waiting = mutableListOf<Deferred<Throwable?>>()
            fun queue(action: suspend () -> Unit) {
                waiting += async(start = CoroutineStart.UNDISPATCHED) { runCatching { action() }.exceptionOrNull() }
            }
            val result = library.restoreOperation().restore(BackupInput { file.inputStream() }, RestoreOptions(categories)) {
                if (it.stage == RestoreStage.PUBLISHING) {
                    // Force rename failure after the journal decision, before Room commit.
                    check(obstruction.mkdir())
                    queue { library.recordReading(book, 200, null) }
                    queue { library.resetReading(book.bookId) }
                    queue { library.renameBook(book.bookId, "queued") }
                    queue { library.removeHighlight(book.bookId, "absent") }
                }
            }
            assertEquals(Recovery.REQUIRED, (result as RestoreResult.Failure).recovery)
            assertEquals(4, waiting.size)
            withTimeout(5000) { waiting.forEach { assertTrue(it.await() is CancellationException) } }
            assertTrue(File(journal, "commit").isFile)
            assertTrue(File(journal, "index").isFile)
            assertEquals(baseline, dao.backupRows(true, true, true, true))
            val restarted = LibraryRepository(context, dao, root)
            assertTrue(runCatching { restarted.resetReading(book.bookId) }.exceptionOrNull() is CancellationException)
            assertTrue(obstruction.delete())
            assertEquals(Recovery.COMPLETED, restarted.restoreOperation().recover())
            assertEquals(Recovery.NONE, restarted.restoreOperation().recover())
            assertFalse(journal.exists())
            assertEquals(2, dao.catalogBooks().size)
            restarted.recordReading(book, 300, null)
            assertEquals(300L, dao.readingState(book.bookId)?.lastReadAt)
        } finally {
            db.close()
            root.deleteRecursively()
        }
        Unit
    }

    @Test fun externalIdentityAndLinkedUriSurviveRoomReopen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "identity-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
        var db = open()
        try {
            val digest = "document".fingerprint()
            val key = "kana-detached:${"row".fingerprint()}:$digest"
            val row = ExternalPdfReading(key, "Document", 456, "pdf:2:1:0.30:0.50:1:2", 4, false)
            db.libraryDao().saveExternalPdfReading(row)
            db.close()
            db = open()
            assertEquals(digest, db.libraryDao().externalPdfReading(key)?.contentIdentity)
            val location = "content://example/document/a%25b"
            db.libraryDao().linkExternalPdf(row, location, false)
            db.close()
            db = open()
            val dao = db.libraryDao()
            assertNull(dao.externalPdfReading(key))
            val linked = requireNotNull(dao.externalPdfReading(location))
            assertEquals(digest, linked.contentIdentity)
            assertEquals(location, linked.localDocument)
            assertEquals(row, linked.copy(uri = key))
            assertEquals(1, dao.backupExternal().size)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun publicationRepairLeavesCapturedGenerationIntact() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val dao = db.libraryDao()
            val library = LibraryRepository(context, dao, root)
            val source = novelFb2("Generation").toByteArray()
            library.importBook("book.fb2") { source.inputStream() }
            val current = dao.files().single()
            val id = dao.catalogBooks().single().bookId
            val file = File(root, "books/${current.sha256}.epub")
            // Give the fixture a one-byte ZIP comment and a different container digest.
            val bytes = file.readBytes().also { it[it.size - 2] = 1 } + 65.toByte()
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
            val old = current.copy(sha256 = digest, converterVersion = 1, byteLength = bytes.size.toLong())
            val historical = File(root, "books/$digest.epub").apply { writeBytes(bytes) }
            dao.updateFile(current.copy(sourceSha256 = null))
            dao.insertFile(old)
            assertEquals(1, dao.switchAsset(id, current.sha256, digest))
            dao.deleteFileRow(current.sha256)
            assertTrue(file.delete())
            val target = File(root, backupFilename())
            val destination = object : BackupDestination {
                override fun open() = target.outputStream()
                override fun remove() = target.delete()
            }
            var repaired = false
            val result = library.backupOperation().run(destination) {
                if (!repaired && it.stage == Stage.FILES) {
                    repaired = true
                    assertTrue(historical.delete())
                    runBlocking { library.importBook("again.fb2") { source.inputStream() } }
                }
            }
            assertEquals(BackupResult.Success(0, 0), result)
            assertEquals(current.sha256, dao.files().single().sha256)
            ZipFile(target).use { archive ->
                assertArrayEquals(bytes, archive.getInputStream(archive.getEntry("objects/$digest")).use { it.readBytes() })
            }
        } finally {
            db.close()
            root.deleteRecursively()
        }
        Unit
    }

    @Test fun orphanPinsUnsupportedLinksAndLargeAnnotationSnapshot() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val dao = db.libraryDao()
            val library = LibraryRepository(context, dao, root)
            val source = novelFb2("Pins").toByteArray()
            library.importBook("pins.fb2") { source.inputStream() }
            val book = dao.catalogBooks().single()
            val reading = File(root, "books/${book.assetSha256}.epub")
            val pins = File(root, "backup-pins").apply { mkdir() }
            File(pins, reading.name).writeText("abandoned generation")
            // Import has already run recovery on the first repository. Simulate a fresh process.
            LibraryRepository(context, dao, root).recover()
            assertFalse(pins.exists())
            val target = File(root, backupFilename())
            val destination = object : BackupDestination {
                override fun open() = target.outputStream()
                override fun remove() = !target.exists() || target.delete()
            }
            val failing = object : BackupDestination by destination {
                override fun open(): java.io.OutputStream = throw java.io.IOException("Destination unavailable")
            }
            assertTrue(library.backupOperation().run(failing) is BackupResult.Failure)
            assertTrue(reading.isFile)
            assertFalse(pins.exists())
            assertFalse(target.exists())
            repeat(1000) { i ->
                dao.insertHighlight(com.artemis.ebookreader.data.library.Highlight(
                    "id$i", book.bookId, "unresolved:$i", "raw", "selection", null,
                    "yellow", "n".repeat(4096), 1, 2, 0, null))
            }
            val runtime = Runtime.getRuntime()
            var peak = 0L
            val start = System.nanoTime()
            var measured = false
            val result = library.backupOperation().run(destination) {
                if (!measured && it.stage == Stage.FILES) {
                    measured = true
                    val elapsed = System.nanoTime() - start
                    val retained = pins.listFiles()!!.sumOf { f -> f.length() }
                    android.util.Log.i("BackupDeviceTest", "Preparation ns=$elapsed retained bytes=$retained directory blocks=${android.system.Os.stat(pins.path).st_blocks}")
                    assertEquals(0L, retained)
                }
                peak = maxOf(peak, runtime.totalMemory() - runtime.freeMemory())
            }
            android.util.Log.i("BackupDeviceTest", "Sampled Java heap with 1000 notes = $peak")
            assertTrue(result is BackupResult.Success)
            val input = BackupInput { target.inputStream() }
            suspend fun <T> measureHeap(label: String, work: suspend () -> T): T = coroutineScope {
                fun used() = runtime.totalMemory() - runtime.freeMemory()
                val baseline = used()
                var javaPeak = baseline
                var nativePeak = 0L
                val sample = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    while (isActive) {
                        javaPeak = maxOf(javaPeak, used())
                        nativePeak = maxOf(nativePeak, android.os.Debug.getNativeHeapAllocatedSize())
                        delay(5)
                    }
                }
                try { work() } finally {
                    sample.cancelAndJoin()
                    android.util.Log.i("BackupDeviceTest", "$label baseline=$baseline javaPeak=$javaPeak nativePeak=$nativePeak")
                }
            }
            val selection = setOf(Category.HIGHLIGHTS)
            val preview = measureHeap("inspect") { library.restoreOperation().inspect(input, selection, replace = true) }
            assertEquals(1000, preview.highlights)
            val resultRestore = measureHeap("restore") {
                library.restoreOperation().restore(input,
                    RestoreOptions(selection, true, preview.manifestHash, reviewedRevision = preview.revision))
            }
            assertTrue(resultRestore is RestoreResult.Success)
            assertEquals(1000, dao.backupHighlights().size)
        } finally {
            db.close()
            root.deleteRecursively()
        }
        Unit
    }

    @Test fun deletionAfterCaptureKeepsOriginalPublicationAndCheckpoint() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val dao = db.libraryDao()
            val library = LibraryRepository(context, dao, root)
            val source = novelFb2("Export").toByteArray()
            library.importBook("test.fb2") { source.inputStream() }
            val book = dao.catalogBooks().single()
            val asset = dao.files().single()
            dao.insertReadingState(ReadingState(book.bookId, 1, progression = 0.25))
            val file = File(root, backupFilename())
            val destination = object : BackupDestination {
                override fun open() = file.outputStream()
                override fun remove() = file.delete()
            }
            var deleted = false
            val result = library.backupOperation().run(destination) {
                if (!deleted && it.stage == Stage.FILES) {
                    runBlocking { library.deleteBook(book.bookId) }
                    deleted = true
                }
            }
            assertEquals(BackupResult.Success(0, 0), result)
            assertTrue(dao.catalogBooks().isEmpty())
            ZipFile(file).use { zip ->
                fun bytes(name: String) = zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
                assertArrayEquals(source, bytes("objects/" + asset.sourceSha256))
                assertTrue(bytes("objects/" + asset.sha256).isNotEmpty())
                assertTrue(bytes("data/progress.ndjson").decodeToString().contains("0.25"))
            }

            val input = BackupInput { file.inputStream() }
            val reading = RestoreOptions(setOf(Category.PROGRESS))
            assertTrue(library.restoreOperation().restore(input, reading) is RestoreResult.Success)
            val pending = dao.catalogBooks().single()
            assertEquals("MISSING", dao.files().single().state)
            assertNull(dao.readingState(pending.bookId)?.lastReadAt)
            library.importBook("again.fb2") { source.inputStream() }
            assertEquals(pending.bookId, dao.catalogBooks().single().bookId)
            assertEquals("PRESENT", dao.files().single().state)
            assertEquals(0.25, dao.readingState(pending.bookId)!!.progression!!, 0.0)

            library.deleteBook(pending.bookId)
            val full = RestoreOptions(Category.full - Category.SETTINGS - Category.READER)
            repeat(2) {
                val restored = library.restoreOperation().restore(input, full)
                if (restored is RestoreResult.Failure) throw restored.cause
                assertTrue(restored is RestoreResult.Success)
                assertEquals(asset.sha256, dao.catalogBooks().single().assetSha256)
                assertEquals(asset, dao.files().single())
            }
            val cancel = library.backupOperation()
            assertEquals(BackupResult.Cancelled(true), cancel.run(destination) {
                if (it.stage == Stage.FILES) cancel.cancel()
            })
            assertFalse(File(root, "backup-pins").exists())
            assertFalse(file.exists())

            val reset = library.resetReading(dao.catalogBooks().single().bookId)
            assertNotNull(reset)
            val history = setOf(Category.HISTORY, Category.PROGRESS)
            assertTrue(library.backupOperation().run(destination, history) is BackupResult.Success)
            library.deleteBook(dao.catalogBooks().single().bookId)
            assertTrue(library.restoreOperation().restore(input, RestoreOptions(history)) is RestoreResult.Success)
            library.importBook("reset.fb2") { source.inputStream() }
            val id = dao.catalogBooks().single().bookId
            assertNotNull(dao.readingState(id)?.historyHiddenAt)
            LibraryRepository(context, dao, root).openBook(id).use { assertNull(it.readingState) }
        } finally {
            db.close()
            root.deleteRecursively()
        }
        Unit
    }
}
