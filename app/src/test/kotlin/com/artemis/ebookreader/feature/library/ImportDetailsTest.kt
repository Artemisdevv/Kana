package com.artemis.ebookreader.feature.library

import com.artemis.ebookreader.data.library.ImportResult
import com.artemis.ebookreader.data.library.ImportSummary
import com.artemis.ebookreader.formats.ConversionDetail
import com.artemis.ebookreader.publication.BookFailure
import com.artemis.ebookreader.publication.BookProblem
import org.junit.Assert.*
import org.junit.Test

class ImportDetailsTest {
    @Test fun distinctTerminalStates() {
        fun result(added: Int, duplicates: Int, failures: Int, cancelled: Boolean = false) =
            FolderResult.Completed(ImportSummary(added, duplicates, 0, failures), if (cancelled) 2 else 0, cancelled)
        assertEquals("Import complete", result(3, 1, 0).heading)
        assertEquals("Already in your library", result(0, 2, 0).heading)
        assertEquals("Partially imported", result(2, 1, 1).heading)
        assertEquals("Import failed", result(0, 0, 2).heading)
        assertEquals("No books imported", result(0, 2, 1).heading)
        assertEquals("Import cancelled", result(2, 1, 1, true).heading)
        assertEquals("Import cancelled", result(0, 0, 0, true).heading)
    }

    @Test fun typedErrorsAndGenericFallback() {
        assertEquals(ImportIssue.Permission, SecurityException().importIssue())
        assertEquals(ImportIssue.Invalid, BookFailure(BookProblem.Corrupt).importIssue())
        assertEquals(ImportIssue.Protected, BookFailure(BookProblem.Protected).importIssue())
        assertEquals(ImportIssue.Variant, BookFailure(BookProblem.UnsupportedMobi).importIssue())
        assertEquals(ImportIssue.ContentLoss, BookFailure(BookProblem.ContentLoss).importIssue())
        assertEquals(ImportIssue.Unknown, java.io.IOException("secret").importIssue())
        assertEquals(ImportIssue.InvalidPdf, BookFailure(BookProblem.PdfCorrupt).importIssue())
        assertEquals(ImportIssue.UnsafeContent, BookFailure(BookProblem.Unsafe).importIssue())
        assertEquals(ImportIssue.UnsafeArchive, BookFailure(BookProblem.Unsafe, ConversionDetail.ArchivePath).importIssue())
        assertEquals(ImportIssue.MarkupAttributes,
            BookFailure(BookProblem.TooLarge, ConversionDetail.MarkupAttributes).importIssue())
        assertEquals(ImportIssue.RepeatedMissingResources,
            BookFailure(BookProblem.ContentLoss, ConversionDetail.RepeatedMissingResources).importIssue())
    }

    @Test fun displayNamesAreNotUriFragments() {
        for (filename in listOf(
            "(RL #1) Kiss Now, Lie Later (C.W. Farnsworth) .epub",
            "#2 (Series) Café & 日本語 – № 4.epub",
            "A #1? @ home + 100% .fb2.zip",
            "Family 👩‍👧 #3.mobi",
            "a".repeat(230) + " #15.epub",
        )) {
            val row = entry(filename, false, null, BookFailure(BookProblem.Corrupt))
            assertEquals(filename, row.name)
            assertTrue(failureReport(listOf(row)).contains("$filename\nFormat: ${row.format}"))
        }
        assertEquals("book.epub", safeFilename("content://private/root%2Fbook.epub?token=abc#secret"))
        assertEquals("Unnamed file", safeFilename("content://private@example.org"))
        assertEquals("Unnamed file", safeFilename("password=secret.epub"))
        assertEquals("file.epub", safeFilename("C:\\private\\file.epub"))
        assertEquals("a.epub", safeFilename("a\u202e.epub"))
    }

    @Test fun onlySanitizedFailuresReachClipboard() {
        val report = failureReport(listOf(
            entry("content://user:password@private/root%2Fbook.fb2.zip?token=abc", true, null,
                BookFailure(BookProblem.ContentLoss)),
            entry("C:\\private\\fail\n.pdf", false, null, Exception("private book text")),
            entry("token=secret", false, null, SecurityException()),
            entry("duplicate.epub", false, ImportResult.Duplicate, null)))
        assertTrue(report.contains("book.fb2.zip\nFormat: FB2.ZIP | Stage: Conversion | Code: ContentLoss"))
        assertTrue(report.contains("fail.pdf"))
        assertTrue(report.contains("Code: Unknown"))
        for (forbidden in listOf("private", "password", "token", "abc", "duplicate", "secret", "book text"))
            assertFalse(report.contains(forbidden))
    }

    @Test fun relinkedBooksCountAsImports() {
        assertEquals(ImportGroup.Imported, entry("original.epub", false, ImportResult.Relinked, null).group)
        assertEquals(ImportGroup.Duplicate, entry("old.epub", false, ImportResult.Duplicate, null).group)
        assertEquals(ImportGroup.Failed, entry("bad.pdf", false, null, Exception()).group)
    }

    @Test fun largeReportIsBounded() {
        val row = entry("bad.epub", false, null, Exception())
        val report = failureReport(List(10000) { row })
        assertTrue(report.length < 98000)
        assertTrue(report.contains("truncated"))
    }
}
