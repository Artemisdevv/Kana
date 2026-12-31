package com.artemis.ebookreader.data.library

import com.artemis.ebookreader.data.backup.Category
import com.artemis.ebookreader.data.backup.RestorePlan
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Ignore
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray

@Entity(tableName = "imported_files", indices = [Index(value = ["sourceSha256"], unique = true)])
internal data class ImportedFile(
    @PrimaryKey val sha256: String,
    val format: String,
    val byteLength: Long,
    val state: String,
    val sourceSha256: String? = null,
    val sourceBytes: Long? = null,
    val converterVersion: Int? = null,
    @ColumnInfo(defaultValue = "1") val originalAvailable: Boolean = true,
    val spineHash: String? = null,
)

@Entity(
    tableName = "books",
    foreignKeys = [ForeignKey(ImportedFile::class, ["sha256"], ["assetSha256"])],
    indices = [Index(value = ["assetSha256"], unique = true)],
)
internal data class Book(
    @PrimaryKey val bookId: String,
    val assetSha256: String,
    val title: String,
    val authorsJson: String,
    val language: String?,
    val publisher: String?,
    val identifier: String?,
    val sourceName: String?,
    val importedAt: Long,
    val pdfPageCount: Int? = null,
    val originalFilename: String? = null,
) {
    @delegate:Ignore
    val authorLine: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        JSONArray(authorsJson).let { authors ->
            List(authors.length()) { authors.getString(it) }.joinToString(", ")
        }
    }
}

