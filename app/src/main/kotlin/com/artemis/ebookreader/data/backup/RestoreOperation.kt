package com.artemis.ebookreader.data.backup

import com.artemis.ebookreader.pdf.PdfCapability
import com.artemis.ebookreader.data.backup.ProcessDeathInjector
import com.artemis.ebookreader.data.library.BackupRows
import com.artemis.ebookreader.data.library.Book
import com.artemis.ebookreader.data.library.contentIdentity
import com.artemis.ebookreader.data.storage.copyAndHash
import java.io.File
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class RestoreStage { VALIDATING, STAGING, PLANNING, COMMITTING, PUBLISHING, PREFERENCES, CLEANUP, RECOVERING }
internal enum class Recovery { NONE, DISCARDED, COMPLETED, REQUIRED, CLEANUP_REQUIRED }

internal data class RestoreProgress(
    val stage: RestoreStage,
    val bytes: Long = 0,
    val records: Int = 0,
    val totalRecords: Int? = null,
    val cancellable: Boolean = true,
    val books: Int? = null,
)

internal data class PreliminaryInspection(val estimatedBytes: Long, val expandedBytes: Long,
    val entries: Int, val verified: Boolean = false)

internal data class RestorePreview(
    val createdAt: Long, val kanaVersion: String, val categories: Set<Category>, val manifestHash: String,
    val archiveBytes: Long, val extractedBytes: Long, val storageEstimate: Long, val books: Int,
    val existingBooks: Int, val newBooks: Int, val bookmarks: Int, val highlights: Int, val history: Int,
    val missingOriginals: Int, val missingPublications: Int, val externalReferences: Int,
    val conflicts: List<String>, val warnings: List<String>,
    val awaiting: Int = 0, val savedBookmarks: Int = 0, val savedHighlights: Int = 0,
    val targets: List<Book> = emptyList(), val choices: Set<String> = emptySet(),
    val revision: String? = null,
    val enabledChoices: Set<String> = emptySet(),
    val changedExisting: Int = 0,
    val conflictCounts: Map<String, Int> = emptyMap(),
    val formatVersion: Int = 1, val verified: Boolean = true,
    val originals: Int = 0, val positions: Int = 0, val hasReaderPreferences: Boolean = false, val hasAppPreferences: Boolean = false,
)

internal sealed interface RestoreResult {
    data class Success(val counts: RestoreCounts, val preview: RestorePreview, val recovery: Recovery,
        val cleanupPending: Boolean = false) : RestoreResult
    data class Failure(val cause: Exception, val recovery: Recovery) : RestoreResult
    data object Cancelled : RestoreResult
}

internal interface RestoreStore {
    val books: File
    val journal: RestoreJournal
    val gate: Mutex
    fun coverFile(publicationDigest: String): File = File(books.parentFile, "book-covers/$publicationDigest.jpg")
    fun free(): Long = journal.root.usableSpace
    fun sync(directory: File)
    fun stamp(file: File): Any?
    suspend fun snapshot(categories: Set<Category>): BackupRows
    suspend fun validate(backup: VerifiedBackup, check: () -> Unit)
    suspend fun exclusive(action: suspend () -> Unit)
    suspend fun transaction(plan: RestorePlan, categories: Set<Category>, decide: (BackupRows) -> Unit)
    fun finishWrites() = Unit
    suspend fun preferences(changes: PreferenceChanges)
}

