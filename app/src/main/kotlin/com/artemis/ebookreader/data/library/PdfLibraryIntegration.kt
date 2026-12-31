package com.artemis.ebookreader.data.library

import com.artemis.ebookreader.pdf.PdfCapability
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.content.FileProvider
import com.artemis.ebookreader.data.storage.copyAndHash
import com.artemis.ebookreader.data.storage.suggestedExportName
import com.artemis.ebookreader.pdf.PdfiumDocumentOpener
import com.artemis.ebookreader.pdf.reader.GuardedPdfSession
import com.artemis.ebookreader.pdf.reader.PdfLibraryAddition
import com.artemis.ebookreader.pdf.reader.PdfReaderHost
import com.artemis.ebookreader.pdf.reader.PdfReaderPreferences
import com.artemis.ebookreader.pdf.reader.PdfReadingPosition
import com.artemis.ebookreader.pdf.reader.PdfReadingSession
import com.artemis.ebookreader.publication.BookFailure
import com.artemis.ebookreader.publication.BookProblem
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun PdfReadingPosition.encodePdfPosition(): String =
    if (currentPageIndex == page) "pdf:1:$page:$x:$y:$zoom"
    else "pdf:2:$page:$x:$y:$zoom:$currentPageIndex"

internal fun decodePdfPosition(value: String?) = decodePosition(value, strict = false)

internal fun decodeArchivePdfPosition(value: String?) = decodePosition(value, strict = true)

