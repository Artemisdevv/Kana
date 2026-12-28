package com.artemis.ebookreader.data.backup

import com.artemis.ebookreader.data.library.*
import com.artemis.ebookreader.data.storage.Sha256Pattern
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.*

internal fun String.fingerprint() = MessageDigest.getInstance("SHA-256").digest(toByteArray()).toHexString()

// v1 emits compact JSON. Round-trip canonical spelling rejects duplicate (even escaped) keys,
// malformed escapes and ambiguous numbers. Bound nesting and allocation before constructing a tree.
internal val PortableId = Regex("[A-Za-z0-9_.:-]{1,160}")
internal const val VersionLimit = 128
internal const val BookmarkLocatorLimit = 65536
private val numberSyntax = Regex("-?(0|[1-9][0-9]*)([.][0-9]+)?([eE][+-]?[0-9]+)?")

internal class JsonBudget(private val limits: ReadLimits) {
    private var quoted = false
    private var escape = false
    private var depth = 0
    private var tokens = 0
    fun accept(text: String) {
        for (c in text) {
            if (escape) escape = false
            else if (c == '"') quoted = !quoted
            else if (quoted) {
                if (c == '\\') escape = true
                require(c >= ' ')
            } else when (c) {
                '[', '{' -> { withinLimit(++depth <= limits.depth); tokens++ }
                ']', '}' -> require(--depth >= 0)
                ',', ':' -> tokens++
            }
        }
        withinLimit(tokens <= limits.tokens)
    }
    fun finish() = require(!quoted && depth == 0)
}

internal fun strictJson(text: String, canonical: Boolean = true, limits: ReadLimits = ReadLimits()): JsonElement {
    JsonBudget(limits).apply { accept(text); finish() }
    val value = Json.parseToJsonElement(text)
    fun validate(element: JsonElement) {
        when (element) {
            is JsonObject -> element.values.forEach(::validate)
            is JsonArray -> element.forEach(::validate)
            is JsonPrimitive -> if (!element.isString && element !== JsonNull && element.booleanOrNull == null)
                require(element.content.length <= 64 && numberSyntax.matches(element.content) && element.double.isFinite())
        }
    }
    validate(value)
    require(!canonical || value.toString() == text) { "Noncanonical or duplicate JSON fields" }
    return value
}

internal fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.let {
    require(it.isString)
    it.content
}
private fun JsonObject.opt(key: String) = if (this[key] == null || this[key] == JsonNull) null else str(key)
private fun JsonObject.num(key: String) = getValue(key).jsonPrimitive.let {
    require(!it.isString && it.content == it.long.toString())
    it.long
}
private fun JsonObject.longOrNull(key: String) = if (this[key] == JsonNull) null else num(key)
private fun JsonObject.int(key: String) = num(key).let { require(it in 0..Int.MAX_VALUE.toLong()); it.toInt() }
private fun JsonObject.fraction(key: String) = getValue(key).takeUnless { it == JsonNull }?.jsonPrimitive?.let {
    require(!it.isString && it.double in 0.0..1.0)
    it.double
}
private fun JsonObject.digest(key: String) = str(key).also { require(Sha256Pattern.matches(it)) }
private fun JsonObject.id(key: String) = str(key).also { require(it.matches(PortableId)) }
private fun JsonObject.strings(key: String) = getValue(key).jsonArray.map {
    require(it.jsonPrimitive.isString)
    it.jsonPrimitive.content
}.also { require(it.distinct().size == it.size) }

internal fun JsonObject.externalIdentities(history: Boolean, referenceCount: Int): Map<Int, String> {
    val mapping = this["externalPdfSha256"]?.jsonObject ?: return emptyMap()
    require(history)
    return mapping.keys.associate { key ->
        val index = key.toInt()
        require(index in 0 until referenceCount && index.toString() == key)
        index to mapping.digest(key)
    }
}

internal data class VerifiedBackup(
    val created: Long, val version: String, val categories: Set<Category>, val rows: BackupRows,
    val reader: JsonObject, val settings: JsonObject, val pdf: JsonObject,
    val directory: Directory, val manifestHash: String, val recordCount: Int, val covers: Map<String, Part> = emptyMap(),
)

