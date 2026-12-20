package com.artemis.ebookreader

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.data.backup.*
import com.artemis.ebookreader.data.library.*
import com.artemis.ebookreader.pdf.reader.PdfReadingPosition
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class RestoreSafetyDeviceTest {
    // Hold a snapshot on an independent connection while the Room writer advances.
    @Test fun pinnedWalReaderPreventsCompleteCheckpoint() = runBlocking {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 35)
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "checkpoint-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(ctx, LibraryDatabase::class.java, name)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING).build()
        var db = open()
        try {
            val writer = db.openHelper.writableDatabase
            val mode = db.runInTransaction(java.util.concurrent.Callable { writer.restoreSqlMode() })
            assertEquals("wal", mode.journal)
            fun checkpoint() = writer.query("PRAGMA main.wal_checkpoint(FULL)").use {
                check(it.moveToFirst())
                val values = List(3) { i -> it.getInt(i) }
                android.util.Log.i("KanaRestore", "FULL busy/log/written=$values")
                requireCompleteCheckpoint(values[0], values[1], values[2])
            }
            writer.execSQL("CREATE TABLE probe(value INTEGER)")
            writer.execSQL("INSERT INTO probe VALUES(1)")
            checkpoint()
            android.database.sqlite.SQLiteDatabase.openDatabase(ctx.getDatabasePath(name).path, null,
                android.database.sqlite.SQLiteDatabase.OPEN_READWRITE or
                    android.database.sqlite.SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING).use { reader ->
                reader.beginTransactionReadOnly()
                try {
                    reader.rawQuery("SELECT value FROM probe", null).use { check(it.moveToFirst() && it.getInt(0) == 1) }
                    writer.execSQL("UPDATE probe SET value=2")
                    val failure = runCatching {
                        if (mode.synchronous == 1) db.finishRestoreWrites() else checkpoint()
                    }.exceptionOrNull()
                    assertEquals("Incomplete restore WAL checkpoint", failure?.message)
                } finally { reader.endTransaction() }
            }
            db.finishRestoreWrites()
            checkpoint()
            db.close()
            db = open()
            db.openHelper.writableDatabase.query("SELECT value FROM probe").use {
                assertTrue(it.moveToFirst())
                assertEquals(2, it.getInt(0))
            }
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test fun onDiskWriterModesAndActiveReaders() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        for (mode in RoomDatabase.JournalMode.entries) {
            val name = "restore-${UUID.randomUUID()}.db"
            val root = File(context.cacheDir, UUID.randomUUID().toString()).apply { check(mkdirs()) }
            fun open() = Room.databaseBuilder(context, LibraryDatabase::class.java, name).setJournalMode(mode).build()
            var db = open()
            try {
                val dao = db.libraryDao()
                val library = LibraryRepository(context, dao, root, db)
                assertEquals(ImportResult.Added, library.importBook("reader.fb2") { novelFb2("Reader").byteInputStream() })
                val epub = dao.catalogBooks().single().bookId
                assertEquals(ImportResult.Added, library.importBook("text.pdf") { instrumentation.context.assets.open("text.pdf") })
                val pdf = dao.catalogBooks().single { it.bookId != epub }.bookId
                dao.insertReadingState(ReadingState(epub, 1, 100, progression = .7))
                dao.insertReadingState(ReadingState(pdf, 1, 100, "pdf:1:1:0:0:1"))
                val file = File(root, "progress.kanabk")
                val selection = setOf(Category.PROGRESS)
                val dest = object : BackupDestination {
                    override fun open() = file.outputStream()
                    override fun remove() = file.delete()
                }
                assertTrue(library.backupOperation().run(dest, selection) is BackupResult.Success)
                for (id in listOf(epub, pdf)) dao.updateReadingState(ReadingState(id, 1, 10))
                val (_, token) = checkNotNull(library.pdfCheckpoint(pdf))
                val book = library.openBook(epub)
                try {
                    val stale = async(start = CoroutineStart.UNDISPATCHED) {
                        library.awaitStaleSession(epub, book.readingGeneration)
                    }
                    assertFalse(stale.isCompleted)
                    val result = library.restoreOperation().restore(BackupInput { file.inputStream() }, RestoreOptions(selection))
                    if (result is RestoreResult.Failure) throw result.cause
                    assertTrue(result is RestoreResult.Success)
                    withTimeout(5000) {
                        stale.await()
                        library.awaitStaleSession(pdf, token)
                    }
                    library.recordReading(book, 300, null)
                    library.recordPdfReading(pdf, token, true, PdfReadingPosition(0, 0f, 0f, 1f), 300)
                } finally { book.close() }
                db.close()
                db = open()
                assertEquals(1L, db.libraryDao().readingState(epub)?.lastReadAt)
                assertEquals(.7, db.libraryDao().readingState(epub)!!.progression!!, 0.0)
                assertEquals("pdf:1:1:0:0:1", db.libraryDao().readingState(pdf)?.locator)
                assertEquals(Recovery.NONE, LibraryRepository(context, db.libraryDao(), root, db).restoreOperation().recover())
            } finally {
                db.close()
                context.deleteDatabase(name)
                root.deleteRecursively()
            }
        }
    }
}
