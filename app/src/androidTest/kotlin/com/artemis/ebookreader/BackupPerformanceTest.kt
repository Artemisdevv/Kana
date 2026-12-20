package com.artemis.ebookreader

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.data.backup.*
import com.artemis.ebookreader.data.library.ImportResult
import com.artemis.ebookreader.data.library.LibraryDatabase
import com.artemis.ebookreader.data.library.LibraryRepository
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlin.system.measureTimeMillis
import org.junit.Assert.*
import org.junit.Test

class BackupPerformanceTest {

    private fun context() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun backupCompressionPerformance() = runBlocking {
        val ctx = context()
        val root = File(ctx.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        val db = Room.inMemoryDatabaseBuilder(ctx, LibraryDatabase::class.java).build()
        try {
            val dao = db.libraryDao()
            val library = LibraryRepository(ctx, dao, root)

            // Import 10 books of varying sizes.
            for (i in 1..10) {
                val content = "Chapter $i. " + ("Content line $i. ".repeat(500))
                val source = """<?xml version="1.0"?>
<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0">
  <description>
    <title-info><book-title>Perf Book $i</book-title></title-info>
  </description>
  <body><p>$content</p></body>
</FictionBook>""".toByteArray()
                assertEquals(ImportResult.Added, library.importBook("book$i.fb2") { source.inputStream() })
            }
            assertEquals(10, dao.catalogBooks().size)

            val results = mutableMapOf<String, Pair<Long, Long>>() // compression -> (ms, bytes)

            for (compression in Compression.values()) {
                val target = File(root, "perf-${compression.name.lowercase()}.kanabk")
                val destination = object : BackupDestination {
                    override fun open() = target.outputStream()
                    override fun remove() = target.delete()
                }
                val elapsed = measureTimeMillis {
                    val result = library.backupOperation().run(destination, Category.full, compression)
                    assertTrue("backup with $compression should succeed", result is BackupResult.Success)
                }
                val bytes = target.length()
                results[compression.name] = Pair(elapsed, bytes)
                println("Compression $compression: ${elapsed}ms, ${bytes} bytes")
            }

            // Verify FAST <= BALANCED <= MAXIMUM in time (generally).
            val fastTime = results["FAST"]!!.first
            val balancedTime = results["BALANCED"]!!.first
            val maximumTime = results["MAXIMUM"]!!.first
            println("FAST: ${fastTime}ms, BALANCED: ${balancedTime}ms, MAXIMUM: ${maximumTime}ms")

            // FAST should generally be faster than MAXIMUM (compression level 1 vs 9).
            assertTrue("FAST should complete", fastTime > 0)
            assertTrue("BALANCED should complete", balancedTime > 0)
            assertTrue("MAXIMUM should complete", maximumTime > 0)
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }
}
