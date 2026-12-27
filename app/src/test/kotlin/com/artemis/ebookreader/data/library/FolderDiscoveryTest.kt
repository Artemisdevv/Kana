package com.artemis.ebookreader.data.library

import com.artemis.ebookreader.data.storage.BookTooLarge
import com.artemis.ebookreader.data.storage.copyAndHash
import com.artemis.ebookreader.feature.library.*
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class FolderDiscoveryTest {
    @Test fun refreshUsesContentForMovedConvertedAndRepeatedBooks() = runBlocking {
        fun digest(content: String) = copyAndHash(content.byteInputStream()).sha256
        val library = listOf(
            ImportedFile(digest("old"), "epub", 3, "PRESENT"),
            ImportedFile(digest("converted"), "fb2", 9, "PRESENT", digest("source"), 6),
        )
        val scan = discover("root", Children { _, visit ->
            visit("old", "renamed.epub", false, null)
            visit("source", "moved.fb2", false, 6)
            visit("converted", "reading.epub", false, 9)
            visit("new", "same.epub", false, 3)
            visit("copy", "other.epub", false, null)
        }, known = setOf("same.epub" to 3L))
        val fresh = scan.newBooks(library, { book ->
            (if (book.id == "copy") "new" else book.id).byteInputStream()
        })
        assertEquals(listOf("new"), fresh.books.map { it.id })
        assertFalse(fresh.books.single().possibleMatch)
        assertEquals(1, fresh.counts.found)
        assertEquals(4, fresh.counts.skipped)
        assertEquals(5, scan.books.size)
        assertTrue(scan.books[3].possibleMatch)
        val review = FolderStep.Review(fresh.counts, FolderSelection(fresh.books), refresh = true)
        assertFalse(review.emptyRefresh)
        assertFalse(review.busy)
        assertEquals(1, review.selection.count)
    }

    @Test fun duplicateOnlyRefreshSkipsReviewButManualEmptyScanDoesNot() = runBlocking {
        val scan = discover("root", Children { _, visit -> visit("1", "renamed.pdf", false, null) })
        val digest = copyAndHash("existing".byteInputStream()).sha256
        val fresh = scan.newBooks(listOf(ImportedFile(digest, "pdf", 8, "PRESENT")), { "existing".byteInputStream() })
        assertEquals(0, fresh.counts.found)
        val selection = FolderSelection(fresh.books)
        assertTrue(FolderStep.Review(fresh.counts, selection, refresh = true).emptyRefresh)
        assertFalse(FolderStep.Review(fresh.counts, selection).emptyRefresh)
    }

    @Test fun refreshSkipsUnreadableEmptyAndOversizedFilesAndPropagatesCancellation() = runBlocking {
        val scan = discover("root", Children { _, visit ->
            for (id in 1..4) visit(id.toString(), "$id.epub", false, null)
        })
        val fresh = scan.newBooks(emptyList(), { book ->
            when (book.id) {
                "1" -> throw IOException()
                "2" -> throw BookTooLarge()
                "3" -> "".byteInputStream()
                else -> "readable".byteInputStream()
            }
        })
        assertEquals(listOf("4"), fresh.books.map { it.id })
        assertEquals(1, fresh.counts.inaccessible)
        assertEquals(2, fresh.counts.skipped)
        var opened = 0
        try {
            scan.newBooks(emptyList(), {
                opened++
                throw CancellationException()
            })
            fail("Refresh swallowed cancellation")
        } catch (_: CancellationException) {
            assertEquals(1, opened)
        }
    }

    @Test fun disabledPdfDiscoveryCountsSkippedFilesWithoutHidingOtherBooks() = runBlocking {
        val children = Children { _, visit ->
            visit("1", "book.PDF", false, 12)
            visit("2", "book.epub", false, 34)
        }
        val scan = discover("root", children, pdfAvailable = false)
        assertEquals(listOf("epub"), scan.books.map { it.format })
        assertEquals(1, scan.counts.skippedPdfs)
        assertEquals(2, discover("root", children, pdfAvailable = true).books.size)
    }

    @Test fun refreshUsesOnlyTheLastAuthorizedDiscoveryTree() {
        val recent = setOf("older", "selected")
        val grants = listOf("unrelated", "selected", "older")
        assertEquals("selected", rescanTarget("selected", recent, grants))
        assertEquals("older", rescanTarget("older", recent, grants))
        assertNull(rescanTarget("revoked", recent, grants))
        assertNull(rescanTarget("selected", recent, emptyList()))
        assertNull(rescanTarget(null, emptySet(), grants))
        assertEquals("selected", rescanTarget(null, recent, grants))
        assertNull(rescanTarget(null, recent, listOf("older")))
    }

    @Test fun refreshCannotReplaceWorkOrSelections() {
        val pending = FolderStep.Review(ScanCounts(), FolderSelection(emptyList()))
        val importing = FolderStep.Importing(2, ImportSummary(1, 0, 0, 0))
        assertTrue(FolderStep.Choose.allowsRescan(false))
        assertFalse(FolderStep.Scanning(ScanCounts()).allowsRescan(false))
        assertFalse(pending.allowsRescan(false))
        assertFalse(importing.allowsRescan(false))
        assertFalse(FolderStep.Interrupted.allowsRescan(true))
        assertTrue(importing.finish(true).allowsRescan(false))
    }

    @Test fun operationCardFollowsDiscoveryAndImport() {
        assertNull(FolderStep.Choose.libraryOperation())
        val scan = FolderStep.Scanning(ScanCounts(found = 7)).libraryOperation()!!
        assertEquals("7 books found", scan.summary)
        assertTrue(scan.active)
        assertNull(scan.fraction)
        val review = FolderStep.Review(ScanCounts(), FolderSelection(emptyList())).libraryOperation()!!
        assertEquals("Review books", review.action)
        assertFalse(review.active)
        val importing = FolderStep.Importing(10, ImportSummary(2, 1, 1, 1))
        assertEquals(.5f, importing.libraryOperation()!!.fraction!!, 0f)
        val cancelled = importing.finish(true).libraryOperation()!!
        assertEquals("3 imported, 5 unprocessed", cancelled.summary)
        assertFalse(cancelled.active)
        assertEquals("View results", cancelled.action)
        val finished = importing.copy(total = 5).finish(false).libraryOperation()!!
        assertEquals("3 imported, 1 duplicate, 1 failed", finished.summary)
        assertEquals("Partially imported", finished.title)
        val failed = importing.copy(total = 1, summary = ImportSummary(0, 0, 0, 1)).finish(false)
        assertEquals("Import failed", failed.libraryOperation()!!.title)
    }

    @Test fun partialResultsRemainAccurateAfterReopening() {
        val step = FolderStep.Importing(13, ImportSummary(2, 3, 1, 4))
        assertTrue(step.busy)
        assertTrue(step.description().startsWith("10 of 13"))
        val finished = step.finish(true)
        assertFalse(finished.busy)
        assertTrue(finished.result.cancelled)
        assertEquals(3, finished.result.skipped)
        assertEquals(finished, finished.encodeResult().decodeResult())
        assertEquals("2 added, 3 duplicates, 4 failed, 1 relinked, 3 not processed", finished.description())
        assertFalse(step.copy(total = 10).finish(true).result.cancelled)
        assertNull("1,2,3".decodeResult())
        assertNull("1,-1,2,3,4,1".decodeResult())
    }

    @Test fun retryMatchesConfirmedIdsOnlyEvenWhenProviderOrderChanges() {
        val selection = FolderSelection(listOf("new", "third", "first").map {
            FolderBook(it, "same.fb2", "", "fb2", false, null)
        })
        selection.restoreSelection(setOf("first", "missing", "third").mapTo(hashSetOf()) { it.selectionKey() })
        assertEquals(listOf("third", "first"), selection.chosen().map { it.id }.toList())
    }

    @Test fun reviewDoesNotStartAnImport() {
        val selection = FolderSelection(listOf(FolderBook("id", "A.fb2", "", "fb2", false, null)))
        val review = FolderStep.Review(ScanCounts(found = 1), selection)
        assertFalse(review.busy)
        assertEquals("Review discovered books", review.entryLabel)
        val confirmed = selection.chosen()
        selection.set(0, false)
        assertEquals("id", confirmed.single().id)
    }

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
