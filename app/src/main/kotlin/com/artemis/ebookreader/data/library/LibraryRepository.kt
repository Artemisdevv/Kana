package com.artemis.ebookreader.data.library

import com.artemis.ebookreader.pdf.PdfCapability
import android.content.Context
import com.artemis.ebookreader.BuildConfig
import com.artemis.ebookreader.data.backup.RestoreOperation
import com.artemis.ebookreader.data.backup.RestoreStore
import com.artemis.ebookreader.data.backup.RestoreJournal
import com.artemis.ebookreader.data.backup.RestorePlan
import com.artemis.ebookreader.data.backup.VerifiedBackup
import com.artemis.ebookreader.data.backup.PreferenceChanges
import com.artemis.ebookreader.data.backup.applyRestoredPreferences
import com.artemis.ebookreader.data.backup.BackupLimitExceeded
import com.artemis.ebookreader.data.backup.withinLimit
import com.artemis.ebookreader.data.backup.BackupOperation
import com.artemis.ebookreader.data.backup.Category
import com.artemis.ebookreader.data.backup.Snapshot
import com.artemis.ebookreader.data.preferences.readerAppearanceStore
import com.artemis.ebookreader.formats.BookFormats
import com.artemis.ebookreader.formats.BookConverter
import com.artemis.ebookreader.formats.ConversionFailure
import com.artemis.ebookreader.formats.ConversionProblem
import com.artemis.ebookreader.data.storage.CopiedBook
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.core.content.FileProvider
import com.artemis.ebookreader.pdf.PdfiumDocumentOpener
import com.artemis.ebookreader.pdf.reader.PdfReadingPosition
import com.artemis.ebookreader.pdf.reader.PdfReaderPreferences
import com.artemis.ebookreader.pdf.PasswordRequiredPdf
import com.artemis.ebookreader.data.storage.BookTooLarge
import com.artemis.ebookreader.data.storage.Sha256Pattern
import com.artemis.ebookreader.data.storage.copyAndHash
import com.artemis.ebookreader.data.storage.currentFilename
import com.artemis.ebookreader.data.storage.filenameCollisionKey
import com.artemis.ebookreader.data.storage.suggestedExportName
import com.artemis.ebookreader.data.storage.validatedBookFilename
import com.artemis.ebookreader.publication.BookFailure
import com.artemis.ebookreader.publication.BookProblem
import com.artemis.ebookreader.publication.EpubEngine
import com.artemis.ebookreader.publication.SavedLocation
import com.artemis.ebookreader.publication.asBookFailure
import com.artemis.ebookreader.publication.bookmarkKey
import com.artemis.ebookreader.publication.bookmarkPoint
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.util.use

internal enum class ImportResult { Added, Duplicate, Relinked }
internal data class ImportedBookResult(val result: ImportResult, val book: Book)
internal enum class RenameResult { Renamed, InvalidName, Conflict, Missing }
internal data class DeleteResult(val digest: String, val cleanupPending: Boolean)
internal data class ImportSummary(val added: Int, val duplicate: Int, val relinked: Int, val failed: Int) {
    val imported: Int get() = added + relinked
}
internal class DeleteFailure(val recoveryPending: Boolean, cause: Exception) : IOException(cause)
internal class ExportFailure(val cleanupFailed: Boolean, cause: Exception) : IOException(cause)
internal class ExportCancelled(val cleanupFailed: Boolean, reason: CancellationException) : CancellationException(reason.message) {
    init { initCause(reason) }
}
internal data class BookDetails(val shelf: ShelfBook, val chapter: String?, val bookmarkCount: Int)

internal class OpenBook(
    val book: Book,
    val publication: Publication,
    val readingState: ReadingState?,
    val readingGeneration: Long?,
) : AutoCloseable {
    override fun close() = publication.close()
}

internal data class ResolvedBookmark(val record: Bookmark, val location: SavedLocation)
internal data class PassageList<T>(val entries: List<T>, val unavailable: Int)

private val BookmarkPathStep = Regex(""":nth-child\((\d+)\)""")

private fun ResolvedBookmark.documentOrder(): List<Int>? {
    val point = location.bookmarkPoint ?: return null
    val selectors = point.cssSelector.split(" > ")
    if (selectors.first() != "body") return null
    val path = selectors.drop(1).map {
        BookmarkPathStep.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() ?: return null
    }
    return path + listOf(0, point.textNodeIndex, point.charOffset ?: 0)
}

private fun List<Int>.compareDocumentOrder(other: List<Int>): Int {
    for (index in 0 until minOf(size, other.size)) {
        val comparison = this[index].compareTo(other[index])
        if (comparison != 0) return comparison
    }
    return size.compareTo(other.size)
}

private fun List<ResolvedBookmark>.inBookmarkOrder(): List<ResolvedBookmark> {
    // Compare DOM points only within the same document. Leave older progression-only
    // bookmarks in their existing slots, since their offsets cannot be compared to text.
    val groups = indices.groupBy { this[it].location.locator.href.removeFragment().normalize() }
    val ordered = toMutableList()
    for (indices in groups.values) {
        val anchored = indices.mapNotNull { index -> this[index].documentOrder()?.let { index to it } }
        val offsets = anchored.associate { (index, _) ->
            index to (this[index].location.reflowAnchor?.locations?.get("kanaTextOffset") as? Number)?.toInt()
        }
        val documentOrder = if (offsets.values.all { it != null }) {
            anchored.sortedBy { offsets[it.first] }
        } else {
            anchored.sortedWith { left, right -> left.second.compareDocumentOrder(right.second) }
        }
        anchored.zip(documentOrder).forEach { (slot, bookmark) -> ordered[slot.first] = this[bookmark.first] }
    }
    return ordered
}

// Generation updates and checkpoint admission share the repository reading lock.
internal class ReadingGenerations(private val gate: Mutex) {
    private val tokens = mutableMapOf<String, Long>()
    private val changes = kotlinx.coroutines.flow.MutableStateFlow(0L)
    operator fun get(id: String) = tokens[id]
    operator fun set(id: String, token: Long) { tokens[id] = token }
    fun remove(id: String) { tokens.remove(id) }

    fun restored(states: List<ReadingState>) {
        if (states.isEmpty()) return
        val now = System.nanoTime()
        for (row in states) tokens[row.bookId] = if (tokens[row.bookId] == now) now + 1 else now
        changes.value++
    }

    // Check on subscription too, in case commitment raced the observer.
    suspend fun awaitChange(id: String, token: Long?) {
        changes.first { gate.withLock { tokens[id] != token } }
    }
}

