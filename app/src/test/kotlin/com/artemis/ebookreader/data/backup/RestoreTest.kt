package com.artemis.ebookreader.data.backup

import com.artemis.ebookreader.data.library.*
import java.io.*
import java.security.MessageDigest
import java.util.zip.ZipFile
import com.artemis.ebookreader.app.completionTime
import com.artemis.ebookreader.app.exportIssue
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RestoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val formats = listOf("pdf", "epub", "fb2", "fb2.zip", "mobi", "azw3")
    private val full = RestoreOptions(Category.full)

    private fun sample(): Snapshot {
        val pins = mutableMapOf<String, File>()
        fun part(text: String, ext: String): String {
            val sha = text.fingerprint()
            pins["$sha.$ext"] = temp.newFile().apply { writeText(text) }
            return sha
        }
        val assets = formats.mapIndexed { i, format ->
            val source = part(format, if (format == "fb2.zip") "zip" else format)
            if (i < 2) ImportedFile(source, format, format.length.toLong(), "PRESENT")
            else ImportedFile(part("epub$i", "epub"), format, 5, "PRESENT", source,
                format.length.toLong(), 2, true, format.fingerprint())
        }
        val books = assets.map {
            Book(it.format, it.sha256, "Shared title", "[]", null, null, null, "title", 100,
                if (it.format == "pdf") 10 else null)
        }
        return Snapshot(BackupRows(books, assets, listOf(
            ReadingState("pdf", 7, 100, "pdf:1:1:0.5:0.5:1", progression = 0.2),
            ReadingState("fb2", 6, 80, section = "Chapter", progression = 0.4)),
            listOf(UnresolvedPosition(3, "old".fingerprint(), ReadingState("fb2", 4, 2, "opaque"))),
            listOf(ExternalPdfReading("content://secret", "Other", 1, "pdf:1:0:0:0:1", 3, true)),
            listOf(Bookmark("b", "fb2", "unresolved:bookmark", "opaque", null, null, 3, 0, null, null)),
            listOf(Highlight("h", "fb2", "unresolved:range", "opaque", "text", null, "yellow", "note", 2, 3, 0, null))),
            pins, mapOf("reader_scroll" to true, "automatic_update_checks" to true, "library_grid_columns" to 4),
            mapOf("fullscreen" to true), 123)
    }

    private fun archive(data: Snapshot = sample(), categories: Set<Category> = Category.full): File =
        temp.newFile().also { file ->
            file.outputStream().buffered().use { ArchiveWriter(it, categories, Compression.BALANCED, {}, {}).write(data, "test") }
        }

    private fun withCover(data: Snapshot, bytes: ByteArray): Snapshot {
        val book = data.rows.books.first()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        val file = temp.newFile().apply { writeBytes(bytes) }
        val part = Part(digest, "jpg", bytes.size.toLong(), book.assetSha256)
        return data.copy(pins = data.pins + (part.filename to file), covers = mapOf(book.bookId to part))
    }

    private fun File.source() = BackupInput {
        object : FilterInputStream(inputStream()) {
            override fun markSupported() = false
            override fun reset(): Unit = error("seek")
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 13))
        }
    }

    private inner class Store : RestoreStore {
        private val root = temp.newFolder()
        override val books = File(root, "books")
        override val gate = Mutex()
        var fault = ""
        var available = Long.MAX_VALUE
        var rows = BackupRows()
        var prefs = mutableMapOf("reader_scroll" to JsonPrimitive(false), "private" to JsonPrimitive("local"))
        var concurrent: (() -> Unit)? = null
        fun fail(point: String) {
            if (fault == point) { fault = ""; throw IOException(point) }
        }
        override val journal = RestoreJournal(File(root, "journal")) {
            when {
                File(it, "applied").exists() -> if (File(it, "commit").exists()) fail("applied") else fail("cleanup")
                File(it, "commit").exists() -> fail("decision")
                File(it, "index").exists() -> fail("prepared")
            }
        }
        override fun finishWrites() = fail("checkpoint")
        override fun free() = available
        override fun sync(directory: File) { if (directory == books) fail("published") }
        override fun stamp(file: File): Any? = file.takeIf { it.exists() }?.length()
        override suspend fun snapshot(categories: Set<Category>) = rows
        override suspend fun validate(backup: VerifiedBackup, check: () -> Unit) { fail("validated") }
        override suspend fun exclusive(action: suspend () -> Unit) { concurrent?.invoke(); action() }
        override suspend fun preferences(changes: PreferenceChanges) {
            for ((key, value) in changes.store) {
                if (value == null) prefs.remove(key) else prefs[key] = value.jsonPrimitive
            }
            fail("preferences")
        }
        override suspend fun transaction(plan: RestorePlan, categories: Set<Category>, decide: (BackupRows) -> Unit) {
            check(rows == plan.before)
            fail("transaction")
            val c = plan.changes
            val next = BackupRows(
                (rows.books + c.books).associateBy { it.bookId }.values.toList(),
                (rows.assets + c.assets).associateBy { it.sha256 }.values.toList(),
                (rows.states + c.states).associateBy { it.bookId }.values.toList(),
                if (Category.PROGRESS in categories || Category.HISTORY in categories)
                    rows.unresolved.filterNot { it.previous.bookId in plan.scope } + c.unresolved else rows.unresolved,
                (rows.external.filterNot { Category.HISTORY in plan.replace && it.uri.startsWith("kana-detached:") } +
                    c.external).distinctBy { it.uri },
                rows.bookmarks.filterNot { Category.BOOKMARKS in plan.replace && it.bookId in plan.scope } + c.bookmarks,
                rows.highlights.filterNot { Category.HIGHLIGHTS in plan.replace && it.bookId in plan.scope } + c.highlights,
            )
            decide(next)
            fail("sqlite")
            rows = next
            fail("committed")
        }

        suspend fun apply(file: File, options: RestoreOptions = full): RestoreResult.Success {
            val result = RestoreOperation(this).restore(file.source(), options)
            if (result is RestoreResult.Failure) throw result.cause
            return result as RestoreResult.Success
        }
    }

    @Test fun onboardingRestoreMarkerRequiresAppliedData() = runBlocking {
        val file = archive()
        for (options in listOf(full, RestoreOptions(setOf(Category.PROGRESS)))) {
            val store = Store()
            var applied = 0
            val operation = RestoreOperation(store, onApplied = { applied++ })
            operation.inspect(file.source(), options.categories)
            assertEquals(0, applied)
            assertTrue(operation.restore(file.source(), options) is RestoreResult.Success)
            assertEquals(1, applied)
        }
        val store = Store().apply { fault = "preferences" }
        var applied = 0
        val operation = RestoreOperation(store, onApplied = { applied++ })
        assertTrue(operation.restore(file.source(), full) is RestoreResult.Failure)
        assertEquals(0, applied)
        assertEquals(Recovery.COMPLETED, operation.recover())
        assertEquals(1, applied)
    }

    @Test fun restorePublishesValidCoverAndIgnoresInvalidCover() = runBlocking {
        val book = sample().rows.books.first()
        val cover = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 1, 2, 0xff.toByte(), 0xd9.toByte())
        val store = Store()
        store.apply(archive(withCover(sample(), cover)))
        assertArrayEquals(cover, store.coverFile(book.assetSha256).readBytes())

        val invalid = byteArrayOf(1, 2, 3, 4, 5, 6)
        val invalidStore = Store()
        invalidStore.apply(archive(withCover(sample(), invalid)))
        assertFalse(invalidStore.coverFile(book.assetSha256).exists())
    }

    @Test fun queuedAndFreshMutationsStayClosedUntilRecoveryCompletes() = runBlocking {
        val file = archive()
        for (point in listOf("published", "sqlite", "committed", "applied", "preferences")) {
            val store = Store().apply { fault = point }
            val gate = store.journal.mutations
            var writes = 0
            lateinit var queued: Deferred<Throwable?>
            val result = RestoreOperation(store).restore(file.source(), full) {
                if (it.stage == RestoreStage.PUBLISHING) {
                    queued = async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching { gate.mutate { writes++ } }.exceptionOrNull()
                    }
                    gate.pdfEdit { writes++ }
                }
            }
            assertEquals(point, Recovery.REQUIRED, (result as RestoreResult.Failure).recovery)
            assertTrue(withTimeout(3000) { queued.await() } is CancellationException)
            assertTrue(runCatching { gate.mutate { writes++ } }.exceptionOrNull() is CancellationException)
            gate.pdfEdit { writes++ }
            val restarted = MutationGate { store.journal.committed }
            assertTrue(runCatching { restarted.mutate { writes++ } }.exceptionOrNull() is CancellationException)
            assertEquals(0, writes)
            assertTrue(store.journal.committed)
            assertEquals(Recovery.COMPLETED, RestoreOperation(store).recover())
            assertEquals(Recovery.NONE, RestoreOperation(store).recover())
            gate.mutate { writes++ }
            gate.pdfEdit { writes++ }
            assertEquals(2, writes)
        }
    }

    @Test fun appliedJournalStillRejectsUnexpectedRevisionAndProtectsPreferences() = runBlocking {
        val store = Store().apply { fault = "preferences" }
        val file = archive()
        val result = RestoreOperation(store).restore(file.source(), full)
        assertEquals(Recovery.REQUIRED, (result as RestoreResult.Failure).recovery)
        assertTrue(store.journal.applied)
        val applied = store.rows
        store.rows = applied.copy(highlights = emptyList())
        assertTrue(runCatching { RestoreOperation(store).recover() }.isFailure)
        val raw = object : androidx.datastore.core.DataStore<Int> {
            override val data = kotlinx.coroutines.flow.MutableStateFlow(5)
            override suspend fun updateData(transform: suspend (Int) -> Int): Int =
                transform(data.value).also { data.value = it }
        }
        val settings = store.journal.mutations.protect(raw)
        assertTrue(runCatching { settings.updateData { it + 1 } }.exceptionOrNull() is CancellationException)
        assertEquals(5, raw.data.value)
        assertTrue(store.journal.committed)
        store.rows = applied
        assertEquals(Recovery.COMPLETED, RestoreOperation(store).recover())
        assertEquals(6, settings.updateData { it + 1 })
    }

    @Test fun decisionDrainsEarlierWriterAndRechecksQueuedPermission() = runBlocking {
        var pending = false
        val gate = MutationGate { pending }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val old = launch { gate.mutate { entered.complete(Unit); release.await() } }
        entered.await()
        val decision = launch(start = CoroutineStart.UNDISPATCHED) { gate.decision { pending = true } }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { gate.mutate { fail("Queued writer bypassed recovery") } }.exceptionOrNull()
        }
        assertFalse(pending)
        release.complete(Unit)
        withTimeout(3000) { old.join(); decision.join(); assertTrue(waiting.await() is CancellationException) }
    }

    @Test fun writerReaderExactLimitsAndFinalByteCleanup() = runBlocking {
        val originalData = sample()
        val external = originalData.rows.external.single()
        val bound = external.copy(uri = "kana-linked:${"external bytes".fingerprint()}:${external.uri}")
        val sample = originalData.copy(rows = originalData.rows.copy(external = listOf(bound)),
            openExternal = { "external bytes".byteInputStream() })
        val original = archive(sample)
        val payloads = ZipFile(original).use { zip ->
            zip.entries().asSequence().associate { entry -> entry.name to zip.getInputStream(entry).use { it.readBytes() } }
        }
        val manifest = payloads.getValue("manifest.json")
        assertTrue(manifest.decodeToString().contains("externalPdfSha256"))
        val lines = payloads.filterKeys { it.endsWith(".ndjson") }.values.flatMap {
            it.decodeToString().lines().dropLast(1)
        }
        val metadata = payloads.filterKeys { !it.startsWith("objects/") }.values.sumOf { it.size.toLong() }
        val expanded = payloads.values.sumOf { it.size.toLong() }
        val longest = lines.maxOf { it.toByteArray().size }
        val shapes = listOf<(Int) -> ReadLimits>(
            { ReadLimits(compressed = original.length() + it) },
            { ReadLimits(expanded = expanded + it) },
            { ReadLimits(metadata = metadata + it) },
            { ReadLimits(manifest = manifest.size + it) },
            { ReadLimits(entries = payloads.size + it) },
            { ReadLimits(records = lines.size + it) },
            { ReadLimits(line = longest + it) },
            { ReadLimits(depth = 4 + it) },
        )
        for (shape in shapes) for (delta in -1..1) {
            val limits = shape(delta)
            val target = temp.newFile()
            val dest = object : BackupDestination {
                override fun open() = target.outputStream()
                override fun remove() = target.delete()
            }
            val result = BackupOperation({ _, _, emit -> emit(sample) }, "test", limits).run(dest)
            if (delta < 0) {
                assertTrue("$limits $result", result is BackupResult.Failure && result.cause is BackupLimitExceeded &&
                    result.destinationRemoved)
                assertFalse(target.exists())
                assertNull(result.completionTime { error("Must not stamp failed backup") })
                assertTrue(runCatching { RestoreOperation(Store(), limits).inspect(original.source()) }.isFailure)
            } else {
                assertTrue("$limits $result", result is BackupResult.Success)
                assertEquals(42L, result.completionTime { 42L })
                assertTrue(RestoreOperation(Store(), limits).inspect(target.source()).verified)
            }
        }
        assertTrue(exportIssue(false, false, true).detail.contains("fewer categories"))
        assertTrue(exportIssue(false, false, true).detail.contains("partial"))
        assertNull(BackupResult.Cancelled(true).completionTime())
    }

    @Test fun oversizedMetadataFailsBeforePublicationReadsEvenWhenCleanupIsRefused() = runBlocking {
        val rows = sample().copy(openPublication = { error("Publication opened before preflight") })
        val output = ByteArrayOutputStream()
        var removals = 0
        val target = object : BackupDestination {
            override fun open() = output
            override fun remove(): Boolean { removals++; return false }
        }
        val result = BackupOperation({ _, _, emit -> emit(rows) }, "test", ReadLimits(line = 8)).run(target)
        assertTrue(result is BackupResult.Failure && result.cause is BackupLimitExceeded && !result.destinationRemoved)
        assertEquals(1, removals)
        assertEquals(0, output.size())
        assertNull(result.completionTime())
    }

    @Test fun streamingJsonBudgetTracksEscapesAndTokenBoundaries() {
        val text = record("key" to "[]{},:").toString()
        for (limit in 1..3) {
            val limits = ReadLimits(tokens = limit)
            val result = runCatching {
                val budget = JsonBudget(limits)
                text.forEach { budget.accept(it.toString()) }
                budget.finish()
            }
            assertEquals(limit >= 2, result.isSuccess)
            assertEquals(result.isSuccess, runCatching { strictJson(text, limits = limits) }.isSuccess)
        }
    }

    @Test fun largeCompressibleObjectsAvoidInflaterPrefixLimits() = runBlocking {
        val bytes = "x".repeat(65536)
        val digest = bytes.fingerprint()
        val asset = ImportedFile(digest, "pdf", bytes.length.toLong(), "PRESENT")
        val data = Snapshot(BackupRows(listOf(sample().rows.books.first().copy(assetSha256 = digest)),
            listOf(asset)), mapOf("$digest.pdf" to temp.newFile().apply { writeText(bytes) }))
        for (delta in -1..1) {
            val limits = ReadLimits(ratioThreshold = bytes.length.toLong() + delta)
            val target = temp.newFile()
            target.outputStream().use {
                ArchiveWriter(it, Category.full, Compression.MAXIMUM, {}, {}, limits).write(data, "test")
            }
            ZipFile(target).use {
                assertEquals(if (delta < 0) 0 else 8, it.getEntry("objects/$digest").method)
            }
            assertTrue(RestoreOperation(Store(), limits).inspect(target.source()).verified)
        }
    }

    @Test fun reviewedReplacementRejectsInterveningEdits() = runBlocking {
        val file = archive()
        val store = Store()
        store.apply(file)
        val selection = com.artemis.ebookreader.app.Selection(setOf(Category.BOOKMARKS), replace = true)
        val preview = RestoreOperation(store).inspect(file.source(), selection.categories, replace = true)
        assertTrue(preview.verified)
        assertTrue(preview.targets.isNotEmpty())
        assertNotNull(preview.revision)
        store.rows = store.rows.copy(bookmarks = emptyList())
        val result = RestoreOperation(store).restore(file.source(), selection.options(preview))
        assertTrue(result is RestoreResult.Failure)
        assertTrue(store.rows.bookmarks.isEmpty())
    }

    @Test fun nonSeekableRoundTripAndRepeat() = runBlocking {
        val file = archive()
        val store = Store()
        val preview = RestoreOperation(store).inspect(file.source())
        assertEquals(6, preview.newBooks)
        assertEquals(1, preview.externalReferences)
        assertEquals(file.length(), preview.archiveBytes)
        assertEquals(0, store.rows.books.size)
        val result = store.apply(file)
        assertEquals(123L, result.preview.createdAt)
        val first = store.rows
        assertEquals(formats.toSet(), first.assets.map { it.format }.toSet())
        assertEquals(4, first.assets.count { it.converterVersion == 2 })
        assertEquals(10, store.books.list()!!.size)
        assertTrue(first.external.single().uri.startsWith("kana-detached:"))
        assertFalse(first.external.single().ownsReadGrant)
        assertEquals("opaque", first.unresolved.single().previous.locator)
        assertEquals(6, store.apply(file).preview.existingBooks)
        assertEquals(first, store.rows)
    }

    @Test fun externalPdfIdentitySurvivesRestoreReplayAndRepeat() = runBlocking {
        val original = sample()
        val pdf = original.rows.external.single().copy(uri = "kana-linked:${"pdf bytes".fingerprint()}:content://secret",
            checkpoint = "pdf:2:0:0.50:0.60:1.2:1")
        val data = original.copy(rows = BackupRows(external = listOf(pdf)),
            openExternal = { "pdf bytes".byteInputStream() })
        val options = RestoreOptions(setOf(Category.HISTORY))
        val file = archive(data, options.categories)
        val store = Store()
        store.fault = "sqlite"
        val failure = RestoreOperation(store).restore(file.source(), options) as RestoreResult.Failure
        assertEquals(Recovery.REQUIRED, failure.recovery)
        assertEquals(Recovery.COMPLETED, RestoreOperation(store).recover())
        val saved = store.rows.external.single()
        assertEquals("pdf bytes".fingerprint(), saved.contentIdentity)
        assertEquals(pdf.copy(uri = saved.uri, ownsReadGrant = false), saved)
        assertFalse(saved.uri.contains("content:"))
        store.apply(file, options)
        assertEquals(listOf(saved), store.rows.external)
        val again = archive(Snapshot(store.rows, emptyMap()), options.categories)
        val next = Store()
        next.apply(again, options)
        assertEquals(listOf(saved), next.rows.external)
        val linked = saved.copy(uri = "kana-linked:${saved.contentIdentity}:content://local")
        next.rows = next.rows.copy(external = listOf(linked))
        next.apply(file, options)
        assertEquals(listOf(linked), next.rows.external)
    }

    @Test fun replacementBeforeBackupCannotRelinkOldPositionToNewBytes() = runBlocking {
        val original = sample().rows.external.single()
        val digest = "pdf A".fingerprint()
        val bound = original.copy(uri = externalReadingKey(original.uri, digest))
        val options = RestoreOptions(setOf(Category.HISTORY))
        val file = archive(Snapshot(BackupRows(external = listOf(bound)), emptyMap(),
            openExternal = { "pdf B".byteInputStream() }), options.categories)
        val store = Store()
        store.apply(file, options)
        val restored = store.rows.external.single()
        assertEquals(original.checkpoint, restored.checkpoint)
        assertNull(restored.localDocument)
        assertFalse(restored.ownsReadGrant)
        assertTrue(restored.matchesDocument({ "pdf A".byteInputStream() }) {})
        assertFalse(restored.matchesDocument({ "pdf B".byteInputStream() }) {})
    }

    @Test fun legacyExternalHistoryRemainsDetachedAndReadable() = runBlocking {
        val store = Store()
        val options = RestoreOptions(setOf(Category.HISTORY))
        val file = archive(sample(), options.categories)
        store.apply(file, options)
        store.apply(file, options)
        val saved = store.rows.external.single()
        assertNull(saved.contentIdentity)
        assertEquals("pdf:1:0:0:0:1", saved.checkpoint)
        assertFalse(saved.ownsReadGrant)
    }

    @Test fun pendingRowsRelinkBySource() = runBlocking {
        val data = sample()
        val store = Store()
        store.apply(archive(data, Category.readingOnly), RestoreOptions(Category.readingOnly))
        val pending = store.rows
        assertEquals(2, pending.books.size)
        assertTrue(pending.assets.all { it.state == "MISSING" })
        assertFalse(store.books.exists())
        val id = pending.highlights.single().bookId
        store.apply(archive(data), RestoreOptions(setOf(Category.FILES)))
        assertEquals(id, store.rows.highlights.single().bookId)
        assertEquals(6, store.rows.books.size)
        assertTrue(store.rows.assets.all { it.state == "PRESENT" })
        assertEquals(pending.states, store.rows.states)
    }

    @Test fun originalAndPublicationRepair() = runBlocking {
        val data = sample()
        val store = Store()
        val pins = data.pins - (data.rows.assets[2].sourceSha256 + ".fb2") - (data.rows.assets[3].sha256 + ".epub")
        val preview = store.apply(archive(data.copy(pins = pins))).preview
        assertEquals(1, preview.missingOriginals)
        assertEquals(1, preview.missingPublications)
        assertEquals(8, store.books.list()!!.size)
        store.apply(archive(data))
        assertEquals(10, store.books.list()!!.size)
        assertTrue(store.rows.assets.all { it.state == "PRESENT" && it.originalAvailable })
    }

    @Test fun incompatiblePublicationIsRetainedAndPositionArchived() = runBlocking {
        val store = Store()
        val file = archive()
        store.apply(file)
        val prior = store.rows.assets.single { it.format == "fb2" }
        val other = "different".fingerprint()
        store.rows = store.rows.copy(
            assets = store.rows.assets.map { if (it == prior) it.copy(sha256 = other, converterVersion = 1) else it },
            books = store.rows.books.map { if (it.assetSha256 == prior.sha256) it.copy(assetSha256 = other) else it })
        store.apply(file, RestoreOptions(setOf(Category.PROGRESS)))
        assertTrue(store.rows.unresolved.any { it.digest == prior.sha256 })
        assertTrue(store.rows.assets.any { it.sha256 == other })
        store.apply(file, RestoreOptions(setOf(Category.PROGRESS)))
        assertEquals(2, store.rows.unresolved.size)
    }

    @Test fun mergeTimestampsAndConflictingAnnotations() = runBlocking {
        val store = Store()
        val file = archive()
        store.apply(file)
        val local = store.rows
        for (time in listOf(101L, 100L, 99L)) {
            store.rows = local.copy(states = local.states.map { it.copy(positionUpdatedAt = time, progression = 0.7) },
                highlights = listOf(local.highlights.single().copy(note = "different", colorKey = "blue")))
            store.apply(file)
            assertEquals(if (time < 100) 0.2 else 0.7, store.rows.states.first().progression!!, 0.0)
            assertEquals(setOf("note", "different"), store.rows.highlights.map { it.note }.toSet())
            store.apply(file)
            assertEquals(2, store.rows.highlights.size)
        }
    }

    @Test fun replacementRequiresConfirmationAndIsScoped() = runBlocking {
        val store = Store()
        val data = sample()
        val file = archive(data)
        store.apply(file)
        val prior = store.rows
        val empty = archive(data.copy(rows = data.rows.copy(bookmarks = emptyList(), states = emptyList())))
        val request = RestoreOptions(setOf(Category.BOOKMARKS), replace = true)
        assertTrue(RestoreOperation(store).restore(empty.source(), request) is RestoreResult.Failure)
        val hash = RestoreOperation(store).inspect(empty.source()).manifestHash
        store.apply(empty, request.copy(confirmedManifest = hash))
        assertEquals(prior.copy(bookmarks = emptyList()), store.rows)
        store.apply(empty, RestoreOptions(setOf(Category.HISTORY), true, hash))
        assertTrue(store.rows.states.all { it.lastReadAt == null })
        assertEquals(prior.states.map { it.progression }, store.rows.states.map { it.progression })
        assertEquals(prior.highlights, store.rows.highlights)
    }

    @Test fun preferencesSelectionAndOptIns() = runBlocking {
        val store = Store()
        val file = archive()
        store.apply(file, RestoreOptions(setOf(Category.SETTINGS)))
        assertEquals(JsonPrimitive(false), store.prefs["reader_scroll"])
        assertFalse("automatic_update_checks" in store.prefs)
        assertEquals(JsonPrimitive(4), store.prefs["library_grid_columns"])
        store.apply(file, RestoreOptions(setOf(Category.READER), preferenceKeys = setOf("reader_scroll")))
        assertEquals(JsonPrimitive(true), store.prefs["reader_scroll"])
        assertEquals(JsonPrimitive("local"), store.prefs["private"])
        assertTrue(store.rows.books.isEmpty())
        val partial = archive(categories = setOf(Category.READER))
        assertTrue(RestoreOperation(store).restore(partial.source(), full) is RestoreResult.Failure)
    }

    @Test fun retirementSyncFailureFencesUntilDurableRetry() = runBlocking {
        val store = Store().apply { fault = "cleanup" }
        val failure = RestoreOperation(store).restore(archive().source(), full) as RestoreResult.Failure
        assertEquals(Recovery.REQUIRED, failure.recovery)
        val gate = store.journal.mutations
        assertTrue(store.journal.retirementPending)
        assertTrue(gate.blocked)
        assertTrue(runCatching { gate.checkWritable() }.exceptionOrNull() is CancellationException)
        assertTrue(File(store.journal.root, "index").exists())
        store.fault = "cleanup"
        assertTrue(runCatching { RestoreOperation(store).recover() }.isFailure)
        assertTrue(gate.blocked)
        assertEquals(Recovery.COMPLETED, RestoreOperation(store).recover())
        gate.checkWritable()
        assertEquals(Recovery.NONE, RestoreOperation(store).recover())
        assertEquals(6, store.rows.books.size)
    }

    @Test fun restoreRequiresDurableSqliteAndRetriesIncompleteCheckpoint() = runBlocking {
        for (mode in listOf(RestoreSqlMode("wal", 1), RestoreSqlMode("wal", 2), RestoreSqlMode("truncate", 2)))
            mode.requireSupported()
        for (mode in listOf(RestoreSqlMode("wal", 0), RestoreSqlMode("truncate", 1), RestoreSqlMode("memory", 2)))
            assertTrue(runCatching { mode.requireSupported() }.isFailure)
        requireCompleteCheckpoint(0, 7, 7)
        assertTrue(runCatching { requireCompleteCheckpoint(1, 7, 7) }.isFailure)
        assertTrue(runCatching { requireCompleteCheckpoint(0, 7, 6) }.isFailure)
        assertTrue(runCatching { requireCompleteCheckpoint(0, -1, -1) }.isFailure)
        val store = Store().apply { fault = "checkpoint" }
        val failure = RestoreOperation(store).restore(archive().source(), full) as RestoreResult.Failure
        assertEquals(Recovery.REQUIRED, failure.recovery)
        assertTrue(store.journal.committed && !store.journal.applied)
        val committed = store.rows
        store.fault = "checkpoint"
        assertTrue(runCatching { RestoreOperation(store).recover() }.isFailure)
        assertFalse(store.journal.applied)
        assertEquals(Recovery.COMPLETED, RestoreOperation(store).recover())
        assertEquals(committed, store.rows)
    }

    @Test fun replaySyncsEvenAfterEveryRenameSucceeded() = runBlocking {
        val store = Store().apply { fault = "published" }
        val failure = RestoreOperation(store).restore(archive().source(), full) as RestoreResult.Failure
        assertEquals(Recovery.REQUIRED, failure.recovery)
        assertEquals(10, store.books.list()!!.size)
        store.fault = "published"
        assertTrue(runCatching { RestoreOperation(store).recover() }.exceptionOrNull() is IOException)
        assertTrue(store.rows.books.isEmpty())
        assertTrue(store.journal.committed)
        assertEquals(Recovery.COMPLETED, RestoreOperation(store).recover())
        assertEquals(6, store.rows.books.size)
    }

    @Test fun historicalOriginalLengthIsRecoveredFromVerifiedBytes() = runBlocking {
        val store = Store()
        val file = archive()
        store.apply(file)
        val old = store.rows.assets.first { it.format == "fb2" }
        assertTrue(File(store.books, "${old.sourceSha256}.fb2").delete())
        store.rows = store.rows.copy(assets = store.rows.assets.map {
            if (it == old) it.copy(sourceBytes = null, originalAvailable = false) else it
        })
        store.apply(file)
        assertEquals(old, store.rows.assets.first { it.format == "fb2" })
        store.rows = store.rows.copy(assets = store.rows.assets.map {
            if (it == old) it.copy(sourceBytes = null) else it
        })
        val missing = sample().let { it.copy(pins = it.pins.filterKeys { name -> !name.endsWith(".fb2") }) }
        store.apply(archive(missing))
        assertEquals(old, store.rows.assets.first { it.format == "fb2" })
    }

    @Test fun semanticErrorClosesRecordInputImmediately() {
        val root = temp.newFolder()
        val directory = archive().inputStream().use { stream ->
            ArchiveInput(stream, ReadLimits()) {}.read { File(root, it.substringAfterLast('/')).outputStream() }
        }
        var closed = false
        val reader = RecordReader(root, ReadLimits(), openRecordStream = { file ->
            assertEquals("catalog.ndjson", file.name)
            object : ByteArrayInputStream("{}\n".toByteArray()) {
                override fun close() { closed = true; super.close() }
            }
        }) {}
        assertTrue(runCatching { reader.decode(directory) }.isFailure)
        assertTrue(closed)
    }

    @Test fun malformedArchivePageIsPreservedSeparatelyAndRejectedForExternalHistory() = runBlocking {
        val data = sample()
        val invalid = "pdf:2:1:0:0:1:bad"
        val store = Store()
        store.apply(archive(data.copy(rows = data.rows.copy(states = listOf(data.rows.states.first().copy(locator = invalid))))))
        assertTrue(store.rows.unresolved.any { it.previous.locator == invalid })
        assertTrue(store.rows.states.none { it.locator == invalid })
        val external = data.rows.external.single().copy(checkpoint = invalid)
        // Build an otherwise valid legacy input without relying on the current writer accepting it.
        val file = temp.newFile()
        file.outputStream().use { output ->
            val zip = StreamingZip(output) {}
            val row = Snapshot(BackupRows(external = listOf(external)), emptyMap()).records(Category.HISTORY).single()
            val entry = zip.entry("data/history.ndjson", 6) { it.write("$row\n".toByteArray()) }
            val index = record("path" to entry.path, "size" to entry.size, "sha256" to entry.sha256, "method" to entry.method)
            val raw = """{"formatVersion":1,"minimumReaderVersion":1,"kanaVersion":"test","createdAt":1,"categories":["history"],"required":["zip64","sha256","records-v1"],"books":[],"entries":[$index]}"""
            val hash = zip.entry("manifest.json", 6) { it.write(raw.toByteArray()) }.sha256
            zip.entry("complete.sha256", 6) { it.write("$hash\n".toByteArray()) }
            zip.finish()
        }
        assertTrue(runCatching { RestoreOperation(store).inspect(file.source()) }.isFailure)
    }

    @Test fun malformedExternalHistoryFailsBeforeWritingAndNeverStampsSuccess() = runBlocking {
        val data = sample()
        val valid = data.rows.external.single()
        for (bad in listOf(valid.copy(checkpoint = "pdf:2:1:0:0:1:bad"), valid.copy(pageCount = 0))) {
            val snapshot = data.copy(rows = data.rows.copy(external = listOf(bad)))
            val bytes = ByteArrayOutputStream()
            var removals = 0
            val dest = object : BackupDestination {
                override fun open() = bytes
                override fun remove(): Boolean { removals++; return false }
            }
            val failure = BackupOperation({ _, _, emit -> emit(snapshot) }, "test").run(dest) as BackupResult.Failure
            assertTrue(failure.cause is InvalidExternalCheckpoint)
            assertFalse(failure.destinationRemoved)
            assertEquals(1, removals)
            assertEquals(0, bytes.size())
            assertNull(failure.completionTime { error("Failed export must not advance time") })
            val message = exportIssue(false, false, invalidCheckpoint = true).detail
            assertTrue("Reading history" in message && "partial" in message)
            val other = archive(snapshot, setOf(Category.PROGRESS))
            assertTrue(RestoreOperation(Store()).inspect(other.source()).verified)
        }
    }

    @Test fun archivePdfRequiresValidCurrentPageWhileLocalLegacyStillDecodes() {
        assertEquals(1, decodeArchivePdfPosition("pdf:1:1:0:0:1")?.currentPageIndex)
        assertEquals(2, decodeArchivePdfPosition("pdf:2:1:0:0:1:2")?.currentPageIndex)
        for (suffix in listOf("bad", "-1", "", "2147483648")) {
            val text = "pdf:2:1:0:0:1:$suffix"
            assertNull(decodeArchivePdfPosition(text))
            assertEquals(1, decodePdfPosition(text)?.currentPageIndex)
        }
    }

    @Test fun injectorRequiresExplicitOneShotArm() {
        val injector = ProcessDeathInjector
        val point = ProcessDeathInjector.Point.BEFORE_DECISION
        var count = 0
        try {
            if (!com.artemis.ebookreader.BuildConfig.DEBUG) {
                assertTrue(runCatching { injector.arm(point) { count++ } }.isFailure)
                injector.hit(point)
                assertEquals(0, count)
                return
            }
            injector.arm(point) { count++ }
            assertTrue(runCatching { injector.arm(point) {} }.isFailure)
            injector.hit(ProcessDeathInjector.Point.AFTER_DECISION)
            assertEquals(0, count)
            repeat(2) { injector.hit(point) }
            injector.arm(point) { count++ }
            injector.reset()
            injector.hit(point)
            assertEquals(1, count)
        } finally { injector.reset() }
    }

    @Test fun annotatedMetadataInspectCommitAndReplay() = runBlocking {
        val data = sample()
        val highlights = List(1000) { i ->
            data.rows.highlights.single().copy(highlightId = "id$i", rangeKey = "unresolved:$i", note = "n".repeat(4096))
        }
        val categories = setOf(Category.HIGHLIGHTS)
        val file = archive(data.copy(rows = data.rows.copy(highlights = highlights)), categories)
        val store = Store()
        val runtime = Runtime.getRuntime()
        fun used() = runtime.totalMemory() - runtime.freeMemory()
        suspend fun <T> sampleHeap(stage: String, work: suspend () -> T): T = coroutineScope {
            val baseline = used()
            var peak = baseline
            val sampler = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                while (isActive) {
                    peak = maxOf(peak, used())
                    delay(5)
                }
            }
            try { work() } finally {
                sampler.cancelAndJoin()
                println("Restore heap JVM $stage baseline=$baseline highWater=${maxOf(peak, used())}")
            }
        }
        val preview = sampleHeap("inspect") { RestoreOperation(store).inspect(file.source()) }
        assertEquals(1000, preview.highlights)
        println("Restore heap JVM expanded=${preview.extractedBytes}")
        store.fault = "checkpoint"
        val failure = sampleHeap("commit") {
            RestoreOperation(store).restore(file.source(), RestoreOptions(categories))
        } as RestoreResult.Failure
        assertEquals(Recovery.REQUIRED, failure.recovery)
        assertEquals(Recovery.COMPLETED, sampleHeap("replay") { RestoreOperation(store).recover() })
        assertEquals(1000, store.rows.highlights.size)
    }

    @Test fun restoreInvalidatesOnlyChangedSessionsIncludingLateObservers() = runBlocking {
        val gate = Mutex()
        val sessions = ReadingGenerations(gate)
        val epub = async(start = CoroutineStart.UNDISPATCHED) { sessions.awaitChange("epub", null) }
        val other = async(start = CoroutineStart.UNDISPATCHED) { sessions.awaitChange("other", null) }
        sessions["pdf"] = 42
        gate.lock()
        try {
            sessions.restored(listOf(ReadingState("epub", 1), ReadingState("pdf", 1)))
        } finally { gate.unlock() }
        withTimeout(3000) {
            epub.await()
            sessions.awaitChange("pdf", 42)
        }
        assertFalse(other.isCompleted)
        other.cancelAndJoin()
        val reopened = async(start = CoroutineStart.UNDISPATCHED) {
            sessions.awaitChange("epub", sessions["epub"])
        }
        assertFalse(reopened.isCompleted)
        reopened.cancelAndJoin()
    }

    @Test fun oldJournalReplaysWithItsOriginalRevisionFormat() = runBlocking {
        val store = Store().apply { fault = "checkpoint" }
        val failure = RestoreOperation(store).restore(archive().source(), full) as RestoreResult.Failure
        assertEquals(Recovery.REQUIRED, failure.recovery)
        val index = File(store.journal.root, "index")
        index.writeText(index.readText().replace("\"revisionVersion\":2,", ""))
        assertTrue(store.journal.legacyRevision())
        // Construct the old fixture directly. Windows renameTo cannot replace an existing decision.
        File(store.journal.root, "commit").writeText(
            listOf(BackupRows().revision(true), store.rows.revision(true), index.readText().fingerprint()).joinToString("\n")
        )
        assertEquals(Recovery.COMPLETED, RestoreOperation(store).recover())
        assertEquals(Recovery.NONE, RestoreOperation(store).recover())
    }

    @Test fun revisionIncludesPositionHistoryPairsButIgnoresGeneratedIds() {
        val a = UnresolvedPosition(1, "old".fingerprint(), ReadingState("b", 100, 1))
        val b = a.copy(id = 2, previous = ReadingState("b", 200, 2))
        val rows = BackupRows(unresolved = listOf(a, b))
        assertEquals(rows.revision(), rows.copy(unresolved = listOf(b.copy(id = 8), a.copy(id = 9))).revision())
        val swapped = rows.copy(unresolved = listOf(a.copy(previous = a.previous.copy(lastReadAt = 200)),
            b.copy(previous = b.previous.copy(lastReadAt = 100))))
        assertEquals(rows.revision(true), swapped.revision(true))
        assertNotEquals(rows.revision(), swapped.revision())
    }

    @Test fun failureInjectionBeforeDecision() = runBlocking {
        val file = archive()
        for (fault in listOf("validated", "prepared", "transaction")) {
            val store = Store().apply { this.fault = fault }
            val result = RestoreOperation(store).restore(file.source(), full) as RestoreResult.Failure
            assertEquals(Recovery.NONE, result.recovery)
            assertEquals(BackupRows(), store.rows)
            assertFalse(store.journal.root.exists())
        }
    }

    @Test fun replayEveryCommitBoundaryTwice() = runBlocking {
        val file = archive()
        for (fault in listOf("decision", "published", "sqlite", "committed", "applied", "preferences")) {
            val store = Store().apply { this.fault = fault }
            val result = RestoreOperation(store).restore(file.source(), full) as RestoreResult.Failure
            assertEquals(fault, Recovery.REQUIRED, result.recovery)
            assertEquals(Recovery.COMPLETED, RestoreOperation(store).recover())
            val after = store.rows
            assertEquals(6, after.books.size)
            assertEquals(10, store.books.list()!!.size)
            assertEquals(Recovery.NONE, RestoreOperation(store).recover())
            assertEquals(after, store.rows)
        }
    }

    @Test fun cancellationAndStorageFailure() = runBlocking {
        val file = archive()
        val store = Store()
        val op = RestoreOperation(store)
        assertEquals(RestoreResult.Cancelled, op.restore(file.source(), full) {
            if (it.stage == RestoreStage.COMMITTING) op.cancel()
        })
        assertFalse(store.journal.root.exists())
        store.available = 1L
        assertTrue(RestoreOperation(store).restore(file.source(), full) is RestoreResult.Failure)
        assertEquals(BackupRows(), store.rows)
    }

    @Test fun concurrentChangeAborts() = runBlocking {
        val store = Store()
        store.concurrent = { store.rows = sample().rows }
        assertTrue(RestoreOperation(store).restore(archive().source(), full) is RestoreResult.Failure)
        assertEquals("pdf", store.rows.books.first().bookId)
        assertFalse(store.journal.root.exists())
    }

    @Test fun invalidStructureTraversalAndTruncation() = runBlocking {
        val original = archive().readBytes()
        val store = Store()
        val attacks = listOf(original.copyOf(original.size - 1), original + 0.toByte(),
            original.clone().apply { this[6] = 1 }, original.clone().apply { this[8] = 12 },
            original.clone().apply { "../".toByteArray().copyInto(this, 30) },
            original.clone().apply { this[size - 51] = -1 },
            original.clone().apply { this[125] = (this[125] + 1).toByte() })
        for (attack in attacks) {
            val result = RestoreOperation(store).restore(BackupInput { attack.inputStream() }, full)
            assertTrue(result is RestoreResult.Failure)
            assertEquals(BackupRows(), store.rows)
        }
    }

    @Test fun forgedManifestAndCompletion() = runBlocking {
        val file = archive()
        val store = Store()
        for (variant in 0..5) {
            val forged = temp.newFile()
            ZipFile(file).use { source ->
                forged.outputStream().use { output ->
                    val zip = StreamingZip(output) {}
                    var digest = ""
                    for (entry in source.entries().asSequence()) {
                        val bytes = source.getInputStream(entry).readBytes()
                        val payload = zip.entry(entry.name, 6) { out ->
                            when (entry.name) {
                                "manifest.json" -> {
                                    val text = bytes.decodeToString()
                                    out.write(when (variant) {
                                        0 -> text.replace("\"formatVersion\":1", "\"formatVersion\":9")
                                        1 -> text.replaceFirst("{", "{\"formatVersion\":1,")
                                        2 -> "{}"
                                        3 -> text.replace("\"included\"", "\"missing\"")
                                        else -> text
                                    }.toByteArray())
                                }
                                "complete.sha256" -> out.write(((if (variant == 4) "bad" else digest) + "\n").toByteArray())
                                else -> out.write(if (variant == 5 && entry.name.startsWith("objects/")) byteArrayOf(0) else bytes)
                            }
                        }
                        if (entry.name == "manifest.json") digest = payload.sha256
                    }
                    zip.finish()
                }
            }
            assertTrue(RestoreOperation(store).restore(forged.source(), full) is RestoreResult.Failure)
        }
    }

    @Test fun resetTokensAreNotWallClockTimesAndUnknownSettingsStayLocal() = runBlocking {
        val data = sample()
        val store = Store()
        store.apply(archive(data))
        val incoming = data.copy(rows = data.rows.copy(states = listOf(
            ReadingState("pdf", null, historyHiddenAt = Long.MAX_VALUE, progression = 0.0))),
            preferences = mapOf("library_grid_columns" to 92, "app_theme" to "unknown"))
        val result = store.apply(archive(incoming))
        assertEquals(7L, store.rows.states.first().lastReadAt)
        assertEquals(0.2, store.rows.states.first().progression!!, 0.0)
        assertEquals(JsonPrimitive(4), store.prefs["library_grid_columns"])
        assertTrue(result.preview.warnings.any { it.contains("preferences") })
    }

    @Test fun orphanCleanupAndPartialPublicationRecovery() = runBlocking {
        val store = Store()
        store.journal.start()
        File(store.journal.root, "orphan").writeText("incomplete")
        assertEquals(Recovery.DISCARDED, RestoreOperation(store).recover())
        val data = sample()
        store.fault = "decision"
        val result = RestoreOperation(store).restore(archive(data).source(), full)
        assertEquals(Recovery.REQUIRED, (result as RestoreResult.Failure).recovery)
        val first = data.rows.assets.first()
        assertTrue(File(store.journal.root, first.sha256).renameTo(File(store.books, first.sha256 + ".pdf")))
        assertEquals(Recovery.COMPLETED, RestoreOperation(store).recover())
        assertEquals(10, store.books.list()!!.size)
        assertEquals(Recovery.NONE, RestoreOperation(store).recover())
    }

    @Test fun conflictingEditsPreventDestructiveReplay() = runBlocking {
        val store = Store()
        val data = sample()
        val file = archive(data)
        store.apply(file)
        val changed = archive(data.copy(rows = data.rows.copy(highlights = emptyList())))
        val hash = RestoreOperation(store).inspect(changed.source()).manifestHash
        store.fault = "decision"
        val result = RestoreOperation(store).restore(changed.source(), RestoreOptions(setOf(Category.HIGHLIGHTS), true, hash))
        assertEquals(Recovery.REQUIRED, (result as RestoreResult.Failure).recovery)
        store.rows = store.rows.copy(highlights = listOf(store.rows.highlights.single().copy(note = "new local note")))
        assertTrue(runCatching { RestoreOperation(store).recover() }.isFailure)
        assertEquals("new local note", store.rows.highlights.single().note)
        assertTrue(runCatching { store.journal.mutations.mutate { error("unsafe") } }.exceptionOrNull() is CancellationException)
        assertTrue(File(store.journal.root, "index").isFile)
        assertTrue(store.journal.committed)
    }

    @Test fun cancelAfterDecisionFinishesAndPreliminaryIsUnverified() = runBlocking {
        val file = archive()
        val store = Store()
        var estimate: PreliminaryInspection? = null
        val verified = RestoreOperation(store).inspect(file.source(), preliminary = { estimate = it })
        assertFalse(estimate!!.verified)
        assertEquals(verified.archiveBytes, estimate.estimatedBytes)
        val op = RestoreOperation(store)
        val result = op.restore(file.source(), full) {
            if (it.stage == RestoreStage.PUBLISHING) {
                assertFalse(it.cancellable)
                op.cancel()
            }
        }
        assertTrue(result is RestoreResult.Success)
        assertFalse(store.journal.root.exists())
    }

    @Test fun duplicatePathsMalformedNdjsonAndUnreferencedObjects() = runBlocking {
        for (kind in listOf("duplicate", "malformed", "orphan", "unterminated", "unsupported", "extra")) {
            val file = temp.newFile()
            file.outputStream().use { output ->
                val zip = StreamingZip(output) {}
                val payloads = mutableListOf<Payload>()
                val path = "data/settings.ndjson"
                val body = when (kind) {
                    "malformed" -> "{invalid}\n"
                    "unterminated" -> "{}"
                    "unsupported" -> "{\"library_grid_columns\":false}\n"
                    else -> "{}\n"
                }
                payloads += zip.entry(path, 6) { it.write(body.toByteArray()) }
                if (kind == "duplicate") payloads += zip.entry(path, 6) {}
                if (kind == "orphan") payloads += zip.entry("objects/" + "orphan".fingerprint(), 6) {
                    it.write("orphan".toByteArray())
                }
                if (kind == "extra") payloads += zip.entry("data/history.ndjson", 6) {}
                val entries = payloads.joinToString(",") {
                    record("path" to it.path, "size" to it.size, "sha256" to it.sha256, "method" to it.method).toString()
                }
                val raw = """{"formatVersion":1,"minimumReaderVersion":1,"kanaVersion":"test","createdAt":1,"categories":["settings"],"required":["zip64","sha256","records-v1"],"books":[],"entries":[$entries]}"""
                val hash = zip.entry("manifest.json", 6) { it.write(raw.toByteArray()) }.sha256
                zip.entry("complete.sha256", 6) { it.write("$hash\n".toByteArray()) }
                zip.finish()
            }
            val result = RestoreOperation(Store()).restore(file.source(), RestoreOptions(setOf(Category.SETTINGS)))
            assertTrue(kind, result is RestoreResult.Failure)
        }
    }

    @Test fun zip64ReaderStreamsBeyondFourGiB() {
        val block = ByteArray(65536)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        repeat(65537) { digest.update(block) }
        val path = "objects/" + digest.digest().toHexString()
        val file = temp.newFile()
        file.outputStream().buffered().use { out ->
            val zip = StreamingZip(out) {}
            zip.entry(path, 1) { sink -> repeat(65537) { sink.write(block) } }
            val manifest = zip.entry("manifest.json", 6) { it.write("{}".toByteArray()) }
            zip.entry("complete.sha256", 6) { it.write((manifest.sha256 + "\n").toByteArray()) }
            zip.finish()
        }
        val discard = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) = Unit
        }
        val directory = file.inputStream().use { ArchiveInput(it, ReadLimits()) {}.read { discard } }
        assertEquals(4295032832L, directory.entries.getValue(path).size)
        assertEquals(file.length(), directory.bytes)
    }

    @Test fun streamingExpansionAndRecordLimits() = runBlocking {
        val file = archive()
        for (limit in listOf(ReadLimits(entries = 1), ReadLimits(line = 20), ReadLimits(records = 1),
            ReadLimits(metadata = 32), ReadLimits(expanded = 16), ReadLimits(manifest = 64))) {
            assertTrue(RestoreOperation(Store(), limit).restore(file.source(), full) is RestoreResult.Failure)
        }
        val bomb = ByteArrayOutputStream()
        val zip = StreamingZip(bomb) {}
        zip.entry("data/history.ndjson", 9) { sink -> repeat(100) { sink.write(ByteArray(65536)) } }
        zip.finish()
        val result = RestoreOperation(Store(), ReadLimits(expanded = 100000))
            .restore(BackupInput { bomb.toByteArray().inputStream() }, full)
        assertTrue((result as RestoreResult.Failure).cause.message!!.contains("streaming limits"))
    }
}
