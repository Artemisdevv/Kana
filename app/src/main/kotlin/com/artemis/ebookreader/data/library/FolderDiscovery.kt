package com.artemis.ebookreader.data.library

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.artemis.ebookreader.data.storage.BookTooLarge
import com.artemis.ebookreader.data.storage.copyAndHash
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine

internal data class FolderBook(
    val id: String, val name: String, val path: String, val format: String, val possibleMatch: Boolean,
    val size: Long?,
)

internal data class ScanCounts(
    val directories: Int = 0, val found: Int = 0, val skipped: Int = 0,
    val inaccessible: Int = 0, val limited: Boolean = false, val skippedPdfs: Int = 0,
)

internal data class Discovery(val books: List<FolderBook>, val counts: ScanCounts)

// Refresh checks actual source bytes. A filename/size match is only a hint for manual scans.
internal suspend fun Discovery.newBooks(
    library: List<ImportedFile>,
    open: (FolderBook) -> InputStream,
    progress: (ScanCounts) -> Unit = {},
): Discovery {
    val context = coroutineContext
    val seen = hashSetOf<String>()
    for (asset in library) {
        seen.add(asset.sha256)
        asset.sourceSha256?.let(seen::add)
    }
    val fresh = mutableListOf<FolderBook>()
    var skipped = counts.skipped
    var inaccessible = counts.inaccessible
    fun current() = counts.copy(found = fresh.size, skipped = skipped, inaccessible = inaccessible)
    for ((index, book) in books.withIndex()) {
        context.ensureActive()
        if (index % 16 == 0) progress(current())
        val content = try {
            open(book).use { copyAndHash(it) { context.ensureActive() } }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: BookTooLarge) {
            skipped++
            continue
        } catch (_: Exception) {
            context.ensureActive()
            inaccessible++
            continue
        }
        if (content.size == 0L || !seen.add(content.sha256)) {
            skipped++
        } else {
            fresh.add(book.copy(possibleMatch = false))
        }
    }
    context.ensureActive()
    return Discovery(fresh, current())
}

internal fun interface Children {
    suspend fun read(id: String, visit: (String?, String?, Boolean, Long?) -> Boolean)
}

// One cursor at a time. Bound even providers with cyclic aliases, enormous names or endless rows.
internal suspend fun discover(
    root: String,
    children: Children,
    known: Set<Pair<String, Long>> = emptySet(),
    pdfAvailable: Boolean = true,
    progress: (ScanCounts) -> Unit = {},
): Discovery {
    val context = coroutineContext
    val pending = ArrayDeque<Pair<String, String>>()
    pending.add(root to "")
    val seen = hashSetOf(root)
    val books = mutableListOf<FolderBook>()
    var directories = 0
    var skipped = 0
    var skippedPdfs = 0
    var inaccessible = 0
    var limited = false
    var rows = 0
    var characters = 0
    fun counts() = ScanCounts(directories, books.size, skipped, inaccessible, limited, skippedPdfs)
    while (pending.isNotEmpty() && !limited) {
        context.ensureActive()
        val (parent, path) = pending.removeFirst()
        directories++
        try {
            children.read(parent) { id, name, directory, size ->
                context.ensureActive()
                if (++rows % 128 == 0) progress(counts())
                if (rows > 100_000 || books.size >= 10_000) {
                    limited = true
                    return@read false
                }
                if (id.isNullOrBlank() || name.isNullOrBlank()) {
                    inaccessible++
                    return@read true
                }
                val format = if (name.endsWith(".fb2.zip", true)) "fb2.zip"
                    else name.substringAfterLast('.', "").lowercase()
                if (!directory && format == BookFormat.Pdf.extension && !pdfAvailable) {
                    skippedPdfs++
                } else if (!directory && BookFormat.fromStorage(format) == null) {
                    skipped++
                } else if (id in seen) {
                    skipped++
                } else if (id.length + name.length + path.length > 8192) {
                    inaccessible++
                } else {
                    characters += id.length + name.length + path.length
                    if (characters > 4_000_000 || (directory && directories + pending.size >= 4096)) {
                        limited = true
                        return@read false
                    }
                    seen.add(id)
                    if (directory) pending.add(id to "$path$name/")
                    else books.add(FolderBook(id, name, path, format, size != null && (name to size) in known, size?.takeIf { it >= 0 }))
                }
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            context.ensureActive()
            if (parent == root) throw e
            inaccessible++
        }
        if (directories % 16 == 0) progress(counts())
    }
    context.ensureActive()
    return Discovery(books, counts())
}

internal class TreeChildren(private val resolver: ContentResolver, private val tree: Uri) : Children {
    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)

    // Called on IO. Propagate cancellation even while the provider is inside query().
    override suspend fun read(id: String, visit: (String?, String?, Boolean, Long?) -> Boolean) =
        suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }
            val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            resolver.query(uri, columns, null, null, null, signal)?.use { cursor ->
                val key = cursor.getColumnIndexOrThrow(columns[0])
                val name = cursor.getColumnIndexOrThrow(columns[1])
                val mime = cursor.getColumnIndexOrThrow(columns[2])
                val size = cursor.getColumnIndex(columns[3])
                while (continuation.isActive && cursor.moveToNext()) {
                    if (!visit(cursor.getString(key), cursor.getString(name),
                            cursor.getString(mime) == Document.MIME_TYPE_DIR,
                            if (size < 0 || cursor.isNull(size)) null else cursor.getLong(size))) break
                }
                if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                    cursor.extras.containsKey(DocumentsContract.EXTRA_ERROR)) throw IOException("Incomplete listing")
            } ?: throw IOException("Folder unavailable")
            continuation.resume(Unit)
        }
}