private fun decodePosition(value: String?, strict: Boolean): PdfReadingPosition? {
    val parts = value?.split(':', limit = 7) ?: return null
    if (parts.firstOrNull() != "pdf") return null
    val hasCurrentPage = when (parts.getOrNull(1)) {
        "1" -> false
        "2" -> true
        else -> return null
    }
    if (parts.size != (if (hasCurrentPage) 7 else 6)) return null
    val page = parts[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
    val x = parts[3].toFloatOrNull()?.takeIf { it in 0f..1f } ?: return null
    val y = parts[4].toFloatOrNull()?.takeIf { it in 0f..1f } ?: return null
    val zoom = parts[5].toFloatOrNull()?.takeIf { it in 0.8f..4f } ?: return null
    val currentPage = if (!hasCurrentPage) page else
        parts[6].toIntOrNull()?.takeIf { it >= 0 } ?: if (strict) return null else page
    return PdfReadingPosition(page, x, y, zoom, currentPage)
}

internal val ShelfBook.isPdf: Boolean get() = format == BookFormat.Pdf.extension

internal fun ShelfBook.pdfPageProgress(): PdfPageProgress? =
    if (isPdf && lastReadAt != null) pdfPageProgress(pdfCheckpoint, book.pdfPageCount) else null

internal data class PdfPageProgress(val page: Int, val total: Int) {
    val fraction: Double get() = page.toDouble() / total
}

internal fun pdfPageProgress(checkpoint: String?, pageCount: Int?): PdfPageProgress? {
    if (pageCount == null || pageCount <= 0) return null
    val pageIndex = decodePdfPosition(checkpoint)?.currentPageIndex ?: return null
    return PdfPageProgress(pageIndex.coerceAtMost(pageCount - 1) + 1, pageCount)
}

class PdfShareProvider : FileProvider()

internal enum class PdfLinkResult(val message: String) {
    Unavailable("PDF support requires Android 8.0 or later."),
    Linked("PDF linked. Open it from History to resume."),
    Disabled("Enable External PDF history in PDF preferences before linking."),
    Conflict("This PDF already has local history. Both positions were kept."),
    Failed("Could not verify or retain access to this PDF. Choose the original file. The saved position was kept.")
}

internal class PdfLibraryIntegration(
    private val context: Context,
    private val library: LibraryRepository,
    private val dao: LibraryDao,
    private val scope: CoroutineScope,
) : PdfReaderHost {
    private val resolver = context.contentResolver
    private val preferences = PdfReaderPreferences(context)
    private val historyGate = Mutex()
    private val historyGenerations = mutableMapOf<Uri, Long>()

    suspend fun relink(key: String, uri: Uri): PdfLinkResult = withContext(Dispatchers.IO) {
        if (!PdfCapability.available) return@withContext PdfLinkResult.Unavailable
        if (!preferences.externalHistory) return@withContext PdfLinkResult.Disabled
        if (!key.startsWith(DetachedPrefix) || uri.scheme != "content" || uri.authority.isNullOrBlank())
            return@withContext PdfLinkResult.Failed
        val detached = dao.externalPdfReading(key) ?: return@withContext PdfLinkResult.Failed
        val location = uri.toString()
        if (!detached.matchesDocument({ context.openExternalSource(location) }, { coroutineContext.ensureActive() }))
            return@withContext PdfLinkResult.Failed
        historyGate.withLock {
            if (!preferences.externalHistory) return@withLock PdfLinkResult.Disabled
            if (dao.externalPdfReading(location) != null) return@withLock PdfLinkResult.Conflict
            coroutineContext.ensureActive()
            withContext(NonCancellable) commit@{
                val owned = retainReadGrant(uri, false)
                if (!owned && resolver.persistedUriPermissions.none { it.uri == uri && it.isReadPermission })
                    return@commit PdfLinkResult.Failed
                try {
                    library.mutations.mutate { dao.linkExternalPdf(detached, location, owned) }
                    historyGenerations[uri] = System.nanoTime()
                    PdfLinkResult.Linked
                } catch (failure: Exception) {
                    if (owned) runCatching {
                        resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    throw failure
                }
            }
        }
    }

    override suspend fun pdfReadingSession(bookId: String?, uri: Uri): PdfReadingSession? {
        if (!PdfCapability.available) return null
        if (bookId != null) return importedSession(bookId)
        if (uri.scheme != ContentResolver.SCHEME_CONTENT && uri.scheme != ContentResolver.SCHEME_FILE) return null
        return historyGate.withLock {
            val saved = if (preferences.externalHistory) dao.externalPdfReading(uri.toString()) else null
            val linked = saved?.uri?.startsWith(LinkedPrefix) == true
            if (linked && saved.contentIdentity == null) return@withLock null
            val generation = historyGenerations[uri]
            // A URI alone cannot authorize resuming the old position.
            lateinit var guard: GuardedPdfSession
            val reading = session(if (linked) decodePdfPosition(saved.checkpoint) else null) { position, pageCount, title, time, opened ->
                historyGate.withLock {
                    if (preferences.externalHistory && historyGenerations[uri] == generation) {
                        saveExternal(uri, position, pageCount, title, time, opened, requireNotNull(guard.expectedDigest), linked)
                    }
                }
            }
            // The render worker verifies the exact descriptor on every open.
            guard = GuardedPdfSession(reading, expectedDigest = saved?.contentIdentity, fingerprint = true)
            guard
        }
    }

    private suspend fun importedSession(bookId: String): PdfReadingSession? {
        val (position, generation) = library.pdfCheckpoint(bookId) ?: return null
        val reading = session(position) { checkpoint, _, _, time, opened ->
            library.recordPdfReading(bookId, generation, opened, checkpoint, time)
        }
        return GuardedPdfSession(reading, generation, awaitInvalidation = {
            library.awaitStaleSession(bookId, generation)
        })
    }

    override suspend fun isPdfInLibrary(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        if (!PdfCapability.available) return@withContext false
        val source = if (uri.scheme == ContentResolver.SCHEME_FILE) {
            ParcelFileDescriptor.AutoCloseInputStream(PdfiumDocumentOpener().openPublicPdf(context, uri))
        } else {
            resolver.openInputStream(uri) ?: throw IOException("Cannot read PDF")
        }
        val digest = source.use { copyAndHash(it) { coroutineContext.ensureActive() }.sha256 }
        dao.bookByDigest(digest) != null
    }

    override suspend fun addPdfToLibrary(uri: Uri, position: PdfReadingPosition, pageCount: Int, openedDigest: String?): PdfLibraryAddition {
        val imported = library.importDocument(uri, requirePdf = true, expectedPdf = openedDigest)
        return withContext(NonCancellable) {
            val bookId = imported.book.bookId
            val (_, generation) = library.pdfCheckpoint(bookId) ?: throw BookFailure(BookProblem.Missing)
            library.recordPdfReading(bookId, generation, true, position, System.currentTimeMillis())
            val session = importedSession(bookId) ?: throw BookFailure(BookProblem.Missing)
            val (libraryUri, _) = library.importedPdf(bookId)
            removeExternalReading(uri, imported.book.assetSha256)
            PdfLibraryAddition(bookId, libraryUri, session, imported.result == ImportResult.Duplicate)
        }
    }

    suspend fun removeExternalReading(uri: Uri) = removeExternalReading(uri, null)

    private suspend fun removeExternalReading(uri: Uri, importedDigest: String?) = withContext(Dispatchers.IO) {
        historyGate.withLock {
            val previous = library.mutations.mutate {
                val row = dao.externalPdfReading(uri.toString())
                // Only an explicit removal may discard a link to different bytes. The provider
                // can change between rendering and import, so use the digest of the staged copy.
                if (importedDigest != null && row?.uri?.startsWith(LinkedPrefix) == true &&
                    row.contentIdentity != importedDigest) return@mutate null
                historyGenerations[uri] = System.nanoTime()
                if (row != null) {
                    if (importedDigest != null && row.contentIdentity == null) dao.detachLegacyPdf(row, null)
                    else dao.deleteExternalPdfReading(row.uri)
                }
                row
            }
            if (previous?.ownsReadGrant == true) {
                try {
                    resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: SecurityException) {
                    // The provider may already have revoked the grant.
                }
            }
        }
    }

    private suspend fun saveExternal(
        uri: Uri, position: PdfReadingPosition, pageCount: Int, title: String, time: Long, opened: Boolean,
        verifiedIdentity: String, previouslyLinked: Boolean,
    ) = withContext(Dispatchers.IO) {
        val key = uri.toString()
        val previous = dao.externalPdfReading(key)
        val legacy = previous?.uri == key
        if (previouslyLinked && (previous == null || legacy)) return@withContext
        if (previous != null && !legacy && !previous.acceptsSession(verifiedIdentity)) return@withContext
        if (previous != null && previous.lastReadAt > time) return@withContext
        val owned = previous?.ownsReadGrant == true
        library.mutations.mutate {
            val ownsGrant = if (uri.scheme == ContentResolver.SCHEME_CONTENT && (opened || previous == null)) {
                retainReadGrant(uri, owned)
            } else owned
            val row = ExternalPdfReading(externalReadingKey(key, verifiedIdentity), title, time,
                position.encodePdfPosition(), pageCount, ownsGrant)
            if (legacy) dao.detachLegacyPdf(requireNotNull(previous), row)
            else dao.saveExternalPdfReading(row)
        }
    }

    private fun retainReadGrant(uri: Uri, alreadyOwned: Boolean): Boolean {
        if (resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }) return alreadyOwned
        return try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    private fun session(
        initial: PdfReadingPosition?,
        write: suspend (PdfReadingPosition, Int, String, Long, Boolean) -> Unit,
    ): PdfReadingSession = object : PdfReadingSession {
        override val position = initial
        private val writes = Mutex()
        private var lastSaved: PdfReadingPosition? = null

        override fun save(position: PdfReadingPosition, pageCount: Int, title: String) {
            val time = System.currentTimeMillis()
            scope.launch {
                writes.withLock {
                    if (position == lastSaved) return@withLock
                    try {
                        write(position, pageCount, title, time, lastSaved == null)
                        lastSaved = position
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w("PdfLibraryIntegration", "Could not save PDF reading position", error)
                    }
                }
            }
        }
    }

    override suspend fun pdfShareUri(uri: Uri, title: String): Uri = withContext(Dispatchers.IO) {
        if (uri.scheme == ContentResolver.SCHEME_CONTENT) return@withContext uri
        if (uri.scheme != ContentResolver.SCHEME_FILE) throw IOException("Unsupported PDF source")
        val cache = File(context.cacheDir, "pdf-shares")
        if (!cache.isDirectory && !cache.mkdirs()) throw IOException("Cannot create PDF sharing cache")
        val expiry = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        cache.listFiles()?.filter { it.lastModified() < expiry }?.forEach { it.delete() }
        val name = suggestedExportName(uri.lastPathSegment, title, BookFormat.Pdf.extension, "Document")
        val copy = File.createTempFile("shared-", ".pdf", cache)
        try {
            ParcelFileDescriptor.AutoCloseInputStream(PdfiumDocumentOpener().openPublicPdf(context, uri)).use { input ->
                copy.outputStream().use { output -> copyAndHash(input, output) { coroutineContext.ensureActive() } }
            }
            FileProvider.getUriForFile(context, "${context.packageName}.pdf-share", copy, name)
        } catch (failure: Exception) {
            copy.delete()
            throw failure
        }
    }
}