internal class RestoreOperation(
    private val store: RestoreStore,
    private val limits: ReadLimits = ReadLimits(),
    private val onApplied: () -> Unit = {},
) {
    private val journal get() = store.journal
    private val cancelled = AtomicBoolean()
    fun cancel() = cancelled.set(true)
    private var status = RestoreProgress(RestoreStage.VALIDATING)
    private var observer: (RestoreProgress) -> Unit = {}
    private var job: Job? = null
    private fun checkActive() {
        job?.ensureActive()
        if (cancelled.get()) throw RequestedCancellation()
    }
    private class RequestedCancellation : Exception()
    private fun report(next: RestoreProgress) {
        status = next
        if (next.cancellable) {
            observer(next)
            checkActive()
        } else runCatching { observer(next) }
    }

    // Preliminary metadata is untrusted until the central directory, ZIP64 footer and EOF agree.
    suspend fun inspect(input: BackupInput, selection: Set<Category>? = null, replace: Boolean = false,
        preliminary: (PreliminaryInspection) -> Unit = {}, progress: (RestoreProgress) -> Unit = {}) =
        withContext(Dispatchers.IO) {
            store.gate.withLock {
                observer = progress
                job = coroutineContext.job
                recoverLocked()
                try {
                    val backup = read(input, false, preliminary)
                    val options = RestoreOptions(selection ?: backup.categories, replace)
                    val plan = plan(backup, options, false).first
                    preview(backup, plan, options)
                } finally {
                    if (!journal.committed) journal.clear()
                }
            }
        }

    suspend fun restore(input: BackupInput, options: RestoreOptions, progress: (RestoreProgress) -> Unit = {}): RestoreResult =
        withContext(Dispatchers.IO) {
            store.gate.withLock {
                observer = progress
                job = coroutineContext.job
                try {
                    val recovery = recoverLocked()
                    val request = options.copy(categories = options.categories.toSet(), preferenceKeys = options.preferenceKeys?.toSet())
                    val backup = read(input, Category.FILES in request.categories)
                    require(!request.replace || request.confirmedManifest == backup.manifestHash) {
                        "Inspect this archive and explicitly confirm replacement first"
                    }
                    if (request.confirmedManifest != null) require(request.confirmedManifest == backup.manifestHash)
                    val (plan, stamps) = plan(backup, request, true)
                    if (request.replace && request.reviewedRevision != null)
                        check(plan.before.revision() == request.reviewedRevision) { "Library changed since confirmation" }
                    val preview = preview(backup, plan, request)
                    journal.prepare(backup, request)
                    val coverBytes = plan.installs.filter { it.coverFor != null }.sumOf { it.bytes ?: 0L }
                    check(store.free() >= RestoreJournal.RESERVE + metadataSize(backup) * 2 + coverBytes) {
                        "Insufficient restore space"
                    }
                    report(status.copy(stage = RestoreStage.COMMITTING))
                    withContext(NonCancellable) {
                        commit(backup, request, plan, stamps, false)
                        applyPreferences(backup, request)
                        val cleanup = runCatching {
                            journal.clear()
                        }
                        if (journal.committed || journal.retirementPending) throw checkNotNull(cleanup.exceptionOrNull())
                        RestoreResult.Success(plan.counts, preview, recovery, cleanup.isFailure)
                    }
                } catch (cancel: CancellationException) {
                    if (!journal.committed) runCatching { journal.clear() }.exceptionOrNull()?.let(cancel::addSuppressed)
                    throw cancel
                } catch (error: Exception) {
                    when {
                        journal.committed || journal.retirementPending -> RestoreResult.Failure(error, Recovery.REQUIRED)
                        runCatching { journal.clear() }.onFailure { error.addSuppressed(it) }.isFailure ->
                            RestoreResult.Failure(error, Recovery.CLEANUP_REQUIRED)
                        error is RequestedCancellation -> RestoreResult.Cancelled
                        else -> RestoreResult.Failure(error, Recovery.NONE)
                    }
                }
            }
        }

    private fun read(input: BackupInput, files: Boolean, preliminary: (PreliminaryInspection) -> Unit = {}): VerifiedBackup {
        report(RestoreProgress(RestoreStage.VALIDATING))
        journal.start()
        val directory = input.open().use { stream ->
            ArchiveInput(stream, limits) { bytes ->
                if (bytes - status.bytes >= 65536) report(status.copy(bytes = bytes)) else checkActive()
            }.read({ preliminary(PreliminaryInspection(it.bytes, it.expanded, it.entries.size)) }) { path ->
                if (path.startsWith("objects/") && !files) Discard
                else {
                    report(status.copy(stage = RestoreStage.STAGING))
                    journal.sink(path.substringAfterLast('/'), store::free)
                }
            }
        }
        report(status.copy(stage = RestoreStage.VALIDATING, bytes = directory.bytes))
        val verified = RecordReader(journal.root, limits) { n -> report(status.copy(records = n)) }.decode(directory)
        report(status.copy(stage = RestoreStage.PLANNING, totalRecords = verified.recordCount, books = verified.rows.books.size))
        return verified
    }

    private suspend fun plan(backup: VerifiedBackup, options: RestoreOptions, staging: Boolean):
        Pair<RestorePlan, Map<File, Any?>> {
        val snapshot = store.snapshot(options.categories)
        val stamps = mutableMapOf<File, Any?>()
        val valid = mutableMapOf<Part, Long?>()
        val plan = backup.plan(snapshot, options, { part ->
            valid.getOrPut(part) {
                val file = part.coverFor?.let(store::coverFile) ?: File(store.books, part.filename)
                stamps[file] = store.stamp(file)
                if (stamps[file] == null) null else verifiedLength(file, part.digest, ::checkActive)
            }
        }, ::checkActive)
        if (staging && Category.FILES in options.categories) {
            require(plan.installs.distinctBy { it.coverFor ?: "book:${it.filename}" }.size == plan.installs.size) { "Ambiguous object roles" }
            store.validate(backup, ::checkActive)
        }
        return plan to stamps
    }

    private fun verifiedLength(file: File, digest: String, check: () -> Unit): Long? =
        file.inputStream().use { copyAndHash(it, limit = Long.MAX_VALUE, checkCancellation = check) }
            .takeIf { it.sha256 == digest }?.size

    private suspend fun commit(
        backup: VerifiedBackup, options: RestoreOptions, plan: RestorePlan, stamps: Map<File, Any?>, replay: Boolean,
    ) {
        val before = plan.before.revision()
        store.exclusive {
            journal.mutations.decision {
                check(stamps.all { (file, stamp) -> stamp == store.stamp(file) }) { "Book files changed. Inspect again." }
                val bookInstalls = plan.installs.filter { it.coverFor == null }
                val coverDirectories = (plan.installs.filter { it.coverFor != null }
                    .map { store.coverFile(checkNotNull(it.coverFor)).parentFile!! } +
                    if (replay && Category.FILES in options.categories) backup.covers.values.map {
                        store.coverFile(checkNotNull(it.coverFor)).parentFile!!
                    } else emptyList()).distinct()
                if (bookInstalls.isNotEmpty()) {
                    check(store.books.isDirectory || store.books.mkdirs())
                    store.sync(store.books.parentFile!!)
                }
                for (directory in coverDirectories) {
                    check(directory.isDirectory || directory.mkdirs())
                    store.sync(directory.parentFile!!)
                }
                store.transaction(plan, options.categories) { after ->
                    val revision = after.revision(replay && journal.legacyRevision())
                    if (replay) check(revision == journal.after()) { "Recovery plan changed" }
                    else {
                        checkActive()
                        if (com.artemis.ebookreader.BuildConfig.DEBUG) ProcessDeathInjector.hit(ProcessDeathInjector.Point.BEFORE_DECISION)
                        journal.decide(before, revision)
                        if (com.artemis.ebookreader.BuildConfig.DEBUG) ProcessDeathInjector.hit(ProcessDeathInjector.Point.AFTER_DECISION)
                    }
                    report(status.copy(stage = RestoreStage.PUBLISHING, cancellable = false))
                    var published = 0
                    for (part in plan.installs.sortedBy { if (it.coverFor == null) 1 else 0 }) {
                        val staged = File(journal.root, part.digest)
                        if (part.coverFor == null) {
                            check(staged.renameTo(File(store.books, part.filename))) { "Cannot publish verified book" }
                        } else {
                            val destination = store.coverFile(part.coverFor)
                            val temporary = File(journal.root, "cover-${part.coverFor}.part")
                            staged.inputStream().use { input ->
                                java.io.FileOutputStream(temporary).use { output -> input.copyTo(output); output.fd.sync() }
                            }
                            if (destination.exists()) check(destination.delete()) { "Cannot replace thumbnail" }
                            check(temporary.renameTo(destination)) { "Cannot publish thumbnail" }
                        }
                        published++
                        if (published == 1) if (com.artemis.ebookreader.BuildConfig.DEBUG) ProcessDeathInjector.hit(ProcessDeathInjector.Point.FIRST_RENAME)
                        if (published == plan.installs.size) if (com.artemis.ebookreader.BuildConfig.DEBUG) ProcessDeathInjector.hit(ProcessDeathInjector.Point.FINAL_RENAME)
                    }
                    // The previous process may have completed every rename without syncing it.
                    if (plan.installs.isNotEmpty() || replay && Category.FILES in options.categories && store.books.isDirectory) {
                        if (bookInstalls.isNotEmpty() || replay && store.books.isDirectory) store.sync(store.books)
                        for (directory in coverDirectories) store.sync(directory)
                        if (com.artemis.ebookreader.BuildConfig.DEBUG) ProcessDeathInjector.hit(ProcessDeathInjector.Point.DIRECTORY_SYNC)
                    }
                }
                if (com.artemis.ebookreader.BuildConfig.DEBUG) ProcessDeathInjector.hit(ProcessDeathInjector.Point.SQLITE_COMMIT)
                store.finishWrites()
                if (com.artemis.ebookreader.BuildConfig.DEBUG) ProcessDeathInjector.hit(ProcessDeathInjector.Point.DURABILITY_BARRIER)
                journal.markApplied()
                if (com.artemis.ebookreader.BuildConfig.DEBUG) ProcessDeathInjector.hit(ProcessDeathInjector.Point.APPLIED_MARKER)
            }
        }
    }

    private suspend fun applyPreferences(backup: VerifiedBackup, options: RestoreOptions) {
        report(status.copy(stage = RestoreStage.PREFERENCES, cancellable = false))
        store.preferences(backup.preferences(options))
        onApplied()
        report(status.copy(stage = RestoreStage.CLEANUP))
    }

    suspend fun recover(): Recovery = withContext(Dispatchers.IO + NonCancellable) {
        store.gate.withLock { recoverLocked() }
    }

    private suspend fun recoverLocked(): Recovery {
        journal.mutations.refresh()
        if (!journal.root.exists()) return Recovery.NONE
        if (!journal.committed) {
            val retiring = journal.retirementPending
            journal.clear()
            return if (retiring) Recovery.COMPLETED else Recovery.DISCARDED
        }
        return withContext(NonCancellable) {
            report(RestoreProgress(RestoreStage.RECOVERING, cancellable = false))
            val (backup, options) = journal.replay()
            val local = store.snapshot(options.categories)
            val revision = local.revision(journal.legacyRevision())
            check(revision == journal.after() || (!journal.applied && revision == journal.before())) {
                "Library changed during interrupted restore. Keep recovery data for review."
            }
            if (!journal.applied) {
                if (revision == journal.before()) {
                    val plan = backup.plan(local, options, { part ->
                        val target = part.coverFor?.let(store::coverFile) ?: File(store.books, part.filename)
                        if (store.stamp(target) == null) null else verifiedLength(target, part.digest) {}
                    })
                    for (part in plan.installs) checkNotNull(verifiedLength(File(journal.root, part.digest), part.digest) {})
                    commit(backup, options, plan, emptyMap(), true)
                } else {
                    store.finishWrites()
                    journal.markApplied()
                }
            }
            applyPreferences(backup, options)
            journal.clear()
            Recovery.COMPLETED
        }
    }

    private fun metadataSize(b: VerifiedBackup) = b.directory.entries.values.filterNot {
        it.path.startsWith("objects/")
    }.sumOf { it.size }

    private fun preview(b: VerifiedBackup, plan: RestorePlan, options: RestoreOptions): RestorePreview {
        val files = Category.FILES in b.categories
        val rows = b.rows
        val missingOriginals = if (files) rows.assets.count { !it.originalAvailable } else 0
        val missingPublications = if (files) rows.assets.count { it.sourceSha256 != null && it.state != "PRESENT" } else 0
        val warnings = buildList {
            if (!files) add("Book files omitted. Unmatched reading data will await import.")
            if (missingOriginals + missingPublications > 0) add("Some files were missing during export.")
            if (Category.HISTORY in options.categories && rows.external.isNotEmpty()) {
                val unknown = rows.external.count { it.contentIdentity == null }
                if (PdfCapability.available && unknown < rows.external.size) add("Choose matching external PDFs in Backup & restore to reconnect saved positions.")
                if (unknown > 0) add("$unknown external PDFs lack fingerprints. Their saved positions will remain separate.")
            }
            if (b.unsupportedKeys().isNotEmpty())
                add("Unsupported preferences will be ignored.")
            if (plan.installs.isNotEmpty()) add("Book files and available covers will be checked during restore.")
        }
        val previousIds = plan.before.books.mapTo(hashSetOf()) { it.bookId }
        val changedIds = buildSet {
            val digests = plan.changes.assets.mapTo(hashSetOf()) { it.sha256 }
            plan.before.books.filter { it.assetSha256 in digests }.forEach { add(it.bookId) }
            plan.changes.books.forEach { add(it.bookId) }
            plan.changes.states.forEach { add(it.bookId) }
            plan.changes.bookmarks.forEach { add(it.bookId) }
            plan.changes.highlights.forEach { add(it.bookId) }
            if (Category.BOOKMARKS in plan.replace) plan.before.bookmarks.forEach { add(it.bookId) }
            if (Category.HIGHLIGHTS in plan.replace) plan.before.highlights.forEach { add(it.bookId) }
        }
        val estimate = RestoreJournal.RESERVE + metadataSize(b) * 2 +
            if (Category.FILES in options.categories) b.directory.expanded else metadataSize(b)
        return RestorePreview(b.created, b.version, b.categories, b.manifestHash, b.directory.bytes, b.directory.expanded,
            estimate, rows.books.size, plan.existing, plan.changes.books.count { book ->
                book.bookId !in previousIds
            }, rows.bookmarks.size, rows.highlights.size, rows.states.count { it.lastReadAt != null } + rows.external.size,
            missingOriginals, missingPublications, if (Category.HISTORY in options.categories) rows.external.size else 0, plan.conflicts, warnings,
            awaiting = (plan.before.assets + plan.changes.assets).associateBy { it.sha256 }.let { assets ->
                (plan.before.books + plan.changes.books).associateBy { it.bookId }.values.count {
                    it.bookId in plan.scope && assets[it.assetSha256]?.state == "MISSING"
                }
            },
            originals = if (files) rows.assets.count { it.originalAvailable } else 0,
            positions = if (Category.PROGRESS in b.categories) rows.states.count {
                it.locator != null || it.progression != null || it.section != null || it.positionUpdatedAt != null
            } + rows.unresolved.size else 0,
            hasReaderPreferences = b.reader.isNotEmpty() || b.pdf.isNotEmpty(),
            hasAppPreferences = b.settings.isNotEmpty(),
            savedBookmarks = plan.changes.bookmarks.count { !it.locationKey.startsWith("unresolved:") },
            savedHighlights = plan.changes.highlights.count { !it.rangeKey.startsWith("unresolved:") },
            targets = if (options.replace) plan.before.books.filter { it.bookId in plan.scope } else emptyList(),
            choices = (b.settings.keys + b.pdf.keys).intersect(optIns),
            changedExisting = changedIds.count { it in previousIds && it in plan.scope },
            enabledChoices = optIns.filterTo(mutableSetOf()) { (b.settings[it] ?: b.pdf[it])?.toString() == "true" },
            revision = if (options.replace) plan.before.revision() else null,
            conflictCounts = plan.conflicts.groupingBy { it.substringBefore(" for ") }.eachCount())
    }

    private object Discard : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }
}