internal class LibraryRepository(
    private val context: Context,
    private val dao: LibraryDao,
    root: File = context.filesDir,
    private val database: LibraryDatabase? = null,
) {
    private val engine = EpubEngine(context)
    private val books = File(root, "books")
    private val covers = File(root, "book-covers")
    private val staging = File(root, "book-staging")
    private val trash = File(root, "book-trash")
    private val fileGate = Mutex()

    private val restoreStore by lazy {
        object : RestoreStore {
            override val gate = backupGate
            override val books = this@LibraryRepository.books
            private val base = if (root == context.filesDir) context.noBackupFilesDir else root
            override val journal = RestoreJournal(File(base, "restore-v1"), ::sync)

            override fun sync(directory: File) {
                val fd = Os.open(directory.path, OsConstants.O_RDONLY, 0)
                try { Os.fsync(fd) } finally { Os.close(fd) }
            }

            override fun stamp(file: File): Any? {
                val parent = file.parentFile
                check(parent == books || parent == covers)
                val folder = inspectStorageEntry(requireNotNull(parent)) ?: return null
                check(folder.type == StorageNodeType.Directory)
                val entry = inspectStorageEntry(file) ?: return null
                check(entry.type == StorageNodeType.File)
                return entry.copy(links = 1)
            }

            override suspend fun snapshot(categories: Set<Category>) = dao.backupRows(
                Category.PROGRESS in categories, Category.HISTORY in categories,
                Category.BOOKMARKS in categories, Category.HIGHLIGHTS in categories,
            )

            override suspend fun validate(backup: VerifiedBackup, check: () -> Unit) {
                val booksByDigest = backup.rows.books.associateBy { it.assetSha256 }
                for (asset in backup.rows.assets.distinct()) {
                    check()
                    if (asset.sourceSha256 != null && asset.originalAvailable) {
                        val source = File(journal.root, asset.sourceSha256)
                        val converter = requireNotNull(BookFormats.identify(context, source, check))
                        // The MOBI parser distinguishes KF8 only during conversion.
                        require(converter.extension == asset.format || converter.extension == "mobi" && asset.format == "azw3")
                    }
                    if (asset.state != Present) continue
                    val file = File(journal.root, asset.sha256)
                    if (asset.format == "pdf") {
                        if (PdfCapability.available) {
                            val info = PdfiumDocumentOpener().inspect(context, file) { it.recycle() }
                            val pages = booksByDigest.getValue(asset.sha256).pdfPageCount
                            require(pages == null || pages == info.pageCount)
                        } else {
                            // Preserve verified archive payloads as unreadable books until PDFium is available.
                            require(file.hasPdfHeader())
                        }
                    } else {
                        validateRestoreEpub(file, check)
                        engine.open(file, "book.epub").use { publication ->
                            if (asset.spineHash != null) require(ReadingProof(publication).hash(file, check) == asset.spineHash)
                        }
                    }
                }
            }

            override suspend fun exclusive(action: suspend () -> Unit) =
                fileGate.withLock { readingGate.withLock { action() } }

            override suspend fun transaction(plan: RestorePlan, categories: Set<Category>, decide: (BackupRows) -> Unit) {
                check(root != context.filesDir || database != null)
                dao.applyRestore(plan, categories) { after ->
                    database?.openHelper?.writableDatabase?.restoreSqlMode()?.requireSupported()
                    decide(after)
                }
                if (Category.PROGRESS in categories) {
                    readingGenerations.restored(plan.changes.states)
                } else if (Category.HISTORY in plan.replace) {
                    // Existing sessions only send checkpoints, which require a live history row.
                    // Reopening is the user's next explicit admission to history.
                    val cleared = plan.changes.states.filter { it.lastReadAt == null }
                    if (cleared.isNotEmpty()) {
                        val live = plan.before.states.asSequence().filter { it.lastReadAt != null }
                            .mapTo(hashSetOf()) { it.bookId }
                        readingGenerations.restored(cleared.filter { it.bookId in live })
                    }
                }
            }

            override fun finishWrites() {
                check(root != context.filesDir || database != null)
                database?.finishRestoreWrites()
            }

            override suspend fun preferences(changes: PreferenceChanges) = context.applyRestoredPreferences(changes)
        }
    }

    // Bound the nested publication before Readium or ReadingProof decompresses any chapter.
    private fun validateRestoreEpub(file: File, check: () -> Unit) {
        val count = BookFormats.checkArchiveDirectory(file, check)
        val buffer = ByteArray(65536)
        java.util.zip.ZipFile(file).use { zip ->
            require(zip.size() == count && zip.getEntry("META-INF/container.xml") != null)
            val names = hashSetOf<String>()
            var total = 0L
            for (entry in zip.entries()) {
                check()
                require(names.add(entry.name))
                val crc = java.util.zip.CRC32()
                var size = 0L
                zip.getInputStream(entry).use { input ->
                    while (true) {
                        check()
                        val n = input.read(buffer)
                        if (n < 0) break
                        size += n
                        total += n
                        withinLimit(size <= (512L shl 20) && total <= (2L shl 30) &&
                            size <= 65536L + entry.compressedSize.coerceAtMost(file.length()) * 1000)
                        crc.update(buffer, 0, n)
                    }
                }
                require(size == entry.size && crc.value == entry.crc)
            }
        }
    }

    // Nested archives have their own expansion limits. Validate the leased inode,
    // including one already unlinked by deletion, without reopening its catalog path.
    private fun openForBackup(file: File, check: () -> Unit): java.io.FileInputStream {
        val input = leases.open(file)
        try {
            if (file.extension == "epub" || file.extension == "zip") {
                ParcelFileDescriptor.dup(input.fd).use { descriptor ->
                    val captured = File("/proc/self/fd/${descriptor.fd}")
                    if (file.extension == "epub") validateRestoreEpub(captured, check)
                    else require(BookFormats.identify(context, captured, check)?.extension == "fb2.zip")
                }
            }
            return input
        } catch (failure: Throwable) {
            input.close()
            if (failure is ConversionFailure && failure.problem == ConversionProblem.Limit) throw BackupLimitExceeded()
            throw failure
        }
    }

    suspend fun estimatedFileBytes() = dao.files().sumOf {
        (if (it.state == Present) it.byteLength else 0L) +
            (if (it.originalAvailable) it.sourceBytes ?: 0L else 0L)
    }

    fun detachedPdfs() = dao.detachedPdfs()

    internal val mutations get() = restoreStore.journal.mutations

    fun restoreOperation(onApplied: () -> Unit = {}) = RestoreOperation(restoreStore, onApplied = onApplied)

    private val pins by lazy { File(if (root == context.filesDir) context.noBackupFilesDir else root, "backup-pins") }

    private val leases by lazy { PublicationLeases(pins, ::renameStorage) }

    private fun clearPins() {
        if (inspectStorageEntry(pins) == null) return
        check(inspectStorageEntry(pins)?.type == StorageNodeType.Directory)
        for (pin in listStorageChildren(pins)) check(pin.delete())
        check(pins.delete())
    }

    fun backupOperation() = BackupOperation({ categories, checkActive, write ->
        if (Category.FILES in categories || restoreStore.journal.committed || restoreStore.journal.retirementPending) recover()
        backupGate.withLock {
            checkActive()
            check(!restoreStore.journal.committed) { "Complete restore recovery before backup" }
            clearPins()
            try {
                val preferences = if (Category.READER in categories || Category.SETTINGS in categories)
                    context.readerAppearanceStore.data.first().asMap().mapKeys { it.key.name } else emptyMap()
                val pdf = if (Category.READER in categories)
                    context.getSharedPreferences("pdf_reader", Context.MODE_PRIVATE).all else emptyMap<String, Any>()
                val captured = mutableMapOf<String, File>()
                val sizes = mutableMapOf<File, Long>()
                val coverParts = mutableMapOf<String, com.artemis.ebookreader.data.backup.Part>()
                val started = System.nanoTime()
                val rows = if (categories.all { it == Category.READER || it == Category.SETTINGS }) BackupRows()
                else fileGate.withLock {
                    checkActive()
                    val snapshot = dao.backupRows(
                        Category.PROGRESS in categories, Category.HISTORY in categories,
                        Category.BOOKMARKS in categories, Category.HIGHLIGHTS in categories,
                    )
                    // Register both roles before releasing file ownership.
                    if (Category.FILES in categories) {
                        check(pins.mkdir())
                        val root = inspectStorageEntry(books)
                        check(root == null || root.type == StorageNodeType.Directory)
                        for (asset in snapshot.assets) {
                            checkActive()
                            for (file in setOf(originalFile(asset), bookFile(asset))) {
                                if (file.name in captured || inspectStorageEntry(file)?.type != StorageNodeType.File) continue
                                leases.capture(file)
                                sizes[file] = file.length()
                                captured[file.name] = file
                            }
                        }
                        for (book in snapshot.books) {
                            checkActive()
                            val file = cover(book.assetSha256)
                            if (!validCoverFile(file)) continue
                            val hash = runCatching { file.inputStream().use { copyAndHash(it, limit = 4L shl 20) } }
                                .getOrNull() ?: continue
                            val part = com.artemis.ebookreader.data.backup.Part(hash.sha256, "jpg", hash.size, book.assetSha256)
                            if (part.filename !in captured) {
                                leases.capture(file)
                                sizes[file] = hash.size
                                captured[part.filename] = file
                            }
                            coverParts[book.bookId] = part
                        }
                    }
                    snapshot
                }
                if (BuildConfig.DEBUG && captured.isNotEmpty()) {
                    val nanos = System.nanoTime() - started
                    android.util.Log.d("KanaSnapshot", "Capture ns=$nanos objects=${captured.size} bytes=${sizes.values.sum()} " +
                        "directoryBlocks=${Os.stat(pins.path).st_blocks} retainedFiles=${pins.list()?.size}")
                }
                write(Snapshot(rows, captured, preferences, pdf, sizeOf = sizes::getValue,
                    openPublication = { openForBackup(it, checkActive) }, openExternal = context::openExternalSource,
                    covers = coverParts))
            } finally {
                try { leases.release() } finally { clearPins() }
            }
        }
    }, BuildConfig.VERSION_NAME)

    // Always acquire source ownership before fileGate, then readingGate.
    // Entries include waiters and disappear after the last cancellation/release.
    private class Owner(val lock: Mutex = Mutex(), var users: Int = 0)
    private val owners = mutableMapOf<String, Owner>()

    private suspend fun <T> owned(key: String, operation: suspend () -> T): T {
        val owner = synchronized(owners) { owners.getOrPut(key) { Owner() }.also { it.users++ } }
        try {
            return owner.lock.withLock { operation() }
        } finally {
            synchronized(owners) { if (--owner.users == 0) owners.remove(key) }
        }
    }

    private suspend fun <T> forBook(id: String, operation: suspend () -> T): T {
        val key = fileGate.withLock {
            dao.book(id)?.assetSha256?.let { dao.file(it)?.sourceSha256 ?: it } ?: id
        }
        return owned(key, operation)
    }

    private val conversionGate = Mutex()
    private val activeImports = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<File, Boolean>())
    private val readingGate = Mutex()
    private val readingGenerations = ReadingGenerations(readingGate)
    suspend fun awaitStaleSession(bookId: String, generation: Long?) =
        readingGenerations.awaitChange(bookId, generation)
    private var recovered = false
    private var checkTrash = true

    val library = dao.library()
    val recent = dao.recent()
    fun observeBook(bookId: String) = dao.observeBook(bookId)

    suspend fun resetReading(bookId: String): ReadingReset? = readingGate.withLock {
        mutations.checkWritable()
        withContext(NonCancellable) {
            if (dao.book(bookId) == null) return@withContext null
            val token = System.nanoTime()
            dao.resetReading(bookId, token).also { readingGenerations[bookId] = token }
        }
    }

    suspend fun undoReset(reset: ReadingReset) = readingGate.withLock {
        mutations.checkWritable()
        val generation = readingGenerations[reset.previous.bookId]
        if (generation == null || generation == reset.token) dao.undoReset(reset)
    }
    val history = dao.history()
    @OptIn(ExperimentalCoroutinesApi::class)
    val externalPdfHistory = PdfReaderPreferences(context).externalHistoryChanges
        .flatMapLatest { enabled -> if (enabled) dao.externalPdfHistory().map { rows ->
            rows.mapNotNull { row -> row.localDocument?.let { row.copy(uri = it) } }
        } else flowOf(emptyList()) }

    fun details(bookId: String) = dao.details(bookId).map { record ->
        record?.let {
            val locator = SavedLocation.decode(it.checkpoint, it.shelf.book.assetSha256)?.locator
            val resourceName = locator?.href?.removeFragment()?.toString()?.substringAfterLast('/')
            val chapter = locator?.let { position ->
                it.shelf.section?.takeUnless { name -> name.isBlank() || name == resourceName }
                    ?: position.title?.takeUnless(String::isBlank)
            }
            BookDetails(it.shelf, chapter, it.bookmarkCount)
        }
    }.flowOn(Dispatchers.Default)

    fun bookmarks(book: Book) = bookmarkPassages(book).map { it.entries }

    fun bookmarkPassages(book: Book) = dao.bookmarks(book.bookId).map { rows ->
        val entries = rows.mapNotNull { row ->
            if (row.locationKey.startsWith("unresolved:")) return@mapNotNull null
            SavedLocation.decode(row.locator, book.assetSha256)?.let { ResolvedBookmark(row, it) }
        }
        PassageList(entries.inBookmarkOrder(), rows.size - entries.size)
    }.flowOn(Dispatchers.Default)

    suspend fun saveBookmark(
        book: Book,
        location: SavedLocation,
        chapter: String?,
        spineIndex: Int,
        now: Long,
    ): Bookmark = saveBookmarkWithResult(book, location, chapter, spineIndex, now).bookmark

    suspend fun saveBookmarkWithResult(
        book: Book,
        location: SavedLocation,
        chapter: String?,
        spineIndex: Int,
        now: Long,
    ): BookmarkSaveResult = mutations.mutate {
        dao.saveBookmark(
            Bookmark(
                bookmarkId = UUID.randomUUID().toString(),
                bookId = book.bookId,
                locationKey = location.bookmarkKey(),
                locator = location.encode(book.assetSha256),
                chapter = chapter?.takeIf(String::isNotBlank),
                excerpt = location.reflowAnchor?.text?.highlight?.replace(Regex("\\s+"), " ")?.trim()
                    ?.take(140)?.takeIf(String::isNotEmpty),
                createdAt = now,
                spineIndex = spineIndex,
                resourceProgression = location.locator.locations.progression,
                totalProgression = location.locator.locations.totalProgression,
            ),
        )
    }

    suspend fun removeBookmark(bookmark: Bookmark): Boolean =
        mutations.mutate { dao.deleteBookmark(bookmark.bookId, bookmark.bookmarkId) != 0 }

    suspend fun restoreBookmark(bookmark: Bookmark): Bookmark = restoreBookmarkWithResult(bookmark).bookmark

    suspend fun restoreBookmarkWithResult(bookmark: Bookmark): BookmarkSaveResult = mutations.mutate { dao.saveBookmark(bookmark) }

    fun highlights(bookId: String) = highlightPassages(bookId).map { it.entries }

    fun highlightPassages(bookId: String) = dao.highlights(bookId)
        .map { rows ->
            val entries = rows.mapNotNull(Highlight::resolve)
            PassageList(entries, rows.size - entries.size)
        }
        .flowOn(Dispatchers.Default)

    /** Returns true when the transaction inserts a highlight or changes its color. */
    suspend fun saveHighlight(
        bookId: String, selection: Locator, chapter: String?, spineIndex: Int, color: HighlightColor, note: String? = null,
    ): Boolean = withContext(Dispatchers.Default) {
        val locator = selection.highlightAnchor()
        val text = requireNotNull(locator.text.highlight).also {
            require(it.isNotBlank() && it.length <= MaxHighlightLength)
        }
        val now = System.currentTimeMillis()
        mutations.mutate {
            dao.saveHighlight(Highlight(
                UUID.randomUUID().toString(), bookId, locator.highlightRangeKey(), locator.toJSON().toString(),
                text, chapter?.takeUnless(String::isBlank), color.key, note?.let(::validatedNote), now, now,
                spineIndex, locator.locations.progression?.takeIf { it in 0.0..1.0 },
            ), legacyKey = locator.highlightQuoteKey().takeIf { locator.locations["kanaUniqueQuote"] == true })
        }
    }

    suspend fun setHighlightColor(bookId: String, id: String, color: HighlightColor): Boolean =
        mutations.mutate { dao.setHighlightColor(bookId, id, color.key, System.currentTimeMillis()) != 0 }

    suspend fun setHighlightNote(bookId: String, id: String, note: String?): Boolean =
        mutations.mutate { dao.setHighlightNote(bookId, id, note?.let(::validatedNote), System.currentTimeMillis()) != 0 }

    suspend fun saveHighlightNote(bookId: String, id: String, note: String?): Boolean =
        mutations.mutate { dao.saveHighlightNote(bookId, id, note?.let(::validatedNote), System.currentTimeMillis()) }

    suspend fun removeHighlight(bookId: String, id: String) = mutations.mutate { dao.removeHighlight(bookId, id) }

    suspend fun restoreHighlight(highlight: Highlight): Boolean = mutations.mutate { dao.insertHighlight(highlight) != -1L }

    private fun validatedNote(note: String): String = note.trim().also {
        require(it.isNotEmpty() && it.length <= MaxNoteLength)
    }

    fun cover(sha256: String): File = File(covers, "${checkedDigest(sha256)}.jpg")

    private fun validCoverFile(file: File): Boolean {
        if (inspectStorageEntry(file)?.type != StorageNodeType.File || file.length() !in 4..(4L shl 20)) return false
        return runCatching {
            file.inputStream().buffered().use { input ->
                input.read() == 0xff && input.read() == 0xd8 &&
                    java.io.RandomAccessFile(file, "r").use { tail ->
                        tail.seek(file.length() - 2)
                        tail.readUnsignedByte() == 0xff && tail.readUnsignedByte() == 0xd9
                    }
            }
        }.getOrDefault(false)
    }

    suspend fun storageReport(checkIntegrity: Boolean = false): StorageReport = withContext(Dispatchers.IO) {
        fileGate.withLock {
            val paths = StoragePaths(
                data = context.dataDir,
                books = books,
                covers = covers,
                staging = staging,
                trash = trash,
                dictionary = File(context.noBackupFilesDir, "dictionary"),
                cache = context.cacheDir,
                codeCache = context.codeCacheDir,
                dataStore = File(context.filesDir, "datastore"),
                database = context.getDatabasePath(LibraryDatabaseName),
            )
            scanLibraryStorage(paths, dao.storageCatalog(), activeImports, checkIntegrity) { coroutineContext.ensureActive() }
        }
    }

    suspend fun clearStorageCache(): CacheCleanup = withContext(Dispatchers.IO) {
        fileGate.withLock { synchronized(activeImports) { clearImportScratch(staging, activeImports) } }
    }

    private fun verified(file: File, size: Long, digest: String, check: () -> Unit): Boolean = try {
        inspectStorageEntry(file)?.type == StorageNodeType.File && hasPayload(file, size) &&
            file.inputStream().use { copyAndHash(it, checkCancellation = check).sha256 == digest }
    } catch (_: IOException) {
        false
    }

    suspend fun recover() = withContext(Dispatchers.IO) {
        // Never wait for an active export or staging pass on the ordinary reader path.
        if (restoreStore.journal.root.exists() && (restoreStore.journal.committed || !backupGate.isLocked)) {
            restoreOperation().recover()
        }
        val audit = fileGate.withLock {
            mutations.checkWritable()
            if (recovered && !checkTrash) return@withContext
            // On first recovery only. Never wait for an export while holding fileGate.
            if (!recovered && backupGate.tryLock()) {
                try {
                    runCatching { clearPins() } // retry orphan cleanup at the next export
                } finally {
                    backupGate.unlock()
                }
            }
            val assets = dao.files().associateBy(ImportedFile::sha256)
            checkTrash = recoverTrash(assets.keys + assets.values.mapNotNull { it.sourceSha256 })
            if (recovered) return@withContext
            if (inspectStorageEntry(staging)?.type == StorageNodeType.Directory) {
                if (!books.exists()) books.mkdirs()
                if (inspectStorageEntry(books)?.type == StorageNodeType.Directory) recoverConversions(assets)
            }
            recovered = true
            assets.values
        }
        try {
            for (snapshot in audit) {
                if (BookFormat.fromStorage(snapshot.format) == null) continue
                owned(snapshot.sourceSha256 ?: snapshot.sha256) {
                    val asset = dao.file(snapshot.sha256) ?: return@owned
                    val safeRoot = inspectStorageEntry(books)?.type == StorageNodeType.Directory
                    val check = { coroutineContext.ensureActive() }
                    val reading = safeRoot && Sha256Pattern.matches(asset.sha256) &&
                        if (asset.sourceSha256 != null || asset.state != Present) {
                            verified(bookFile(asset), asset.byteLength, asset.sha256, check)
                        } else inspectStorageEntry(bookFile(asset))?.let {
                            it.type == StorageNodeType.File && it.bytes == asset.byteLength
                        } == true
                    val original = asset.sourceSha256?.let {
                        safeRoot && Sha256Pattern.matches(it) && verified(originalFile(asset), asset.sourceBytes ?: -1, it, check)
                    } ?: asset.originalAvailable
                    val state = if (reading) Present else Missing
                    if (state != asset.state || original != asset.originalAvailable) {
                        fileGate.withLock {
                            mutations.checkWritable()
                            if (dao.file(asset.sha256) == asset) {
                                dao.updateFile(asset.copy(state = state, originalAvailable = original))
                            }
                        }
                    }
                }
            }
        } catch (failure: Exception) {
            withContext(NonCancellable) { fileGate.withLock { recovered = false } }
            throw failure
        }
    }

    suspend fun renameBook(bookId: String, name: String): RenameResult = withContext(Dispatchers.IO) {
        fileGate.withLock {
            mutations.checkWritable()
            val book = dao.book(bookId) ?: return@withLock RenameResult.Missing
            val asset = dao.file(book.assetSha256) ?: return@withLock RenameResult.Missing
            if (BookFormat.fromStorage(asset.format) == null) return@withLock RenameResult.Missing
            val filename = validatedBookFilename(name, asset.format) ?: return@withLock RenameResult.InvalidName
            if (book.sourceName == filename) return@withLock RenameResult.Renamed
            val key = filenameCollisionKey(filename)
            if (dao.otherFilenames(bookId, asset.format).any {
                    currentFilename(it, asset.format)?.let(::filenameCollisionKey) == key
                }) return@withLock RenameResult.Conflict
            if (dao.renameFile(bookId, filename) == 1) RenameResult.Renamed else RenameResult.Missing
        }
    }

    suspend fun exportBook(bookId: String, destination: Uri, checkCancellation: () -> Unit = {}) {
        try {
            writeBookCopy(bookId, checkCancellation) {
                context.contentResolver.openOutputStream(destination, "w")
                    ?: throw IOException("Could not open export destination")
            }
        } catch (failure: Exception) {
            val removed = withContext(NonCancellable + Dispatchers.IO) {
                try {
                    DocumentsContract.deleteDocument(context.contentResolver, destination)
                } catch (_: Exception) {
                    false
                }
            }
            if (failure is CancellationException) throw ExportCancelled(cleanupFailed = !removed, reason = failure)
            throw ExportFailure(cleanupFailed = !removed, cause = failure)
        }
    }

    suspend fun openExportDirectory(tree: Uri) = withContext(Dispatchers.IO) {
        BookExportDirectory(context.contentResolver, tree)
    }

    suspend fun exportBookToDirectory(
        bookId: String,
        directory: BookExportDirectory,
        fallback: String,
        checkCancellation: () -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        checkCancellation()
        val book = dao.book(bookId) ?: throw BookFailure(BookProblem.Missing)
        val asset = dao.file(book.assetSha256) ?: throw BookFailure(BookProblem.Missing)
        if (asset.sourceSha256 == null && asset.state != Present) throw BookFailure(BookProblem.Missing)
        val format = BookFormat.fromStorage(asset.format) ?: throw BookFailure(BookProblem.Unsupported)
        val name = suggestedExportName(book.sourceName, book.title, asset.format, fallback)
        val destination = directory.create(name, format, asset.format)
        exportBook(bookId, destination.uri, checkCancellation)
        destination.name != name
    }

    // The destination is opened only after the source's availability has been checked.
    suspend fun writeBookCopy(bookId: String, checkCancellation: () -> Unit = {}, destination: () -> OutputStream) = withContext(Dispatchers.IO) {
        recover()
        forBook(bookId) {
            checkCancellation()
            val book = dao.book(bookId) ?: throw BookFailure(BookProblem.Missing)
            val asset = dao.file(book.assetSha256) ?: throw BookFailure(BookProblem.Missing)
            val source = originalFile(asset)
            val length = asset.sourceBytes ?: asset.byteLength
            if ((asset.sourceSha256 == null && asset.state != Present) ||
                inspectStorageEntry(source)?.type != StorageNodeType.File || !hasPayload(source, length)) {
                if (asset.sourceSha256 != null) mutations.mutate { dao.setOriginalAvailable(asset.sha256, false) }
                throw BookFailure(BookProblem.Missing)
            }
            source.inputStream().use { input ->
                destination().use { output ->
                    val copy = copyAndHash(input, output, limit = length) {
                        coroutineContext.ensureActive()
                        checkCancellation()
                    }
                    if (copy.size != length || copy.sha256 != (asset.sourceSha256 ?: asset.sha256)) {
                        if (asset.sourceSha256 != null) mutations.mutate { dao.setOriginalAvailable(asset.sha256, false) }
                        throw BookFailure(BookProblem.Corrupt)
                    }
                }
            }
            if (asset.sourceSha256 != null && !asset.originalAvailable) mutations.mutate { dao.setOriginalAvailable(asset.sha256, true) }
        }
    }

    suspend fun deleteBook(bookId: String): DeleteResult? = withContext(Dispatchers.IO) {
        recover()
        forBook(bookId) {
            fileGate.withLock {
                mutations.checkWritable()
                readingGate.withLock deletion@{
                    val book = dao.book(bookId) ?: return@deletion null
                    val asset = dao.file(book.assetSha256) ?: throw BookFailure(BookProblem.Missing)
                    withContext(NonCancellable) {
                        val paths = listOf(bookFile(asset), originalFile(asset), cover(asset.sha256)).distinct()
                        val moved = mutableListOf<Pair<File, File>>()
                        try {
                            for (source in paths) {
                                if (!source.exists()) continue
                                if (!source.isFile) throw IOException("Invalid book storage path")
                                if (!trash.isDirectory && !trash.mkdirs()) throw IOException("Could not stage book deletion")
                                val staged = File(trash, source.name)
                                promote(source, staged)
                                moved += source to staged
                            }
                            if (moved.isNotEmpty()) {
                                syncDirectory(trash)
                                if (books.isDirectory) syncDirectory(books)
                                if (covers.isDirectory) syncDirectory(covers)
                            }
                            dao.deleteCatalogEntry(bookId, asset.sha256)
                        } catch (failure: Exception) {
                            var recoveryPending = false
                            for ((source, staged) in moved.asReversed()) {
                                try {
                                    promote(staged, source)
                                } catch (restoreFailure: IOException) {
                                    failure.addSuppressed(restoreFailure)
                                    recoveryPending = true
                                }
                            }
                            if (recoveryPending) checkTrash = true
                            throw DeleteFailure(recoveryPending, failure)
                        }
                        readingGenerations.remove(bookId)
                        val cleanupPending = paths.map { File(trash, it.name) }.anyFileRemains()
                        if (cleanupPending) checkTrash = true
                        DeleteResult(asset.sha256, cleanupPending)
                    }
                }
            }
        }
    }

    private fun List<File>.anyFileRemains(): Boolean =
        count { runCatching { it.exists() && !leases.delete(it) }.getOrDefault(true) } != 0

    // A catalog row means deletion never committed. Otherwise the staged files are disposable.
    private fun recoverTrash(liveDigests: Set<String>): Boolean {
        if (inspectStorageEntry(trash)?.type != StorageNodeType.Directory) return false
        var retry = false
        for (staged in listStorageChildren(trash)) {
            if (inspectStorageEntry(staged)?.type != StorageNodeType.File || !Sha256Pattern.matches(staged.nameWithoutExtension)) continue
            val directory = when {
                isBookExtension(staged.extension) -> books
                staged.extension == "jpg" -> covers
                else -> continue
            }
            val source = File(directory, staged.name)
            if (staged.nameWithoutExtension in liveDigests) {
                // Two copies for a live catalog entry are ambiguous. Preserve both for review.
                if (inspectStorageEntry(directory)?.type == StorageNodeType.Directory && inspectStorageEntry(source) != null) continue
                if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not restore staged book files")
                if (inspectStorageEntry(directory)?.type != StorageNodeType.Directory) throw IOException("Invalid book storage path")
                promote(staged, source)
            } else if (!leases.delete(staged)) {
                Log.w("LibraryRepository", "Could not clean a staged book file")
                retry = true
            }
        }
        return retry
    }

    suspend fun importBook(uri: Uri): ImportResult = importDocument(uri).result

    suspend fun importDocument(
        uri: Uri, requirePdf: Boolean = false, matching: Book? = null, expectedPdf: String? = null,
        onOperation: (String, Boolean) -> Unit = { _, _ -> }, onConverted: (ImportResult) -> Unit = {},
    ): ImportedBookResult = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val name = try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        val mime = try {
            resolver.getType(uri)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        val sourceName = name ?: uri.takeIf { it.scheme == "file" }?.lastPathSegment
        val display = sourceName.orEmpty()
        onOperation(display, false)
        importDocument(sourceName, mime.equals(BookFormat.Pdf.mimeType, ignoreCase = true), requirePdf, matching, expectedPdf,
            onConverted = onConverted, onConversion = { onOperation(display, it) }) {
            if (requirePdf && uri.scheme == "file") {
                ParcelFileDescriptor.AutoCloseInputStream(PdfiumDocumentOpener().openPublicPdf(context, uri))
            } else resolver.openInputStream(uri) ?: throw BookFailure(BookProblem.Unreadable)
        }
    }

    suspend fun importBooks(
        uris: List<Uri>, progress: (ImportSummary) -> Unit = {}, onOperation: (String, Boolean) -> Unit = { _, _ -> },
        onItem: (ImportResult?, Exception?) -> Unit = { _, _ -> },
    ): ImportSummary = importBatch(uris, progress, onItem) { uri ->
        var committed: ImportResult? = null
        try {
            importDocument(uri, onOperation = onOperation, onConverted = { committed = it }).result
        } catch (cancelled: CancellationException) {
            committed ?: throw cancelled
        }
    }

    suspend fun sourceHints() = dao.sourceHints().mapTo(hashSetOf()) { it.filename to it.bytes }

    suspend fun newFolderBooks(tree: Uri, discovery: Discovery, progress: (ScanCounts) -> Unit): Discovery =
        discovery.newBooks(dao.files(), open = { book ->
            val uri = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, book.id)
            context.contentResolver.openInputStream(uri) ?: throw BookFailure(BookProblem.Unreadable)
        }, progress = progress)

    suspend fun importFolder(
        tree: Uri, books: Sequence<FolderBook>,
        onOperation: (filename: String, converting: Boolean) -> Unit,
        progress: (ImportSummary) -> Unit,
        onItem: (ImportResult?, Exception?) -> Unit,
    ) =
        importBatch(books.asIterable(), progress, onItem) { book ->
            onOperation(book.name, false)
            val uri = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, book.id)
            var committed: ImportResult? = null
            try {
                importDocument(book.name, pdfHint = false, requirePdf = false, onConverted = { committed = it },
                    onConversion = { onOperation(book.name, it) }) {
                    context.contentResolver.openInputStream(uri) ?: throw BookFailure(BookProblem.Unreadable)
                }.result
            } catch (cancelled: CancellationException) {
                // A converted book is durable before its optional thumbnail. Count it even
                // if cancellation interrupted the thumbnail. The loop checks the job next.
                committed ?: throw cancelled
            }
        }

    internal suspend fun <T> importBatch(
        items: Iterable<T>,
        progress: (ImportSummary) -> Unit = {},
        onItem: (ImportResult?, Exception?) -> Unit = { _, _ -> },
        importOne: suspend (T) -> ImportResult,
    ): ImportSummary = withContext(Dispatchers.IO) {
        var added = 0
        var duplicate = 0
        var relinked = 0
        var failed = 0
        for (item in items) {
            coroutineContext.ensureActive()
            var failure: Exception? = null
            val result = try {
                importOne(item)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error
                null
            }
            when (result) {
                ImportResult.Added -> added++
                ImportResult.Duplicate -> duplicate++
                ImportResult.Relinked -> relinked++
                null -> failed++
            }
            onItem(result, failure)
            progress(ImportSummary(added, duplicate, relinked, failed))
        }
        ImportSummary(added, duplicate, relinked, failed)
    }

    suspend fun importBook(sourceName: String?, source: () -> InputStream): ImportResult =
        importDocument(sourceName, pdfHint = false, requirePdf = false, source = source).result

    private suspend fun importDocument(
        sourceName: String?, pdfHint: Boolean, requirePdf: Boolean, matching: Book? = null,
        expectedPdf: String? = null, onConverted: (ImportResult) -> Unit = {},
        onConversion: (Boolean) -> Unit = {}, source: () -> InputStream,
    ): ImportedBookResult =
        withContext(Dispatchers.IO) {
            if (!PdfCapability.available && (requirePdf || pdfHint || sourceName?.endsWith(".pdf", true) == true)) {
                throw BookFailure(BookProblem.PdfUnavailable)
            }
            recover()
            val temporary = fileGate.withLock {
                if (!staging.isDirectory && !staging.mkdirs()) throw IOException("Could not create import staging directory")
                if (inspectStorageEntry(staging)?.type != StorageNodeType.Directory) throw IOException("Invalid import staging path")
                File.createTempFile("incoming-", ".part", staging).also { activeImports.add(it) }
            }
            try {
                val copied = source().use { input ->
                    temporary.outputStream().use { output ->
                        copyAndHash(input, output, checkCancellation = { coroutineContext.ensureActive() })
                            .also { output.fd.sync() }
                    }
                }
                // Reopening a provider for import may yield a different document.
                if (expectedPdf != null) require(copied.sha256 == expectedPdf)
                if (matching != null) {
                    val asset = requireNotNull(dao.file(matching.assetSha256))
                    require(copied.sha256 == (asset.sourceSha256 ?: asset.sha256))
                }
                if (!requirePdf) {
                    val check = { coroutineContext.ensureActive() }
                    val converter = BookFormats.identify(context, temporary, check)
                    if (converter != null) return@withContext owned(copied.sha256) {
                        importConverted(temporary, copied, sourceName, converter, check, onConverted, onConversion)
                    }
                }
                owned(copied.sha256) {
                    val format = if (requirePdf || (!temporary.hasZipHeader() &&
                        (temporary.hasPdfHeader() || pdfHint || sourceName?.endsWith(".pdf", ignoreCase = true) == true))
                    ) BookFormat.Pdf else BookFormat.Epub
                    if (format == BookFormat.Pdf && !PdfCapability.available) throw BookFailure(BookProblem.PdfUnavailable)
                    val existing = dao.bookByDigest(copied.sha256)
                    val asset = existing?.let { dao.file(copied.sha256) }
                    if (asset != null && asset.format != format.extension) throw BookFailure(BookProblem.Unsupported)
                    val target = bookFile(copied.sha256, format)
                    if (existing != null && asset?.state == Present && hasPayload(target, copied.size) &&
                        target.inputStream().use {
                            copyAndHash(it, checkCancellation = { coroutineContext.ensureActive() }).sha256
                        } == copied.sha256
                    ) return@owned ImportedBookResult(ImportResult.Duplicate, existing)

                    val book = when (format) {
                        BookFormat.Fb2, BookFormat.Mobi, BookFormat.Azw3 -> throw BookFailure(BookProblem.Unsupported)
                        BookFormat.Epub -> engine.open(temporary, sourceName).use { publication ->
                            val metadata = publication.metadata
                            saveCover(copied.sha256) { engine.thumbnail(publication) }
                            existing ?: Book(
                                bookId = UUID.randomUUID().toString(),
                                assetSha256 = copied.sha256,
                                title = metadata.title.orEmpty(),
                                authorsJson = JSONArray(metadata.authors.map { it.name.trim() }.filter(String::isNotEmpty))
                                    .toString(),
                                language = metadata.languages.firstOrNull(),
                                publisher = metadata.publishers.firstOrNull()?.name,
                                identifier = metadata.identifier,
                                sourceName = sourceName,
                                importedAt = System.currentTimeMillis(),
                            )
                        }
                        BookFormat.Pdf -> {
                            val metadata = try {
                                PdfiumDocumentOpener().inspect(context, temporary) { saveCoverBitmap(it, copied.sha256) }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: PasswordRequiredPdf) {
                                throw BookFailure(BookProblem.PdfPassword)
                            } catch (failure: Exception) {
                                Log.w("LibraryRepository", "Could not inspect PDF", failure)
                                throw BookFailure(BookProblem.PdfCorrupt)
                            }
                            existing ?: Book(
                                bookId = UUID.randomUUID().toString(),
                                assetSha256 = copied.sha256,
                                title = metadata.title.orEmpty(),
                                authorsJson = JSONArray(listOfNotNull(metadata.author)).toString(),
                                language = metadata.language,
                                publisher = null,
                                identifier = null,
                                sourceName = sourceName,
                                importedAt = System.currentTimeMillis(),
                                pdfPageCount = metadata.pageCount,
                                originalFilename = sourceName,
                            )
                        }
                    }
                    coroutineContext.ensureActive()
                    fileGate.withLock {
                        mutations.checkWritable()
                        if (dao.file(copied.sha256) != asset) throw BookFailure(BookProblem.Unsupported)
                        withContext(NonCancellable) {
                            books.mkdirs()
                            promote(temporary, target)
                            if (existing == null) {
                                try {
                                    dao.addToLibrary(ImportedFile(copied.sha256, format.extension, copied.size, Present), book)
                                } catch (failure: Exception) {
                                    leases.delete(target)
                                    cover(copied.sha256).delete()
                                    throw failure
                                }
                                ImportedBookResult(ImportResult.Added, book)
                            } else {
                                dao.updateFile(requireNotNull(asset).copy(byteLength = copied.size, state = Present,
                                    originalAvailable = true))
                                ImportedBookResult(ImportResult.Relinked, book)
                            }
                        }
                    }
                }
            } catch (failure: ConversionFailure) {
                throw failure.asBookFailure()
            } catch (_: BookTooLarge) {
                throw BookFailure(BookProblem.TooLarge)
            } finally {
                withContext(NonCancellable) {
                    fileGate.withLock {
                        activeImports.remove(temporary)
                        temporary.delete()
                    }
                }
            }
        }

    private suspend fun importConverted(
        source: File, copied: CopiedBook, name: String?, converter: BookConverter, check: () -> Unit,
        onConverted: (ImportResult) -> Unit, onConversion: (Boolean) -> Unit,
    ): ImportedBookResult {
        val prior = dao.convertedFile(copied.sha256)
        val existing = prior?.let { dao.bookByDigest(it.sha256) ?: throw BookFailure(BookProblem.Missing) }
        val originalIntact = prior != null && verified(originalFile(prior), copied.size, copied.sha256, check)
        if (prior != null && existing != null && verified(bookFile(prior), prior.byteLength, prior.sha256, check)) {
            if (originalIntact && prior.originalAvailable && prior.state == Present && prior.sourceBytes == copied.size) {
                return ImportedBookResult(ImportResult.Duplicate, existing)
            }
            fileGate.withLock {
                mutations.checkWritable()
                check()
                withContext(NonCancellable) {
                    check(dao.convertedFile(copied.sha256) == prior) { "Source changed during import" }
                    if (!originalIntact) {
                        promote(source, originalFile(prior))
                        syncDirectory(books)
                    }
                    dao.updateFile(prior.copy(state = Present, originalAvailable = true, sourceBytes = copied.size))
                }
            }
            return ImportedBookResult(ImportResult.Relinked, existing)
        }
        val output = fileGate.withLock {
            File.createTempFile("normalized-", ".part", staging).also { activeImports.add(it) }
        }
        try {
            conversionGate.withLock {
                onConversion(true)
                converter.convert(output, copied.sha256, check)
                onConversion(false)
            }
            java.io.FileOutputStream(output, true).use { it.fd.sync() }
            val reading = output.inputStream().use { copyAndHash(it, checkCancellation = check) }
            return engine.open(output, "book.epub").use { publication ->
                val proof = ReadingProof(publication)
                val asset = ImportedFile(reading.sha256, prior?.format ?: converter.extension, reading.size, Present,
                    copied.sha256, copied.size, converter.version, spineHash = proof.hash(output, check))
                val metadata = publication.metadata
                val book = existing?.copy(assetSha256 = reading.sha256) ?: Book(
                    bookId = UUID.randomUUID().toString(),
                    assetSha256 = reading.sha256,
                    title = metadata.title.orEmpty(),
                    authorsJson = JSONArray(metadata.authors.map { it.name.trim() }.filter(String::isNotEmpty)).toString(),
                    language = metadata.languages.firstOrNull(),
                    publisher = metadata.publishers.firstOrNull()?.name,
                    identifier = metadata.identifier?.takeUnless { it == "urn:sha256:${copied.sha256}" },
                    sourceName = name,
                    importedAt = System.currentTimeMillis(),
                    originalFilename = name,
                )
                val plan = if (prior != null && prior.sha256 != asset.sha256) {
                    dao.planRepair(book.bookId, prior, asset, proof, output, check,
                        trustPreviousSpine = !book.bookId.startsWith("kana-") || prior.state == Present)
                } else null
                fileGate.withLock {
                    mutations.checkWritable()
                    check(dao.convertedFile(copied.sha256) == prior) { "Source changed during import" }
                    if (prior?.sha256 != asset.sha256 && dao.file(asset.sha256) != null) throw BookFailure(BookProblem.Unsupported)
                    readingGate.withLock {
                        check()
                        withContext(NonCancellable) {
                            commitConversion(asset, book, source, output, prior, plan, originalIntact)
                            if (plan != null) readingGenerations[book.bookId] = System.nanoTime()
                        }
                    }
                }
                val result = if (existing == null) ImportResult.Added else ImportResult.Relinked
                onConverted(result)
                check()
                saveCover(reading.sha256) { engine.thumbnail(publication) }
                ImportedBookResult(result, book)
            }
        } finally {
            withContext(NonCancellable) {
                fileGate.withLock {
                    activeImports.remove(output)
                    output.delete()
                }
            }
        }
    }

    private fun syncDirectory(directory: File) {
        try {
            val fd = Os.open(directory.path, OsConstants.O_RDONLY, 0)
            try { Os.fsync(fd) } finally { Os.close(fd) }
        } catch (e: ErrnoException) {
            Log.w("LibraryRepository", "Directory sync unavailable", e)
        }
    }

    // A replacement keeps the old reading path until Room has switched the FK.
    // Original repairs only ever replace failed verification with identical source bytes.
    private suspend fun commitConversion(
        asset: ImportedFile, book: Book, source: File, output: File, prior: ImportedFile?,
        plan: RepairPlan?, originalIntact: Boolean,
    ) {
        if (!books.isDirectory && !books.mkdirs()) throw IOException("Book directory unavailable")
        val original = originalFile(asset)
        val reading = bookFile(asset)
        val marker = when {
            prior == null -> File(staging, "pending-${asset.sha256}-${original.name}")
            plan != null -> File(staging, "replace-${prior.sha256}-${asset.sha256}")
            else -> null
        }
        if (marker != null) {
            if ((prior == null && original.exists()) || reading.exists() || !marker.createNewFile()) {
                throw IOException("Import destination occupied")
            }
            syncDirectory(staging)
        }
        try {
            if (!originalIntact) promote(source, original)
            promote(output, reading)
            syncDirectory(books)
            when {
                prior == null -> dao.addToLibrary(asset, book)
                plan != null -> dao.replacePublication(prior, asset, plan)
                else -> dao.updateFile(asset)
            }
        } catch (error: Exception) {
            // A failed commit may be ambiguous. Consult the catalog before unlinking.
            if (marker != null && dao.file(asset.sha256) == null) {
                val paths = if (prior == null) listOf(original, reading) else listOf(reading)
                if (!paths.anyFileRemains()) marker.delete()
            }
            throw error
        }
        if (prior != null && plan != null && listOf(bookFile(prior), cover(prior.sha256)).anyFileRemains()) return
        marker?.delete()
    }

    private fun recoverConversions(assets: Map<String, ImportedFile>) {
        val originals = assets.values.mapNotNullTo(mutableSetOf()) { it.sourceSha256 }
        val pending = Regex("""pending-([0-9a-f]{64})-([0-9a-f]{64})\.([a-z0-9]+)""")
        val interrupted = Regex("replace-([0-9a-f]{64})-([0-9a-f]{64})")
        val scratch = Regex("""(?:incoming|normalized)-[0-9]+\.part""")
        for (marker in listStorageChildren(staging)) {
            if (scratch.matches(marker.name)) {
                val entry = inspectStorageEntry(marker)
                if (entry != null && isRemovableScratch(entry, staging, activeImports)) marker.delete()
                continue
            }
            val replacement = interrupted.matchEntire(marker.name)
            if (replacement != null) {
                val (old, new) = replacement.destructured
                val stale = if (new in assets) old else new
                val abandoned = buildList {
                    if (stale !in assets) {
                        add(bookFile(stale, BookFormat.Epub))
                        if (stale == old) add(cover(stale))
                    }
                }
                if (!abandoned.anyFileRemains()) marker.delete()
                continue
            }
            val (reading, source, extension) = pending.matchEntire(marker.name)?.destructured ?: continue
            if (!isBookExtension(extension)) continue
            val abandoned = buildList {
                if (reading !in assets) add(bookFile(reading, BookFormat.Epub))
                if (source !in originals) add(File(books, "$source.$extension"))
            }
            if (!abandoned.anyFileRemains()) marker.delete()
        }
    }

    suspend fun shareOriginal(bookId: String): android.content.Intent = withContext(Dispatchers.IO) {
        recover()
        forBook(bookId) {
            val book = dao.book(bookId) ?: throw BookFailure(BookProblem.Missing)
            val asset = dao.file(book.assetSha256) ?: throw BookFailure(BookProblem.Missing)
            val format = BookFormat.fromStorage(asset.format) ?: throw BookFailure(BookProblem.Unsupported)
            val original = originalFile(asset)
            if (asset.sourceSha256 == null || inspectStorageEntry(original)?.type != StorageNodeType.File ||
                !hasPayload(original, asset.sourceBytes ?: -1)) {
                if (asset.sourceSha256 != null) mutations.mutate { dao.setOriginalAvailable(asset.sha256, false) }
                throw BookFailure(BookProblem.Missing)
            }
            val hash = original.inputStream().use { input ->
                copyAndHash(input, checkCancellation = { coroutineContext.ensureActive() }).sha256
            }
            if (hash != asset.sourceSha256) {
                mutations.mutate { dao.setOriginalAvailable(asset.sha256, false) }
                throw BookFailure(BookProblem.Corrupt)
            }
            if (!asset.originalAvailable) mutations.mutate { dao.setOriginalAvailable(asset.sha256, true) }
            val name = suggestedExportName(book.sourceName, book.title, asset.format, "Book")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.pdf-share", original, name)
            android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = format.mimeFor(asset.format)
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                clipData = android.content.ClipData.newRawUri(name, uri)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    suspend fun formatOf(bookId: String): BookFormat? =
        dao.book(bookId)?.let { dao.file(it.assetSha256)?.format }?.let(BookFormat::fromStorage)

    suspend fun importedPdf(bookId: String): Pair<Uri, String> = withContext(Dispatchers.IO) {
        if (!PdfCapability.available) throw BookFailure(BookProblem.PdfUnavailable)
        recover()
        fileGate.withLock {
            val book = dao.book(bookId) ?: throw BookFailure(BookProblem.Missing)
            val asset = dao.file(book.assetSha256) ?: throw BookFailure(BookProblem.Missing)
            if (asset.format != BookFormat.Pdf.extension) throw BookFailure(BookProblem.Unsupported)
            val file = bookFile(asset)
            if (asset.state != Present || !hasPayload(file, asset.byteLength)) {
                mutations.mutate { dao.setAvailability(asset.sha256, Missing) }
                throw BookFailure(BookProblem.Missing)
            }
            val name = suggestedExportName(book.sourceName, book.title, BookFormat.Pdf.extension, "Document")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.pdf-share", file, name)
            uri to (book.title.ifBlank { name })
        }
    }

    suspend fun pdfCheckpoint(bookId: String): Pair<PdfReadingPosition?, Long?>? = readingGate.withLock {
        if (formatOf(bookId) != BookFormat.Pdf) return@withLock null
        val state = dao.readingState(bookId)
        val generation = readingGenerations[bookId] ?: state?.historyHiddenAt?.also {
            readingGenerations[bookId] = it
        }
        decodePdfPosition(state?.locator) to generation
    }

    suspend fun recordPdfReading(
        bookId: String, generation: Long?, opened: Boolean, position: PdfReadingPosition, now: Long,
    ) = readingGate.withLock {
        mutations.checkWritable()
        if (readingGenerations[bookId] != generation || dao.book(bookId) == null) return@withLock
        if ((dao.readingState(bookId)?.positionUpdatedAt ?: Long.MIN_VALUE) > now) return@withLock
        dao.recordReading(
            bookId, now, position.encodePdfPosition(), section = null, progression = null,
            opened = opened,
        )
    }

    suspend fun openBook(bookId: String): OpenBook {
        var opened: OpenBook? = null
        try {
            return withContext(Dispatchers.IO) {
                recover()
                forBook(bookId) {
                    val book = dao.book(bookId) ?: throw BookFailure(BookProblem.Missing)
                    val asset = dao.file(book.assetSha256) ?: throw BookFailure(BookProblem.Missing)
                    if (asset.readingFormat != BookFormat.Epub) throw BookFailure(BookProblem.Unsupported)
                    val file = bookFile(asset)
                    val (state, generation) = readingGate.withLock {
                        val saved = dao.readingState(bookId)
                        val token = readingGenerations[bookId] ?: saved?.historyHiddenAt?.also {
                            readingGenerations[bookId] = it
                        }
                        // A reset-only row is an undo/write barrier, not a resume checkpoint.
                        saved?.takeUnless {
                            it.lastReadAt == null && it.locator == null && it.positionUpdatedAt == null &&
                                it.section == null && (it.progression ?: 0.0) == 0.0
                        } to token
                    }
                    // Availability describes the stored bytes, independently of parser acceptance.
                    // Recheck a formerly missing asset against its recorded identity before restoring it.
                    val problem = publicationProblem(asset, file)
                    if (problem != null) {
                        if (problem == BookProblem.Missing && asset.state != Missing) {
                            mutations.mutate { dao.setAvailability(asset.sha256, Missing) }
                        }
                        throw BookFailure(problem)
                    }
                    val publication = engine.open(file, file.name, paginated = true)
                    OpenBook(book, publication, state, generation).also {
                        opened = it
                        if (asset.state != Present) mutations.mutate { dao.setAvailability(asset.sha256, Present) }
                    }
                }
            }
        } catch (failure: Exception) {
            opened?.close()
            throw failure
        }
    }

    private suspend fun publicationProblem(asset: ImportedFile, file: File): BookProblem? {
        val job = kotlinx.coroutines.currentCoroutineContext()
        return try {
            val entry = inspectStorageEntry(file) ?: return BookProblem.Missing
            if (entry.type != StorageNodeType.File) return BookProblem.Unreadable
            if (entry.bytes != asset.byteLength) return BookProblem.Corrupt
            if (asset.sourceSha256 != null || asset.state != Present) {
                val digest = file.inputStream().use { copyAndHash(it) { job.ensureActive() }.sha256 }
                if (digest != asset.sha256) return BookProblem.Corrupt
            }
            null
        } catch (_: IOException) {
            BookProblem.Unreadable
        }
    }

    // Open the exact asset without marking availability or touching reading state.
    suspend fun openPaginationPublication(digest: String): Publication {
        var opened: Publication? = null
        try {
            return withContext(Dispatchers.IO) {
                fileGate.withLock {
                    val asset = dao.file(digest) ?: throw BookFailure(BookProblem.Missing)
                    if (asset.readingFormat != BookFormat.Epub) throw BookFailure(BookProblem.Unsupported)
                    val file = bookFile(asset)
                    publicationProblem(asset, file)?.let { throw BookFailure(it) }
                    engine.open(file, file.name, paginated = true).also { opened = it }
                }
            }
        } catch (failure: Exception) {
            opened?.close()
            throw failure
        }
    }

    suspend fun recordReading(book: Book, time: Long, location: SavedLocation?) {
        readingGate.withLock {
            mutations.checkWritable()
            writeReading(book, time, location, null)
        }
    }

    suspend fun recordReading(session: OpenBook, time: Long, location: SavedLocation?, chapter: String? = null) {
        readingGate.withLock {
            mutations.checkWritable()
            val book = session.book
            if (readingGenerations[book.bookId] != session.readingGeneration || dao.book(book.bookId) == null) {
                return@withLock
            }
            writeReading(book, time, location, chapter)
        }
    }

    private suspend fun writeReading(book: Book, time: Long, location: SavedLocation?, chapter: String?) {
        if (dao.book(book.bookId)?.assetSha256 != book.assetSha256) return
        dao.recordReading(
            bookId = book.bookId,
            now = time,
            locator = location?.encode(book.assetSha256),
            section = chapter?.takeUnless(String::isBlank) ?: location?.locator?.title?.takeUnless(String::isBlank),
            progression = location?.locator?.locations?.totalProgression?.takeIf { it.isFinite() && it in 0.0..1.0 },
        )
    }

    private fun bookFile(asset: ImportedFile) =
        bookFile(asset.sha256, asset.readingFormat ?: throw BookFailure(BookProblem.Unsupported))

    private fun originalFile(asset: ImportedFile): File {
        val digest = asset.sourceSha256 ?: return bookFile(asset)
        return File(books, "${checkedDigest(digest)}.${asset.sourceExtension}")
    }

    private fun bookFile(sha256: String, format: BookFormat) = File(books, "${checkedDigest(sha256)}.${format.extension}")

    private fun checkedDigest(sha256: String): String = sha256.also { require(Sha256Pattern.matches(it)) }

    private fun hasPayload(file: File, expectedSize: Long) = file.isFile && file.length() == expectedSize

    private fun promote(from: File, to: File) = leases.move(from, to)

    private fun renameStorage(from: File, to: File) {
        try {
            Os.rename(from.path, to.path)
        } catch (error: ErrnoException) {
            throw IOException("Could not move book into internal storage.", error)
        }
    }

    private suspend fun saveCover(sha256: String, thumbnail: suspend () -> Bitmap?) {
        try {
            val bitmap = thumbnail() ?: return
            try {
                saveCoverBitmap(bitmap, sha256)
            } finally {
                bitmap.recycle()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("LibraryRepository", "Could not generate a cover thumbnail", error)
        }
    }

    private fun saveCoverBitmap(bitmap: Bitmap, sha256: String) {
        try {
            covers.mkdirs()
            val temporary = synchronized(activeImports) {
                File.createTempFile("cover-", ".part", staging).also { activeImports.add(it) }
            }
            try {
                val written = temporary.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 87, it) }
                if (written) promote(temporary, cover(sha256))
            } finally {
                temporary.delete()
                activeImports.remove(temporary)
            }
        } catch (error: IOException) {
            Log.w("LibraryRepository", "Could not save a cover thumbnail", error)
        }
    }

    private fun File.hasPdfHeader(): Boolean = inputStream().use { input ->
        val header = ByteArray(1024)
        var length = 0
        while (length < header.size) {
            val read = input.read(header, length, header.size - length)
            if (read < 0) break
            length += read
        }
        String(header, 0, length, Charsets.US_ASCII).contains("%PDF-")
    }

    private fun File.hasZipHeader(): Boolean = inputStream().use { input ->
        input.read() == 80 && input.read() == 75 && input.read() == 3 && input.read() == 4
    }
    private companion object {
        val backupGate = Mutex()
        const val Present = "PRESENT"
        const val Missing = "MISSING"
    }
}
