package com.artemis.ebookreader.feature.library

import android.database.sqlite.SQLiteFullException
import android.system.ErrnoException
import android.system.OsConstants
import android.util.AtomicFile
import com.artemis.ebookreader.data.library.ImportResult
import com.artemis.ebookreader.formats.ConversionDetail
import com.artemis.ebookreader.publication.BookFailure
import com.artemis.ebookreader.publication.BookProblem
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

internal enum class ImportGroup(val label: String) {
    Imported("Imported books"), Duplicate("Duplicate books"), Failed("Failed imports")
}

internal enum class ImportIssue(val reason: String, val detail: String) {
    Protected("Protected book", "Kana cannot import DRM-protected books."),
    PdfUnavailable("PDF skipped", "PDF support requires Android 8.0 or later."),
    Password("Password required", "This PDF requires a password."),
    Invalid("Invalid file", "The file could not be validated as a readable book."),
    InvalidArchive("Invalid archive", "The ZIP directory or archive structure is damaged."),
    UnsafeArchive("Unsafe archive path", "An archive entry has an absolute, malformed or parent-relative path."),
    UnsafeContent("Unsafe content", "The book contains content that Kana cannot safely process."),
    InvalidPdf("Invalid PDF", "The PDF could not be opened or its pages could not be read."),
    Unsupported("Unsupported format", "This file type is not supported."),
    Variant("Unsupported MOBI variant", "Try another edition of this book."),
    Limit("Import limit exceeded", "The book exceeds a supported size or processing limit."),
    MarkupTags("Too many markup tags", "One document exceeds the safe limit of 100,000 markup tag markers."),
    MarkupAttributes("Too many markup attributes", "One document exceeds the safe limit of 65,536 attribute separators."),
    PublicationTags("Too many markup tags", "The publication exceeds the safe limit of 200,000 markup tag markers."),
    PublicationAttributes("Too many markup attributes", "The publication exceeds the safe limit of 200,000 attribute separators."),
    AttributesPerTag("Too many attributes on a tag", "A markup tag exceeds the safe limit of 64 attribute separators."),
    Permission("Access denied", "Choose the file again and allow access."),
    Storage("Insufficient storage", "Free some device storage and try again."),
    Missing("File unavailable", "Check that the file still exists and is accessible."),
    Unreadable("Cannot read file", "Check the source and try again."),
    Parser("Processing failed", "The book parser could not complete its work."),
    ContentLoss("Conversion incomplete", "Kana stopped conversion to avoid losing content."),
    EssentialResource("Required content unavailable", "A required resource has no usable text alternative."),
    RepeatedMissingResources("Missing resources", "At least three resources could not be resolved and have no text alternatives."),
    NoReadableContent("No readable content", "After unresolved resources were excluded, no readable content remained."),
    Unknown("Import failed", "Kana could not determine the cause.")
}

internal fun Exception.importIssue(): ImportIssue {
    if (this is BookFailure && detail != null) return when (detail) {
        ConversionDetail.ArchivePath -> ImportIssue.UnsafeArchive
        ConversionDetail.ArchiveStructure -> ImportIssue.InvalidArchive
        ConversionDetail.MarkupTags -> ImportIssue.MarkupTags
        ConversionDetail.MarkupAttributes -> ImportIssue.MarkupAttributes
        ConversionDetail.PublicationTags -> ImportIssue.PublicationTags
        ConversionDetail.PublicationAttributes -> ImportIssue.PublicationAttributes
        ConversionDetail.AttributesPerTag -> ImportIssue.AttributesPerTag
        ConversionDetail.EssentialResource -> ImportIssue.EssentialResource
        ConversionDetail.RepeatedMissingResources -> ImportIssue.RepeatedMissingResources
        ConversionDetail.NoReadableContent -> ImportIssue.NoReadableContent
    }
    if (this is BookFailure) return when (problem) {
        BookProblem.UnsupportedMobi -> ImportIssue.Variant
        BookProblem.Parser -> ImportIssue.Parser
        BookProblem.Unsupported -> ImportIssue.Unsupported
        BookProblem.Corrupt -> ImportIssue.Invalid
        BookProblem.PdfCorrupt -> ImportIssue.InvalidPdf
        BookProblem.Unsafe -> ImportIssue.UnsafeContent
        BookProblem.Protected -> ImportIssue.Protected
        BookProblem.TooLarge -> ImportIssue.Limit
        BookProblem.Unreadable -> ImportIssue.Unreadable
        BookProblem.Missing -> ImportIssue.Missing
        BookProblem.PdfUnavailable -> ImportIssue.PdfUnavailable
        BookProblem.PdfPassword -> ImportIssue.Password
        BookProblem.ContentLoss -> ImportIssue.ContentLoss
    }
    for (error in generateSequence<Throwable>(this) { it.cause }.take(6)) {
        when (error) {
            is SecurityException -> return ImportIssue.Permission
            is SQLiteFullException -> return ImportIssue.Storage
            is ErrnoException -> when (error.errno) {
                OsConstants.ENOSPC -> return ImportIssue.Storage
                OsConstants.EACCES, OsConstants.EPERM -> return ImportIssue.Permission
            }
        }
    }
    return if (this is java.io.FileNotFoundException) ImportIssue.Missing else ImportIssue.Unknown
}

