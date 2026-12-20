package com.artemis.ebookreader.data.backup

import com.artemis.ebookreader.data.storage.Sha256Pattern
import com.artemis.ebookreader.data.library.contentIdentity
import com.artemis.ebookreader.data.library.decodeArchivePdfPosition
import com.artemis.ebookreader.data.library.externalDigest
import com.artemis.ebookreader.data.library.localDocument
import com.artemis.ebookreader.data.library.MaxHighlightLength
import com.artemis.ebookreader.data.library.MaxNoteLength
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlinx.serialization.json.JsonObject

internal class InvalidExternalCheckpoint : IllegalArgumentException("Invalid external PDF reading position")

internal class ArchiveWriter(
    output: OutputStream,
    private val selection: Set<Category>,
    private val compression: Compression,
    private val checkActive: () -> Unit,
    private val report: (BackupProgress) -> Unit,
    private val limits: ReadLimits = ReadLimits(),
) {
    private val zip = StreamingZip(output, limits, checkActive)
    private var recordCount = 0
    private val entries = mutableListOf<Payload>()
    private val buffer = ByteArray(65536)
    private var progress = BackupProgress()

    private fun update(next: BackupProgress) {
        progress = next
        report(next)
        checkActive()
    }

    fun write(snapshot: Snapshot, version: String): BackupResult.Success {
        val rows = snapshot.rows
        val files = Category.FILES in selection
        val assets = rows.assets.associateBy { it.sha256 }
        val ids = buildSet {
            if (Category.HISTORY in selection || Category.PROGRESS in selection) {
                rows.states.forEach { add(it.bookId) }
                rows.unresolved.forEach { add(it.previous.bookId) }
            }
            if (Category.BOOKMARKS in selection) rows.bookmarks.forEach { add(it.bookId) }
            if (Category.HIGHLIGHTS in selection) rows.highlights.forEach { add(it.bookId) }
        }
        val catalog = rows.books.filter { files || it.bookId in ids }.map {
            CatalogEntry(it, assets.getValue(it.assetSha256))
        }
        val objects = linkedMapOf<String, Pair<Part, File>>()
        fun status(part: Part) = when {
            !files -> "omitted"
            part.filename !in snapshot.pins -> "missing"
            else -> "included"
        }
        var missing = 0
        for (book in catalog) for (part in book.parts) {
            checkActive()
            require(Sha256Pattern.matches(part.digest))
            when (status(part)) {
                "missing" -> missing++
                "included" -> {
                    val pin = snapshot.pins.getValue(part.filename)
                    check(part.bytes == null || snapshot.sizeOf(pin) == part.bytes) { "Unexpected book size" }
                    objects[part.digest] = part to pin
                }
            }
        }
        val references = if (Category.HISTORY in selection) rows.external else emptyList()
        for (pdf in references) {
            checkActive()
            if (pdf.pageCount <= 0 || decodeArchivePdfPosition(pdf.checkpoint) == null) throw InvalidExternalCheckpoint()
        }
        val hasCatalog = files || ids.isNotEmpty()
        val data = selection - Category.FILES
        val entryCount = objects.size.toLong() + data.size + (if (hasCatalog) 1 else 0) + 2
        withinLimit(entryCount <= limits.entries)
        // Every entry needs a local header, central record and two nonempty names.
        withinLimit(98L + entryCount * (50 + 74 + 2) <= limits.compressed)
        var bytes = 0L
        for ((_, file) in objects.values) {
            val size = snapshot.sizeOf(file)
            withinLimit(size > 0 && size <= limits.expanded - bytes)
            bytes += size
        }
        withinLimit(limits.expanded - bytes >= 65 && limits.metadata >= 65)
        val states = rows.states.size.toLong() + rows.unresolved.size
        val count = catalog.size + data.sumOf { category ->
            when (category) {
                Category.PROGRESS -> states
                Category.HISTORY -> states + references.size
                Category.BOOKMARKS -> rows.bookmarks.size.toLong()
                Category.HIGHLIGHTS -> rows.highlights.size.toLong()
                Category.READER, Category.SETTINGS -> 1L
                Category.FILES -> error("Binary category")
            }
        }
        withinLimit(count <= limits.records && version.length in 1..VersionLimit)
        if (Category.BOOKMARKS in data) withinLimit(rows.bookmarks.all {
            it.bookmarkId.matches(PortableId) && it.locator.length <= BookmarkLocatorLimit
        })
        if (Category.HIGHLIGHTS in data) withinLimit(rows.highlights.all {
            it.highlightId.matches(PortableId) && it.selectedText.length <= MaxHighlightLength && (it.note?.length ?: 0) <= MaxNoteLength
        })
        catalog.forEach {
            checkActive()
            withinLimit(it.book.bookId.matches(PortableId))
            JsonBudget(limits).apply { accept(it.book.authorsJson); finish() }
        }
        // Two bounded passes over immutable rows. Reject oversized metadata before
        // opening any publication, without retaining a second serialized library.
        val documents = linkedMapOf<String, Sequence<JsonObject>>()
        if (hasCatalog) documents["catalog"] = catalog.asSequence().map { it.metadata(files) }
        for (category in data.sortedBy { it.ordinal }) {
            documents[category.name.lowercase()] = snapshot.records(category)
        }
        var metadata = 65L
        val documentEntries = documents.map { (name, rows) ->
            var size = 0L
            for (row in rows) {
                val length = encodeRow(name, row).size + 1L
                size += length
                metadata += length
                withinLimit(metadata <= limits.metadata && metadata <= limits.expanded - bytes)
            }
            Payload("data/$name.ndjson", size, "0".repeat(64), "deflate")
        }
        val identities = linkedMapOf<String, JsonPrimitive>()
        var unavailable = 0
        for ((index, pdf) in references.withIndex()) {
            update(progress.copy(stage = Stage.EXTERNAL_PDFS, externalIndex = index + 1, externalTotal = references.size))
            val location = pdf.localDocument
            val expected = pdf.contentIdentity
            val measured = if (location != null && snapshot.openExternal != null) {
                externalDigest({ snapshot.openExternal.invoke(location) }, checkActive) { count ->
                    update(progress.copy(bytes = progress.bytes + count))
                }
            } else null
            // A linked checkpoint belongs to the verified original even if the URI now serves different bytes.
            if (location != null && (measured == null || expected != null && measured != expected) ||
                location == null && expected == null) unavailable++
            (expected ?: measured)?.let { identities[index.toString()] = JsonPrimitive(it) }
        }
        fun writeManifest(indexed: Sequence<Payload>, sink: (ByteArray) -> Unit) {
            val budget = JsonBudget(limits)
            fun emit(text: String) {
                budget.accept(text)
                checkActive()
                sink(text.toByteArray())
            }
            val header = record(
                "formatVersion" to 1, "minimumReaderVersion" to 1, "kanaVersion" to version,
                "createdAt" to snapshot.createdAt, "categories" to selection.map { it.name.lowercase() }.toSet(),
                "required" to setOf("zip64", "sha256", "records-v1"),
            )
            emit(header.toString().dropLast(1))
            if (identities.isNotEmpty()) {
                emit(",\"externalPdfSha256\":{")
                identities.entries.forEachIndexed { index, (key, digest) ->
                    checkActive()
                    if (index > 0) emit(",")
                    emit("\"$key\":$digest")
                }
                emit("}")
            }
            emit(",\"books\":[")
            catalog.forEachIndexed { index, book ->
                if (index > 0) emit(",")
                emit(book.identity(::status).toString())
            }
            emit("],\"entries\":[")
            indexed.forEachIndexed { index, entry ->
                if (index > 0) emit(",")
                emit(record("path" to entry.path, "size" to entry.size,
                    "sha256" to entry.sha256, "method" to entry.method).toString())
            }
            emit("]}")
            budget.finish()
        }
        // STORE is the shorter possible method spelling. Actual DEFLATE entries
        // cost two more bytes each, enforced by the streaming ZIP counters.
        val planned = objects.values.asSequence().map { (part, file) ->
            Payload(part.path, snapshot.sizeOf(file), part.digest, "store")
        } + documentEntries.asSequence()
        var manifestBytes = 0L
        writeManifest(planned) { fragment ->
            manifestBytes += fragment.size
            withinLimit(manifestBytes <= limits.manifest && metadata + manifestBytes <= limits.metadata &&
                metadata + manifestBytes <= limits.expanded - bytes)
        }

        update(BackupProgress(stage = Stage.FILES, totalBytes = bytes))
        for ((part, file) in objects.values) {
            entries += snapshot.openPublication(file).use { binary(part, it) }
            update(progress.copy(entries = entries.size))
        }
        update(progress.copy(stage = Stage.METADATA))
        for ((name, rows) in documents) {
            entries += zip.entry("data/$name.ndjson", compression.level) { out ->
                for (row in rows) {
                    withinLimit(++recordCount <= limits.records)
                    out.write(encodeRow(name, row))
                    out.write(10)
                    if (name == "catalog") update(progress.copy(books = progress.books + 1))
                }
            }
            update(progress.copy(entries = entries.size))
        }
        check(recordCount.toLong() == count)
        update(progress.copy(stage = Stage.FINALIZING))
        val manifest = zip.entry("manifest.json", compression.level) { out ->
            writeManifest(entries.asSequence()) { out.write(it) }
        }
        zip.entry("complete.sha256", compression.level) { it.text(manifest.sha256 + "\n") }
        update(progress.copy(entries = entries.size + 2))
        zip.finish()
        return BackupResult.Success(missing, references.size, unavailable)
    }

    private fun encodeRow(name: String, row: JsonObject): ByteArray {
        checkActive()
        val text = row.toString()
        withinLimit(text.length <= limits.line)
        val encoded = text.toByteArray()
        withinLimit(encoded.size <= limits.line)
        JsonBudget(limits).apply { accept(text); finish() }
        if (name == "reader" || name == "settings") {
            val empty = JsonObject(emptyMap())
            try {
                if (name == "reader") validatePreferenceFields(row.getValue("reader").jsonObject,
                    empty, row.getValue("pdf").jsonObject)
                else validatePreferenceFields(empty, row, empty)
            } catch (_: IllegalArgumentException) { throw BackupLimitExceeded() }
        }
        return encoded
    }

    private fun OutputStream.text(value: String) = write(value.toByteArray())

    private fun binary(part: Part, file: FileInputStream): Payload {
        // A compressible prefix alone can trip the streaming inflater's expansion check.
        val store = file.channel.size() > limits.ratioThreshold || part.extension in setOf("epub", "zip") || !worthDeflating(file)
        val crc = CRC32()
        if (store) scan(file) { crc.update(buffer, 0, it) }
        val entry = zip.entry(part.path, compression.level, if (store) file.channel.size() else null, crc.value) { out ->
            scan(file) {
                out.write(buffer, 0, it)
                update(progress.copy(bytes = progress.bytes + it))
            }
        }
        check(entry.sha256 == part.digest) { "Book integrity mismatch" }
        return entry
    }

    private inline fun scan(file: FileInputStream, consume: (Int) -> Unit) {
        file.channel.position(0)
        file.let { input ->
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                consume(count)
            }
        }
    }

    private fun worthDeflating(file: FileInputStream): Boolean {
        val count = file.read(buffer)
        if (count <= 0) return false
        val probe = Deflater(1, true)
        try {
            probe.setInput(buffer, 0, count)
            probe.finish()
            return probe.deflate(ByteArray(buffer.size)) < count * 0.97
        } finally {
            probe.end()
        }
    }
}
