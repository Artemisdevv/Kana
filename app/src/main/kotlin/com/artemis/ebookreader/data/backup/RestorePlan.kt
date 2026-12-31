package com.artemis.ebookreader.data.backup

import com.artemis.ebookreader.data.library.*
import com.artemis.ebookreader.publication.SavedLocation

internal data class RestoreOptions(
    val categories: Set<Category>,
    val replace: Boolean = false,
    val confirmedManifest: String? = null,
    val preferenceKeys: Set<String>? = null,
    val reviewedRevision: String? = null,
)

internal data class RestoreCounts(val restored: Int, val merged: Int, val skipped: Int, val unresolved: Int)
internal data class RestorePlan(
    val before: BackupRows,
    val changes: BackupRows,
    val scope: Set<String>,
    val replace: Set<Category>,
    val installs: Set<Part>,
    val conflicts: List<String>,
    val counts: RestoreCounts,
    val existing: Int,
)

private fun String.safeLocator() = length <= 65536 && runCatching {
    strictJson(this, canonical = false) is kotlinx.serialization.json.JsonObject
}.getOrDefault(false)

private fun ReadingState.withPosition(other: ReadingState) = copy(positionUpdatedAt = other.positionUpdatedAt,
    locator = other.locator, section = other.section, progression = other.progression)
private fun ReadingState.withHistory(other: ReadingState) =
    copy(lastReadAt = other.lastReadAt, historyHiddenAt = other.historyHiddenAt)
// historyHiddenAt is also an undo token from System.nanoTime(), never a portable wall clock.
private fun ReadingState.preferHistory(other: ReadingState): Boolean {
    if (historyHiddenAt != null) return false
    if (lastReadAt == null) return true
    return other.lastReadAt != null && other.lastReadAt > lastReadAt
}
private fun ReadingState.hasPosition() = locator != null || section != null || progression != null || positionUpdatedAt != null
private fun ReadingState.positionTime() = positionUpdatedAt ?: Long.MIN_VALUE

