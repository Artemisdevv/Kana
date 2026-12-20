package com.artemis.ebookreader.data.backup

import com.artemis.ebookreader.data.library.BackupRows
import com.artemis.ebookreader.data.storage.copyAndHash
import java.io.*
import java.security.MessageDigest
import kotlinx.serialization.json.*

// Only the app-private directory is ever used for replay. No archive-supplied filesystem paths.
internal class RestoreJournal(val root: File, private val sync: (File) -> Unit) {
    private val decision = File(root, "commit")
    private val database = File(root, "applied")
    val committed get() = decision.isFile
    // A surviving applied marker without a decision means deletion may still need a barrier.
    val retirementPending get() = applied && !committed
    val mutations = MutationGate { committed || retirementPending }
    val applied get() = database.isFile
    fun start() {
        check(!root.exists() && root.mkdirs())
        sync(root.parentFile!!)
    }

    fun clear() {
        if (!root.exists()) return
        // Remove the decision atomically before reclaiming any replay inputs.
        if (decision.exists()) {
            check(applied)
            check(decision.delete())
            if (com.artemis.ebookreader.BuildConfig.DEBUG) ProcessDeathInjector.hit(ProcessDeathInjector.Point.DECISION_DELETED)
        }
        if (retirementPending) {
            // Preserve the marker and every replay input if the deletion is not durable.
            sync(root)
            check(database.delete())
            mutations.refresh()
        }
        root.listFiles()!!.forEach {
            check(it.isFile && it.delete())
            if (com.artemis.ebookreader.BuildConfig.DEBUG) ProcessDeathInjector.hit(ProcessDeathInjector.Point.RECLAIMING)
        }
        check(root.delete())
    }

    fun sink(name: String, free: () -> Long): OutputStream {
        val raw = FileOutputStream(File(root, name))
        return object : BufferedOutputStream(raw, 65536) {
            private var remaining = 0L
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (remaining < len) {
                    remaining = minOf(4L shl 20, free() - RESERVE)
                    if (remaining < len) throw IOException("Insufficient restore storage")
                }
                remaining -= len
                super.write(b, off, len)
            }
            override fun close() {
                try { flush(); raw.fd.sync() } finally { raw.close() }
            }
        }
    }

    private fun atomic(name: String, data: String) {
        val tmp = File(root, "next")
        tmp.outputStream().use { it.write(data.toByteArray()); it.fd.sync() }
        check(tmp.renameTo(File(root, name)))
        sync(root)
    }

    fun prepare(backup: VerifiedBackup, options: RestoreOptions) {
        val file = File(root, "index")
        file.outputStream().use { stream ->
            val writer = stream.bufferedWriter()
            writer.appendLine(record("bytes" to backup.directory.bytes, "expanded" to backup.directory.expanded,
                "categories" to options.categories.map { it.name }.toSet(), "replace" to options.replace,
                "revisionVersion" to 2, "keys" to options.preferenceKeys).toString())
            for (e in backup.directory.entries.values) writer.appendLine(record("path" to e.path, "size" to e.size,
                "sha256" to e.sha256, "method" to e.method).toString())
            writer.flush()
            stream.fd.sync()
        }
        sync(root)
    }

    fun decide(before: String, after: String) = atomic("commit", "$before\n$after\n" + hash(File(root, "index")))
    fun markApplied() = atomic("applied", "1")

    fun replay(): Pair<VerifiedBackup, RestoreOptions> {
        val index = File(root, "index")
        check(hash(index) == decision.readLines()[2])
        return index.bufferedReader().use { reader ->
            val head = strictJson(reader.readLine()).jsonObject
            val entries = linkedMapOf<String, Payload>()
            reader.forEachLine { line ->
                val row = strictJson(line).jsonObject
                val path = row.str("path")
                val payload = Payload(path, row.getValue("size").jsonPrimitive.long, row.str("sha256"), row.str("method"))
                if (!path.startsWith("objects/")) check(hash(File(root, path.substringAfterLast('/'))) == payload.sha256)
                entries[path] = payload
            }
            val dir = Directory(entries, head.getValue("bytes").jsonPrimitive.long, head.getValue("expanded").jsonPrimitive.long)
            val backup = RecordReader(root, ReadLimits()) {}.decode(dir)
            val categories = head.getValue("categories").jsonArray.map { Category.valueOf(it.jsonPrimitive.content) }.toSet()
            val keys = head["keys"]?.takeUnless { it == JsonNull }?.jsonArray?.map { it.jsonPrimitive.content }?.toSet()
            backup to RestoreOptions(categories, head.getValue("replace").jsonPrimitive.boolean, backup.manifestHash, keys)
        }
    }

    // Decisions from the previous build used separate position and history projections.
    fun legacyRevision() = File(root, "index").bufferedReader().use {
        val version = strictJson(it.readLine()).jsonObject["revisionVersion"]
        check(version == null || version == JsonPrimitive(2)) { "Unsupported journal revision" }
        version == null
    }

    fun before() = decision.readLines()[0]
    fun after() = decision.readLines()[1]
    private fun hash(file: File) = file.inputStream().use { copyAndHash(it, limit = Long.MAX_VALUE).sha256 }

    companion object { const val RESERVE = 16L shl 20 }
}

// Detect the narrow crash window between the SQLite commit and persisting the applied marker.
// Ignore auto-generated unresolved row numbers. Never reapply replace over a changed database.
internal fun BackupRows.revision(legacy: Boolean = false): String {
    val hash = MessageDigest.getInstance("SHA-256")
    fun group(rows: Sequence<String>) {
        rows.map { it.fingerprint() }.sorted().forEach { hash.update(it.toByteArray()) }
        hash.update(0)
    }
    val snapshot = Snapshot(if (legacy) this else copy(unresolved = emptyList()), emptyMap())
    if (!legacy) group(unresolved.asSequence().map { row ->
        val state = row.previous
        record("book" to state.bookId, "digest" to row.digest, "time" to state.positionUpdatedAt,
            "locator" to state.locator, "section" to state.section, "progress" to state.progression,
            "lastRead" to state.lastReadAt, "hidden" to state.historyHiddenAt).toString()
    })
    group(assets.asSequence().map { record("digest" to it.sha256, "format" to it.format, "size" to it.byteLength,
        "state" to it.state, "original" to it.sourceSha256, "length" to it.sourceBytes, "version" to it.converterVersion,
        "available" to it.originalAvailable, "spine" to it.spineHash).toString() })
    val byDigest = assets.associateBy { it.sha256 }
    group(books.asSequence().map { it.assetSha256 + CatalogEntry(it, byDigest.getValue(it.assetSha256)).metadata(true) })
    for (category in listOf(Category.PROGRESS, Category.HISTORY, Category.BOOKMARKS, Category.HIGHLIGHTS)) {
        group(snapshot.records(category).filter { "externalId" !in it }.map { JsonObject(it - "archiveId").toString() })
    }
    group(external.asSequence().map { record("uri" to it.uri, "time" to it.lastReadAt, "position" to it.checkpoint,
        "pages" to it.pageCount, "title" to it.title, "grant" to it.ownsReadGrant).toString() })
    return hash.digest().toHexString()
}
