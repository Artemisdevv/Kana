package com.artemis.ebookreader.data.library

import android.util.Xml
import com.artemis.ebookreader.publication.SavedLocation
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication
import org.xmlpull.v1.XmlPullParser

// Fingerprint generated chapters in Readium spine order, independent of ZIP
// compressor, timestamps and OPF metadata. Never trust a damaged old ZIP.
internal class ReadingProof(publication: Publication) {
    private val order = publication.readingOrder.map { it.url().removeFragment().normalize().toString() }

    fun hash(output: File, check: () -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        ZipFile(output).use { zip ->
            for (name in order) {
                check()
                val entry = requireNotNull(zip.getEntry(name.removePrefix("/")))
                digest.update("$name:".toByteArray())
                digest.update("${entry.size}:".toByteArray())
                zip.getInputStream(entry).use { input ->
                    while (true) {
                        check()
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                    }
                }
            }
        }
        return digest.digest().toHexString()
    }

    fun index(locator: Locator) = order.indexOf(locator.href.removeFragment().normalize().toString())

    // Only generated XHTML is inspected here. No publisher XML, network or
    // WebView. Bound quote matching work independently of annotation count.
    fun matchQuotes(output: File, rows: List<Highlight>, check: () -> Unit): Map<String, Locator> {
        val matched = mutableMapOf<String, Locator>()
        var remaining = 32L * 1024 * 1024
        ZipFile(output).use { zip ->
            for ((index, group) in rows.groupBy { it.spineIndex }) {
                val name = order.getOrNull(index) ?: continue
                val entry = zip.getEntry(name.removePrefix("/")) ?: continue
                if (entry.size !in 1..minOf(remaining, 2L * 1024 * 1024)) continue
                val body = zip.getInputStream(entry).use { stream ->
                    val parser = Xml.newPullParser()
                    parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
                    parser.setInput(stream, "UTF-8")
                    var inside = false
                    buildString {
                        while (parser.next() != XmlPullParser.END_DOCUMENT) {
                            check()
                            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "body") inside = true
                            if (inside && parser.eventType == XmlPullParser.TEXT) append(parser.text)
                        }
                    }
                }
                remaining -= entry.size
                for (row in group) {
                    check()
                    if (remaining < body.length) break
                    val locator = row.resolve()?.locator ?: continue
                    if (this.index(locator) != index) continue
                    val text = locator.text
                    if (text.highlight != row.selectedText || row.selectedText.isBlank()) continue
                    val context = text.before.orEmpty() + row.selectedText + text.after.orEmpty()
                    if (context.length < 12 || context.length == row.selectedText.length) continue
                    remaining -= body.length
                    val at = body.indexOf(context)
                    if (at < 0 || body.indexOf(context, at + 1) >= 0) continue
                    // Discard stale DOM ranges, CSS selectors and progression.
                    matched[row.highlightId] = locator.copy(href = locator.href.removeFragment(), locations = Locator.Locations())
                }
            }
        }
        return matched
    }
}

internal data class RepairPlan(
    val id: String, val previous: ReadingState?, val next: ReadingState?, val archive: Boolean,
    val bookmarks: Map<Bookmark, Bookmark>, val highlights: Map<Highlight, Highlight>,
)

internal suspend fun LibraryDao.planRepair(
    id: String, old: ImportedFile, replacement: ImportedFile, proof: ReadingProof, output: File, check: () -> Unit,
    trustPreviousSpine: Boolean = true,
): RepairPlan {
    val identicalOrder = trustPreviousSpine && old.spineHash != null && old.spineHash == replacement.spineHash
    fun migrate(json: String?, index: Int? = null): String? {
        if (!identicalOrder) return null
        val saved = SavedLocation.decode(json, old.sha256) ?: return null
        val actual = proof.index(saved.locator)
        if (actual < 0 || (index != null && actual != index)) return null
        if (saved.reflowAnchor != null && proof.index(saved.reflowAnchor) != actual) return null
        return saved.encode(replacement.sha256)
    }
    val previous = readingState(id)
    val locator = migrate(previous?.locator)
    val archive = previous != null && locator == null &&
        (previous.locator != null || (previous.progression != null && previous.progression != 0.0) || previous.section != null)
    val next = if (archive) previous?.copy(locator = null, progression = null, section = null, positionUpdatedAt = null)
        else previous?.copy(locator = locator)
    val bookmarks = repairBookmarks(id).associateWith { row ->
        check()
        val updated = migrate(row.locator, row.spineIndex)
        when {
            row.locationKey.startsWith("unresolved:") -> row
            updated != null -> row.copy(locator = updated)
            else -> row.copy(locationKey = "unresolved:${old.sha256}:${row.bookmarkId}:${row.locationKey}")
        }
    }
    val rows = repairHighlights(id)
    val matches = if (identicalOrder) emptyMap() else proof.matchQuotes(output, rows, check)
    val keys = mutableSetOf<String>()
    val highlights = rows.associateWith { row ->
        check()
        val oldLocator = row.resolve()?.locator
        val match = matches[row.highlightId]
        when {
            row.rangeKey.startsWith("unresolved:") -> row
            identicalOrder && oldLocator != null && row.spineIndex >= 0 && proof.index(oldLocator) == row.spineIndex -> row
            match != null && keys.add(match.highlightQuoteKey()) -> row.copy(
                locator = match.toJSON().toString(), rangeKey = match.highlightQuoteKey(), resourceProgression = null,
            )
            else -> row.copy(rangeKey = "unresolved:${old.sha256}:${row.highlightId}:${row.rangeKey}")
        }
    }
    return RepairPlan(id, previous, next, archive, bookmarks, highlights)
}
