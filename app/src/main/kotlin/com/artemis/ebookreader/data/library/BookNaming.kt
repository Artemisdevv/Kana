package com.artemis.ebookreader.data.library

import com.artemis.ebookreader.data.preferences.BookDisplayName
import com.artemis.ebookreader.data.storage.bookFilename
import com.artemis.ebookreader.data.storage.bookTitle
import com.artemis.ebookreader.data.storage.filenameStem

internal fun Book.displayName(mode: BookDisplayName): String? {
    val filename = if (pdfPageCount != null) filenameStem(sourceName, BookFormat.Pdf.extension) else bookFilename(sourceName)
    val title = bookTitle(title, null)
    return when (mode) {
        BookDisplayName.Filename -> filename ?: title
        BookDisplayName.BookTitle -> title ?: filename
    }
}

internal fun Book.matchesSearch(term: String): Boolean =
    term.isEmpty() || sourceName?.contains(term, ignoreCase = true) == true ||
        title.contains(term, ignoreCase = true) || authorLine.contains(term, ignoreCase = true)

internal fun ShelfBook.matchesSearch(term: String): Boolean =
    book.matchesSearch(term) || (format != BookFormat.Epub.extension && format.substringBefore('.').equals(term, ignoreCase = true))
