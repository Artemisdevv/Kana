package com.artemis.ebookreader

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Process
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnitRunner
import com.artemis.ebookreader.data.backup.*
import com.artemis.ebookreader.data.backup.ProcessDeathInjector.Point
import com.artemis.ebookreader.data.library.*
import com.artemis.ebookreader.data.preferences.readerAppearanceStore
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

// Avoid starting the user's library, preference delegate and update worker.
class QualificationRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application =
        super.newApplication(cl, Application::class.java.name, context)
}

class ProcessDeathRestoreTest {
    @Test fun stage() {
        val runner = InstrumentationRegistry.getInstrumentation()
        assumeTrue(runner is QualificationRunner)
        val args = InstrumentationRegistry.getArguments()
        val id = requireNotNull(args.getString("caseId"))
        require(id.matches(Regex("[a-f0-9]{32}")))
        val scenario = requireNotNull(args.getString("scenario"))
        val conflict = scenario == "UNEXPECTED_REVISION"
        val point = if (conflict) Point.AFTER_DECISION else Point.valueOf(scenario)
        val stage = requireNotNull(args.getString("stage"))
        val base = runner.targetContext
        val name = "phase4f-$id"
        val root = File(base.filesDir, name)
        if (stage == "prepare") check(root.mkdir()) else check(root.isDirectory)
        val ctx = object : ContextWrapper(base) {
            override fun getFilesDir() = root
            override fun getNoBackupFilesDir() = root
            override fun getApplicationContext() = this
            override fun getSharedPreferences(key: String, mode: Int) =
                base.getSharedPreferences("$name-$key", mode)
        }
        val database = "$name.db"
        if (stage != "prepare") check(base.getDatabasePath(database).isFile)
        val db = Room.databaseBuilder(base, LibraryDatabase::class.java, database).build()
        val dao = db.libraryDao()
        val library = LibraryRepository(ctx, dao, root, db)
        val journal = File(root, "restore-v1")
        val books = File(root, "books")
        val archive = File(root, "input.kanabk")
        val pid = Process.myPid()
        val evidence = File(root, "$stage.txt")
        fun record(line: String) = evidence.appendText("$line\n")
        fun hash(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).toHexString()
        fun inventory(dir: File) = dir.listFiles()?.sortedBy { it.name }?.joinToString {
            "${it.name}=${hash(it)}"
        } ?: "absent"
        suspend fun rows() = dao.backupRows(true, true, true, true)
        fun snapshot(r: BackupRows): String = buildString {
            appendLine("revision=${r.revision()}")
            listOf(r.books, r.assets, r.states, r.unresolved, r.external, r.bookmarks, r.highlights)
                .forEach { list -> appendLine(list.map { it.toString() }.sorted()) }
        }
        val scroll = booleanPreferencesKey("reader_scroll")
        val awake = booleanPreferencesKey("reader_keep_screen_awake")
        val pdf = ctx.getSharedPreferences("pdf_reader", Context.MODE_PRIVATE)
        suspend fun setPrefs(value: Boolean) {
            ctx.readerAppearanceStore.edit { it[scroll] = value; it[awake] = value }
            check(pdf.edit().putBoolean("fullscreen", value).putBoolean("paginated", value).commit())
        }
        suspend fun prefs(): List<Boolean?> {
            val data = ctx.readerAppearanceStore.data.first()
            return listOf(data[scroll], data[awake], pdf.all["fullscreen"] as Boolean?, pdf.all["paginated"] as Boolean?)
        }
        suspend fun verify(expected: String, restored: Boolean) {
            val actual = rows()
            val state = snapshot(actual)
            record("actual=$state files=${inventory(books)} prefs=${prefs()}")
            assertEquals(File(root, expected).readText(), state)
            assertEquals(listOf(restored, false, restored, false), prefs())
            val parts = actual.books.flatMap { book ->
                CatalogEntry(book, actual.assets.single { it.sha256 == book.assetSha256 }).parts
            }
            assertEquals(parts.map { it.filename }.sorted(), books.list()!!.sorted())
            for (part in parts) assertEquals(part.digest, hash(File(books, part.filename)))
        }
        suspend fun add(title: String): String {
            assertEquals(ImportResult.Added, library.importBook("$title.fb2") { novelFb2(title).byteInputStream() })
            return dao.catalogBooks().single { it.sourceName == "$title.fb2" }.bookId
        }
        suspend fun prepare() {
            val source = add("Incoming")
            dao.insertReadingState(ReadingState(source, 20, 10, section = "Opening", progression = .42))
            dao.insertBookmark(Bookmark("b", source, "unresolved:b", "opaque", "Opening", "text", 3, 0, null, null))
            dao.insertHighlight(Highlight("h", source, "unresolved:h", "opaque", "text", "Opening", "yellow", "note", 2, 3, 0, null))
            val incoming = rows()
            val targetId = "kana-" + checkNotNull(incoming.assets.single().sourceSha256)
            setPrefs(true)
            val dest = object : BackupDestination {
                override fun open() = archive.outputStream()
                override fun remove() = archive.delete()
            }
            val backup = library.backupOperation().run(dest, Category.full)
            if (backup is BackupResult.Failure) throw backup.cause
            check(backup is BackupResult.Success)
            record("archive=${hash(archive)} incoming=${inventory(books)}")
            library.deleteBook(source)
            check(dao.files().isEmpty())
            val local = add("Existing")
            dao.insertReadingState(ReadingState(local, 5, 4, progression = .25))
            setPrefs(false)
            val old = rows()
            val merged = old.copy(
                books = old.books + incoming.books.single().copy(bookId = targetId),
                assets = old.assets + incoming.assets,
                states = old.states + incoming.states.single().copy(bookId = targetId),
                bookmarks = listOf(incoming.bookmarks.single().copy(bookId = targetId)),
                highlights = listOf(incoming.highlights.single().copy(bookId = targetId)),
            )
            for ((key, value) in mapOf("original" to old, "merged" to merged,
                "changed" to old.copy(states = listOf(old.states.single().copy(lastReadAt = 99))))) {
                File(root, key).writeText(snapshot(value))
                record("$key=${snapshot(value)}")
            }
            record("expected preferences original=false,false,false,false merged=true,false,true,false")
            verify("original", false)
        }
        suspend fun interrupt() {
            verify("original", false)
            ProcessDeathInjector.arm(point) {
                record("reached=$point files=${inventory(books)} journal=${inventory(journal)}")
                val marker = File(root, "armed.tmp")
                marker.writeText("$id $point $pid")
                check(marker.renameTo(File(root, "reached")))
                // Never return to the restore. The host must signal this exact PID.
                check(CountDownLatch(1).await(90, TimeUnit.SECONDS)) { "Host kill timed out" }
            }
            val result = library.restoreOperation().restore(BackupInput { archive.inputStream() },
                RestoreOptions(Category.full, preferenceKeys = setOf("reader_scroll", "fullscreen")))
            if (result is RestoreResult.Failure) throw result.cause
            error("Missed $point")
        }
        suspend fun recover() {
            val before = inventory(journal)
            record("entry journal=$before files=${inventory(books)} revision=${rows().revision()} prefs=${prefs()}")
            val first = stage == "recover"
            val committed = point != Point.BEFORE_DECISION
            if (first || conflict) {
                check(journal.isDirectory)
                assertEquals(point.ordinal in 1..8, File(journal, "commit").exists())
                assertEquals(point.ordinal in 7..9, File(journal, "applied").exists())
                assertEquals(when (point) {
                    Point.BEFORE_DECISION, Point.AFTER_DECISION -> 2
                    Point.FIRST_RENAME -> 3
                    else -> 4
                }, books.list()!!.size)
                val key = when {
                    conflict -> "changed"
                    point.ordinal >= Point.SQLITE_COMMIT.ordinal -> "merged"
                    else -> "original"
                }
                assertEquals(File(root, key).readText(), snapshot(rows()))
                assertEquals(listOf(point.ordinal >= Point.BETWEEN_PREFERENCES.ordinal, false,
                    point.ordinal >= Point.DECISION_DELETED.ordinal, false), prefs())
            } else check(!journal.exists())
            library.mutations.refresh()
            assertEquals((first || conflict) && committed && point != Point.RECLAIMING, library.mutations.blocked)
            val op = library.restoreOperation()
            if (conflict) {
                val error = runCatching { op.recover() }.exceptionOrNull()
                check(error is IllegalStateException && error.message?.contains("Library changed") == true) { "$error" }
                check(library.mutations.blocked)
                val id = dao.catalogBooks().single().bookId
                check(runCatching { library.removeHighlight(id, "probe") }.exceptionOrNull() is CancellationException)
                assertEquals(before, inventory(journal))
                assertEquals(File(root, "retained").readText(), before)
                verify("changed", false)
                record("blocked=true retained=$before")
            } else {
                val outcome = op.recover()
                record("recovery=$outcome blocked=${library.mutations.blocked} journal=${inventory(journal)}")
                assertEquals(when {
                    !first -> Recovery.NONE
                    !committed || point == Point.RECLAIMING -> Recovery.DISCARDED
                    else -> Recovery.COMPLETED
                }, outcome)
                check(!library.mutations.blocked && !journal.exists())
                library.recover()
                check(File(root, "book-staging").list().isNullOrEmpty())
                val probe = Bookmark("probe", dao.catalogBooks().first().bookId, "probe", "opaque", null, null, 1, 0, null, null)
                check(library.restoreBookmarkWithResult(probe).inserted)
                dao.deleteBookmark(probe.bookId, probe.bookmarkId)
                verify(if (committed) "merged" else "original", committed)
            }
        }
        try {
            record("case=$id scenario=$scenario stage=$stage pid=$pid")
            runBlocking {
                when (stage) {
                    "prepare" -> prepare()
                    "interrupt" -> interrupt()
                    "diverge" -> {
                        check(conflict && File(journal, "commit").isFile)
                        File(root, "retained").writeText(inventory(journal))
                        dao.updateReadingState(dao.backupStates().single().copy(lastReadAt = 99))
                        verify("changed", false)
                    }
                    "recover", "verify" -> recover()
                    else -> error(stage)
                }
            }
            record("PASS")
        } finally {
            ProcessDeathInjector.reset()
            db.close()
        }
    }
}
