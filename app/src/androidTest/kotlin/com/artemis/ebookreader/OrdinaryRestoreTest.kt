package com.artemis.ebookreader

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.data.backup.*
import com.artemis.ebookreader.data.library.DeleteResult
import com.artemis.ebookreader.data.library.ImportResult
import com.artemis.ebookreader.data.library.LibraryDatabase
import com.artemis.ebookreader.data.library.LibraryRepository
import com.artemis.ebookreader.data.library.ReadingState
import com.artemis.ebookreader.data.backup.ProcessDeathInjector
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class OrdinaryRestoreTest {

    @org.junit.Before fun disarmBefore() = ProcessDeathInjector.reset()
    @org.junit.After fun disarmAfter() = ProcessDeathInjector.reset()

    private fun context() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun injectorIsNoopWhenNotArmed() = runBlocking {
        val ctx = context()
        ProcessDeathInjector.reset()

        val root = File(ctx.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        val db = Room.inMemoryDatabaseBuilder(ctx, LibraryDatabase::class.java).build()
        try {
            val dao = db.libraryDao()
            val library = LibraryRepository(ctx, dao, root)

            val source = novelFb2("FaultInjection").toByteArray()
            assertEquals("import", ImportResult.Added, library.importBook("fault.fb2") { source.inputStream() })
            val book = dao.catalogBooks().single()
            dao.insertReadingState(ReadingState(book.bookId, 1, progression = 0.42))
            val asset = dao.files().single()

            val target = File(root, backupFilename())
            val destination = object : BackupDestination {
                override fun open() = target.outputStream()
                override fun remove() = target.delete()
            }
            assertTrue("backup", library.backupOperation().run(destination, Category.full) is BackupResult.Success)

            val deleted: DeleteResult? = library.deleteBook(book.bookId)
            assertNotNull("delete", deleted)
            assertTrue("empty after delete", dao.catalogBooks().isEmpty())

            // Restore without injection should succeed normally.
            val input = BackupInput { target.inputStream() }
            val options = RestoreOptions(Category.full)
            val result = library.restoreOperation().restore(input, options)
            assertTrue("restore succeeds without injection", result is RestoreResult.Success)

            assertEquals("book restored", 1, dao.catalogBooks().size)
            val restored = dao.catalogBooks().single()
            assertEquals("asset sha256 matches", asset.sha256, restored.assetSha256)
            assertEquals("file state PRESENT", "PRESENT", dao.files().single().state)
            assertEquals("reading progress matches", 0.42, dao.readingState(restored.bookId)!!.progression!!, 0.0)
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    @Test fun noJournalBeforeAndAfterOrdinaryRestore() = runBlocking {
        val ctx = context()
        val root = File(ctx.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        val db = Room.inMemoryDatabaseBuilder(ctx, LibraryDatabase::class.java).build()
        try {
            val dao = db.libraryDao()
            val library = LibraryRepository(ctx, dao, root)

            val source = novelFb2("FaultInjection").toByteArray()
            assertEquals("import", ImportResult.Added, library.importBook("fault.fb2") { source.inputStream() })
            val book = dao.catalogBooks().single()
            dao.insertReadingState(ReadingState(book.bookId, 1, progression = 0.42))
            val asset = dao.files().single()

            val target = File(root, backupFilename())
            val destination = object : BackupDestination {
                override fun open() = target.outputStream()
                override fun remove() = target.delete()
            }
            assertTrue("backup", library.backupOperation().run(destination, Category.full) is BackupResult.Success)

            val deleted: DeleteResult? = library.deleteBook(book.bookId)
            assertNotNull("delete", deleted)
            assertTrue("empty after delete", dao.catalogBooks().isEmpty())

            val input = BackupInput { target.inputStream() }
            val options = RestoreOptions(Category.full)

            val restarted = LibraryRepository(ctx, dao, root)
            val recovery = restarted.restoreOperation().recover()
            assertEquals("no journal present, recovery is NONE", Recovery.NONE, recovery)

            // Now do a full restore (no injection) and verify it works.
            val result = library.restoreOperation().restore(input, options)
            assertTrue("restore succeeds", result is RestoreResult.Success)
            assertEquals("book restored", 1, dao.catalogBooks().size)
            val restored = dao.catalogBooks().single()
            assertEquals("asset sha256 matches", asset.sha256, restored.assetSha256)
            assertEquals("reading progress matches", 0.42, dao.readingState(restored.bookId)!!.progression!!, 0.0)

            // Second recovery is NONE (journal already cleared).
            assertEquals("second recovery NONE", Recovery.NONE, restarted.restoreOperation().recover())
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }
}