// Resolve only byte-identical publications. Cross-generation migration belongs to planRepair,
// where the actual EPUB, chapter proof and quote matching are available.
internal fun VerifiedBackup.plan(
    local: BackupRows, options: RestoreOptions,
    verifiedLength: (Part) -> Long? = { null },
    checkActive: () -> Unit = {},
): RestorePlan {
    val selected = options.categories
    require(selected.isNotEmpty() && categories.containsAll(selected)) { "Choose available categories" }
    val replace = if (options.replace) selected else emptySet()
    val files = Category.FILES in selected
    val progress = Category.PROGRESS in selected
    val history = Category.HISTORY in selected
    val bookmarks = Category.BOOKMARKS in selected
    val highlights = Category.HIGHLIGHTS in selected
    val conflicts = mutableListOf<String>()
    val affected = buildSet {
        if (files) rows.books.forEach { add(it.bookId) }
        else if (options.replace && (progress || history || bookmarks || highlights)) {
            val present = local.assets.mapTo(hashSetOf()) { it.sourceSha256 ?: it.sha256 }
            val sources = rows.assets.associate { it.sha256 to (it.sourceSha256 ?: it.sha256) }
            for (row in rows.books) if (sources[row.assetSha256] in present) add(row.bookId)
        }
        if (progress || history) {
            rows.states.forEach { add(it.bookId) }
            rows.unresolved.forEach { add(it.previous.bookId) }
        }
        if (bookmarks) rows.bookmarks.forEach { add(it.bookId) }
        if (highlights) rows.highlights.forEach { add(it.bookId) }
    }
    val localIds = local.books.mapTo(hashSetOf()) { it.bookId }
    val localBooks = local.books.associateBy { it.assetSha256 }
    val bySource = local.assets.associateBy { it.sourceSha256 ?: it.sha256 }.toMutableMap()
    val byPublication = local.assets.associateBy { it.sha256 }.toMutableMap()
    val books = linkedMapOf<String, Book>()
    val assets = linkedMapOf<String, ImportedFile>()
    val publications = rows.assets.associateBy { it.sha256 }
    require(rows.assets.all { publications[it.sha256] == it }) { "Ambiguous publication identities" }
    val targets = mutableMapOf<String, Book>()
    val sourceById = rows.books.associateBy { it.bookId }
    val installs = linkedSetOf<Part>()
    val snapshotReader = Snapshot(BackupRows(), emptyMap())
    var existing = 0
    var skipped = 0
    var merged = 0
    var added = 0
    var unresolved = 0
    for (incoming in rows.books.filter { it.bookId in affected }) {
        checkActive()
        val a = publications.getValue(incoming.assetSha256)
        val source = a.sourceSha256 ?: a.sha256
        val prev = bySource[source]
        require(prev == null || prev.format == a.format) { "Source format conflict" }
        require(prev != null || a.sha256 !in byPublication) { "Publication already belongs to another source" }
        require(prev != null || source !in byPublication && a.sha256 !in bySource) { "Local digest role collision" }
        val base = prev ?: a
        if (prev != null && a.sha256 == prev.sha256) {
            require(prev.byteLength == a.byteLength &&
                (prev.sourceBytes == null || a.sourceBytes == null || prev.sourceBytes == a.sourceBytes)) {
                "Inconsistent lengths for the same publication"
            }
        }
        val prior = localBooks[base.sha256] ?: books[base.sha256]
        val id = prior?.bookId ?: ("kana-" + source)
        require(prior != null || id !in localIds) { "Local identity collision" }
        val compatible = a.sha256 == base.sha256
        if (!compatible) conflicts += "Different publication for $id. Local publication retained."
        val book = if (prior == null || Category.FILES in replace && compatible)
            incoming.copy(bookId = id, assetSha256 = base.sha256, importedAt = incoming.importedAt.takeIf { files } ?: created)
        else prior
        targets[incoming.bookId] = book
        if (prior?.bookId in localIds) existing++
        if (book != prior) {
            books[base.sha256] = book
            if (prior == null) added++ else merged++
        }
        val entry = CatalogEntry(book, base)
        var originalLength = base.sourceBytes
        fun present(part: Part, included: Boolean, known: Boolean): Boolean {
            if (!files) return known
            val length = verifiedLength(part)
            if (length != null) {
                if (part.digest == base.sourceSha256 && originalLength == null) originalLength = length
                return true
            }
            if (included) installs += part
            return included
        }
        val original = present(entry.original, a.originalAvailable,
            prev?.let { if (it.sourceSha256 == null) it.state == "PRESENT" else it.originalAvailable } == true)
        val reading = entry.normalized?.let {
            present(it, compatible && a.state == "PRESENT", prev?.state == "PRESENT")
        } ?: original
        if (files && compatible) covers[incoming.bookId]?.let { coverPart ->
            present(coverPart, included = true, known = false)
        }
        val asset = if (!files && prev != null) prev else base.copy(
            state = if (reading) "PRESENT" else "MISSING", originalAvailable = original,
            sourceBytes = originalLength ?: a.sourceBytes?.takeIf { files && original && a.originalAvailable },
        )
        if (prev != asset) assets[base.sha256] = asset
        if (prior != null && book == prior) {
            if (prev != asset) merged++ else skipped++
        }
        bySource[source] = asset
        byPublication[base.sha256] = asset
    }
    val scope = targets.values.mapTo(mutableSetOf()) { it.bookId }
    val live = local.states.associateBy { it.bookId }
    val states = mutableMapOf<String, ReadingState>()
    val archived = linkedSetOf<UnresolvedPosition>()
    fun empty(id: String) = ReadingState(id, null)
    fun cleared(state: ReadingState): ReadingState {
        val blank = empty(state.bookId)
        var result = state
        if (Category.PROGRESS in replace) result = result.withPosition(blank)
        if (Category.HISTORY in replace) result = result.withHistory(blank)
        return result
    }
    if (progress || history) {
        for (prior in local.states.filter { it.bookId in scope }) states[prior.bookId] = cleared(prior)
        for (prior in local.unresolved.filter { it.previous.bookId in scope }) {
            val keep = cleared(prior.previous)
            if (keep != empty(keep.bookId) || replace.isEmpty()) archived += prior.copy(id = 0, previous = keep)
        }
    }
    fun projected(previous: ReadingState): ReadingState {
        var state = empty(previous.bookId)
        if (progress) state = state.withPosition(previous)
        if (history) state = state.withHistory(previous)
        return state
    }
    val known = archived.mapTo(hashSetOf()) { it.digest to projected(it.previous) }
    fun preserve(digest: String, position: ReadingState) {
        if (known.add(digest to projected(position))) {
            archived += UnresolvedPosition(0, digest, position)
            unresolved++
        } else skipped++
    }
    if (progress || history) {
        for (old in rows.unresolved) {
            val id = targets.getValue(old.previous.bookId).bookId
            var state = empty(id)
            if (progress) state = state.withPosition(old.previous)
            if (history) state = state.withHistory(old.previous)
            if (state != empty(id)) preserve(old.digest, state)
        }
        for (incoming in rows.states) {
            checkActive()
            val book = targets.getValue(incoming.bookId)
            val id = book.bookId
            val digest = sourceById.getValue(incoming.bookId).assetSha256
            val asset = byPublication.getValue(book.assetSha256)
            var result = states[id] ?: empty(id)
            val start = result
            if (progress && incoming.hasPosition()) {
                val valid = digest == book.assetSha256 && (incoming.locator == null ||
                    if (asset.format == "pdf") decodeArchivePdfPosition(incoming.locator) != null
                    else incoming.locator.safeLocator() && SavedLocation.decode(incoming.locator, digest) != null)
                if (!valid) {
                    preserve(digest, empty(id).withPosition(incoming))
                    conflicts += "Unresolved position for $id"
                } else {
                    val candidate = result.withPosition(incoming)
                    if (candidate != result && result.hasPosition()) conflicts += "Position conflict for $id"
                    if (!result.hasPosition() || incoming.positionTime() > result.positionTime()) result = candidate
                }
            }
            if (history && result.preferHistory(incoming))
                result = result.withHistory(incoming)
            states[id] = result
            if (result == start) skipped++ else if (id in live) merged++ else added++
        }
    }

    val existingBookmarks = local.bookmarks.filterNot { Category.BOOKMARKS in replace && it.bookId in scope }
    val existingHighlights = local.highlights.filterNot { Category.HIGHLIGHTS in replace && it.bookId in scope }
    val bookmarkIds = existingBookmarks.associateBy { it.bookmarkId }.toMutableMap()
    val highlightIds = existingHighlights.associateBy { it.highlightId }.toMutableMap()
    val locations = existingBookmarks.associateBy { it.bookId to it.locationKey }.toMutableMap()
    val ranges = existingHighlights.associateBy { it.bookId to it.rangeKey }.toMutableMap()
    val newBookmarks = mutableListOf<Bookmark>()
    val newHighlights = mutableListOf<Highlight>()
    if (bookmarks) for (b in rows.bookmarks) {
        checkActive()
        val target = targets.getValue(b.bookId)
        val digest = sourceById.getValue(b.bookId).assetSha256
        var row = b.copy(bookId = target.bookId)
        val prior = locations[row.bookId to row.locationKey]
        if (prior?.copy(bookmarkId = row.bookmarkId) == row) { skipped++; continue }
        val collision = prior != null || row.bookmarkId in bookmarkIds
        if (collision || !row.locationKey.startsWith("unresolved:") &&
            (digest != target.assetSha256 || !row.locator.safeLocator() || SavedLocation.decode(row.locator, digest) == null)) {
            val key = (digest + snapshotReader.copy(rows = BackupRows(bookmarks = listOf(row)))
                .records(Category.BOOKMARKS).single()).fingerprint()
            row = row.copy(bookmarkId = key, locationKey = "unresolved:$digest:$key:${row.locationKey}")
        }
        if (bookmarkIds[row.bookmarkId] == row) { skipped++; continue }
        require(bookmarkIds.put(row.bookmarkId, row) == null && locations.put(row.bookId to row.locationKey, row) == null)
        if (row.locationKey.startsWith("unresolved:")) { unresolved++; conflicts += "Unresolved bookmark for ${row.bookId}" }
        else added++
        newBookmarks += row
    }
    if (highlights) for (h in rows.highlights) {
        checkActive()
        val target = targets.getValue(h.bookId)
        val digest = sourceById.getValue(h.bookId).assetSha256
        var row = h.copy(bookId = target.bookId)
        val prior = ranges[row.bookId to row.rangeKey]
        if (prior?.copy(highlightId = row.highlightId) == row) { skipped++; continue }
        val collision = prior != null || row.highlightId in highlightIds
        if (collision || !row.rangeKey.startsWith("unresolved:") &&
            (digest != target.assetSha256 || !row.locator.safeLocator() || row.resolve() == null)) {
            val key = (digest + snapshotReader.copy(rows = BackupRows(highlights = listOf(row)))
                .records(Category.HIGHLIGHTS).single()).fingerprint()
            row = row.copy(highlightId = key, rangeKey = "unresolved:$digest:$key:${row.rangeKey}")
        }
        if (highlightIds[row.highlightId] == row) { skipped++; continue }
        require(highlightIds.put(row.highlightId, row) == null && ranges.put(row.bookId to row.rangeKey, row) == null)
        if (row.rangeKey.startsWith("unresolved:")) { unresolved++; conflicts += "Unresolved highlight for ${row.bookId}" }
        else added++
        newHighlights += row
    }
    val existingExternal = local.external.toHashSet()
    // A repeated restore should not recreate an identical detached checkpoint after relinking.
    fun ExternalPdfReading.portableIdentity() = copy(uri = contentIdentity.orEmpty(), ownsReadGrant = false)
    val linked = local.external.filter { it.uri.startsWith(LinkedPrefix) && it.contentIdentity != null }
        .mapTo(hashSetOf()) { it.portableIdentity() }
    val external = if (history) rows.external.distinctBy { it.uri }.filter {
        (it !in existingExternal || Category.HISTORY in replace) && it.portableIdentity() !in linked
    } else emptyList()
    val changes = BackupRows(books.values.toList(), assets.values.toList(), states.values.filter { live[it.bookId] != it },
        archived.toList(), external, newBookmarks, newHighlights)
    return RestorePlan(local, changes, scope, replace, installs, conflicts,
        RestoreCounts(added + external.size, merged, skipped, unresolved), existing)
}