internal class RecordReader(
    private val folder: File,
    private val limits: ReadLimits,
    private val openRecordStream: (File) -> java.io.InputStream = { it.inputStream() },
    private val tick: (Int) -> Unit,
) {
    private var count = 0

    private fun <T> records(name: String, decode: (JsonObject) -> T): List<T> = buildList {
        forRecords(name) { add(decode(it)) }
    }

    private fun single(name: String): JsonObject {
        var value: JsonObject? = null
        forRecords(name) { require(value == null); value = it }
        return requireNotNull(value)
    }

    private fun forRecords(name: String, consume: (JsonObject) -> Unit) {
        val file = File(folder, "$name.ndjson")
        if (!file.exists()) return
        openRecordStream(file).buffered().use { stream ->
            val line = ByteArrayOutputStream()
            while (true) {
                val b = stream.read()
                if (b == -1) break
                if (b == 10) {
                    require(++count <= limits.records)
                    tick(count)
                    consume(strictJson(line.toByteArray().decodeToString(throwOnInvalidSequence = true), limits = limits).jsonObject)
                    line.reset()
                } else {
                    require(line.size() < limits.line)
                    line.write(b)
                }
            }
            require(line.size() == 0) { "Missing NDJSON terminator" }
        }
    }

    fun decode(directory: Directory): VerifiedBackup {
        val hash = directory.entries.getValue("manifest.json").sha256
        require(File(folder, "complete.sha256").readText() == "$hash\n")
        val m = strictJson(File(folder, "manifest.json").readBytes().decodeToString(throwOnInvalidSequence = true), limits = limits).jsonObject
        require(m.num("formatVersion") == 1L && m.num("minimumReaderVersion") == 1L) { "Unsupported backup version" }
        require(m.strings("required").toSet() == setOf("zip64", "sha256", "records-v1")) { "Unsupported capabilities" }
        val categories = m.strings("categories").map { code -> Category.entries.single { it.name.lowercase() == code } }.toSet()
        require(categories.isNotEmpty() && m.str("kanaVersion").length in 1..VersionLimit)
        val indexed = m.getValue("entries").jsonArray.map {
            val e = it.jsonObject
            Payload(e.str("path"), e.num("size"), e.digest("sha256"), e.str("method"))
        }
        require(indexed == directory.entries.values.dropLastEntries()) { "Manifest integrity mismatch" }
        val files = Category.FILES in categories
        val expected = (categories - Category.FILES).mapTo(mutableSetOf()) { "data/${it.name.lowercase()}.ndjson" }
        val assets = linkedMapOf<String, ImportedFile>()
        val covers = linkedMapOf<String, Part>()
        val sources = mutableMapOf<String, ImportedFile>()
        val publications = mutableMapOf<String, ImportedFile>()
        for (element in m.getValue("books").jsonArray) {
            val b = element.jsonObject
            require("spineHash" in b)
            val format = b.str("format")
            val converted = format in setOf("fb2", "fb2.zip", "mobi", "azw3")
            require(converted || format == "pdf" || format == "epub")
            val original = b.getValue("original").jsonObject
            val normalized = b.getValue("normalized").takeUnless { it == JsonNull }?.jsonObject
            require(converted == (normalized != null))
            val reading = normalized ?: original
            fun included(role: JsonObject): Boolean {
                val sha = role.digest("sha256")
                val size = role.longOrNull("size")
                require(size == null || size > 0)
                val status = role.str("status")
                require(if (files) status == "included" || status == "missing" else status == "omitted")
                if (status == "included") {
                    val path = "objects/$sha"
                    require(role.str("path") == path)
                    val actual = directory.entries.getValue(path).size
                    require(size == null || size == actual)
                    expected += path
                    return true
                }
                require(role.getValue("path") == JsonNull)
                return false
            }
            val originalAvailable = included(original)
            val available = normalized?.let { included(it) } ?: originalAvailable
            val bookId = b.id("bookId")
            val generation = b.longOrNull("converterVersion")
            val spine = b.opt("spineHash")
            require(spine == null || Sha256Pattern.matches(spine))
            if (converted) require(generation in 0L..2L && original.digest("sha256") != reading.digest("sha256")) {
                "Unsupported converter generation or invalid identity"
            } else require(generation == null && spine == null)
            val asset = ImportedFile(reading.digest("sha256"), format, reading.num("size"),
                if (available) "PRESENT" else "MISSING", original.digest("sha256").takeIf { converted },
                if (converted) original.longOrNull("size") ?: original.opt("path")?.let { directory.entries.getValue(it).size }
                else null, generation?.toInt(), originalAvailable, spine)
            require(assets.put(bookId, asset) == null)
            require(sources.getOrPut(asset.sourceSha256 ?: asset.sha256) { asset } == asset &&
                publications.getOrPut(asset.sha256) { asset } == asset) { "Conflicting publication identities" }
            val cover = b["cover"]?.takeUnless { it == JsonNull }?.jsonObject
            if (cover != null && runCatching { included(cover) }.getOrDefault(false)) {
                val digest = cover.digest("sha256")
                val size = cover.num("size")
                val part = Part(digest, "jpg", size, asset.sha256)
                if (validJpeg(File(folder, digest), size)) covers[bookId] = part
            }
        }
        if (files || assets.isNotEmpty()) expected += "data/catalog.ndjson"
        require(expected == indexed.map { it.path }.toSet()) { "Missing or unreferenced backup entries" }
        require(assets.values.none { it.sourceSha256 in publications }) { "Ambiguous normalized source" }
        val books = records("catalog") { r ->
            val id = r.id("bookId")
            val asset = assets.getValue(id)
            val authors = r.str("authorsJson")
            require(strictJson(authors, canonical = false, limits = limits).jsonArray.all { it.jsonPrimitive.isString })
            val pages = r.longOrNull("pdfPageCount")?.also { require(it in 1..Int.MAX_VALUE.toLong()) }?.toInt()
            val book = Book(id, asset.sha256, r.str("title"), authors, r.opt("language"), r.opt("publisher"),
                r.opt("identifier"), r.opt("sourceName"), if (files) r.num("importedAt") else 0L, pages, r.opt("originalFilename"))
            require(CatalogEntry(book, asset).metadata(files) == r)
            book
        }
        require(books.size == assets.size && books.map { it.bookId }.toSet() == assets.keys)
        val states = mutableMapOf<Pair<String, Long?>, ReadingState>()
        val old = mutableMapOf<Pair<String, Long?>, String?>()
        val external = mutableListOf<ExternalPdfReading>()
        val snapshot = Snapshot(BackupRows(), emptyMap())
        fun JsonObject.book() = id("bookId").also { require(it in assets) }
        for (kind in listOf(Category.PROGRESS, Category.HISTORY)) {
            val seen = mutableSetOf<Pair<String, Long?>>()
            forRecords(kind.name.lowercase()) { r ->
                if ("externalId" in r) {
                    require(kind == Category.HISTORY && r.int("externalId") == external.size &&
                        r.str("fileStatus") == "externalExcluded" && r.size == 6)
                    val key = DetachedPrefix + (r - "externalId").toSortedMap().toString().fingerprint()
                    val pdf = ExternalPdfReading(key,
                        r.str("title"), r.num("lastReadAt"), r.str("checkpoint"), r.int("pageCount"), false)
                    require(decodeArchivePdfPosition(pdf.checkpoint) != null && pdf.pageCount > 0)
                    external += pdf
                    return@forRecords
                }
                val key = r.book() to r.longOrNull("archiveId")
                require("previousDigest" in r)
                val digest = r.opt("previousDigest")
                require(if (key.second == null) digest == null else key.second!! > 0 && digest != null && Sha256Pattern.matches(digest))
                require(seen.add(key) && (key !in old || old[key] == digest))
                old[key] = digest
                val state = states[key] ?: ReadingState(key.first, null)
                states[key] = if (kind == Category.HISTORY) {
                    require(r.size == 5)
                    state.copy(lastReadAt = r.longOrNull("lastReadAt"), historyHiddenAt = r.longOrNull("historyHiddenAt"))
                } else {
                    require(r.size == 7 && "locator" in r && "section" in r)
                    state.copy(positionUpdatedAt = r.longOrNull("positionUpdatedAt"), locator = r.opt("locator"),
                        section = r.opt("section"), progression = r.fraction("progression"))
                }
            }
            if (kind == Category.HISTORY && Category.PROGRESS in categories && kind in categories)
                require(seen == states.keys)
        }
        for ((index, digest) in m.externalIdentities(Category.HISTORY in categories, external.size)) {
            val row = external[index]
            external[index] = row.copy(uri = "${row.uri}:$digest")
        }
        val bookmarks = records("bookmarks") { r ->
            val row = Bookmark(r.id("bookmarkId"), r.book(), r.str("locationKey"), r.str("locator"),
                r.opt("chapter"), r.opt("excerpt"), r.num("createdAt"), r.int("spineIndex"),
                r.fraction("resourceProgression"), r.fraction("totalProgression"))
            require(snapshot.copy(rows = BackupRows(bookmarks = listOf(row))).records(Category.BOOKMARKS).single() == r)
            row
        }
        val highlights = records("highlights") { r ->
            val row = Highlight(r.id("highlightId"), r.book(), r.str("rangeKey"), r.str("locator"),
                r.str("selectedText"), r.opt("chapter"), r.str("colorKey"), r.opt("note"),
                r.num("createdAt"), r.num("modifiedAt"), r.int("spineIndex"), r.fraction("resourceProgression"))
            require(snapshot.copy(rows = BackupRows(highlights = listOf(row))).records(Category.HIGHLIGHTS).single() == r)
            row
        }
        require(bookmarks.distinctBy { it.bookmarkId }.size == bookmarks.size &&
            highlights.distinctBy { it.highlightId }.size == highlights.size)
        for (row in bookmarks) require(row.locationKey.isNotEmpty() && row.locator.length <= BookmarkLocatorLimit)
        for (row in highlights) require(row.rangeKey.isNotEmpty() && row.selectedText.length <= MaxHighlightLength &&
            (row.note?.length ?: 0) <= MaxNoteLength)
        val rows = BackupRows(books, assets.values.toList(), states.filterKeys { it.second == null }.values.toList(),
            old.mapNotNull { (key, digest) -> digest?.let { UnresolvedPosition(key.second!!, it, states.getValue(key)) } },
            external, bookmarks, highlights)
        val empty = JsonObject(emptyMap())
        val reader = if (Category.READER in categories) single("reader") else null
        require(reader == null || reader.keys == setOf("reader", "pdf"))
        if (!files) {
            val referenced = states.keys.mapTo(hashSetOf()) { it.first }
            bookmarks.mapTo(referenced) { it.bookId }
            highlights.mapTo(referenced) { it.bookId }
            require(referenced == assets.keys) { "Unreferenced catalog record" }
        }
        val settings = if (Category.SETTINGS in categories) single("settings") else empty
        return VerifiedBackup(m.num("createdAt"), m.str("kanaVersion"), categories, rows,
            reader?.getValue("reader")?.jsonObject ?: empty, settings, reader?.getValue("pdf")?.jsonObject ?: empty,
            directory, hash, count, covers).also { it.validatePreferences() }
    }

    private fun validJpeg(file: File, expectedSize: Long): Boolean {
        if (!file.isFile || expectedSize !in 4..(4L shl 20) || file.length() != expectedSize) return false
        return runCatching {
            java.io.RandomAccessFile(file, "r").use { input ->
                input.readUnsignedByte() == 0xff && input.readUnsignedByte() == 0xd8 &&
                    input.seek(expectedSize - 2).let { input.readUnsignedByte() == 0xff && input.readUnsignedByte() == 0xd9 }
            }
        }.getOrDefault(false)
    }

    private fun Collection<Payload>.dropLastEntries() = toList().dropLast(2)
}
