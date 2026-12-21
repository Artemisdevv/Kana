package com.artemis.ebookreader.data.library

import com.artemis.ebookreader.feature.library.FolderSelection
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class FolderDiscoveryTest {
    @Test fun nestedFormatsCyclesMatchesAndFilters() = runBlocking {
        val queried = mutableSetOf<String>()
        val scan = discover("root", Children { id, visit ->
            assertTrue(queried.add(id))
            when (id) {
                "root" -> {
                    visit("sub", "Series", true, null)
                    visit("empty", "Empty", true, null)
                    visit("denied", "Private", true, null)
                    visit("other", "notes.zip", false, null)
                    visit(null, null, false, null)
                    visit("1", "book.PDf", false, 42)
                }
                "sub" -> {
                    visit("root", "Cycle", true, null)
                    visit("leaf", "Vol", true, null)
                }
                "leaf" -> listOf("PDf", "ePuB", "FB2", "Fb2.ZIp", "moBI", "aZW3").forEach {
                    visit(it, "book.$it", false, 10)
                }
                "denied" -> throw SecurityException()
            }
        }, setOf("book.PDf" to 42L))
        assertEquals(ScanCounts(5, 7, 2, 2), scan.counts)
        assertEquals(42L, scan.books.first().size)
        assertTrue(scan.books.first().possibleMatch)
        assertFalse(scan.books[1].possibleMatch)
        assertEquals("Series/Vol/", scan.books.last().path)
        val model = FolderSelection(scan.books)
        assertEquals(7, model.count)
        assertEquals(6, model.formats.size)
        model.visible("pdf").forEach { model.set(it, false) }
        assertEquals(5, model.count)
        assertEquals(1, model.visible("fb2.zip").size)
        assertEquals(7, model.visible(null).size)
        model.set(1, true)
        assertEquals(6, model.chosen().count())
        assertEquals("PDf", model.chosen().first().id)
    }

    @Test fun empty() = runBlocking {
        assertEquals(ScanCounts(directories = 1), discover("root", Children { _, _ -> }).counts)
    }

    @Test(expected = SecurityException::class)
    fun revoked() {
        runBlocking { discover("root", Children { _, _ -> throw SecurityException() }) }
    }

    @Test fun largeFolderReportsProgressAndStopsAtLimit() = runBlocking {
        var reports = 0
        val scan = discover("root", Children { _, visit ->
            for (i in 1..20_000) if (!visit("$i", "$i.epub", false, null)) break
        }) { reports++ }
        assertTrue(reports > 1)
        assertTrue(scan.counts.limited)
        assertEquals(10_000, scan.books.size)
    }

    @Test fun cancellationStopsTraversal() = runBlocking {
        var read = 0
        val task = launch {
            discover("root", Children { _, visit ->
                repeat(5000) { read++; visit("$it", "$it.pdf", false, null) }
            }) { cancel() }
        }
        task.join()
        assertTrue(task.isCancelled)
        assertTrue(read in 128..129)
    }
}