private val unsafe = Regex("""[\p{Cc}\p{Zl}\p{Zp}\u202A-\u202E\u2066-\u2069]""")
private val encodedSeparator = Regex("(?i)%2f|%5c")
private val secret = Regex("(?i)(password|passwd|secret|token|api[_-]?key|authorization)\\s*[:=]|://")
private val uriPrefix = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
internal fun safeFilename(raw: String): String {
    // DISPLAY_NAME is a filename, so # and ? are literal. Only strip URI
    // fragments and queries when a provider actually returns a URI.
    val path = if (uriPrefix.containsMatchIn(raw)) {
        val uri = raw.substringBefore('?').substringBefore('#')
        if (uri.substringAfter("://").indexOf('/') < 0) return "Unnamed file"
        uri.replace(encodedSeparator, "/")
    } else raw
    val name = path.substringAfterLast('/').substringAfterLast('\\').replace(unsafe, "")
    if (name.isBlank() || secret.containsMatchIn(name)) return "Unnamed file"
    // The result cache uses writeUTF. Keep normal filenames intact and reject
    // hostile provider values that could overflow a single encoded field.
    return if (name.length <= 8192) name else "Unnamed file"
}

internal data class ImportEntry(val name: String, val group: ImportGroup, val issue: ImportIssue?, val converting: Boolean) {
    val format get() = if (name.endsWith(".fb2.zip", true)) "FB2.ZIP" else
        name.substringAfterLast('.', "").uppercase().takeIf { it in setOf("PDF", "EPUB", "MOBI", "AZW3", "FB2") } ?: "Unknown"
}

internal fun entry(name: String?, converting: Boolean, result: ImportResult?, failure: Exception?) =
    ImportEntry(safeFilename(name.orEmpty()), when (result) {
        ImportResult.Duplicate -> ImportGroup.Duplicate
        ImportResult.Added, ImportResult.Relinked -> ImportGroup.Imported
        null -> ImportGroup.Failed
    }, failure?.importIssue(), converting)

internal val FolderResult.Completed.heading get() = when {
    cancelled -> "Import cancelled"
    summary.failed > 0 && summary.imported > 0 -> "Partially imported"
    summary.failed > 0 && summary.duplicate > 0 -> "No books imported"
    summary.failed > 0 -> "Import failed"
    summary.imported > 0 -> "Import complete"
    summary.duplicate > 0 -> "Already in your library"
    else -> "No books imported"
}

// Keep clipboard transactions well below Android's shared Binder limit.
internal fun failureReport(entries: List<ImportEntry>): String = buildString {
    appendLine("Kana import failures")
    for (item in entries) {
        val issue = item.issue ?: continue
        if (length > 96000) {
            appendLine("Report truncated. Remaining failures are available in Kana.")
            break
        }
        appendLine(safeFilename(item.name))
        appendLine("Format: ${item.format} | Stage: ${if (item.converting) "Conversion" else "Import"} | Code: ${issue.name}")
        appendLine(issue.detail)
        appendLine()
    }
}

// The token binds the single private results file to its matching summary.
internal class ImportDetails(directory: File) {
    private val file = AtomicFile(File(directory, "last-import.bin"))

    fun save(token: String, rows: List<ImportEntry>) {
        val stream = file.startWrite()
        try {
            val output = DataOutputStream(stream.buffered())
            output.writeUTF(token)
            output.writeInt(rows.size)
            for (row in rows) {
                output.writeUTF(row.name)
                output.writeUTF(row.group.name)
                output.writeUTF(row.issue?.name.orEmpty())
                output.writeBoolean(row.converting)
            }
            output.flush()
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }

    fun read(token: String, count: Int): List<ImportEntry> = runCatching {
        DataInputStream(file.openRead().buffered()).use { input ->
            require(input.readUTF() == token && input.readInt() == count && count in 0..10000)
            List(count) {
                ImportEntry(input.readUTF(), ImportGroup.valueOf(input.readUTF()),
                    input.readUTF().takeIf { it.isNotEmpty() }?.let(ImportIssue::valueOf), input.readBoolean())
            }
        }
    }.getOrDefault(emptyList())
}
