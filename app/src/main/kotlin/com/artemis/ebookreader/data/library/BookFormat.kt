package com.artemis.ebookreader.data.library

internal enum class BookFormat(val extension: String, val mimeType: String) {
    Epub("epub", "application/epub+zip"),
    Fb2("fb2", "application/x-fictionbook+xml"),
    Mobi("mobi", "application/x-mobipocket-ebook"),
    Azw3("azw3", "application/vnd.amazon.ebook"),
    Pdf("pdf", "application/pdf");

    companion object {
        fun fromStorage(value: String) = when (value) {
            "fb2.zip" -> Fb2
            else -> entries.firstOrNull { it.extension.equals(value, ignoreCase = true) }
        }
    }
}

internal val ShelfBook.sourceLabel: String?
    get() = when (BookFormat.fromStorage(format)) {
        BookFormat.Fb2 -> "FB2"
        BookFormat.Mobi -> "MOBI"
        BookFormat.Azw3 -> "AZW3"
        else -> null
    }

internal val ImportedFile.readingFormat get() =
    if (sourceSha256 != null) BookFormat.Epub else BookFormat.fromStorage(format)

internal val ImportedFile.sourceExtension get() =
    if (format == "fb2.zip") "zip" else requireNotNull(BookFormat.fromStorage(format)).extension

internal fun isBookExtension(extension: String) = extension == "zip" || BookFormat.fromStorage(extension) != null

internal fun BookFormat.mimeFor(extension: String) = if (extension == "fb2.zip") "application/zip" else mimeType