@Entity(
    tableName = "reading_state",
    foreignKeys = [ForeignKey(Book::class, ["bookId"], ["bookId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["lastReadAt", "bookId"])],
)
internal data class ReadingState(
    @PrimaryKey val bookId: String,
    val lastReadAt: Long?,
    val positionUpdatedAt: Long? = null,
    val locator: String? = null,
    val section: String? = null,
    val progression: Double? = null,
    val historyHiddenAt: Long? = null,
)

// A new checkpoint must never overwrite an unresolved position from a prior rendition.
@Entity(
    tableName = "unresolved_positions",
    foreignKeys = [ForeignKey(Book::class, ["bookId"], ["bookId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["bookId"])],
)
internal data class UnresolvedPosition(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val digest: String,
    @Embedded val previous: ReadingState,
)

internal data class ReadingReset(val previous: ReadingState, val token: Long)

@Entity(tableName = "external_pdf_history")
internal data class ExternalPdfReading(
    @PrimaryKey val uri: String,
    val title: String,
    val lastReadAt: Long,
    val checkpoint: String,
    val pageCount: Int,
    val ownsReadGrant: Boolean,
)

@Entity(
    tableName = "bookmarks",
    foreignKeys = [ForeignKey(Book::class, ["bookId"], ["bookId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["bookId", "locationKey"], unique = true)],
)
internal data class Bookmark(
    @PrimaryKey val bookmarkId: String,
    val bookId: String,
    val locationKey: String,
    val locator: String,
    val chapter: String?,
    val excerpt: String?,
    val createdAt: Long,
    val spineIndex: Int,
    val resourceProgression: Double?,
    val totalProgression: Double?,
)

internal data class BookmarkSaveResult(val bookmark: Bookmark, val inserted: Boolean)

internal data class ShelfBook(
    @Embedded val book: Book,
    val available: Boolean,
    val lastReadAt: Long?,
    val section: String?,
    val progression: Double?,
    val fileSize: Long?,
    val format: String,
    val pdfCheckpoint: String? = null,
    val originalAvailable: Boolean = available,
    val unresolved: Boolean = false,
)

internal data class SourceHint(val filename: String, val bytes: Long)

internal data class DetailsRecord(
    @Embedded val shelf: ShelfBook,
    val checkpoint: String?,
    val bookmarkCount: Int,
)

private const val AvailabilityColumns = """
    SELECT b.*, (f.state = 'PRESENT') AS available,
        CASE WHEN f.sourceSha256 IS NULL THEN f.state = 'PRESENT' ELSE f.originalAvailable END AS originalAvailable,
        (EXISTS(SELECT 1 FROM unresolved_positions u WHERE u.bookId=b.bookId)
          OR EXISTS(SELECT 1 FROM bookmarks k WHERE k.bookId=b.bookId AND k.locationKey LIKE 'unresolved:%')
          OR EXISTS(SELECT 1 FROM highlights h WHERE h.bookId=b.bookId AND h.rangeKey LIKE 'unresolved:%')) AS unresolved,
"""

private const val ShelfColumns = """
    $AvailabilityColumns
        s.lastReadAt, s.section, s.progression,
           COALESCE(f.sourceBytes, f.byteLength) AS fileSize, f.format, CASE WHEN f.format = 'pdf' THEN s.locator END AS pdfCheckpoint
    FROM books b JOIN imported_files f ON b.assetSha256 = f.sha256
"""
private const val HistoryOrder = " ORDER BY s.lastReadAt DESC, b.bookId ASC"

internal data class BackupRows(
    val books: List<Book> = emptyList(),
    val assets: List<ImportedFile> = emptyList(),
    val states: List<ReadingState> = emptyList(),
    val unresolved: List<UnresolvedPosition> = emptyList(),
    val external: List<ExternalPdfReading> = emptyList(),
    val bookmarks: List<Bookmark> = emptyList(),
    val highlights: List<Highlight> = emptyList(),
)

@Dao
internal abstract class LibraryDao {
    @Query("SELECT * FROM reading_state")
    abstract suspend fun backupStates(): List<ReadingState>

    @Query("SELECT * FROM unresolved_positions")
    abstract suspend fun backupUnresolved(): List<UnresolvedPosition>

    @Query("SELECT * FROM external_pdf_history WHERE uri LIKE 'kana-detached:%' ORDER BY lastReadAt DESC")
    abstract fun detachedPdfs(): Flow<List<ExternalPdfReading>>

    @Query("SELECT * FROM external_pdf_history")
    abstract suspend fun backupExternal(): List<ExternalPdfReading>

    @Query("SELECT * FROM bookmarks")
    abstract suspend fun backupBookmarks(): List<Bookmark>

    @Query("SELECT * FROM highlights")
    abstract suspend fun backupHighlights(): List<Highlight>

    @Transaction
    open suspend fun backupRows(progress: Boolean, history: Boolean, bookmarks: Boolean, highlights: Boolean) =
        BackupRows(
            catalogBooks(), files(),
            if (progress || history) backupStates() else emptyList(),
            if (progress || history) backupUnresolved() else emptyList(),
            if (history) backupExternal() else emptyList(),
            if (bookmarks) backupBookmarks() else emptyList(),
            if (highlights) backupHighlights() else emptyList(),
        )

    @Update
    abstract suspend fun updateRestoredBook(book: Book)

    @Query("DELETE FROM bookmarks WHERE bookId = :id")
    abstract suspend fun clearBookmarks(id: String)

    @Query("DELETE FROM highlights WHERE bookId = :id")
    abstract suspend fun clearHighlights(id: String)

    @Query("DELETE FROM unresolved_positions WHERE bookId = :id")
    abstract suspend fun clearArchivedPositions(id: String)

    @Query("DELETE FROM external_pdf_history WHERE uri LIKE 'kana-detached:%'")
    abstract suspend fun clearDetachedHistory()

    @Transaction
    open suspend fun applyRestore(plan: RestorePlan, selected: Set<Category>, decide: (BackupRows) -> Unit) {
        val progress = Category.PROGRESS in selected
        val history = Category.HISTORY in selected
        val current = backupRows(progress, history, Category.BOOKMARKS in selected, Category.HIGHLIGHTS in selected)
        check(current == plan.before) { "Library changed during restore. Inspect again." }
        val changes = plan.changes
        val existingFiles = current.assets.mapTo(hashSetOf()) { it.sha256 }
        val existingBooks = current.books.mapTo(hashSetOf()) { it.bookId }
        for (row in changes.assets) if (row.sha256 in existingFiles) updateFile(row) else insertFile(row)
        for (row in changes.books) if (row.bookId in existingBooks) updateRestoredBook(row) else insertBook(row)
        for (id in plan.scope) {
            if (Category.BOOKMARKS in plan.replace) clearBookmarks(id)
            if (Category.HIGHLIGHTS in plan.replace) clearHighlights(id)
        }
        if (Category.HISTORY in plan.replace) clearDetachedHistory()
        for (row in changes.external) saveExternalPdfReading(row)
        for (row in changes.states) {
            insertReadingState(row)
            updateReadingState(row)
        }
        if (progress || history) {
            val previous = current.unresolved.filter { it.previous.bookId in plan.scope }.map { it.copy(id = 0) }
            if (previous != changes.unresolved) {
                for (id in plan.scope) clearArchivedPositions(id)
                for (row in changes.unresolved) preservePosition(row)
            }
        }
        for (row in changes.bookmarks) check(insertBookmark(row) != -1L)
        for (row in changes.highlights) check(insertHighlight(row) != -1L)
        // No external visibility until the durable decision and publication renames succeed.
        decide(backupRows(progress, history, Category.BOOKMARKS in selected, Category.HIGHLIGHTS in selected))
    }

    @Query("SELECT * FROM external_pdf_history WHERE uri NOT LIKE 'kana-detached:%' ORDER BY lastReadAt DESC, uri")
    abstract fun externalPdfHistory(): Flow<List<ExternalPdfReading>>

    // The linked key contains one fixed-width SHA-256 followed by the exact local URI.
    @Query("SELECT * FROM external_pdf_history WHERE uri = :uri OR " +
        "(uri LIKE 'kana-linked:%' AND substr(uri, length('kana-linked:') + 66) = :uri)")
    abstract suspend fun externalPdfReading(uri: String): ExternalPdfReading?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun saveExternalPdfReading(reading: ExternalPdfReading)

    // Move unverifiable progress aside atomically. Only the live row owns the grant.
    @Transaction
    open suspend fun detachLegacyPdf(previous: ExternalPdfReading, replacement: ExternalPdfReading?) {
        check(previous.localDocument == previous.uri && externalPdfReading(previous.uri) == previous)
        saveExternalPdfReading(previous.copy(uri = DetachedPrefix + java.util.UUID.randomUUID(), ownsReadGrant = false))
        deleteExternalPdfReading(previous.uri)
        if (replacement != null) saveExternalPdfReading(replacement)
    }

    @Transaction
    open suspend fun linkExternalPdf(detached: ExternalPdfReading, location: String, ownsGrant: Boolean) {
        require(detached.uri.startsWith(DetachedPrefix) && location.startsWith("content://"))
        val digest = requireNotNull(detached.contentIdentity)
        check(externalPdfReading(detached.uri) == detached && externalPdfReading(location) == null)
        saveExternalPdfReading(detached.copy(uri = externalReadingKey(location, digest), ownsReadGrant = ownsGrant))
        deleteExternalPdfReading(detached.uri)
    }

    @Query("DELETE FROM external_pdf_history WHERE uri = :uri")
    abstract suspend fun deleteExternalPdfReading(uri: String)

    @Query(ShelfColumns + " LEFT JOIN reading_state s ON b.bookId = s.bookId")
    abstract fun library(): Flow<List<ShelfBook>>

    // Only a hint. Keep the lookup bounded and avoid materializing the entire shelf.
    @Query("""
        SELECT COALESCE(b.originalFilename, b.sourceName) AS filename,
               COALESCE(f.sourceBytes, f.byteLength) AS bytes
        FROM books b JOIN imported_files f ON b.assetSha256 = f.sha256
        WHERE length(COALESCE(b.originalFilename, b.sourceName)) BETWEEN 1 AND 255
        LIMIT 10000
    """)
    abstract suspend fun sourceHints(): List<SourceHint>

    @Query(ShelfColumns + " JOIN reading_state s ON b.bookId = s.bookId WHERE s.lastReadAt IS NOT NULL AND s.historyHiddenAt IS NULL" + HistoryOrder)
    abstract fun history(): Flow<List<ShelfBook>>

    @Query(ShelfColumns + " JOIN reading_state s ON b.bookId = s.bookId WHERE s.lastReadAt IS NOT NULL" + HistoryOrder + " LIMIT 5")
    abstract fun recent(): Flow<List<ShelfBook>>

    @Query("""
        $AvailabilityColumns
        s.lastReadAt, s.section, s.progression,
            COALESCE(f.sourceBytes, f.byteLength) AS fileSize, f.format, s.locator AS checkpoint,
            CASE WHEN f.format = 'pdf' THEN s.locator END AS pdfCheckpoint,
            (SELECT COUNT(*) FROM bookmarks m WHERE m.bookId = b.bookId) AS bookmarkCount
        FROM books b JOIN imported_files f ON f.sha256 = b.assetSha256
        LEFT JOIN reading_state s ON b.bookId = s.bookId
        WHERE b.bookId = :bookId
    """)
    abstract fun details(bookId: String): Flow<DetailsRecord?>

    @Query("SELECT * FROM books WHERE bookId = :bookId")
    abstract suspend fun book(bookId: String): Book?

    @Query("SELECT * FROM books WHERE bookId = :bookId")
    abstract fun observeBook(bookId: String): Flow<Book?>

    @Query("SELECT * FROM books WHERE assetSha256 = :sha256")
    abstract suspend fun bookByDigest(sha256: String): Book?

    @Query("SELECT * FROM imported_files WHERE sourceSha256 = :digest")
    abstract suspend fun convertedFile(digest: String): ImportedFile?

    @Query("SELECT * FROM imported_files WHERE sha256 = :sha256")
    abstract suspend fun file(sha256: String): ImportedFile?

    @Query("SELECT * FROM imported_files")
    abstract suspend fun files(): List<ImportedFile>

    @Query("SELECT * FROM books")
    abstract suspend fun catalogBooks(): List<Book>

    @Transaction
    open suspend fun storageCatalog() = StorageCatalog(catalogBooks(), files())

    @Query("""
        SELECT b.sourceName FROM books b JOIN imported_files f ON b.assetSha256 = f.sha256
        WHERE b.bookId != :bookId AND f.format = :format AND b.sourceName IS NOT NULL
    """)
    abstract suspend fun otherFilenames(bookId: String, format: String): List<String>

    @Query("UPDATE books SET sourceName = :filename WHERE bookId = :bookId")
    abstract suspend fun renameFile(bookId: String, filename: String): Int

    @Query("DELETE FROM books WHERE bookId = :bookId")
    abstract suspend fun deleteBookRow(bookId: String): Int

    @Query("DELETE FROM imported_files WHERE sha256 = :digest")
    abstract suspend fun deleteFileRow(digest: String): Int

    @Transaction
    open suspend fun deleteCatalogEntry(bookId: String, digest: String) {
        check(deleteBookRow(bookId) == 1)
        check(deleteFileRow(digest) == 1)
    }

    @Query("SELECT * FROM reading_state WHERE bookId = :bookId")
    abstract suspend fun readingState(bookId: String): ReadingState?

    @Query("""
        SELECT * FROM bookmarks WHERE bookId = :bookId
        ORDER BY spineIndex, resourceProgression, createdAt, bookmarkId
    """)
    abstract fun bookmarks(bookId: String): Flow<List<Bookmark>>

    @Query("SELECT * FROM bookmarks WHERE bookId = :bookId AND locationKey = :locationKey")
    abstract suspend fun bookmarkAt(bookId: String, locationKey: String): Bookmark?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertBookmark(bookmark: Bookmark): Long

    @Transaction
    open suspend fun saveBookmark(bookmark: Bookmark): BookmarkSaveResult {
        if (insertBookmark(bookmark) != -1L) return BookmarkSaveResult(bookmark, inserted = true)
        val existing = checkNotNull(bookmarkAt(bookmark.bookId, bookmark.locationKey))
        return BookmarkSaveResult(existing, inserted = false)
    }

    @Query("DELETE FROM bookmarks WHERE bookId = :bookId AND bookmarkId = :bookmarkId")
    abstract suspend fun deleteBookmark(bookId: String, bookmarkId: String): Int

    @Query("""
        SELECT * FROM highlights WHERE bookId = :bookId
        ORDER BY spineIndex, resourceProgression IS NULL, resourceProgression, createdAt, highlightId
    """)
    abstract fun highlights(bookId: String): Flow<List<Highlight>>

    @Query("SELECT * FROM highlights WHERE bookId = :bookId AND rangeKey = :key")
    abstract suspend fun highlightAt(bookId: String, key: String): Highlight?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertHighlight(highlight: Highlight): Long

    @Query("""
        UPDATE highlights SET colorKey = :colorKey, modifiedAt = :now
        WHERE bookId = :bookId AND highlightId = :id AND colorKey != :colorKey
    """)
    abstract suspend fun setHighlightColor(bookId: String, id: String, colorKey: String, now: Long): Int

    @Query("""
        UPDATE highlights SET note = :note, modifiedAt = :now
        WHERE bookId = :bookId AND highlightId = :id AND note IS NOT :note
    """)
    abstract suspend fun setHighlightNote(bookId: String, id: String, note: String?, now: Long): Int

    @Query("SELECT * FROM highlights WHERE bookId = :bookId AND highlightId = :id")
    abstract suspend fun highlight(bookId: String, id: String): Highlight?

    @Query("DELETE FROM highlights WHERE bookId = :bookId AND highlightId = :id")
    abstract suspend fun deleteHighlight(bookId: String, id: String): Int

    @Transaction
    open suspend fun saveHighlight(candidate: Highlight, legacyKey: String? = null): Boolean {
        val legacy = legacyKey?.let { highlightAt(candidate.bookId, it) }
        if (legacy == null && insertHighlight(candidate) != -1L) return true
        val existing = checkNotNull(highlightAt(candidate.bookId, candidate.rangeKey) ?: legacy)
        if (candidate.note != null) {
            setHighlightNote(existing.bookId, existing.highlightId, candidate.note, candidate.modifiedAt)
            return false
        }
        return setHighlightColor(existing.bookId, existing.highlightId, candidate.colorKey, candidate.modifiedAt) != 0
    }

    @Transaction
    open suspend fun saveHighlightNote(bookId: String, id: String, note: String?, now: Long): Boolean {
        if (setHighlightNote(bookId, id, note, now) != 0) return true
        return highlight(bookId, id)?.let { it.note == note } == true
    }

    @Transaction
    open suspend fun removeHighlight(bookId: String, id: String): Highlight? {
        val previous = highlight(bookId, id) ?: return null
        return previous.takeIf { deleteHighlight(bookId, id) == 1 }
    }

    @Query("UPDATE imported_files SET originalAvailable = :available WHERE sha256 = :digest")
    abstract suspend fun setOriginalAvailable(digest: String, available: Boolean)

    @Query("SELECT * FROM unresolved_positions WHERE bookId = :id")
    abstract suspend fun unresolvedPositions(id: String): List<UnresolvedPosition>

    @Insert
    abstract suspend fun preservePosition(position: UnresolvedPosition)

    @Query("SELECT * FROM bookmarks WHERE bookId = :id")
    abstract suspend fun repairBookmarks(id: String): List<Bookmark>

    @Query("SELECT * FROM highlights WHERE bookId = :id")
    abstract suspend fun repairHighlights(id: String): List<Highlight>

    @Update
    abstract suspend fun updateBookmark(row: Bookmark)

    @Update
    abstract suspend fun updateHighlight(row: Highlight)

    @Update
    abstract suspend fun updateFile(row: ImportedFile)

    @Query("UPDATE books SET assetSha256 = :newDigest WHERE bookId = :id AND assetSha256 = :oldDigest")
    abstract suspend fun switchAsset(id: String, oldDigest: String, newDigest: String): Int

    @Transaction
    open suspend fun replacePublication(old: ImportedFile, replacement: ImportedFile, plan: RepairPlan) {
        check(file(old.sha256) == old)
        check(readingState(plan.id) == plan.previous)
        check(repairBookmarks(plan.id).toSet() == plan.bookmarks.keys)
        check(repairHighlights(plan.id).toSet() == plan.highlights.keys)
        // Release the unique source key inside this transaction only.
        updateFile(old.copy(sourceSha256 = null))
        insertFile(replacement)
        check(switchAsset(plan.id, old.sha256, replacement.sha256) == 1)
        if (plan.previous != null) {
            if (plan.archive) preservePosition(UnresolvedPosition(digest = old.sha256, previous = plan.previous))
            updateReadingState(checkNotNull(plan.next))
        }
        for (row in plan.bookmarks.values) updateBookmark(row)
        // Free keys that are changing before assigning context-based keys.
        for ((before, after) in plan.highlights) {
            if (before.rangeKey != after.rangeKey) updateHighlight(before.copy(rangeKey = "repair:" + before.highlightId))
        }
        for (row in plan.highlights.values) updateHighlight(row)
        check(deleteFileRow(old.sha256) == 1)
    }

    @Insert
    abstract suspend fun insertFile(file: ImportedFile)

    @Insert
    abstract suspend fun insertBook(book: Book)

    @Query("UPDATE imported_files SET state = :state WHERE sha256 = :sha256")
    abstract suspend fun setAvailability(sha256: String, state: String)

    @Transaction
    open suspend fun addToLibrary(file: ImportedFile, book: Book) {
        insertFile(file)
        insertBook(book)
    }

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertReadingState(state: ReadingState)

    @Query("""
        UPDATE reading_state SET lastReadAt = MAX(COALESCE(lastReadAt, :now), :now),
        historyHiddenAt = CASE WHEN :opened THEN NULL ELSE historyHiddenAt END
        WHERE bookId = :bookId AND (:opened OR lastReadAt IS NOT NULL)
    """)
    abstract suspend fun touchReadingState(bookId: String, now: Long, opened: Boolean)

    @Update
    abstract suspend fun updateReadingState(state: ReadingState)

    @Transaction
    open suspend fun resetReading(bookId: String, token: Long): ReadingReset? {
        // Keep a marker for this reset so an older Undo cannot replace a new reading session.
        val cleared = ReadingState(bookId, lastReadAt = null, progression = 0.0, historyHiddenAt = token)
        val previous = readingState(bookId)
        if (previous == null) {
            insertReadingState(cleared)
            return null
        }
        updateReadingState(cleared)
        return previous.takeIf {
            it.lastReadAt != null || it.locator != null || it.positionUpdatedAt != null || it.section != null ||
                (it.progression != null && it.progression != 0.0)
        }?.let { ReadingReset(it, token) }
    }

    @Transaction
    open suspend fun undoReset(reset: ReadingReset) {
        val current = readingState(reset.previous.bookId) ?: return
        if (current.lastReadAt == null && current.historyHiddenAt == reset.token) {
            updateReadingState(reset.previous)
        }
    }

    @Query("""
        UPDATE reading_state SET locator = :locator, positionUpdatedAt = :now,
        section = :section, progression = :progression
        WHERE bookId = :bookId AND lastReadAt IS NOT NULL
    """)
    abstract suspend fun updateCheckpoint(
        bookId: String,
        locator: String,
        section: String?,
        progression: Double?,
        now: Long,
    )

    @Transaction
    open suspend fun recordReading(
        bookId: String,
        now: Long,
        locator: String?,
        section: String?,
        progression: Double?,
        opened: Boolean = locator == null,
    ) {
        insertReadingState(ReadingState(bookId, now))
        touchReadingState(bookId, now, opened)
        if (locator != null) {
            updateCheckpoint(bookId, locator, section, progression, now)
        }
    }
}

@Database(
    entities = [
        Book::class, ImportedFile::class, ReadingState::class, Bookmark::class, Highlight::class,
        PaginationCacheEntry::class, ExternalPdfReading::class, UnresolvedPosition::class,
    ],
    version = 9,
    autoMigrations = [
        AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3),
        AutoMigration(from = 3, to = 4), AutoMigration(from = 4, to = 5),
        AutoMigration(from = 5, to = 6),
        AutoMigration(from = 6, to = 7), AutoMigration(from = 7, to = 8),
        AutoMigration(from = 8, to = 9),
    ],
)
internal abstract class LibraryDatabase : RoomDatabase() {
    abstract fun libraryDao(): LibraryDao
    abstract fun paginationCacheDao(): PaginationCacheDao
}
