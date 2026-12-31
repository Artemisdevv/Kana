package com.artemis.ebookreader.data.backup

import com.artemis.ebookreader.data.library.Book
import com.artemis.ebookreader.data.library.ImportedFile
import com.artemis.ebookreader.data.library.ReadingState
import com.artemis.ebookreader.data.library.sourceExtension
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal val readerKeys = setOf(
    "reader_font", "reader_theme", "fullscreen_reading", "reader_show_page_numbers",
    "reader_keep_screen_awake", "reader_show_battery", "reader_font_size_percent", "reader_font_weight",
    "reader_line_height_percent", "reader_custom_line_height_percent", "reader_paragraph_spacing_percent",
    "reader_custom_paragraph_spacing_percent", "reader_scroll", "reader_horizontal_margin_percent",
    "reader_vertical_margin_dp", "reader_alignment", "reader_publisher_styles",
)
internal val appKeys = setOf(
    "app_theme", "app_color_theme", "app_amoled_black", "automatic_online_definitions", "automatic_update_checks",
    "library_view_mode", "library_grid_columns", "library_book_display_name", "library_sort_by",
    "library_sort_order", "library_file_filter_version", "library_file_types",
)
internal val pdfKeys = setOf("paginated", "fullscreen", "keep_awake", "snap_to_fit_width", "external_history")

internal fun record(vararg pairs: Pair<String, Any?>) = JsonObject(pairs.toMap().mapValues { (_, value) ->
    when (value) {
        null -> JsonNull
        is String -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Set<*> -> JsonArray(value.map { it as String }.sorted().map { JsonPrimitive(it) })
        is JsonObject -> value
        else -> error("Unsupported portable value")
    }
})

private fun Map<String, *>.portable(keys: Set<String>) =
    record(*filterKeys { it in keys }.toList().toTypedArray())

private fun ReadingState.position(digest: String?, id: Long?) = record(
    "bookId" to bookId, "previousDigest" to digest, "archiveId" to id, "positionUpdatedAt" to positionUpdatedAt,
    "locator" to locator, "section" to section, "progression" to progression,
)

private fun ReadingState.history(digest: String?, id: Long?) = record(
    "bookId" to bookId, "previousDigest" to digest, "archiveId" to id,
    "lastReadAt" to lastReadAt, "historyHiddenAt" to historyHiddenAt,
)

internal fun Snapshot.records(category: Category): Sequence<JsonObject> = sequence {
    when (category) {
        Category.PROGRESS -> {
            for (state in rows.states) yield(state.position(null, null))
            for (old in rows.unresolved) yield(old.previous.position(old.digest, old.id))
        }
        Category.HISTORY -> {
            for (state in rows.states) yield(state.history(null, null))
            for (old in rows.unresolved) yield(old.previous.history(old.digest, old.id))
            for ((index, pdf) in rows.external.withIndex()) yield(record(
                "externalId" to index, "fileStatus" to "externalExcluded", "title" to pdf.title,
                "pageCount" to pdf.pageCount, "lastReadAt" to pdf.lastReadAt, "checkpoint" to pdf.checkpoint,
            ))
        }
        Category.BOOKMARKS -> for (b in rows.bookmarks) yield(record(
            "bookId" to b.bookId, "bookmarkId" to b.bookmarkId, "locationKey" to b.locationKey,
            "locator" to b.locator, "chapter" to b.chapter, "excerpt" to b.excerpt, "createdAt" to b.createdAt,
            "spineIndex" to b.spineIndex, "resourceProgression" to b.resourceProgression,
            "totalProgression" to b.totalProgression,
        ))
        Category.HIGHLIGHTS -> for (h in rows.highlights) yield(record(
            "bookId" to h.bookId, "highlightId" to h.highlightId, "rangeKey" to h.rangeKey,
            "locator" to h.locator, "selectedText" to h.selectedText, "chapter" to h.chapter,
            "colorKey" to h.colorKey, "note" to h.note, "createdAt" to h.createdAt, "modifiedAt" to h.modifiedAt,
            "spineIndex" to h.spineIndex, "resourceProgression" to h.resourceProgression,
        ))
        Category.READER -> yield(record("reader" to preferences.portable(readerKeys), "pdf" to pdf.portable(pdfKeys)))
        Category.SETTINGS -> yield(preferences.portable(appKeys))
        Category.FILES -> error("Binary category")
    }
}

internal data class Part(val digest: String, val extension: String, val bytes: Long?, val coverFor: String? = null) {
    val filename get() = "$digest.$extension"
    val path get() = "objects/$digest"
}

internal data class CatalogEntry(val book: Book, val asset: ImportedFile, val cover: Part? = null) {
    val original = Part(asset.sourceSha256 ?: asset.sha256, asset.sourceExtension,
        if (asset.sourceSha256 == null) asset.byteLength else asset.sourceBytes)
    val normalized = asset.sourceSha256?.let { Part(asset.sha256, "epub", asset.byteLength) }
    val parts = listOfNotNull(original, normalized)

    fun identity(status: (Part) -> String) = record(
        "bookId" to book.bookId, "format" to asset.format, "converterVersion" to asset.converterVersion,
        "spineHash" to asset.spineHash, "original" to original.describe(status(original)),
        "normalized" to normalized?.let { it.describe(status(it)) },
        "cover" to cover?.let { it.describe(status(it)) },
    )

    private fun Part.describe(state: String) = record(
        "sha256" to digest, "size" to bytes, "status" to state, "path" to path.takeIf { state == "included" },
    )

    fun metadata(files: Boolean): JsonObject {
        val base = record("bookId" to book.bookId, "title" to book.title, "authorsJson" to book.authorsJson,
            "pdfPageCount" to book.pdfPageCount)
        if (!files) return base
        return JsonObject(base + record(
            "language" to book.language, "publisher" to book.publisher, "identifier" to book.identifier,
            "sourceName" to book.sourceName?.basename(), "originalFilename" to book.originalFilename?.basename(),
            "importedAt" to book.importedAt,
        ))
    }

    private fun String.basename() = substringAfterLast('/').substringAfterLast('\\')
}
